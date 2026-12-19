package io.github.romanvht.byedpi.lab

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Task 4 (ruling 6): мутации должны терпеть длинные опции и общую таблицу
 * StrategyArgs. Приватная копия таблицы в источнике теряла A/n/L и
 * parseGroups возвращал null на любой `--x` — обе проблемы устранены портом.
 */
class StrategyMutationsLongOptTest {

    private val cfg = LabConfig(
        baseUrl = "", model = "", apiKey = "",
        rounds = 1, repeats = 1,
        sites = listOf("youtube.com"), strategies = emptyList()
    )

    private fun emptyRun() = LabRun(
        id = "t", created = "", sites = cfg.sites,
        repeats = 1, baseline = null, results = emptyList()
    )

    private fun mutate(parent: String): List<String> =
        StrategyMutations.from(emptyRun(), cfg, emptySet(), limit = 100, extraParents = listOf(parent))

    @Test
    fun `long options are tolerated`() {
        val cands = mutate("-X --tls-pad 1500 --drop-quic -J")
        assertTrue("мутации не дали кандидатов", cands.isNotEmpty())
        for (c in cands) {
            val p = StrategyArgs.parse(c, cfg.sni)
            assertTrue("плохой кандидат: $c — ${p.error}", p.ok)
        }
    }

    @Test
    fun `shared table lets short-arg opts mutate`() {
        // Приватная копия источника не знала -A → parseGroups null → from() пуст.
        val cands = mutate("-X -A s")
        assertTrue(cands.isNotEmpty())
    }

    @Test
    fun `ret sweep mutates -A ret value`() {
        val cands = mutate("-X -A s,ret=1")
        assertTrue("нет варианта ret=2: $cands", cands.any { it.contains("ret=2") })
    }

    @Test
    fun `seg-delay jitter mutates ms`() {
        val cands = mutate("-X --seg-delay 1:30")
        assertTrue(
            "нет варианта джиттера: $cands",
            cands.any { it.contains("--seg-delay 1:20") } ||
                cands.any { it.contains("--seg-delay 1:40") }
        )
    }

    @Test
    fun `hrr toggles on split candidates`() {
        val cands = mutate("-X -s 1+s")
        assertTrue("нет варианта -J: $cands", cands.any { it.contains("-J") })
    }
}