package io.github.romanvht.byedpi.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fake-сеть: argv стратегии → SiteStat по каждому сайту. */
private typealias Oracle = (List<String>) -> Map<String, SiteStat>

/**
 * Симулятор пайплайна автопилота (шаг 8, критерий приёмки дизайна).
 *
 * Прогоняет те же чистые компоненты, что и LabRunner.run:
 *   baseline → доминирующий провал → память победителей + каталог семейств
 *   → tuning вокруг победителя → confirmation 3/3 → обучение кэша → вердикт,
 * но вместо реальной сети и движка ciadpi — детерминированный fake-оракл.
 * Так проверяется сквозная логика без телефона и без LLM.
 */
class LabPipelineSimTest {

    private val cfg = LabConfig(
        sites = listOf("blocked.com", "free.com"),
        repeats = 2,
        forbidD1 = true,
        sni = "google.com",
        maxCandidates = 14
    )

    private fun stat(ok: Int, failure: String? = null, total: Int = 2) =
        SiteStat(ok = ok, total = total, failure = failure, kbps = 100.0)

    /** Всё открывается без техник. */
    private val allOpen: Oracle = { mapOf("blocked.com" to stat(2), "free.com" to stat(2)) }

    /** blocked.com открыт, только если техника [works] присутствует; иначе RST сразу. */
    private fun blockedUnless(failure: String = "RST_IMMED", works: (List<String>) -> Boolean): Oracle =
        { argv ->
            mapOf(
                "blocked.com" to (if (works(argv)) stat(2) else stat(0, failure)),
                "free.com" to stat(2)
            )
        }

    /** Сводка одного симулированного прогона. */
    private data class Sim(
        val verdict: Verdict,
        val best: String,
        val probed: List<String>,
        val tuned: List<String>,
        val confirmed: Boolean,
        val winners: WinnersCache
    )

    /**
     * Один прогон пайплайна на fake-сети. Возвращает вердикт и то,
     * что успели попробовать (порядок проливает порядок очереди).
     */
    private fun simulate(
        oracle: Oracle,
        winners: WinnersCache = WinnersCache()
    ): Sim {
        fun probe(strategy: String): StrategyResult {
            val p = StrategyArgs.parse(strategy, cfg.sni)
            check(p.ok) { "симулятор: невалидная стратегия '$strategy'" }
            return StrategyResult(
                strategy = strategy,
                perSite = LinkedHashMap(oracle(p.argv))
            )
        }

        // Фаза 0: baseline-диагностика.
        val baseline = probe("")
        if (baseline.engineError == null && baseline.total > 0 && baseline.score >= 1.0) {
            return Sim(Verdict.WORKS_WITHOUT_BYPASS, "", emptyList(), emptyList(), false, winners)
        }
        val blocked = baseline.perSite.filterValues { it.ok < it.total }.keys.toSet()
        val failure = StrategyFamilies.dominantFailure(
            baseline.perSite.values.map { it.failure }
        )

        // Очередь: память победителей первой, затем каталог под тип провала.
        val tried = LinkedHashSet<String>()
        val queue = LinkedHashSet<String>()
        winners.candidates(tried, 3).forEach { queue.add(it.strategy) }
        StrategyFamilies.candidates(cfg, tried, cfg.maxCandidates, failure)
            .forEach { queue.add(it) }

        val probed = mutableListOf<String>()
        val session = mutableListOf<StrategyResult>()
        var best = ""
        var bestScore = 0.0
        for (strategy in queue) {
            tried.add(strategy)
            val r = probe(strategy)
            probed.add(strategy)
            session.add(r)
            if (r.score > bestScore + 1e-9) {
                bestScore = r.score
                best = strategy
            }
            if (bestScore >= 1.0) break // раннер бы перешёл к tuning
        }

        // Tuning вокруг победителя: TTL sweep / двоичный поиск позиции.
        val tuned = mutableListOf<String>()
        if (bestScore >= 0.999) {
            val run = LabRun("sim", "now", cfg.sites, cfg.repeats, baseline, session.toList())
            StrategyTuning.candidates(cfg, run, best, tried, limit = 2).forEach { cand ->
                tuned.add(cand)
                tried.add(cand)
                val r = probe(cand)
                session.add(r)
                if (r.score > bestScore + 1e-9) {
                    bestScore = r.score
                    best = cand
                }
            }
        }

        // Confirmation 3/3: детерминированный DPI либо работает всегда,
        // либо никогда — success из probe переносим на 3 попытки.
        // Подтверждаем сайты, открытые в основном прогоне (semantics 2026-12).
        var confirmed = false
        if (bestScore >= 0.999) {
            val argv = StrategyArgs.parse(best, cfg.sni).argv
            val perSite = LinkedHashMap<String, SiteStat>()
            oracle(argv).forEach { (site, s) ->
                perSite[site] = s.copy(
                    ok = if (s.ok > 0) ConfirmPolicy.RETRIES else 0,
                    total = ConfirmPolicy.RETRIES
                )
            }
            val mainRes = session.filter { it.engineError == null && it.total > 0 }
                .maxByOrNull { it.score }
            confirmed = ConfirmPolicy.confirmed(mainRes, StrategyResult(best, perSite))
        }

        // Память победителей и вердикт.
        winners.learnRun(session, blocked)
        val verdict = LabVerdicts.classify(baseline, confirmed, session)
        return Sim(verdict, best, probed, tuned, confirmed, winners)
    }

    // ------------------------------------------------------------- сценарии

    @Test
    fun `baseline fully open means no bypass needed and nothing is probed`() {
        val sim = simulate(allOpen)
        assertEquals(Verdict.WORKS_WITHOUT_BYPASS, sim.verdict)
        assertTrue(sim.probed.isEmpty())
        assertTrue(sim.best.isBlank())
        assertTrue(sim.winners.entriesView().isEmpty())
    }

    @Test
    fun `split winner is found confirmed and remembered`() {
        // Работает только фрагментация по SNI.
        val sim = simulate(blockedUnless { "-s" in it })

        assertEquals(Verdict.FOUND, sim.verdict)
        assertTrue(sim.confirmed)
        // Провал baseline — RST: очередь приоритизирует fake-семейства,
        // но split входит в лимит раунда и побеждает первым работающим.
        assertTrue("победитель должен быть split: ${sim.best}", "-s" in sim.best)
        // Кэш победителей: одна запись split:1+s.
        val entries = sim.winners.entriesView()
        assertEquals(1, entries.size)
        assertEquals("split:1+s", entries[0].key)
        // Победитель уже на минимуме позиции — tuning сужать нечего.
        assertTrue(sim.tuned.isEmpty())
    }

    @Test
    fun `fake ttl winner triggers ttl sweep tuning`() {
        // Работает только fake TTL ровно 3.
        val sim = simulate(blockedUnless {
            val i = it.indexOf("-t")
            i in it.indices && i + 1 < it.size && it[i + 1] == "3"
        })

        assertEquals(Verdict.FOUND, sim.verdict)
        assertTrue("-t" in sim.best)
        // Sweep TTL предложил ещё не проверенные TTL (4 и 5 по TTL_ORDER).
        assertEquals(2, sim.tuned.size)
        sim.tuned.forEach { assert("-t" in it) }
        // Кэш: победа fake_ttl запомнилась.
        assertEquals(1, sim.winners.entriesView().size)
        assertEquals("fake_ttl:3", sim.winners.entriesView()[0].key)
    }

    @Test
    fun `memory winners go first in the next run queue`() {
        // Память с прошлого прогона: split на позиции 4.
        val seeded = WinnersCache()
        seeded.recordSuccess(
            "-X -I 0.0.0.0 -s 4+s",
            "split",
            StrategyResult("-X -I 0.0.0.0 -s 4+s"),
            0L
        )
        // Сеть снова блокирует всё, кроме split — но оракл смотрит на любую -s.
        val sim = simulate(blockedUnless { "-s" in it }, winners = seeded)

        // Первый в очереди — remembered-победитель, а не первый шаблон каталога.
        assertEquals("-X -I 0.0.0.0 -s 4+s", sim.probed.first())
        assertEquals(Verdict.FOUND, sim.verdict)
    }

    @Test
    fun `dns failing everywhere is reported as not dpi blocked`() {
        val dnsDead: Oracle = {
            mapOf(
                "blocked.com" to stat(0, "DNS_FAIL"),
                "free.com" to stat(0, "DNS_FAIL")
            )
        }
        val sim = simulate(dnsDead)
        assertEquals(Verdict.NOT_DPI_BLOCKED, sim.verdict)
        assertTrue(sim.best.isBlank())
        assertTrue(sim.winners.entriesView().isEmpty())
    }

    @Test
    fun `nothing working ends in not found without polluting the cache`() {
        // DPI режет всё и всегда.
        val sim = simulate(blockedUnless { false })
        assertEquals(Verdict.NOT_FOUND, sim.verdict)
        // Ничего не подтверждено и не настроено — победителя для применения нет.
        assertFalse(sim.confirmed)
        assertTrue(sim.tuned.isEmpty())
        // Провалы не приносят страйков и записей: никто не открыл blocked.com,
        // а free.com открыт — значит проблема не в стратегиях.
        assertTrue(sim.winners.entriesView().isEmpty())
        // Прогнаны все 14 кандидатов каталога — очередь не оборвалась раньше.
        assertEquals(cfg.maxCandidates, sim.probed.size)
    }
}