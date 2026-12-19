package io.github.romanvht.byedpi.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Фаза tuning (шаг 4 автопилота): линейный sweep TTL и двоичный поиск
 * позиции — детерминированные, без повторных замеров, с учётом результатов
 * уже пройденного раунда. Порт 1:1.
 */
class StrategyTuningTest {

    private val cfg = LabConfig(
        baseUrl = "", model = "", apiKey = "",
        rounds = 1, repeats = 1,
        sites = listOf("youtube.com"), strategies = emptyList()
    )

    private fun runOf(vararg pairs: Pair<String, Double>): LabRun {
        val results = pairs.map { (s, score) ->
            StrategyResult(
                strategy = s,
                perSite = linkedMapOf(
                    "youtube.com" to SiteStat(total = 1, ok = if (score >= 0.999) 1 else 0)
                )
            )
        }
        return LabRun(
            id = "t", created = "", sites = listOf("youtube.com"),
            repeats = 1, baseline = null, results = results
        )
    }

    // ------------------------------------------------------------- PositionTuner

    @Test
    fun `binary search probes midpoint then narrows`() {
        val tuner = StrategyTuning.PositionTuner(1, 8)
        // Без истории — середина диапазона.
        assertEquals(4, tuner.next(emptyMap()))
        // 4 не сработала → верх отбрасывается, следующий пробник 6.
        assertEquals(6, tuner.next(mapOf(4 to false)))
        // 6 сработала → граница опускается, пробуем 5.
        assertEquals(5, tuner.next(mapOf(4 to false, 6 to true)))
        // 5 сработала → минимум найден, новых кандидатов нет.
        assertNull(tuner.next(mapOf(4 to false, 5 to true, 6 to true)))
    }

    @Test
    fun `binary search respects known lower bound`() {
        val tuner = StrategyTuning.PositionTuner(1, 8)
        // Позиция 2 уже работала → минимум ищем в 1..2, середина — 1.
        assertEquals(1, tuner.next(mapOf(2 to true)))
        // Все успехи тянут границу к минимальной работающей позиции:
        // 3..5 работают → окно 1..3, середина 2.
        assertEquals(2, tuner.next(mapOf(3 to true, 4 to true, 5 to true)))
        // Успехов нет, провалы до 4 включительно → окно 5..8, середина 6.
        assertEquals(6, tuner.next(mapOf(2 to false, 3 to false, 4 to false)))
    }

    @Test
    fun `binary search never proposes d1`() {
        // Для -d диапазон начинается с 2: единица недостижима ни при каком наборе знаний.
        val tuner = StrategyTuning.PositionTuner(2, 8)
        var known: Map<Int, Boolean> = emptyMap()
        repeat(10) {
            val next = tuner.next(known) ?: return@repeat
            assertTrue(next >= 2)
            known = known + (next to false)
        }
    }

    @Test
    fun `all failures collapse the range without repeats`() {
        val tuner = StrategyTuning.PositionTuner(1, 4)
        var known: Map<Int, Boolean> = emptyMap()
        val seen = ArrayList<Int>()
        while (true) {
            val next = tuner.next(known) ?: break
            assertTrue("повтор $next", next !in seen)
            seen.add(next)
            known = known + (next to false)
        }
        // Середины: 2 → (3..4) → 3 → 4 → всё провалилось, конец.
        assertEquals(listOf(2, 3, 4), seen)
    }

    // ------------------------------------------------------------- candidates

    @Test
    fun `ttl family gets linear sweep excluding tried`() {
        val best = "-X -I 0.0.0.0 -f-1 -t 5"
        val tried = StrategyTuning.TTL_ORDER.take(3).mapNotNull {
            StrategyArgs.parse("-X -I 0.0.0.0 -f-1 -t $it", cfg.sni)
                .normalized.ifBlank { null }
        }.toSet()
        val cands = StrategyTuning.candidates(cfg, runOf(), best, tried)
        assertEquals(2, cands.size)
        assertTrue(cands.all { "-t" in it })
        // Линейный порядок: следующий по TTL_ORDER (6), потом 7.
        assertTrue(cands[0].endsWith("-t 6"))
        assertTrue(cands[1].endsWith("-t 7"))
    }

    @Test
    fun `split family gets single binary-search candidate`() {
        val best = "-X -I 0.0.0.0 -s 6+s"
        val run = runOf("-X -I 0.0.0.0 -s 4+s" to 0.0, best to 1.0)
        val tried = setOf(StrategyArgs.parse(best, cfg.sni).normalized)
        val cands = StrategyTuning.candidates(cfg, run, best, tried)
        assertEquals(1, cands.size)
        // 4 провалилась, 6 работает → окно 5..6, середина 5.
        assertTrue(cands[0].endsWith("-s 5+s"))
        // Остальные параметры сохранены.
        assertTrue(cands[0].contains("-X"))
        assertTrue(cands[0].contains("-I 0.0.0.0"))
    }

    @Test
    fun `non positional families get no tuning candidates`() {
        val best = "-X -I 0.0.0.0 -A t,r,s,n,c"
        assertTrue(StrategyTuning.candidates(cfg, runOf(), best, emptySet()).isEmpty())
        assertTrue(StrategyTuning.candidates(cfg, runOf(), "", emptySet()).isEmpty())
        assertTrue(
            StrategyTuning.candidates(
                cfg, runOf(), "-X -I 0.0.0.0 -a 64", emptySet(), limit = 0
            ).isEmpty()
        )
    }

    @Test
    fun `r family keeps negative format`() {
        val best = "-X -I 0.0.0.0 -r -5+se"
        val run = runOf(best to 1.0)
        val tried = setOf(StrategyArgs.parse(best, cfg.sni).normalized)
        val cands = StrategyTuning.candidates(cfg, run, best, tried)
        assertEquals(1, cands.size)
        // 5 работает, окно 1..5, середина 3 — формат отрицательной позиции сохранён.
        assertTrue(cands[0].contains("-r -3+se"))
    }

    @Test
    fun `deterministic - same input same output`() {
        val best = "-X -I 0.0.0.0 -f-1 -t 5"
        val run = runOf(best to 1.0)
        assertEquals(
            StrategyTuning.candidates(cfg, run, best, emptySet()),
            StrategyTuning.candidates(cfg, run, best, emptySet())
        )
    }
}