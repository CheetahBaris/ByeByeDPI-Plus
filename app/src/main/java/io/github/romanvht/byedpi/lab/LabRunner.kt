package io.github.romanvht.byedpi.lab

import android.content.Context
import android.net.Network
import androidx.core.content.edit
import io.github.romanvht.byedpi.core.ByeDpiProxyCmdPreferences
import io.github.romanvht.byedpi.data.AdviceStats
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.EngineStats
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.services.NativeEngine
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.HistoryUtils
import io.github.romanvht.byedpi.utility.LabProber
import io.github.romanvht.byedpi.utility.NetworkProfileUtils
import io.github.romanvht.byedpi.utility.ProbeFailureKind
import io.github.romanvht.byedpi.utility.SmartStrategySynthesizer
import io.github.romanvht.byedpi.utility.getCmdArgs
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.testConfiguration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.util.LinkedHashMap

/**
 * Цикл подбора — детерминированный автопилот в стиле b4 Discovery:
 * baseline-диагностика -> каталог семейств (очередь под тип провала) ->
 * мутации лучших -> финальная проверка. LLM занимает место в отчёте,
 * но не в очереди кандидатов.
 *
 * Движок запускается в режиме Proxy на отдельном порту (1081), чтобы не мешать
 * основному прокси приложения на 1080. Лучшая стратегия сохраняется в историю
 * и (опционально) автоматически применяется в настройки.
 *
 * Отличия от источника (ByeByeDPI-x-tg-ai, Part G):
 *  - probe-side сеть не привязывается: тестовый трафик в форке и так идёт
 *    через VPN-туннель/сеть телефона; привязка осталась только у LLM-запросов
 *    ([LabNetwork.find] + [LlmClient]);
 *  - вместо SiteCheckUtils — [LabProber];
 *  - после каждого прогона добавляется ADVICE-снимок движка
 *    (torst/tls_err/redirect/connect/ret) — он уходит в промпт модели.
 */
class LabRunner(
    private val ctx: Context,
    private val cfg: LabConfig,
    private val store: LabStore,
    private val log: (String) -> Unit,
    private val progress: (LabProgress) -> Unit = {}
) {

    private var llm: LlmClient? = null

    /** A6.3: модель участвует в прогоне (стартовое значение — по baseUrl). */
    @Volatile
    private var hasLlm = false

    /** A6.3: circuit-breaker — модель отключена в ходе прогона ошибкой запроса. */
    @Volatile
    private var llmDisabledByBreaker = false

    /** A6.3: причина отключения (видна в баннере UI). */
    @Volatile
    private var llmDisabledReason = ""

    /**
     * Живость LLM по probe (GET /models):
     *  - null  — не проверялась (клиента нет) или ещё нет результата;
     *  - true  — сервер подтвердил живость;
     *  - false — probe не ответил. Клиент НЕ удаляем: PocketPal/LM Studio
     *    мог быть ещё не запущен в момент старта прогона. Повторный probe
     *    выполняется в начале каждого раунда; первый analyze после
     *    неудачного probe идёт с осторожным таймаутом (45 с), чтобы не
     *    ждать полный llmTimeoutSec на мёртвый сервер.
     */
    private var llmProbeOk: Boolean? = null

    private val history = ArrayList<String>()
    private var llmNetwork: Network? = null

    /** Тестовая сеть probe-side (Part G). null = системная по умолчанию. */
    private var testNetwork: Network? = null

    /** О неудаче привязки предупреждаем один раз за прогон. */
    private var bindWarned = false

    /** Тип провала baseline: управляет очередью кандидатов (как в b4). */
    private var baselineFailure: ProbeFailureKind? = null

    /** Все результаты сессии: пул кандидатов для confirm с demote (фаза 4 b4). */
    private val sessionResults = ArrayList<StrategyResult>()

    /** A10-2: структурные анализы раундов текущего прогона — для памяти
     *  следующего запуска (сохраняются в LabStore.memory.txt). */
    private val runAnalyses = ArrayList<LlmAnalysis>()

    /** Нормализованные стратегии из встроенной базы: для них разрешён -d1. */
    private val d1Allowed = HashSet<String>()

    /** A8: у текущей лучшей стратегии есть -d 1 — потомкам разрешено наследовать.
     *  Победитель уже проверен поведением (часто это CMD пользователя с -d 1),
     *  модель строит варианты вокруг него; слепой запрет -d 1 выбрасывал бы
     *  все модельные предложения (ретенест 2026-12-20: 5/5 отклонено). */
    private var d1InheritBest = false

    suspend fun run(): LabResult {
        // Встроенный тест и Synthesizer работают на том же движке: два
        // параллельных прогона подрали бы нативный процесс.
        if (TestService.isRunning || SmartStrategySynthesizer.isRunning) {
            throw IllegalStateException(
                "Встроенное тестирование уже запущено — сначала останови его: " +
                    "лаборатория работает на своём движке"
            )
        }
        // Останавливаем основную сессию прокси: движок лаборатории забирает
        // нативный процесс себе (waitStop безопасен, когда сессии нет).
        ServiceManager.waitStop()
        try {
            return runInternal()
        } finally {
            // После прогона (включая ошибки и отмену) возвращаем приложение
            // в системную сеть и снимаем поднятые requestNetwork-сети.
            withContext(NonCancellable + Dispatchers.IO) {
                LabNetwork.bindAppProcess(ctx, null)
                LabNetwork.release(ctx)
            }
        }
    }

    private suspend fun runInternal(): LabResult {
        val started = System.currentTimeMillis()
        var round = 0
        var bestScore = 0.0
        var bestStrategy = ""
        var lastImprove = 0
        var stopReason = "завершено"
        var baseline: StrategyResult? = null

        val tried = LinkedHashSet<String>()

        // {blob:}/{listfile:}-макросы раскрываем до парсинга: сид без файла
        // blob отбрасывается вместе с опцией — ровно как их видит движок.
        fun expand(raw: String): String =
            runCatching { ByeDpiProxyCmdPreferences.expandMacros(raw, ctx) }.getOrDefault(raw)

        cfg.baseStrategies.forEach { raw ->
            val p = StrategyArgs.parse(expand(raw), cfg.sni)
            if (p.ok && p.normalized.isNotBlank()) d1Allowed.add(p.normalized)
        }

        fun normalized(raw: String): String? {
            val p = StrategyArgs.parse(expand(raw), cfg.sni)
            if (!p.ok || p.normalized.isBlank()) return null
            if (cfg.forbidD1 && isD1(p.argv) && p.normalized !in d1Allowed) return null
            return p.normalized
        }

        logConfig()

        val stored = runCatching { store.lastBest() }.getOrNull()
        if (stored != null && stored.score > 0 && stored.strategy.isNotBlank()) {
            log("Прошлый лучший результат: ${pct(stored.score)} — ${stored.strategy}")
        }

        val pending = LinkedHashSet<String>()
        if (stored != null) normalized(stored.strategy)?.let { pending.add(it) }

        val baseSeed = LinkedHashSet<String>()
        if (cfg.useBaseStrategies) {
            cfg.baseStrategies.forEach { raw ->
                normalized(raw)?.let { baseSeed.add(it) }
            }
        }
        val ownSeed = LinkedHashSet<String>()
        if (cfg.useOwnStrategies) {
            cfg.strategies.forEach { raw ->
                normalized(raw)?.let { ownSeed.add(it) }
            }
        }
        pending.addAll(baseSeed)
        pending.addAll(ownSeed)

        // Стратегии «Редактора» (главный экран → CMD-настройки):
        // текущая команда всегда идёт в прогон; история — уже проверенные,
        // помечаем их в tried, чтобы не гонять заново. Дедупликация — через
        // normalized, так что пересечение с базой/своими/прошлым лучшим
        // ничего не плодит.
        val editorCurrent = runCatching { ctx.getPreferences().getCmdArgs() }
            .getOrDefault("").trim()
        val editorCurrentNorm = normalized(editorCurrent)
        var editorHistoryCount = 0
        runCatching { HistoryUtils(ctx).getHistory() }
            .getOrDefault(emptyList())
            .mapNotNull { cmd -> normalized(cmd.text) }
            .forEach { if (tried.add(it)) editorHistoryCount++ }
        val editorAdded = editorCurrentNorm != null && pending.add(editorCurrentNorm)

        if (pending.isEmpty()) {
            // Каталог семейств (b4 Phase 1) вместо сетки вокруг одного шаблона.
            pending.addAll(StrategyFamilies.candidates(cfg, emptySet(), cfg.maxCandidates))
        }
        log(
            "Стартовый раунд: прошлый лучший ${if (stored?.strategy.isNullOrBlank()) "нет" else "да"}, " +
                "из базы ${baseSeed.size}, своих ${ownSeed.size}, " +
                "редактор ${if (editorAdded) "добавлен" else "уже в списке"}, " +
                "история редактора ${editorHistoryCount} шт. в «проверенных», " +
                "всего ${pending.size}"
        )

        // Тестовая сеть (Part G): пробы идут через выбранную сеть, а не через
        // системную по умолчанию. CELLULAR и не найдена — явная ошибка до
        // старта (никакого тихого отката на Wi-Fi).
        testNetwork = LabNetwork.acquire(ctx, cfg.testNetwork, cfg.bringUpNetwork)
        if (cfg.testNetwork == NetTarget.CELLULAR && testNetwork == null) {
            throw IllegalStateException(
                "Мобильная сеть недоступна: включи мобильные данные " +
                    "или выбери другую сеть для тестов"
            )
        }
        log(
            "Тестовая сеть: ${LabNetwork.targetLabel(cfg.testNetwork)}" +
                (testNetwork?.let { " — ${LabNetwork.label(ctx, it)}" } ?: "")
        )
        if (cfg.testNetwork == NetTarget.CELLULAR && cfg.llmNetwork == NetTarget.CELLULAR) {
            log("Внимание: тесты и LLM идут через мобильную сеть — запросы модели тоже расходуют мобильный трафик")
        }

        val localLlm = LabNetwork.isLoopbackUrl(cfg.baseUrl)
        hasLlm = cfg.baseUrl.isNotBlank()
        if (hasLlm) {
            // LLM-сторона: точечная привязка сети. Probe-side привязывается
            // отдельно (bindAppProcess перед каждым прогоном стратегии).
            llmNetwork = if (cfg.llmNetwork == NetTarget.USB || localLlm) {
                null
            } else {
                LabNetwork.find(ctx, cfg.llmNetwork)
            }
            llm = LlmClient(
                baseUrl = cfg.baseUrl,
                model = cfg.model,
                apiKey = cfg.apiKey,
                network = llmNetwork,
                readTimeoutMs = cfg.llmTimeoutSec.coerceIn(10, 1800) * 1000,
                params = cfg.llmParams,
                session = cfg.useSession,
                contextTokens = cfg.contextTokens,
                onLog = log
            )
            log(
                "LLM: ${llm?.baseUrl} (model=${cfg.model.ifBlank { "auto" }}) через " +
                    LabNetwork.targetLabel(cfg.llmNetwork) +
                    when {
                        localLlm -> " — локально, без привязки к сети"
                        llmNetwork != null -> " — ${LabNetwork.label(ctx, llmNetwork)}"
                        cfg.llmNetwork == NetTarget.USB -> " — без привязки к сети"
                        else -> " — сеть не найдена"
                    }
            )
            // Быстрая проверка живости (GET /models, ~4 с). Неответ probe'а
            // БОЛЬШЕ не отключает модель: сервер часто стартует медленнее
            // 4 с (холодный PocketPal/LM Studio). Клиент остаётся; живой
            // статус уточняется в начале каждого раунда, а первый analyze
            // после «неответа» идёт с осторожным таймаутом. Модель реально
            // выключается только на ошибке самого запроса (circuit-breaker).
            val alive = withContext(Dispatchers.IO) { runCatching { llm?.available() ?: false }.getOrDefault(false) }
            llmProbeOk = alive
            if (!alive) {
                log(
                    "Probe LLM: ${cfg.baseUrl} не ответил за 4 с — сервер, возможно, " +
                        "ещё запускается. Модель остаётся в прогоне: повторная " +
                        "проверка в начале каждого раунда, первый запрос — с таймаутом 45 с."
                )
            } else {
                log("Probe LLM: сервер отвечает — модель будет использоваться.")
            }
        }
        if (!hasLlm && cfg.baseUrl.isBlank()) {
            log("LLM отключена: работают только детерминированные мутации")
        }
        log("Сайтов: ${cfg.sites.size}, повторов: ${cfg.repeats}, раундов: ${cfg.rounds}")
        log("Стартовых стратегий: ${pending.size}")

        while (currentCoroutineContext().isActive) {
            // Повторная проверка живости LLM: после «неответа» probe'а сервер
            // мог запуститься, пока шёл раунд. Проверяем только при
            // не подтверждённой живости — лишний раз не дёргаем сервер.
            if (hasLlm && llmProbeOk == false) {
                val alive2 = withContext(Dispatchers.IO) { runCatching { llm?.available() ?: false }.getOrDefault(false) }
                llmProbeOk = alive2
                if (alive2) {
                    log("Probe LLM: сервер ответил — модель подключается к анализу раундов.")
                }
            }
            if (round >= cfg.rounds) {
                stopReason = "достигнуто число раундов"
                break
            }
            val elapsedMin = (System.currentTimeMillis() - started) / 60_000.0
            if (elapsedMin >= cfg.maxMinutes) {
                stopReason = "лимит времени"
                break
            }
            if (bestScore >= cfg.target) {
                stopReason = "цель достигнута (${pct(bestScore)})"
                break
            }
            if (round > 0 && cfg.patience > 0 && round - lastImprove >= cfg.patience) {
                stopReason = "нет прироста ${cfg.patience} раунд(а)"
                break
            }

            round++

            // Baseline нужен один раз, если включено переиспользование.
            if (baseline == null || !cfg.reuseBaseline) {
                progress(LabProgress(phase = "baseline", round = round, message = "Измеряю baseline…"))
                val b = probeStrategy("")
                log("baseline: ${b.ok}/${b.total} (${pct(b.score)})${perSiteDetail(b)}")
                if (baseline == null || !cfg.reuseBaseline) baseline = b

                // Phase 0 (b4): честная диагностика по baseline.
                if (b.engineError == null && b.total > 0 && b.score >= 1.0) {
                    stopReason = "works_without_bypass: всё открылось без стратегии"
                    log("Вердикт: все сайты открылись без обхода — блок не мешает, поиск не нужен.")
                    break
                }
                val failure = StrategyFamilies.dominantFailure(
                    b.perSite.values.map { it.failure }
                )
                if (failure != null) {
                    baselineFailure = failure
                    log("Тип провала baseline: $failure — очередь кандидатов переставлена под него")
                }
            }

            val run = runRound(round, pending.toList(), baseline, bestStrategy, bestScore)
            runCatching { store.saveRun(run) }
            runCatching { store.recordRun(run) }
            // Память победителей (b4 cache): победы копятся, 3 страйка — удаление.
            runCatching {
                val cache = store.loadWinners()
                val blocked = baseline?.perSite
                    ?.filterValues { it.ok < it.total }?.keys?.toSet()
                    ?: cfg.sites.toSet()
                val outcome = cache.learnRun(run.results, blocked)
                store.saveWinners(cache)
                if (outcome.added > 0 || outcome.removed > 0) {
                    log("Память победителей: +${outcome.added} побед, страйков ${outcome.strikes}, удалено ${outcome.removed} (3 страйка)")
                }
            }
            val scoreBefore = bestScore
            val roundBest = run.results
                .filter { it.engineError == null && it.total > 0 && it.strategy.isNotBlank() }
                .maxByOrNull { it.score }
            if (roundBest != null) {
                if (roundBest.score > bestScore + 1e-9) {
                    bestScore = roundBest.score
                    bestStrategy = roundBest.strategy
                    // A8: наследование -d 1 следует за текущим победителем.
                    d1InheritBest = hasD1(bestStrategy)
                }
                if (roundBest.score > scoreBefore + cfg.minImprovement) {
                    lastImprove = round
                    log("↑ Новый лучший: ${pct(bestScore)} — $bestStrategy")
                }
            }

            tried += run.results.map { it.strategy }.filter { it.isNotBlank() }
            sessionResults.addAll(run.results)

            // После первого прогона встроенной базы оставляем для LLM только топ
            // «Кандидатов»: модель не тонет в длинном списке и видит лучшие результаты.
            val analysisRun = if (round == 1 && cfg.useBaseStrategies &&
                run.results.size > cfg.maxCandidates
            ) {
                val top = run.results
                    .filter { it.engineError == null && it.total > 0 && it.strategy.isNotBlank() }
                    .sortedByDescending { it.score }
                    .take(cfg.maxCandidates)
                log("Базовый прогон: ${run.results.size} стратегий, для анализа отобрано топ-${top.size}")
                top.forEachIndexed { i, r ->
                    log("  топ-${i + 1}: ${r.ok}/${r.total} ${pct(r.score)} ${r.strategy}")
                }
                if (top.isNotEmpty()) run.copy(results = top) else run
            } else {
                run
            }

            if (bestScore >= cfg.target) {
                stopReason = "цель достигнута (${pct(bestScore)})"
                runCatching { store.saveReport(analysisRun, null, bestStrategy, bestScore) }
                break
            }

            val analysis = if (hasLlm) {
                progress(LabProgress(
                    phase = "analyze",
                    round = round,
                    message = "Анализ раунда моделью…",
                    bestStrategy = bestStrategy,
                    bestScore = bestScore
                ))
                try {
                    analyze(analysisRun, bestStrategy, bestScore, tried)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Circuit-breaker (A6.3): модель не смогла ответить —
                    // отключаем её до конца прогона (ждать llmTimeoutSec ради
                    // каждого раунда бессмысленно), но причинy показываем в UI:
                    // баннер с кнопкой «Сбросить», а не тихий фоллбэк. Клиент
                    // НЕ удаляем: reset вернёт модель, если сервер ожил.
                    llmDisabledByBreaker = true
                    llmDisabledReason = e.message ?: "ошибка запроса"
                    hasLlm = false
                    log("LLM недоступна: ${e.message} — отключаю модель до конца прогона (баннер «Сбросить» на экране)")
                    progress(LabProgress(
                        phase = "analyze",
                        round = round,
                        message = "LLM отключена: $llmDisabledReason",
                        bestStrategy = bestStrategy,
                        bestScore = bestScore,
                        llmError = llmDisabledReason
                    ))
                    null
                }
            } else {
                null
            }
            runCatching {
                store.saveReport(analysisRun, analysis, bestStrategy, bestScore)
            }

            // F2: если модель отключена, раунд НЕ заполняем каталожными
            // fallback-стратегиями: одиночные `-X -I 0.0.0.0 <флаг>` не работают
            // (вердикт пользователя 2026-12-20 — это трата времени девайса).
            // Лучший результат прогона сохраняется, вердикт считается по нему.
            if (analysis == null && llmDisabledByBreaker) {
                stopReason = "модель недоступна — раунды остановлены"
                log(
                    "Модель отключена (на экране баннер «Сбросить»). Останавливаю раунды: " +
                        "каталожные fallback-стратегии не дают результата. Вердикт считается " +
                        "по лучшему результату прогона; если есть победитель, он будет записан " +
                        "в поле «Свои стратегии». «Сбросить» вернёт модель для следующего прогона."
                )
                break
            }

            val candidates = pickCandidates(analysisRun, tried, bestStrategy, analysis)
            if (candidates.isEmpty()) {
                // A8: если модель работала, а валидных кандидатов не дала —
                // говорим прямо, что именно отклонено, а не «кандидаты
                // закончились» (это скрывало причину: дубликаты/-d 1/формат).
                stopReason = if (analysis != null)
                    "модель не предложила валидных кандидатов (все отклонены: дубликаты/параметры/формат)"
                else
                    "нет новых кандидатов"
                log("СТОП: $stopReason")
                break
            }

            pending.clear()
            pending.addAll(candidates)
            log("Следующий раунд: ${candidates.size} стратегий")
            candidates.forEachIndexed { i, s -> log("  ${i + 1}. $s") }
        }

        // Фаза 4 (b4 confirm): победитель считается найденным, если 3/3 подряд
        // открыл КАЖДЫЙ сайт основного прогона (пауза 2 с между попытками).
        // Сайты, которые не открылись в основном прогоне, не подтверждаются —
        // на сетях с жёстким блоком (googlevideo и т.п.) «все сайты 3/3»
        // недостижимо. Меньше — demote и следующий кандидат; до MAX_DEMOTES
        // demote за прогон.
        var confirmedStrategy: String? = null
        var confirmedSites: List<String> = emptyList()
        if (bestStrategy.isNotBlank() && bestScore > 0) {
            val demoted = HashSet<String>()
            var candidate = bestStrategy
            var tries = 0
            var lastProbe: StrategyResult? = null
            while (candidate.isNotBlank() && tries < ConfirmPolicy.MAX_DEMOTES) {
                tries++
                // Результат кандидата в основном прогоне: по нему решаем,
                // какие сайты подтверждать (только открытые).
                val mainRes = sessionResults
                    .filter { it.strategy == candidate && it.engineError == null && it.total > 0 }
                    .maxByOrNull { it.score }
                val confirmSites = mainRes?.perSite
                    ?.filterValues { it.ok > 0 }?.keys?.toList()
                    ?.takeIf { it.isNotEmpty() }
                    ?: cfg.sites
                progress(LabProgress(
                    phase = "confirm",
                    round = round,
                    message = "Подтверждаю $candidate (${ConfirmPolicy.RETRIES}/3, сайтов ${confirmSites.size})",
                    bestStrategy = bestStrategy,
                    bestScore = bestScore
                ))
                val v = probeStrategy(
                    candidate,
                    sites = confirmSites,
                    repeats = ConfirmPolicy.RETRIES,
                    attemptPauseMs = ConfirmPolicy.PAUSE_MS
                )
                lastProbe = v
                if (ConfirmPolicy.confirmed(mainRes, v)) {
                    confirmedStrategy = candidate
                    confirmedSites = confirmSites
                    val blocked = cfg.sites.filter { it !in confirmSites }
                    // F4: дребезг (1–2/3) не отклоняет кандидата — помечаем
                    // его в отчёте, а не валяем весь прогон.
                    val jitter = ConfirmPolicy.unstableSites(mainRes, v)
                    log(
                        "Подтверждено: $candidate — воспроизводимо на " +
                            "${confirmSites.size}/${cfg.sites.size} сайтах"
                    )
                    if (jitter.isNotEmpty()) {
                        log("Нестабильные сайты (дребезг 1–2/${ConfirmPolicy.RETRIES}): ${jitter.joinToString(", ")}")
                    }
                    if (blocked.isNotEmpty()) {
                        log(
                            "Не обходятся на этой сети (${blocked.size}) — " +
                                "нужен другой путь или это не DPI-блок: ${blocked.joinToString(", ")}"
                        )
                    }
                    stopReason = if (jitter.isEmpty()) {
                        "подтверждено 3/3 на ${confirmSites.size} сайтах"
                    } else {
                        "подтверждено (с дребезгом): ${jitter.size}/${confirmSites.size}, " +
                            "нестабильные сайты: ${jitter.joinToString(", ")}"
                    }
                    runCatching {
                        store.markConfirmed(candidate, confirmSites.size, cfg.sites.size)
                    }
                    break
                } else {
                    log(
                        "Не воспроизводимо (${v.ok}/${v.total})${perSiteDetail(v)} " +
                            "— demote: $candidate"
                    )
                    demoted.add(candidate)
                    candidate = ConfirmPolicy.nextCandidate(sessionResults, demoted) ?: ""
                }
            }
            if (confirmedStrategy == null) {
                stopReason = "not_reproducible: ничего не прошло подтверждение ${ConfirmPolicy.RETRIES}/3"
                log("Ни одна стратегия не подтверждена — применять нельзя, это шум.")
            }

            lastProbe?.let { v ->
                val confirmRun = LabRun(
                    id = "${LabStore.timestamp()}-confirm",
                    created = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                        .format(java.util.Date()),
                    sites = cfg.sites,
                    repeats = ConfirmPolicy.RETRIES,
                    baseline = baseline,
                    results = listOf(v),
                    network = networkSummary()
                )
                // Только история. recordRun намеренно не вызываем: результат
                // подтверждения — по подмножеству сайтов, и его 100%
                // засоряют глобальный топ (там должен оставаться честный
                // coverage основного прогона).
                runCatching { store.saveRun(confirmRun) }
            }
        }

        // Вердикт прогона (шаг 7, аналог Outcome в b4).
        val verdict = LabVerdicts.classify(baseline, confirmedStrategy != null, sessionResults)

        // Диагностика «не DPI»: системный DNS vs DoH + прямое TCP до заблокированных сайтов.
        if (verdict == Verdict.NOT_DPI_BLOCKED || verdict == Verdict.NOT_FOUND) {
            progress(LabProgress(
                phase = "diagnose",
                round = round,
                message = "Диагностика блокировки (DNS/DoH/TCP)…"
            ))
            for (site in cfg.sites) {
                val (dns, doh, tcp) = diagnoseSite(site)
                log(
                    "  $site: ${LabVerdicts.diagnoseBlock(dns, doh, tcp)}" +
                        // F3: если процесс не привязан к тестовой сети, DNS-проверка
                        // шла через основную сеть — помечаем честно.
                        (if (bindWarned) "  [DNS — основная сеть]" else "")
                )
            }
        }
        log("Вердикт: ${LabVerdicts.text(verdict)}")

        // Резюме прогона модели: отправляется ВСЕГДА, если LLM настроена и
        // сервер жив, — даже когда стратегия уже найдена и применять её уже
        // некуда. Это и точка контроля (в логе видно, что запрос ушёл и что
        // ответила модель), и механизм улучшения следующего прогона:
        // валидные стратегии из ответа сохраняются в model-suggestions.json.
        var modelSummary = ""
        when {
            cfg.baseUrl.isBlank() ->
                log("Резюме модели: LLM не настроена — пропущено.")
            llmDisabledByBreaker ->
                log("Резюме модели: модель отключена в ходе прогона (ошибка запроса) — пропущено.")
            else -> {
                // Сервер мог запуститься после последнего probe'а — ещё одна
                // попытка живости перед финальным запросом.
                if (llmProbeOk == false) {
                    val alive2 = withContext(Dispatchers.IO) { runCatching { llm?.available() ?: false }.getOrDefault(false) }
                    llmProbeOk = alive2
                    if (alive2) log("Probe LLM: сервер ответил — отправляю резюме прогона.")
                }
                if (llmProbeOk == false) {
                    log("Резюме модели: сервер не отвечает даже сейчас — пропущено.")
                } else {
                    modelSummary = requestRunSummary(
                        best = bestStrategy,
                        bestScore = bestScore,
                        confirmed = confirmedStrategy,
                        confirmedSites = confirmedSites,
                        verdictText = LabVerdicts.text(verdict),
                        stopReason = stopReason,
                        baseline = baseline,
                        rounds = round,
                        seconds = (System.currentTimeMillis() - started) / 1000
                    )
                }
            }
        }

        val topStrategies = runCatching {
            store.bestStrategies()
                .filter {
                    it.strategy.isNotBlank() && it.score > 0 &&
                        !(cfg.forbidD1 && isD1(StrategyArgs.parse(it.strategy, cfg.sni).argv))
                }
                .take(cfg.maxCandidates)
                .map { it.strategy }
        }.getOrDefault(emptyList())

        val result = LabResult(
            bestStrategy = bestStrategy,
            bestScore = bestScore,
            rounds = round,
            stopReason = stopReason,
            seconds = (System.currentTimeMillis() - started) / 1000,
            topStrategies = topStrategies,
            verdict = verdict.name,
            modelSummary = modelSummary
        )
        runCatching { store.saveResult(result) }

        // A10-2: память прогона — выводы (анализы модели + итоговое резюме)
        // сохраняются для следующего запуска. Прогон без модели (пустые
        // анализы и пустое резюме) существующую память НЕ перезаписывает.
        if (runAnalyses.isNotEmpty() || modelSummary.isNotBlank()) {
            val memory = buildRunMemory(result)
            runCatching { store.saveMemory(memory) }
            log("Память прогона сохранена для следующего запуска (${memory.length} символов)")
        }

        if (topStrategies.isNotEmpty()) {
            log("Топ стратегий (${topStrategies.size}) для следующего запуска:")
            topStrategies.forEachIndexed { i, s -> log("  ${i + 1}. $s") }
        }

        // Применяем только подтверждённую стратегию (иначе — шум одного прогона).
        if (cfg.autoApply && confirmedStrategy != null) {
            applyBest(confirmedStrategy)
        }

        log("Готово (${result.seconds} с). Лучшее: ${bestStrategy.ifBlank { "нет" }} (${pct(bestScore)})")
        log("Причина остановки: $stopReason")
        progress(LabProgress(
            phase = "done",
            round = round,
            message = "Готово: ${pct(bestScore)}",
            bestStrategy = bestStrategy,
            bestScore = bestScore
        ))
        return result
    }

    // ------------------------------------------------------------------ раунд

    private suspend fun runRound(
        round: Int,
        strategies: List<String>,
        baseline: StrategyResult?,
        bestStrategy: String,
        bestScore: Double
    ): LabRun {
        val id = "${LabStore.timestamp()}-r$round"
        val results = ArrayList<StrategyResult>()

        log("── Раунд $round ($id): ${strategies.size} стратегий")

        for ((i, strategy) in strategies.withIndex()) {
            currentCoroutineContext().ensureActive()
            progress(LabProgress(
                phase = "probe",
                round = round,
                index = i + 1,
                total = strategies.size,
                message = strategy,
                bestStrategy = bestStrategy,
                bestScore = bestScore
            ))
            val r = probeStrategy(strategy)
            results.add(r)
            log(
                "  ${r.ok}/${r.total}  ${pct(r.score)}  ${strategy.ifBlank { "<baseline>" }}" +
                    "  ${r.sec}с" +
                    perSiteDetail(r) +
                    (if (r.engineError != null) "  [${r.engineError}]" else "") +
                    adviceSuffix(r.advice)
            )
        }

        return LabRun(
            id = id,
            created = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date()),
            sites = cfg.sites,
            repeats = cfg.repeats,
            baseline = baseline,
            results = results,
            network = networkSummary()
        )
    }

    /**
     * Диагностика одного сайта для вердикта NOT_DPI_BLOCKED (минимум дизайна):
     * системный DNS, DoH через HTTPS (cloudflare-dns.com) и прямое TCP:443.
     * Triple(dnsResolves, dohWorks, tcpConnects); ошибки сети = false.
     */
    private suspend fun diagnoseSite(site: String): Triple<Boolean, Boolean, Boolean> {
        val host = site.substringAfter("://").substringBefore('/').substringBefore(':')
        if (host.isBlank()) return Triple(false, false, false)
        return withContext(Dispatchers.IO) {
            // DNS следует процессной сети (покрывается привязкой probe'ов);
            // DoH и TCP привязываем точечно к тестовой сети (F3), чтобы
            // вердикты измерялись в той же сети, где и результаты подбора.
            val dns = runCatching {
                java.net.InetAddress.getByName(host)
                true
            }.isSuccess
            val doh = runCatching {
                val conn = LabNetwork.openConnection(
                    testNetwork,
                    java.net.URL("https://cloudflare-dns.com/dns-query?name=$host&type=A")
                ) as java.net.HttpURLConnection
                conn.connectTimeout = 4_000
                conn.readTimeout = 4_000
                conn.setRequestProperty("Accept", "application/dns-json")
                val code = conn.responseCode
                conn.disconnect()
                code == 200
            }.getOrDefault(false)
            val tcp = runCatching {
                java.net.Socket().use { s ->
                    LabNetwork.bindSocket(s, testNetwork)
                    s.connect(java.net.InetSocketAddress(host, 443), 3_000)
                    true
                }
            }.getOrDefault(false)
            Triple(dns, doh, tcp)
        }
    }

    private fun networkSummary(): String = buildString {
        append("Тест: ").append(LabNetwork.targetLabel(cfg.testNetwork))
        testNetwork?.let { append(" — ").append(LabNetwork.label(ctx, it)) }
        append("; LLM: ").append(LabNetwork.targetLabel(cfg.llmNetwork))
        llmNetwork?.let { append(" — ").append(LabNetwork.label(ctx, it)) }
    }

    private suspend fun probeStrategy(
        strategy: String,
        sites: List<String> = cfg.sites,
        repeats: Int = cfg.repeats,
        attemptPauseMs: Long = 0
    ): StrategyResult {
        val parsed = StrategyArgs.parse(expandMacros(strategy), cfg.sni)
        if (!parsed.ok) {
            return StrategyResult(strategy, engineError = "невалидно: ${parsed.error}")
        }
        // A8: !d1InheritBest — потомки победителя с -d 1 проверяются, а не
        // отбрасываются (иначе модельные кандидаты умирают здесь даже после
        // add(); см. pickCandidates).
        if (cfg.forbidD1 && !d1InheritBest && isD1(parsed.argv) && parsed.normalized !in d1Allowed) {
            return StrategyResult(strategy, engineError = "запрещён -d 1")
        }

        val t0 = System.currentTimeMillis()
        val configuration = withContext(Dispatchers.IO) {
            runCatching { testConfiguration(ctx, parsed.normalized, "127.0.0.1", cfg.port) }
        }.getOrElse {
            return StrategyResult(parsed.normalized, engineError = "config: ${it.message}")
        }

        var engine: NativeEngine? = null
        // Привязываем процесс приложения к тестовой сети: тогда DNS и любые
        // прямые соединения тоже уходят в неё, а не в Wi-Fi по умолчанию.
        if (testNetwork != null && !LabNetwork.bindAppProcess(ctx, testNetwork)) {
            // F3: первый отказ может быть LTE-рандаутом между find и bind —
            // перенаходим сеть и повторяем привязку один раз.
            LabNetwork.find(ctx, cfg.testNetwork)?.let { testNetwork = it }
            // A9: диагностика привязки — один раз за прогон. Раньше она
            // печаталась на каждый probe (~40 одинаковых строк на раунд).
            val diag: ((String) -> Unit)? = if (bindWarned) null else { line -> log(line) }
            if (!LabNetwork.bindAppProcess(ctx, testNetwork, log = diag) && !bindWarned) {
                bindWarned = true
                log(
                    "Не удалось привязать процесс к тестовой сети — прямые проверки " +
                        "(вердикты) пойдут через основную сеть; движок привязан отдельно. " +
                        "Результаты probe'ов в этом случае не полностью в тестовой сети. " +
                        "Дальше об отказах привязки молчим."
                )
            }
        }
        return try {
            withContext(Dispatchers.IO) {
                val e = NativeEngine(ctx, Mode.Proxy, foreground = false)
                engine = e
                e.connect()
                // Процесс движка создаёт сокеты уже в тестовой сети.
                e.setNetwork(testNetwork)
                e.start(configuration)
            }
            delay(150)
            if (!waitForPort(cfg.port, 4_000, open = true)) {
                log("Порт ${cfg.port} не открылся (pid=${engine?.processId})")
                return StrategyResult(parsed.normalized, engineError = "движок не поднялся")
            }

            val pairs = withContext(Dispatchers.IO) {
                LabProber("127.0.0.1", cfg.port).checkSitesAsync(
                    sites = sites,
                    requestsCount = repeats,
                    requestTimeout = cfg.timeoutSec,
                    concurrentRequests = cfg.concurrency.coerceAtLeast(1),
                    fullLog = false,
                    onSiteChecked = null,
                    attemptPauseMs = attemptPauseMs
                )
            }

            val perSite = LinkedHashMap<String, SiteStat>()
            for (p in pairs) perSite[p.site] = SiteStat(p.successCount, repeats, p.failure, p.kbps)

            // ADVICE-снимок движка (Part A): torst/tls_err/redirect/connect/ret.
            // Берём до остановки движка; в промпт модели уходит для baseline
            // и для лучшей стратегии.
            val advice = runCatching {
                engine?.queryStats()?.first?.let { EngineStats.fromJson(it)?.advice }
            }.getOrNull() ?: AdviceStats()

            StrategyResult(
                strategy = parsed.normalized,
                perSite = perSite,
                sec = (System.currentTimeMillis() - t0) / 1000,
                advice = advice
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            StrategyResult(
                parsed.normalized,
                engineError = e.message?.take(120) ?: e.javaClass.simpleName
            )
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { engine?.stop() }
                waitForPort(cfg.port, 2_500, open = false)
                LabNetwork.bindAppProcess(ctx, null)
            }
        }
    }

    /** {blob:}/{listfile:}-макросы: раскрываем до парсинга (как движок). */
    private fun expandMacros(raw: String): String =
        runCatching { ByeDpiProxyCmdPreferences.expandMacros(raw, ctx) }.getOrDefault(raw)

    /** Ждёт, пока порт откроется (open=true) или освободится (open=false). */
    private suspend fun waitForPort(port: Int, timeoutMs: Long, open: Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            // Обязательно вне главного потока: иначе Android бросает
            // NetworkOnMainThreadException и проверка всегда «не поднялся».
            val connected = withContext(Dispatchers.IO) {
                runCatching {
                    Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 250) }
                }.isSuccess
            }
            if (connected == open) return true
            delay(120)
        }
        return false
    }

    // ------------------------------------------------------------- LLM/отбор

    private suspend fun analyze(
        run: LabRun,
        best: String,
        bestScore: Double,
        tried: Collection<String>
    ): LlmAnalysis {
        val client = llm ?: throw IllegalStateException("LLM не настроена")
        val system = PromptBuilder.system(
            knowledgeBase = cfg.knowledgeBase,
            useKnowledge = cfg.useKnowledge,
            systemPrompt = cfg.systemPrompt,
            useSystemPrompt = cfg.useSystemPrompt,
            detailed = cfg.detailedAnalysis
        )
        val systemTokens = PromptBuilder.estimateTokens(system)
        val reuseSession = cfg.useSession && client.hasSessionHistory()

        // Сжимаем промпт сами: сначала режем таблицу результатов (хвост по
        // score; строки best и baseline остаются всегда), затем список
        // проверенных и историю. Цель — 80% бюджета: оценка токенов занижает
        // пути, флаги и цифры (A9: прогон 20261220-153005 упёрся в контекст).
        val budget =
            if (cfg.contextTokens > 0) cfg.contextTokens - cfg.maxTokens - 128 else Int.MAX_VALUE
        var triedLimit = 15
        var historyLimit = 3
        var maxResultRows = 0 // 0 = все строки таблицы
        var user: String
        var promptTokens: Int
        while (true) {
            user = PromptBuilder.user(
                run = run,
                history = history,
                bestStrategy = best,
                bestScore = bestScore,
                tried = tried,
                maxCandidates = cfg.maxCandidates,
                minImprovement = cfg.minImprovement,
                triedLimit = triedLimit,
                historyLimit = historyLimit,
                maxResultRows = maxResultRows,
                memory = if (cfg.useMemory) cfg.memory else ""
            )
            // В одной сессии system/правила/база уже лежат в истории:
            // повторно их не отправляем и не считаем как новые токены.
            val sessionPart = if (cfg.useSession) client.sessionTokens() else 0
            val systemPart = if (cfg.useSession && sessionPart > 0) 0 else systemTokens
            promptTokens = systemPart + sessionPart + PromptBuilder.estimateTokens(user)
            if (cfg.contextTokens <= 0) break
            if (promptTokens * 5 <= budget * 4) break
            if (maxResultRows == 0) {
                maxResultRows = 8
            } else if (triedLimit > 8) {
                triedLimit = 8
            } else if (historyLimit > 1) {
                historyLimit = 1
            } else if (maxResultRows > 5) {
                maxResultRows = 5
            } else if (triedLimit > 3) {
                triedLimit = 3
            } else {
                break
            }
        }
        if (cfg.contextTokens > 0) {
            val squeezed = buildString {
                if (maxResultRows > 0) append("таблицы $maxResultRows строк")
                if (triedLimit < 15) {
                    if (isNotEmpty()) append(", ")
                    append("проверенных $triedLimit")
                }
                if (historyLimit < 3) {
                    if (isNotEmpty()) append(", ")
                    append("истории $historyLimit")
                }
            }
            log(
                "Контекст: промпт ~$promptTokens + ответ ≤${cfg.maxTokens} = " +
                    "~${promptTokens + cfg.maxTokens} из ${cfg.contextTokens} токенов" +
                    if (squeezed.isNotEmpty()) " (сжато: $squeezed)" else ""
            )
            if (promptTokens + cfg.maxTokens > cfg.contextTokens) {
                log(
                    "ВНИМАНИЕ: промпт ~$promptTokens + ответ ≤${cfg.maxTokens} = " +
                        "~${promptTokens + cfg.maxTokens} больше контекста ${cfg.contextTokens} — " +
                        "LlmClient по подсказке сервера увеличит бюджет ответа и повторит, " +
                        "затем сожмёт сессию; если не поможет — честно назовёт причину. " +
                        "Уменьши сайты/повторы/кандидатов либо подними контекст модели."
                )
            }
        }

        // Полные промпты в лог: по ним можно разобрать поведение модели без
        // повтора запуска. A9: заголовки показывают реальный состав и помечают,
        // что system может ещё сжаться внутри LlmClient.
        if (reuseSession) {
            log(
                "──── LLM system prompt: уже в сессии " +
                    "(история ~${client.sessionTokens()} токенов), повторно не отправляется ────"
            )
        } else {
            val ruleTokens = if (cfg.useSystemPrompt) {
                PromptBuilder.estimateTokens(
                    cfg.systemPrompt.trim().ifEmpty { PromptBuilder.defaultSystemPrompt() }
                )
            } else {
                0
            }
            val kbTokens = if (cfg.useKnowledge) PromptBuilder.estimateTokens(cfg.knowledgeBase) else 0
            val schemaTokens = PromptBuilder.estimateTokens(PromptBuilder.responseFormat(cfg.detailedAnalysis))
            log(
                "──── LLM system prompt: ~$systemTokens токенов " +
                    "(правила ~$ruleTokens + база ~$kbTokens + схема ~$schemaTokens; " +
                    "до возможного сжатия сессии) ────"
            )
            log(system)
        }
        log(
            "──── LLM user prompt: ~${PromptBuilder.estimateTokens(user)} токенов " +
                "(итого промпт ~$promptTokens) ────"
        )
        log(user)

        // Первый запрос после неподтверждённого probe'а: не ждём полный
        // llmTimeoutSec на мёртвый сервер — 45 с хватает, чтобы локальная
        // модель начала генерацию. Если и это не помогло — circuit-breaker.
        val timeoutOverride = if (llmProbeOk == false) 45_000 else 0
        val text = try {
            withContext(Dispatchers.IO) { client.chat(system, user, cfg.maxTokens, timeoutOverride) }
        } catch (e: java.net.SocketTimeoutException) {
            throw IllegalStateException(
                if (timeoutOverride > 0)
                    "таймаут LLM: модель не ответила за 45 с (первый запрос после " +
                        "неответа probe'а — сервер, скорее всего, не запущен)."
                else
                    "таймаут LLM: модель не ответила за ${cfg.llmTimeoutSec} с. " +
                        "Увеличь «Ответ LLM, с» или уменьши «Ответ, токенов»/«Контекст».",
                e
            )
        }
        log("──── LLM ответ (${text.length} символов) ────")
        log(text)
        // Строгий JSON-контракт (A1.2): ответ без полного набора обязательных
        // полей — «не по формату»; кандидаты берутся ТОЛЬКО из валидного
        // анализа, проза в очередь кандидатов не собирается.
        var parsed = PromptBuilder.parseAnalysisStrict(text, cfg.detailedAnalysis)
        if (!parsed.ok) {
            // Небольшие модели иногда отвечают прозой, ломают JSON или
            // обрезают его по max_tokens — один повтор с точной схемой + причиной.
            val hitLimit = parsed.failure == AnalysisFailure.TRUNCATED &&
                PromptBuilder.estimateTokens(text) >= cfg.maxTokens * 9 / 10
            // F1: сервер не даст больше остатка контекста (контекст − промпт),
            // поэтому повтор урезает бюджет ответа, а не советует «увеличить».
            val headroom = if (cfg.contextTokens > 0) {
                cfg.contextTokens - promptTokens - 128
            } else {
                Int.MAX_VALUE
            }
            val retryBudget = cfg.maxTokens.coerceAtMost(headroom.coerceAtLeast(256))
            log(
                "Модель ответила не по формату (${parsed.reason()})." +
                    (if (hitLimit) " Похоже, упёрлась в лимит «Ответ, токенов»=${cfg.maxTokens} — " +
                        "повторяю с бюджетом ответа ≤$retryBudget токенов." else "") +
                    " Повторяю запрос с точной схемой"
            )
            val correction = PromptBuilder.analysisRetryPrompt(parsed, cfg.detailedAnalysis)
            val retry = runCatching {
                withContext(Dispatchers.IO) {
                    if (cfg.useSession) {
                        client.followUp(correction, retryBudget)
                    } else {
                        client.chat(system, user + "\n\n" + correction, retryBudget)
                    }
                }
            }.getOrNull()
            if (retry != null) {
                log("──── LLM повторный ответ (${retry.length} символов) ────")
                log(retry)
                val second = PromptBuilder.parseAnalysisStrict(retry, cfg.detailedAnalysis)
                if (second.ok) {
                    parsed = second
                } else {
                    log(
                        "Анализ пропущен: модель ответила не по формату " +
                            "(причина: ${second.reason()}). Раунд продолжается без модельных " +
                            "кандидатов — ничего не додумывается."
                    )
                }
            } else {
                log("Повторный ответ не получен — раунд продолжается без модельных кандидатов.")
            }
        }
        // Проза модели (если анализ так и не сложился) остаётся читаемым
        // резюме для человека в журнале и истории — но НЕ источником кандидатов.
        val analysis = parsed.analysis ?: LlmAnalysis(summary = text.trim().take(1500))
        if (analysis.summary.isNotBlank()) {
            history.add("${run.id}: ${analysis.summary.take(220)}")
            while (history.size > 8) history.removeAt(0)
        }
        runAnalyses.add(analysis)
        return analysis
    }

    /**
     * A10-2: текст памяти прогона для следующего запуска. Короткий набор
     * выводов: лучшая стратегия и вердикт, гипотезы и находки модели по
     * раундам, итоговое резюме. Текст редактируется пользователем в поле
     * «Память прошлых прогонов» на экране Lab.
     */
    private fun buildRunMemory(result: LabResult): String = buildString {
        append("Прошёл прогон: лучшая `").append(result.bestStrategy.ifBlank { "нет" })
            .append("` (").append(pct(result.bestScore)).append("), раундов ")
            .append(result.rounds).append(", остановка: ").append(result.stopReason).append('\n')
        if (result.verdict.isNotBlank()) {
            append("Вердикт: ").append(result.verdict).append('\n')
        }
        runAnalyses.forEachIndexed { i, a ->
            append("\nАнализ раунда ").append(i + 1).append(":\n")
            if (a.summary.isNotBlank()) {
                append("- ").append(a.summary.take(300)).append('\n')
            }
            a.hypotheses.take(3).forEach {
                if (it.isNotBlank()) append("- гипотеза: ").append(it.take(160)).append('\n')
            }
            a.findings.take(4).forEach { f ->
                if (f.arg.isNotBlank()) {
                    append("- ").append(f.arg).append(": ").append(f.effect.take(120))
                    if (f.confidence.isNotBlank()) append(" (").append(f.confidence).append(')')
                    append('\n')
                }
            }
        }
        if (result.modelSummary.isNotBlank()) {
            append("\nИтог прогона (модель):\n")
            append(result.modelSummary.trim().take(1200)).append('\n')
        }
    }.trim()

    /**
     * Итоговое резюме прогона в модель. Отправляется всегда, когда клиент
     * жив: короткие факты + просьба о разборе и советах. Ответ — в лог и в
     * [LabResult.modelSummary]. Кандидаты модели берутся ТОЛЬКО из структурного
     * анализа раунда (analysis.next) — свободное резюме предназначено человеку
     * и в очередь кандидатов не собирается. Ошибка запроса здесь НЕ роняет
     * прогон — итог уже посчитан, резюме лишь дополняет его.
     */
    private suspend fun requestRunSummary(
        best: String,
        bestScore: Double,
        confirmed: String?,
        confirmedSites: List<String>,
        verdictText: String,
        stopReason: String,
        baseline: StrategyResult?,
        rounds: Int,
        seconds: Long
    ): String {
        val client = llm ?: return ""
        val system = PromptBuilder.system(
            knowledgeBase = cfg.knowledgeBase,
            useKnowledge = cfg.useKnowledge,
            systemPrompt = cfg.systemPrompt,
            useSystemPrompt = cfg.useSystemPrompt
        )
        // ADVICE лучшей стратегии сессии (Part A): для модели это прямой
        // сигнал, где обход умирает (torst/redirect/ret).
        val bestAdvice = sessionResults
            .filter { it.strategy == best && it.engineError == null }
            .maxByOrNull { it.score }?.advice
        val user = PromptBuilder.summaryUser(
            network = networkSummary(),
            baseline = baseline,
            sites = cfg.sites,
            best = best,
            bestScore = bestScore,
            confirmed = confirmed,
            confirmedSites = confirmedSites,
            verdictText = verdictText,
            stopReason = stopReason,
            rounds = rounds,
            seconds = seconds,
            bestAdvice = bestAdvice
        )
        log("──── LLM: резюме прогона (~${PromptBuilder.estimateTokens(user)} токенов user) ────")
        log(user)
        val timeoutOverride = if (llmProbeOk == false) 45_000 else 0
        val text = runCatching {
            // F7b: резюме — проза, не JSON. jsonMode=false убирает принудительный
            // response_format, иначе сервер валидирует прозу как JSON и валит её
            // в 502 structured_output_failed (лог lab_20261220_165935, строка 483).
            withContext(Dispatchers.IO) { client.chat(system, user, 700, timeoutOverride, jsonMode = false) }
        }.getOrElse {
            log("Резюме модели не получено: ${it.message}")
            return ""
        }
        log("──── Модель ответила на резюме (${text.length} символов) ────")
        log(text)
        return text
    }

    private fun pickCandidates(
        run: LabRun,
        tried: Set<String>,
        best: String,
        analysis: LlmAnalysis? = null
    ): List<String> {
        val out = ArrayList<String>()
        val seen = HashSet<String>()

        // A8: -d 1 наследуется потомкам, если он есть у лучшей стратегии:
        // победитель уже проверен поведением (часто это CMD пользователя с
        // -d 1), модель строит варианты вокруг него. Без наследования все
        // модельные предложения отклонялись по forbidD1 (ретенест 2026-12-20: 5/5).
        val d1Inherit = hasD1(best)

        fun add(raw: String) {
            val p = StrategyArgs.parse(raw, cfg.sni)
            if (!p.ok || p.normalized.isBlank()) return
            if (p.normalized in tried || p.normalized in seen) return
            if (cfg.forbidD1 && !d1Inherit && isD1(p.argv) && p.normalized !in d1Allowed) return
            seen.add(p.normalized)
            out.add(p.normalized)
        }

        // Предложения модели — ПЕРВЫМИ в очереди: модель зовём именно ради
        // улучшения результата следующего раунда, а не только ради отчёта.
        // Источник модельных кандидатов — ТОЛЬКО структурный анализ.next
        // (строгий JSON-контракт); из свободного текста резюме ничего не
        // собирается — иначе в очередь утекают стратегии, которых не тестировали.
        // Валидация/дедупликация/-d1 — через add().
        val modelNext = analysis?.next.orEmpty()
        if (out.size < cfg.maxCandidates) {
            modelNext.forEach { add(it.args) }
        }
        if (analysis != null) {
            log(
                if (modelNext.isEmpty())
                    "Кандидаты модели, раунд ${run.id}: нет (валидных next_strategies нет)"
                else
                    "Кандидаты модели, раунд ${run.id}: " + modelNext.joinToString { it.args }
            )
            // A8: модель работает — раунд состоит ТОЛЬКО из её кандидатов.
            // Fallback-добор (tuning/winners/каталог/мутации) не подмешиваем:
            // одиночные каталожные `-X -I 0.0.0.0 <флаг>` тратят время девайса
            // вместо предложений модели (вердикт пользователя 2026-12-20).
            // Если модель не дала ничего валидного — вызывающий остановит
            // прогон с честной причиной (см. «модель не предложила...»).
            return out.take(cfg.maxCandidates)
        }

        // Фаза 2 tuning (b4 optimize): сужаем вокруг текущего победителя
        // (TTL sweep / двоичный поиск позиции) до новых записей каталога.
        if (best.isNotBlank() && out.size < cfg.maxCandidates) {
            for (s in StrategyTuning.candidates(
                cfg = cfg,
                run = run,
                best = best,
                tried = tried + out,
                limit = 2
            )) add(s)
        }

        // Память победителей (b4 cache.go): проверенные на этой сети стратегии
        // идут в очередь раньше каталога.
        if (out.size < cfg.maxCandidates) {
            val memory = runCatching {
                store.loadWinners().candidates(
                    tried = tried + out,
                    limit = cfg.maxCandidates - out.size
                )
            }.getOrDefault(emptyList())
            memory.forEach { add(it.strategy) }
        }

        // Автопилот детерминированный (b4): затем новые кандидаты каталога
        // (очередь переставлена под тип провала baseline), потом мутации.
        // Предложения модели (если были) уже стоят в начале очереди.
        if (out.size < cfg.maxCandidates) {
            for (s in StrategyFamilies.candidates(
                cfg = cfg,
                tried = tried + out,
                limit = cfg.maxCandidates - out.size,
                failure = baselineFailure
            )) add(s)
        }

        // Мутации вокруг лучших стратегий раунда — «фаза оптимизации».
        val extra = if (best.isNotBlank()) listOf(best) else emptyList()
        if (out.size < cfg.maxCandidates) {
            for (s in StrategyMutations.from(
                run = run,
                cfg = cfg,
                tried = tried + out,
                limit = cfg.maxCandidates - out.size,
                extraParents = extra
            )) add(s)
        }

        return out.take(cfg.maxCandidates)
    }

    // ------------------------------------------------------------- логирование

    /**
     * A6.3: кнопка «Сбросить» в баннере circuit-breaker'а. Повторно проверяет
     * живость модели, отключённой после ошибок. Успех — возвращает модель в
     * прогон (следующие раунды снова идут с анализом); неудача — обновляет
     * причину в баннере. Возвращает новую причину или null (модель снова жива).
     */
    suspend fun resetLlm(): String? {
        if (!llmDisabledByBreaker) return null
        val client = llm ?: return llmDisabledReason
        val alive = withContext(Dispatchers.IO) {
            runCatching { client.available() }.getOrDefault(false)
        }
        return if (alive) {
            llmDisabledByBreaker = false
            llmDisabledReason = ""
            hasLlm = true
            llmProbeOk = true
            log("LLM: circuit-breaker сброшен — модель снова в прогоне")
            progress(LabProgress(phase = "analyze", message = "LLM снова доступна", llmError = ""))
            null
        } else {
            llmDisabledReason = "сервер по-прежнему не отвечает"
            log("LLM: сброс не удался — сервер по-прежнему не отвечает")
            progress(LabProgress(
                phase = "analyze",
                message = "LLM недоступна: $llmDisabledReason",
                llmError = llmDisabledReason
            ))
            llmDisabledReason
        }
    }

    private fun logConfig() {
        log("════════ Конфигурация запуска ════════")
        log(
            "LLM: ${cfg.baseUrl}  model=${cfg.model.ifBlank { "auto" }}  " +
                "timeout=${cfg.llmTimeoutSec}с  context=${cfg.contextTokens}  " +
                "max_tokens=${cfg.maxTokens}"
        )
        log("Параметры API: ${cfg.llmParams.describe()}")
        log(
            "Подбор: раундов=${cfg.rounds}  повторов=${cfg.repeats}  " +
                "кандидатов=${cfg.maxCandidates}  стоп без прироста=${cfg.patience}  " +
                "параллельно=${cfg.concurrency}  таймаут=${cfg.timeoutSec}с"
        )
        log(
            "Сеть: тест=${LabNetwork.targetLabel(cfg.testNetwork)}" +
                (if (cfg.bringUpNetwork) " (поднимать: да)" else "") +
                ", LLM=${LabNetwork.targetLabel(cfg.llmNetwork)}"
        )
        log("Сайты (${cfg.sites.size}): ${cfg.sites.joinToString(", ")}")
        log(
            "Стратегии: база=" + (if (cfg.useBaseStrategies) "${cfg.baseStrategies.size}" else "выкл") +
                ", свои=" + (if (cfg.useOwnStrategies) "${cfg.strategies.size}" else "выкл") +
                ", прошлый лучший=да/нет (см. ниже)"
        )
        log(
            "Системный промпт (правила): " +
                if (cfg.useSystemPrompt) {
                    val p = cfg.systemPrompt.trim()
                    if (p.isEmpty()) "по умолчанию" else "~${PromptBuilder.estimateTokens(p)} токенов"
                } else {
                    "не отправляется"
                }
        )
        log(
            "System всего (правила + база + схема): " +
                "~${PromptBuilder.estimateTokens(
                    PromptBuilder.system(
                        cfg.knowledgeBase, cfg.useKnowledge, cfg.systemPrompt, cfg.useSystemPrompt,
                        cfg.detailedAnalysis
                    )
                )} токенов"
        )
        log(
            "Режим LLM: " +
                if (cfg.useSession) {
                    "одна сессия — system, правила и база отправляются один раз"
                } else {
                    "каждый запрос отдельно"
                }
        )
        log(
            "Анализ модели: " +
                if (cfg.detailedAnalysis) {
                    "подробный — полная схема (summary, выводы, гипотезы)"
                } else {
                    "краткий — только стратегии (компактная схема)"
                }
        )
        log(
            "Память прошлых прогонов: " +
                if (!cfg.useMemory || cfg.memory.isBlank()) "выкл"
                else "вкл (${cfg.memory.length} символов)"
        )
        log(
            "База знаний: " +
                if (cfg.useKnowledge && cfg.knowledgeBase.isNotBlank()) {
                    "~${PromptBuilder.estimateTokens(cfg.knowledgeBase)} токенов"
                } else {
                    "выключена"
                }
        )
        log("══════════════════════════════════════")
    }

    private fun perSiteDetail(r: StrategyResult): String {
        if (r.perSite.isEmpty()) return ""
        return " | " + r.perSite.entries.joinToString("  ") { (site, stat) ->
            "$site=${stat.ok}/${stat.total}" + (stat.failure?.let { "!$it" } ?: "")
        }
    }

    /**
     * ADVICE-суффикс строки результата (A4.3): только ненулевые счётчики
     * (torst/tls_err/redirect/connect/ret). Журнал разбирает его и рисует
     * ADVICE-чипы; при нулевых счётчиках строка не засоряется.
     */
    private fun adviceSuffix(a: AdviceStats): String {
        val parts = ArrayList<String>()
        if (a.torst > 0) parts.add("torst=${a.torst}")
        if (a.tlsErr > 0) parts.add("tls_err=${a.tlsErr}")
        if (a.redirect > 0) parts.add("redirect=${a.redirect}")
        if (a.connect > 0) parts.add("connect=${a.connect}")
        if (a.ret > 0) parts.add("ret=${a.ret}")
        return if (parts.isEmpty()) "" else "  ADVICE: " + parts.joinToString(" ")
    }

    private fun applyBest(strategy: String) {
        runCatching {
            // Profile-aware запись (как TestActivity/ToggleActivity): при включённых
            // Wi-Fi/mobile профилях движок читает профильный ключ, а не byedpi_cmd_args.
            NetworkProfileUtils.saveActiveCmdArgs(ctx, strategy, commit = true)
            val prefs = ctx.getPreferences()
            if (!prefs.getBoolean("byedpi_enable_cmd_settings", true)) {
                prefs.edit(commit = true) {
                    putBoolean("byedpi_enable_cmd_settings", true)
                }
            }
            HistoryUtils(ctx).addCommand(strategy)

            val (state, mode) = appStatus
            if (state == AppStatus.Running) {
                ServiceManager.restart(ctx, mode)
                log("Стратегия применена, прокси перезапускается.")
            } else {
                log("Лучшая стратегия сохранена в настройки приложения.")
            }
        }.onFailure {
            log("Не удалось применить стратегию: ${it.message}")
        }
    }

    private fun isD1(argv: List<String>): Boolean =
        argv.indices.any { i -> argv[i] == "-d" && i + 1 < argv.size && argv[i + 1] == "1" }

    /** A8: содержит ли стратегия -d 1 (стратегия не парсится — false). */
    private fun hasD1(strategy: String): Boolean {
        if (strategy.isBlank()) return false
        val p = StrategyArgs.parse(strategy, cfg.sni)
        return p.ok && isD1(p.argv)
    }

    private fun pct(v: Double): String = "${(v * 100).toInt()}%"
}