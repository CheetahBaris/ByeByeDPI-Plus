package io.github.romanvht.byedpi.lab

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.romanvht.byedpi.data.AdviceStats

/** Причина отказа строгого JSON-парсинга ответа модели (см. [PromptBuilder.parseAnalysisStrict]). */
enum class AnalysisFailure {
    /** JSON не закрыт — ответ обрезался (чаще всего по лимиту max_tokens). */
    TRUNCATED,

    /** Модель ответила прозой, JSON в ответе нет вовсе. */
    PROSE,

    /** JSON сбалансирован, но не парсится. */
    INVALID_JSON,

    /** JSON валиден, но не хватает обязательных полей схемы. */
    MISSING_FIELDS
}

/**
 * Результат строгого парсинга: либо полный анализ ([ok]=true, [analysis]!=null),
 * либо причина отказа + список недостающих полей для повторного запроса.
 * Дополнительные поля модели в [analysis] попадают, но на валидацию не влияют.
 */
data class AnalysisParseResult(
    val ok: Boolean,
    val analysis: LlmAnalysis?,
    val failure: AnalysisFailure?,
    val missingFields: List<String>
) {
    /** Человекочитаемая причина отказа — в журнал и в повторный запрос. */
    fun reason(): String = when (failure) {
        AnalysisFailure.TRUNCATED -> "ответ обрезан (JSON не закрыт)"
        AnalysisFailure.PROSE -> "проза вместо JSON"
        AnalysisFailure.INVALID_JSON -> "битый JSON"
        AnalysisFailure.MISSING_FIELDS ->
            "не хватает обязательных полей: ${missingFields.joinToString(", ")}"

        null -> ""
    }
}

/**
 * Prompts and model response parsing.
 *
 * Everything that does not depend on the round (role, ciadpi syntax, diagnostics, JSON schema)
 * lives in the system message. The user knowledge base is added there as well
 * and is not duplicated in the request. The user message contains only data
 * for the current round — this way small models don't waste context repeating rules.
 *
 * Fork delta (Parts A/F): the system prompt documents the full ciadpi 17.6-max flag
 * surface (HRR, ret-trigger, tls-pad, QUIC, seg-delay/fix-seg/tamper-window, auto-TTL)
 * and the ADVICE engine counters are rendered per strategy so the model can diagnose
 * what the engine actually observed (killed connections, TLS errors, DPI redirects).
 */
object PromptBuilder {

    /** Default knowledge base: can be edited on the lab screen. */
    fun defaultKnowledge(): String = DEFAULT_KB.trim()

    /** Default system prompt shown in the lab editor (without the JSON format block). */
    fun defaultSystemPrompt(): String = CORE.trim()

    /**
     * JSON response format: always appended so the answer stays parseable.
     *
     * A10-1: [detailed] = true — полная схема из 7 полей; false — компактная
     * схема «только стратегии» (меньше выходных токенов, ниже риск обрезки).
     */
    fun responseFormat(detailed: Boolean = true): String = formatFor(detailed).trim()

    private fun formatFor(detailed: Boolean): String = if (detailed) OUTPUT else OUTPUT_COMPACT

    /**
     * System message: editable prompt + optional knowledge base + JSON format.
     *
     * When [useSystemPrompt] is false the editable rules are not sent at all,
     * but the response format is kept so parsing keeps working.
     */
    fun system(
        knowledgeBase: String = "",
        useKnowledge: Boolean = false,
        systemPrompt: String = "",
        useSystemPrompt: Boolean = true,
        detailed: Boolean = true
    ): String {
        val kb = knowledgeBase.trim()
        val base = if (useSystemPrompt) {
            systemPrompt.trim().ifEmpty { CORE.trim() }
        } else {
            ""
        }
        return buildString {
            if (base.isNotEmpty()) append(base)
            if (useKnowledge && kb.isNotEmpty()) {
                if (base.isNotEmpty()) append("\n\n")
                append("=== KNOWLEDGE BASE (editable) ===\n")
                append(kb)
            }
            append("\n\n")
            append(formatFor(detailed).trim())
        }
    }

    /**
     * System message without the knowledge base.
     *
     * Used when the session has to be compacted and the editable base no longer
     * fits into the model context: rules and the JSON schema stay, the base goes.
     */
    fun withoutKnowledge(system: String): String {
        val start = system.indexOf("=== KNOWLEDGE BASE")
        if (start < 0) return system
        val end = system.indexOf("=== RESPONSE FORMAT", start)
        if (end < 0) return system
        return (system.substring(0, start).trimEnd() + "\n\n" + system.substring(end)).trim()
    }

    fun user(
        run: LabRun,
        history: List<String>,
        bestStrategy: String,
        bestScore: Double,
        tried: Collection<String>,
        maxCandidates: Int = 12,
        minImprovement: Double = 0.02,
        triedLimit: Int = 15,
        historyLimit: Int = 3,
        /** A9: максимум строк таблицы результатов (0 = все). Хвост по score
         *  убирается первым при нехватке контекста; best и baseline остаются. */
        maxResultRows: Int = 0,
        /** A10-2: память прошлых прогонов (выводы, что уже проверено).
         *  Пустая = секция не добавляется. */
        memory: String = ""
    ): String {
        val sites = run.sites
        val sb = StringBuilder()

        sb.append("## Round ").append(run.id).append('\n')
        sb.append("- repeats per site: ").append(run.repeats).append('\n')
        sb.append("- baseline (no bypass): ")
            .append(run.baseline?.let { "${it.ok}/${it.total}" } ?: "n/a")
            .append('\n')
        sb.append("- best ever: ")
            .append(if (bestStrategy.isBlank()) "none yet" else "`$bestStrategy` (${pct(bestScore)})")
            .append('\n')
        if (!run.network.isNullOrBlank()) sb.append("- network: ").append(run.network).append('\n')

        // Compact format: full site names once, then only numbers in rows.
        // Saves ~2/3 of table volume, critical for local 4B models.
        sb.append("\n## Sites (number = column in results)\n")
        sites.forEachIndexed { i, s ->
            sb.append(i + 1).append('=').append(siteLabel(s))
                .append(if (i == sites.lastIndex) '\n' else ' ')
        }

        sb.append("\n## Round results\n")
        sb.append("Line format: Σ `strategy` | digits for sites 1..N. Digit = how many out of ")
            .append(run.repeats)
            .append(" repeats succeeded (2 2 0 = site 1: 2/2, site 2: 2/2, site 3: 0/2). ")
            .append("An optional trailing `torst=N tls_err=N ...` token = engine ADVICE counters ")
            .append("(nonzero only; see the ADVICE section of the system prompt).\n")
        // A9: при нехватке контекста LabRunner режет хвост таблицы по score;
        // строка best и baseline-строка (пустой strategy) остаются всегда.
        val bestRow = run.results.filter { it.engineError == null && it.total > 0 }
            .maxByOrNull { it.score }
        val sorted = run.results.sortedByDescending { it.score }
        val shownRows = if (maxResultRows in 1 until sorted.size) {
            val rows = sorted.take(maxResultRows).toMutableList()
            val mustKeep = ArrayList<StrategyResult>()
            bestRow?.let { b -> if (rows.none { r -> r === b }) mustKeep.add(b) }
            sorted.firstOrNull { it.strategy.isBlank() }?.let { b ->
                if (rows.none { r -> r === b }) mustKeep.add(b)
            }
            for (keep in mustKeep) {
                val victim = rows.firstOrNull { it !== bestRow && it.strategy.isNotBlank() }
                if (victim != null) rows[rows.indexOf(victim)] = keep else rows.add(keep)
            }
            rows
        } else {
            sorted
        }
        if (shownRows.size < sorted.size) {
            sb.append("(shown ${shownRows.size} of ${sorted.size} results, ")
                .append("lowest scores omitted)\n")
        }
        shownRows.forEach { r ->
            sb.append(r.ok).append('/').append(r.total).append(' ')
                .append('`').append(r.strategy.ifBlank { "<baseline>" }).append("` |")
            for (s in sites) {
                val st = r.perSite[s]
                sb.append(' ').append(if (st == null) "?" else st.ok.toString())
            }
            val adv = adviceToken(r.advice)
            if (adv.isNotEmpty()) sb.append(" | ").append(adv)
            sb.append('\n')
        }

        val dead = sites.withIndex().filter { (_, s) ->
            run.results.all { (it.perSite[s]?.ok ?: 0) == 0 }
        }
        if (dead.isNotEmpty()) {
            sb.append("\nDead sites (0 for all strategies — likely IP/DNS block, ")
                .append("their failures are not about args): ")
            dead.forEachIndexed { i, (idx, s) ->
                if (i > 0) sb.append(", ")
                sb.append(idx + 1).append('=').append(siteLabel(s))
                // Доминирующий тип провала: DNS_FAIL/UNKNOWN — транспорт/IP,
                // TLS_ERROR — ClientHello/SNI, CONNECT_TIMEOUT — тихий дроп.
                // По нему модель отличает «не чинится аргументами» от DPI-сценария.
                val failures = run.results.mapNotNull { it.perSite[s]?.failure }
                    .filter { it.isNotBlank() }
                if (failures.isNotEmpty()) {
                    val dominant = failures.groupingBy { it }.eachCount()
                        .maxByOrNull { it.value }?.key
                    sb.append(" (").append(dominant).append('×').append(failures.size).append(')')
                }
            }
            sb.append('\n')
        }

        if (bestRow != null && bestRow.strategy.isNotBlank()) {
            val base = run.baseline?.score ?: 0.0
            sb.append("\nBest strategy of the round: `").append(bestRow.strategy)
                .append("` — ").append(bestRow.ok).append('/').append(bestRow.total)
                .append(", ").append(pct(bestRow.score - base)).append(" vs baseline\n")
        }

        if (history.isNotEmpty()) {
            sb.append("\n## History of previous rounds\n")
            history.takeLast(historyLimit.coerceAtLeast(1)).forEach {
                sb.append("- ").append(it.take(140)).append('\n')
            }
        }

        // A10-2: память прошлых прогонов — чтобы модель не повторяла
        // заведомо мёртвые подходы из предыдущих запусков.
        if (memory.isNotBlank()) {
            sb.append("\n## Memory of previous runs\n")
            sb.append("Conclusions from earlier runs on this device/network. ")
            sb.append("Do NOT re-test approaches already marked dead; build on what worked.\n")
            sb.append(memory.trim()).append('\n')
        }

        if (tried.isNotEmpty()) {
            val all = tried.toList()
            val shown = all.takeLast(triedLimit.coerceAtLeast(1))
            sb.append("\n## Already tested strategies (DO NOT repeat)\n")
            if (all.size > shown.size) {
                sb.append("(").append(all.size - shown.size)
                    .append(" more tested earlier — do not repeat them either)\n")
            }
            shown.forEach { sb.append("- `").append(it).append("`\n") }
        }

        sb.append("\n## Task\n")
        sb.append("Propose up to ").append(maxCandidates)
            .append(" strategies: majority — one edit of the best, 1–2 bold variants. ")
            .append("Do not repeat tested ones. Difference less than ")
            .append(pct(minImprovement)).append(" — noise, not proof.\n")
        sb.append("Reply with a single JSON object according to the schema in the system message, ")
            .append("without markdown or surrounding text.\n")
        // Qwen3 and compatible models understand this directive; others simply ignore it.
        sb.append("/no_think")
        return sb.toString()
    }

    /**
     * Итоговое резюме прогона для модели. Отправляется ВСЕГДА, когда LLM
     * настроена и сервер жив — даже если стратегия уже найдена: модель
     * видит общий исход сети и может предложить, что улучшить дальше.
     * Промпт короткий, ответ — обычный текст (не JSON): разбор + советы.
     *
     * Fork delta (Part A): [bestAdvice] carries the best strategy's engine ADVICE
     * counters; the baseline's advice is read from [baseline].advice.
     */
    fun summaryUser(
        network: String,
        baseline: StrategyResult?,
        sites: List<String>,
        best: String,
        bestScore: Double,
        confirmed: String?,
        confirmedSites: List<String>,
        verdictText: String,
        stopReason: String,
        rounds: Int,
        seconds: Long,
        bestAdvice: AdviceStats? = null
    ): String {
        val blocked = sites.filter { it !in confirmedSites }
        return buildString {
            append("## Run summary — final report\n")
            append("- network: ").append(network).append('\n')
            append("- sites tested: ").append(sites.size)
                .append(", rounds: ").append(rounds)
                .append(", time: ").append(seconds / 60).append('m')
                .append(seconds % 60).append('s').append('\n')
            append("- baseline (no bypass): ")
                .append(baseline?.let { "${it.ok}/${it.total} (${pct(it.score)})" } ?: "n/a")
                .append('\n')
            baseline?.let { b ->
                val adv = adviceToken(b.advice)
                if (adv.isNotEmpty()) append("- baseline advice: ").append(adv).append('\n')
            }
            append("- best: `").append(best.ifBlank { "none" }).append("` (")
                .append(if (best.isBlank()) "0%" else pct(bestScore)).append(")\n")
            bestAdvice?.let {
                val adv = adviceToken(it)
                if (adv.isNotEmpty()) append("- best advice: ").append(adv).append('\n')
            }
            if (confirmed != null) {
                append("- CONFIRMED 3/3 on ").append(confirmedSites.size)
                    .append('/').append(sites.size).append(" sites: `")
                    .append(confirmed).append("`\n")
            } else {
                append("- NOT confirmed (not reproducible / noise)\n")
            }
            if (blocked.isNotEmpty()) {
                append("- sites NOT bypassed on this network (")
                    .append(blocked.size).append("): ")
                    .append(blocked.joinToString(", ")).append('\n')
            }
            append("- verdict: ").append(verdictText).append('\n')
            append("- stop reason: ").append(stopReason).append('\n')
            append("\n## Task\n")
            append("Answer in plain text, briefly (no JSON, no markdown headers):\n")
            append("1. diagnosis of this network in 1–2 sentences;\n")
            append("2. up to 3 concrete things to try in the next run;\n")
            append("3. if you suggest ciadpi strategies, put each on its own ")
            append("line starting with '-'.\n")
            // Qwen3 и совместимые понимают директиву; остальные игнорируют.
            append("/no_think")
        }
    }

    fun parseAnalysis(text: String): LlmAnalysis {
        val json = extractJson(text)
            ?: return LlmAnalysis(summary = text.trim().take(1500))
        val root = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull()
            ?: return LlmAnalysis(summary = text.trim().take(1500))
        return buildAnalysis(root)
    }

    /**
     * Строгий парсинг ответа модели (JSON-контракт): ответ обязан быть одним
     * полным JSON-объектом (сбалансированные скобки) и содержать ВСЕ обязательные
     * поля схемы [OUTPUT] — модель не может их удалить или переименовать (добавить
     * свои поля можно, они молча игнорируются). Не хватает поля → ответ «не по
     * формату» ([AnalysisFailure.MISSING_FIELDS] со списком полей); повторный
     * запрос ([analysisRetryPrompt]) возвращает точную схему + причину отказа.
     *
     * A10-1: [detailed] = false — компактный контракт: обязательное поле только
     * next_strategies; полный JSON с ним тоже проходит.
     */
    fun parseAnalysisStrict(text: String, detailed: Boolean = true): AnalysisParseResult {
        val json = extractJson(text)
            ?: return AnalysisParseResult(
                ok = false,
                analysis = null,
                // Открывающая скобка есть, но не закрылась — ответ обрезан.
                failure = if (text.contains('{')) AnalysisFailure.TRUNCATED else AnalysisFailure.PROSE,
                missingFields = emptyList()
            )
        val root = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull()
            ?: return AnalysisParseResult(false, null, AnalysisFailure.INVALID_JSON, emptyList())

        val missing = ArrayList<String>()
        if (detailed) {
            for (key in REQUIRED_STRING_FIELDS) {
                val node = root.get(key)
                if (node == null || !node.isJsonPrimitive) missing.add(key)
            }
            for (key in REQUIRED_ARRAY_FIELDS) {
                val node = root.get(key)
                if (node == null || !node.isJsonArray) missing.add(key)
            }
        } else {
            // Компактный режим: единственное обязательное поле — next_strategies.
            val node = root.get("next_strategies")
            if (node == null || !node.isJsonArray) missing.add("next_strategies")
        }
        if (missing.isNotEmpty()) {
            return AnalysisParseResult(false, null, AnalysisFailure.MISSING_FIELDS, missing)
        }
        return AnalysisParseResult(true, buildAnalysis(root), null, emptyList())
    }

    /**
     * Повторный запрос после «модель ответила не по формату»: точная схема из
     * [OUTPUT] дословно + причина прошлого отказа + список недостающих полей.
     * Заменяет прежнюю общую фразу «ответь в JSON».
     */
    fun analysisRetryPrompt(result: AnalysisParseResult, detailed: Boolean = true): String = buildString {
        append("ВАЖНО: предыдущий ответ не по формату: ${result.reason()}.\n")
        append("Ответь ТОЛЬКО валидным JSON-объектом по схеме ниже — ")
        append("без markdown, без пояснений, без текста до/после.\n")
        if (detailed) {
            append("Все поля обязательны: summary, data_quality, arg_findings, hypotheses, ")
            append("next_strategies, next_experiment, apply_recommendation.\n")
        } else {
            append("Единственное обязательное поле: next_strategies.\n")
        }
        if (result.failure == AnalysisFailure.TRUNCATED) {
            append("Не обрывай ответ на середине: если не хватает места — сокращай значения ")
            append("полей, но заполни все обязательные поля.\n")
        }
        append('\n')
        append(formatFor(detailed).trim())
    }

    /** Сборка [LlmAnalysis] из корня JSON (общая для мягкого и строгого парсинга). */
    private fun buildAnalysis(root: JsonObject): LlmAnalysis {
        val nextArray = arrayOf("next_strategies", "strategies", "candidates")
            .firstNotNullOfOrNull { key -> root.array(key) }

        return LlmAnalysis(
            summary = root.str("summary"),
            dataQuality = root.str("data_quality"),
            findings = (root.array("arg_findings") ?: emptyList()).mapNotNull { item ->
                val x = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                Finding(
                    arg = x.str("arg"),
                    effect = x.str("effect"),
                    confidence = x.str("confidence"),
                    evidence = x.str("evidence")
                )
            },
            hypotheses = (root.array("hypotheses")
                ?: emptyList()).mapNotNull { it.asStringOrNull() },
            next = (nextArray ?: emptyList()).mapNotNull { item ->
                when {
                    item.isJsonObject -> {
                        val x = item.asJsonObject
                        val args = x.str("args").ifBlank { x.str("strategy") }
                        if (args.isBlank()) null else Candidate(args, x.str("why"))
                    }

                    item.isJsonPrimitive -> Candidate(item.asString, "")
                    else -> null
                }
            },
            experiment = root.str("next_experiment"),
            apply = root.str("apply_recommendation")
        )
    }

    /** JSON-контракт: поля схемы [OUTPUT], которые нельзя удалить или переименовать. */
    private val REQUIRED_STRING_FIELDS =
        listOf("summary", "data_quality", "next_experiment", "apply_recommendation")

    private val REQUIRED_ARRAY_FIELDS =
        listOf("arg_findings", "hypotheses", "next_strategies")

    /** Rough token estimate: Latin ~0.28 token/char, Cyrillic ~0.55. */
    fun estimateTokens(text: String): Int {
        var cost = 0.0
        for (ch in text) cost += if (ch.code < 0x80) 0.28 else 0.55
        return cost.toInt()
    }

    /** Renders nonzero ADVICE counters as a compact `torst=N tls_err=N ...` token. */
    private fun adviceToken(a: AdviceStats): String {
        val parts = ArrayList<String>(5)
        if (a.torst > 0) parts.add("torst=${a.torst}")
        if (a.tlsErr > 0) parts.add("tls_err=${a.tlsErr}")
        if (a.redirect > 0) parts.add("redirect=${a.redirect}")
        if (a.connect > 0) parts.add("connect=${a.connect}")
        if (a.ret > 0) parts.add("ret=${a.ret}")
        return parts.joinToString(" ")
    }

    /**
     * Извлекает первый ПОЛНЫЙ JSON-объект из ответа: скобки сбалансированы,
     * строки и экранированные кавычки учитываются. В отличие от «первая `{`…
     * последняя `}`» не склеивает прозу с фигурными скобками и несколько JSON;
     * если скобка не закрылась (ответ обрезан) — возвращает null.
     */
    private fun extractJson(text: String): String? {
        var t = text.trim()
        if (t.startsWith("```")) {
            t = t.removePrefix("```json").removePrefix("```").trim()
            if (t.endsWith("```")) t = t.dropLast(3).trim()
        }
        val start = t.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until t.length) {
            val c = t[i]
            when {
                escaped -> escaped = false
                c == '\\' && inString -> escaped = true
                c == '"' -> inString = !inString
                inString -> Unit
                c == '{' -> depth++
                c == '}' -> {
                    depth--
                    if (depth == 0) return t.substring(start, i + 1)
                }
            }
        }
        return null
    }

    /** Site text for the LLM prompt and logs: keep long URLs intact. */
    private fun siteLabel(site: String): String = site.trim()

    private fun pct(v: Double): String {
        val sign = if (v > 0) "+" else ""
        return "$sign${(v * 100).toInt()}%"
    }

    private fun JsonObject.str(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

    private fun JsonObject.array(key: String): List<JsonElement>? {
        val node = get(key) ?: return null
        if (!node.isJsonArray) return null
        return runCatching { node.asJsonArray.toList() }.getOrNull()
    }

    private fun JsonElement.asStringOrNull(): String? =
        if (isJsonPrimitive) asString else null

    // ---------------------------------------------------------------- texts

    private val CORE = """
You are a DPI bypass engineer (ciadpi, ByeByeDPI 1.8.2 / byedpi 17.x, Android).
Using the run table, determine how DPI handles TLS/HTTP and propose next
strategies. You only see numbers, not traffic or logs. Do not invent facts.

=== INPUT ===
- "repeats per site: R" — number of checks per site.
- "Sites": 1=youtube.com 2=... — column numbers.
- Line `ok/total strategy | 2 1 0`: digit = successes out of R on the site with that number,
  `?` = no data.
- `<baseline>` — no bypass; compare against it, not zero.
- "Best..." — parent of new candidates; "dead" sites (0 for all) — IP/DNS block,
  they are not fixed by args; "tested" — do not repeat.

=== SYNTAX ===
pos_t = offset[:repeats:skip][+s|+h|+n][e|m|r]
- offset — bytes from start of request, negative — from end.
- :repeats:skip — series of cuts: 1:3:5 = positions 1, 6, 11.
- +s — from SNI (TLS), +h — from Host (HTTP), +n — no anchor; then +e (end of name),
  +m (middle), +r (random within name).
- Examples: -s1+s, -d3+s, -o2, -r-5+se, -f-1 -t4, -s1:3:5+sm.
- Keys can be repeated; order — as in command line; tlsrec (-r) always before split.

Operations:
- -s — split and send in order.
- -d — disorder: first part with TTL=1, server re-requests, order breaks.
  On mobile network -d 1 often gives 0 — do not propose.
- -o — OOB (URG), part out of stream; -q — disorder + OOB.
- -f — fake before original; -t TTL of fake (default 8, try 3..6);
  -O fake shift, -l ':string' custom bytes, -n 'www.?????.com' random SNI,
  -Q r|o|d|h,m=N ClientHello modification.
- -r — tlsrec: split TLS record with new 5-byte header; usually -r-5+se.
- -M h,d,r — HTTP (Host/domain case, spaces→tabs); -m N — minor TLS version.

Network/service:
- -X no-ipv6, -I IP (0.0.0.0 = IPv4 only), -N no-domain, -U no-udp, -g N def-ttl,
  -a N UDP-fake, -Y drop-sack, -F tfo.
- -S md5sig on Android without root almost always EPERM — do not propose.
- -T sec timeout auto; -A t,r,s,c,n — new group (timeout/RST, redirect, TLS error,
  connect error, always); -L s,o,n — auto-mode; groups left to right, after failure
  the next suitable one is taken.

=== FORK ciadpi 17.6-max (extra flags; use when base tactics stall) ===
- -J — HRR re-desync (re-send ClientHello after HelloRetryRequest).
- -A ...,ret=N — group also triggers on N retransmits (ret= is an item inside -A,
  e.g. -A t,r,s,n,c,ret=1; p=X = improvement threshold, optional).
- --tls-pad N (1..15000) — pad ClientHello/TLS records toward N bytes.
- --autottl [min[:max]] — auto-lower TTL of repeats when connections stall.
- --drop-quic / --quic-rand / --quic-upgrade — QUIC: drop / randomize id / upgrade to TLS.
- --rst — send RST instead of FIN on teardown.
- --udp-ttl N (0..255), --udp-pad spec — UDP TTL and UDP padding.
- --disorder-ttl N (1..255) — TTL for deliberately disordered packets.
- --tamper-window N — cap bytes subject to tampering.
- --seg-delay pos:ms — delay part `pos` by ms (round 1 only; adds latency).
- --fix-seg ms — cap SNDBUF-drain wait at part boundaries (round 1 only).
- Allowed: -X -I -N -U -g -s -d -o -q -f -t -O -l -n -Q -e -M -r -m -a -Y -T -A -L -R -K -H -j -V -J --tls-pad --autottl --drop-quic --quic-rand --quic-upgrade --rst --udp-ttl --udp-pad --disorder-ttl --tamper-window --seg-delay --fix-seg.
- Forbidden: -i -p -D -w -E -B -C -h -v. No port, IP, or launch params. -d 1 forbidden.

=== ADVICE (engine counters, per strategy) ===
A result row may end with `torst=N tls_err=N redirect=N connect=N ret=N` (nonzero only):
- torst = connections DPI killed (RST) before any response. torst high + ret=0 → no
  self-heal trigger; add -A ...,ret=N.
- tls_err = TLS handshake errors (ClientHello/SNI blocked) → try -s/-d/-r/-n/-Q.
- redirect = HTTP redirect seen (DPI intercepting TLS) → fake SNI / split.
- connect = connect errors (timeout/silent drop) → -X -I 0.0.0.0, fake SNI.
- ret = retransmit trigger fired (-A ret=N). ret>0 → trigger works, tune N.

=== DIAGNOSTICS ===
1. All zeros, including baseline → bench/network/port, not strategy. data_quality=insufficient.
2. baseline > 0, desync helps on most TLS → block of ClientHello/SNI.
3. timeout without RST, HTTP dead → silent drop of IP/SNI; check -X, IPv4, fake SNI;
   do not fix a site dead for everyone.
4. RST/TLS error on all TLS, HTTP alive → ClientHello; try -s/-d/-o/-r, -n, -Q.
5. Only -f TTL 3..6 helps → TTL-based filter, fragile; check TTL and repeats.
6. Only -r helps → DPI parses TLS record entirely; move position, add second -r.
7. Only -o/-q helps → OOB; watch middleboxes, combine with -d.
8. One site 0 for all → CDN/QUIC/IPv6, not arg failure.
9. Difference <10–15% or 1 of 2 repeats → noise.
10. engineError/invalid → launch error, not measurement.

=== SEARCH ===
- Start — best ever; if none: -X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1.
- 60–70% of candidates — one edit of the best: ±1..3 offset, -o1/-o2/-o3, -r-5/-6+se,
  -s2+s, TTL 3..6, order of split/disorder, remove one arg (ablation).
- 20–30% — different mechanic: -q instead of -d, -s1:3:5, -n, -M, -m, fake+split.
- 0–1 bold hypothesis; ≤8–10 args per line.
- Best ≥90% → check stability (neighboring TTL/offset, repeat, ablation).
- All at baseline level → change mechanic, do not tweak offset.
- On mobile network add -X -I 0.0.0.0 if IPv6 is not proven.
- Do not repeat tested ones, do not duplicate, do not propose invalid.
""".trimIndent()

    private val OUTPUT = """
=== RESPONSE FORMAT ===
Return exactly one JSON object:
{
  "summary": "1–2 sentences: what the round showed",
  "data_quality": "sufficient|low|insufficient: why",
  "arg_findings": [
    {"arg": "-r-5+se", "effect": "positive|negative|neutral|unknown",
     "confidence": "low|medium|high",
     "evidence": "sites 1,3: 2 2 vs 0 0 for baseline"}
  ],
  "hypotheses": ["what we assume about DPI behavior"],
  "next_strategies": [
    {"args": "-X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1",
     "why": "which single parameter we test"}
  ],
  "next_experiment": "one question that closes the round",
  "apply_recommendation": "what to apply and when; if too early — say so"
}

Response rules:
- All text fields — in Russian, concise.
- evidence — only site numbers and figures from the request; do not invent.
- next_strategies — 3–5 (or as many as the request asks), only valid args,
  without -i/-p; each line unique.
- Do not recommend applying a strategy that was not tested in this run.
- No markdown, ```json, comments, or extra fields.
- If data is scarce: data_quality="insufficient", but still provide next_strategies.
""".trimIndent()

    /**
     * A10-1: компактная схема ответа — только стратегии. Анализ модель держит
     * при себе: ответ короче, риск обрезки по лимиту токенов ниже. Кандидаты
     * и так берутся только из next_strategies, поэтому качество от режима не
     * зависит — режим экономит выходные токены.
     */
    private val OUTPUT_COMPACT = """
=== RESPONSE FORMAT ===
Return exactly one JSON object:
{
  "next_strategies": [
    {"args": "-X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1",
     "why": "which single parameter we test"}
  ]
}

Response rules:
- Keep the analysis to yourself: the JSON contains ONLY strategies —
  no summary, hypotheses, findings or any other fields.
- next_strategies — 3–5 (or as many as the request asks), only valid args,
  without -i/-p; each line unique; do not repeat tested ones.
- "why" — one short sentence, only site numbers and figures from the request.
- No markdown, ```json, comments, or extra fields.
""".trimIndent()

    /**
     * Compact default knowledge base.
     *
     * Only practical observations that cannot be derived from the table.
     * Everything else (syntax, diagnostics, schema) is already in the system prompt,
     * so the base does not duplicate rules and is easy for the user to edit.
     */
    private val DEFAULT_KB = """
Practice (Android, ciadpi 17.x):
- On mobile networks there is often an IPv6 address but no IPv6 route: without -X -I 0.0.0.0
  some domains fail with ENETUNREACH. If baseline is low, start with these args.
- Working formula on LTE (MegaFon, Xiaomi 13): -X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1
  (12/12 YouTube + Instagram). Stable neighborhood: -o1/-o3, -r-6+se, -s2+s,
  adding -f-1 -t3.
- -d 1 on mobile channel often gives 0/timeouts; use -s1+s -d3+s instead.
- tlsrec -r-5+se — key argument; -r1+s and -r4+se are noticeably worse.
- -f/-q do not always add gain to split+oob+tlsrec; test separately.
- -S (md5sig) on Android without root almost always EPERM; -E requires root. Do not propose.
- -Y and -F depend on kernel: test in a separate run, do not mix with the working formula.
- telegram.org and web.telegram.org are often DNS-blocked; discord.com, x.com, rutracker.org,
  speedtest.net — IP-blocked. Their zeros are not fixed by args.
- youtube.com can work while googlevideo.com is dead for all strategies (TLS_ERROR): then video
  loads partially, stalls on seek and Shorts load slowly — the media CDN is cut by DPI separately
  from the main site. Not an args problem; do not chase it with offsets.
- Mobile network ≠ Wi-Fi: DPI and MTU differ, do not transfer results between networks.
- Adaptive DPI: behavior changes after a series of failures; baseline and repeats are mandatory.
""".trimIndent()
}