package io.github.romanvht.byedpi.lab

import io.github.romanvht.byedpi.utility.ProbeFailureKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Каталог семейств (шаг 2 автопилота): валидность шаблонов, отсутствие -d 1,
 * перестановка под тип провала, детерминизм и лимиты кандидатов.
 *
 * Порт 1:1; тест `every family except baseline is represented` автоматически
 * покрывает новые семейства Part F (сравнение со StrategyFamily.entries).
 */
class StrategyFamiliesTest {

    private val cfg = LabConfig(
        baseUrl = "",
        model = "",
        apiKey = "",
        rounds = 1,
        repeats = 1,
        sites = listOf("youtube.com"),
        strategies = emptyList()
    )

    @Test
    fun `all catalog templates are valid`() {
        for (t in StrategyFamilies.catalog()) {
            val p = StrategyArgs.parse(t.args, "google.com")
            assertTrue("bad template [${t.family.id}] ${t.args}: ${p.error}", p.ok)
            assertFalse("blank normalized: ${t.args}", p.normalized.isBlank())
        }
    }

    @Test
    fun `catalog has no d1 and no forbidden options`() {
        for (t in StrategyFamilies.catalog()) {
            val p = StrategyArgs.parse(t.args, "google.com")
            val hasD1 = p.argv.indices.any {
                i -> p.argv[i] == "-d" && i + 1 < p.argv.size && p.argv[i + 1] == "1"
            }
            assertFalse("-d 1 в шаблоне ${t.args}", hasD1)
        }
    }

    @Test
    fun `catalog templates are unique`() {
        val args = StrategyFamilies.catalog().map { it.args }
        assertEquals(args.size, args.distinct().size)
    }

    @Test
    fun `every family except baseline is represented`() {
        val families = StrategyFamilies.catalog().map { it.family }.toSet()
        val expected = StrategyFamily.entries.filter { it != StrategyFamily.BASELINE }.toSet()
        assertEquals(expected, families)
    }

    @Test
    fun `base args are applied to every template`() {
        for (t in StrategyFamilies.catalog()) {
            assertTrue("нет -X в ${t.args}", t.args.contains("-X"))
        }
        // Кастомная база тоже подставляется.
        assertTrue(StrategyFamilies.catalog(base = "").all { !it.args.contains("-X") })
    }

    @Test
    fun `failure reordering moves fake families first on RST`() {
        val templates = StrategyFamilies.templates(ProbeFailureKind.RST_IMMED)
        val firstFamily = templates.first().family
        assertEquals(StrategyFamily.FAKE_TTL, firstFamily)
        // Фрагментация не пропала, просто ушла назад (стабильная сортировка).
        assertTrue(templates.any { it.family == StrategyFamily.SPLIT })
        assertTrue(templates.lastIndex > templates.indexOfFirst { it.family == StrategyFamily.SPLIT })
    }

    @Test
    fun `failure reordering moves fragmentation first on stall and timeout`() {
        for (kind in listOf(ProbeFailureKind.STALLED, ProbeFailureKind.CONNECT_TIMEOUT)) {
            val templates = StrategyFamilies.templates(kind)
            // Приоритетные семейства идут блоками вперёд, остальные — назад.
            val priorityFamilies = StrategyFamilies.familiesForFailure(kind)
            val ranks = templates.map {
                priorityFamilies.indexOf(it.family).let { i -> if (i < 0) Int.MAX_VALUE else i }
            }
            assertEquals(ranks.sorted(), ranks)
            // Первые шаблоны — SPLIT (самое устойчивое приоритетное семейство).
            assertEquals(StrategyFamily.SPLIT, templates.first().family)
            // Все шаблоны приоритетных семейств раньше любого «обычного».
            val lastPriority = ranks.lastIndexOfFirst()
            val firstNormal = ranks.indexOf(Int.MAX_VALUE)
            assertTrue(lastPriority < firstNormal)
        }
    }

    private fun List<Int>.lastIndexOfFirst(): Int {
        var last = -1
        for (i in indices) if (this[i] != Int.MAX_VALUE) last = i
        return last
    }

    @Test
    fun `failure reordering keeps order for unknown failure`() {
        val plain = StrategyFamilies.templates(null)
        val unknown = StrategyFamilies.templates(ProbeFailureKind.UNKNOWN)
        val dns = StrategyFamilies.templates(ProbeFailureKind.DNS_FAIL)
        assertEquals(plain, unknown)
        assertEquals(plain, dns)
    }

    @Test
    fun `reorder is stable inside families`() {
        // Внутри семейства порядок каталога сохраняется (1+s раньше 2+s).
        val templates = StrategyFamilies.templates(ProbeFailureKind.STALLED)
        val splits = templates.filter { it.family == StrategyFamily.SPLIT }.map { it.args }
        val idx1 = splits.indexOfFirst { it.endsWith("-s 1+s") }
        val idx2 = splits.indexOfFirst { it.endsWith("-s 2+s") }
        assertTrue(idx1 in splits.indices)
        assertTrue(idx2 > idx1)
    }

    @Test
    fun `candidates are valid unique deterministic and limited`() {
        val a = StrategyFamilies.candidates(cfg, emptySet(), 20)
        val b = StrategyFamilies.candidates(cfg, emptySet(), 20)
        assertEquals(a, b)
        assertEquals(20, a.size)
        assertEquals(a.size, a.distinct().size)
        for (s in a) {
            val p = StrategyArgs.parse(s, cfg.sni)
            assertTrue("bad candidate: $s — ${p.error}", p.ok)
        }
    }

    @Test
    fun `candidates respect tried set`() {
        val all = StrategyFamilies.candidates(cfg, emptySet(), 40)
        val tried = all.take(10).toSet()
        val rest = StrategyFamilies.candidates(cfg, tried, 40)
        assertTrue(rest.isNotEmpty())
        assertTrue(rest.none { it in tried })
        // Round-robin не даёт одному семейству съесть весь лимит:
        // среди первых 20 кандидатов — техники минимум из 5 семейств.
        val familyOf = StrategyFamilies.catalog().associate { normalizedOf(it.args) to it.family }
        val fams = rest.take(20).mapNotNull { familyOf[it] }.toSet()
        assertTrue("семейств=${fams.size}: $fams", fams.size >= 5)
    }

    private fun normalizedOf(args: String): String =
        StrategyArgs.parse(args, cfg.sni).normalized

    @Test
    fun `candidates fit into one phone-friendly batch`() {
        // Полный каталог с лимитом раунда — реальный размер батча на телефоне.
        val batch = StrategyFamilies.candidates(cfg, emptySet(), 14)
        assertEquals(14, batch.size)
    }

    @Test
    fun `dominant failure picks the most common kind`() {
        val d = StrategyFamilies.dominantFailure(
            listOf("STALLED", "STALLED", "RST_IMMED", null, "BOGUS")
        )
        assertEquals(ProbeFailureKind.STALLED, d)

        assertEquals(
            ProbeFailureKind.RST_IMMED,
            StrategyFamilies.dominantFailure(listOf(null, "RST_IMMED"))
        )
        assertEquals(null, StrategyFamilies.dominantFailure(listOf(null, null, "ЧТО_ТО")))
        assertEquals(null, StrategyFamilies.dominantFailure(emptyList()))
    }
}