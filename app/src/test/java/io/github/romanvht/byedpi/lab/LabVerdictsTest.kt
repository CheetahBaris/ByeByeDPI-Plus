package io.github.romanvht.byedpi.lab

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Вердикты прогона (шаг 7 автопилота, Outcome в b4): FOUND,
 * WORKS_WITHOUT_BYPASS, NOT_DPI_BLOCKED, BAD_LINK, NOT_FOUND.
 */
class LabVerdictsTest {

    /** Сайт → (ok из двух попыток, тип провала или null). */
    private fun result(
        strategy: String,
        vararg sites: Pair<String, Pair<Int, String?>>
    ) = StrategyResult(
        strategy = strategy,
        perSite = LinkedHashMap<String, SiteStat>().apply {
            sites.forEach { (site, okFailure) ->
                put(site, SiteStat(ok = okFailure.first, total = 2, failure = okFailure.second))
            }
        }
    )

    @Test
    fun `baseline fully open means no bypass needed`() {
        val baseline = result("", "a.com" to (2 to null))
        assertEquals(
            Verdict.WORKS_WITHOUT_BYPASS,
            LabVerdicts.classify(baseline, false, emptyList())
        )
        // Даже с подтверждённым «победителем» — обход не нужен.
        assertEquals(
            Verdict.WORKS_WITHOUT_BYPASS,
            LabVerdicts.classify(
                baseline, true,
                listOf(result("-X -s1+s", "a.com" to (2 to null)))
            )
        )
    }

    @Test
    fun `confirmed winner is found`() {
        val baseline = result("", "a.com" to (0 to "RST_IMMED"))
        assertEquals(
            Verdict.FOUND,
            LabVerdicts.classify(
                baseline, true,
                listOf(result("-X -s1+s", "a.com" to (2 to null)))
            )
        )
    }

    @Test
    fun `dns failing everywhere is not dpi`() {
        val baseline = result(
            "",
            "a.com" to (0 to "DNS_FAIL"),
            "b.com" to (0 to "DNS_FAIL")
        )
        val results = listOf(
            result(
                "-X -s1+s",
                "a.com" to (0 to "DNS_FAIL"),
                "b.com" to (0 to "DNS_FAIL")
            ),
            result(
                "-X -d3+s",
                "a.com" to (0 to "DNS_FAIL"),
                "b.com" to (0 to "DNS_FAIL")
            )
        )
        assertEquals(
            Verdict.NOT_DPI_BLOCKED,
            LabVerdicts.classify(baseline, false, results)
        )
    }

    @Test
    fun `http error everywhere without baseline is bad link`() {
        val results = listOf(
            result("-X -s1+s", "a.com" to (0 to "HTTP_ERROR"))
        )
        assertEquals(
            Verdict.BAD_LINK,
            LabVerdicts.classify(null, false, results)
        )
    }

    @Test
    fun `mixed failures are not found`() {
        val baseline = result(
            "",
            "a.com" to (0 to "RST_IMMED"),
            "b.com" to (0 to "STALLED")
        )
        val results = listOf(
            result(
                "-X -s1+s",
                "a.com" to (0 to "STALLED"),
                "b.com" to (0 to "RST_IMMED")
            )
        )
        assertEquals(
            Verdict.NOT_FOUND,
            LabVerdicts.classify(baseline, false, results)
        )
    }

    @Test
    fun `opened but unconfirmed is not a finding`() {
        val baseline = result(
            "",
            "a.com" to (0 to "RST_IMMED"),
            "b.com" to (0 to "RST_IMMED")
        )
        val results = listOf(
            result(
                "-X -s1+s",
                "a.com" to (2 to null),
                "b.com" to (2 to null)
            )
        )
        // Всё открылось, но без подтверждения 3/3 — это шум.
        assertEquals(
            Verdict.NOT_FOUND,
            LabVerdicts.classify(baseline, false, results)
        )
    }

    @Test
    fun `empty everything is not found`() {
        assertEquals(Verdict.NOT_FOUND, LabVerdicts.classify(null, false, emptyList()))
    }

    @Test
    fun `diagnose block covers all four combinations`() {
        assertEquals(
            "системный DNS блокируется, через DoH домен резолвится — DPI-фильтр по DNS",
            LabVerdicts.diagnoseBlock(dnsResolves = false, dohWorks = true, tcpConnects = false)
        )
        assertEquals(
            "DNS не отвечает даже через DoH — блокировка транспорта, фрагментация не поможет",
            LabVerdicts.diagnoseBlock(dnsResolves = false, dohWorks = false, tcpConnects = false)
        )
        assertEquals(
            "домен резолвится, но TCP не коннектится — блокируется транспорт",
            LabVerdicts.diagnoseBlock(dnsResolves = true, dohWorks = true, tcpConnects = false)
        )
        assertEquals(
            "сайт доступен напрямую — блок только в прокси-слое (DPI режет TLS/SNI)",
            LabVerdicts.diagnoseBlock(dnsResolves = true, dohWorks = true, tcpConnects = true)
        )
    }

    @Test
    fun `verdict texts are non-empty and distinct`() {
        val texts = Verdict.entries.map { LabVerdicts.text(it) }
        assertEquals(Verdict.entries.size, texts.size)
        assertEquals(Verdict.entries.size, texts.toSet().size)
        texts.forEach { assert(it.isNotBlank()) }
    }
}