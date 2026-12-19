package io.github.romanvht.byedpi.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Память победителей (шаг 6 автопилота, b4 cache.go): дедуп по сходству,
 * 3 страйка, вытеснение наименее успешной, порядок выдачи.
 */
class WinnersCacheTest {

    private fun result(
        strategy: String,
        vararg sites: Pair<String, Pair<Int, Int>>,
        kbps: Double? = null
    ) = StrategyResult(
        strategy = strategy,
        perSite = LinkedHashMap<String, SiteStat>().apply {
            sites.forEach { (site, okTotal) ->
                put(site, SiteStat(ok = okTotal.first, total = okTotal.second, kbps = kbps))
            }
        }
    )

    // ------------------------------------------------------------- familyOf/keyOf

    @Test
    fun `familyOf maps signature options to families`() {
        assertEquals(StrategyFamily.FAKE_SNI, StrategyFamilies.familyOf("-X -f-1 -n google.com"))
        assertEquals(StrategyFamily.FAKE_TTL, StrategyFamilies.familyOf("-X -f-1 -t 5"))
        assertEquals(StrategyFamily.SPLIT, StrategyFamilies.familyOf("-X -s 1+s"))
        assertEquals(StrategyFamily.DISORDER, StrategyFamilies.familyOf("-X -d 3+s"))
        assertEquals(StrategyFamily.TLSREC, StrategyFamilies.familyOf("-X -r -5+se"))
        assertEquals(StrategyFamily.OOB, StrategyFamilies.familyOf("-X -o 2"))
        assertEquals(StrategyFamily.AUTO, StrategyFamilies.familyOf("-X -A t,r,s,n,c"))
        assertEquals(StrategyFamily.UDP_FAKE, StrategyFamilies.familyOf("-X -a 64"))
        assertEquals(StrategyFamily.MOD_HTTP, StrategyFamilies.familyOf("-X -M h"))
        // Baseline без техники — не копим.
        assertNull(StrategyFamilies.familyOf("-X -I 0.0.0.0"))
        assertNull(StrategyFamilies.familyOf("мусор @@@"))
    }

    @Test
    fun `keyOf dedups by family plus essential param`() {
        // Один параметр — один ключ, разные — разные.
        assertEquals(StrategyFamilies.keyOf("-X -s 1+s"), StrategyFamilies.keyOf("-X -I 0.0.0.0 -s 1+s -a 64"))
        assertFalse(StrategyFamilies.keyOf("-X -s 1+s") == StrategyFamilies.keyOf("-X -s 2+s"))
        assertEquals("fake_ttl:5", StrategyFamilies.keyOf("-X -f-1 -t 5"))
        assertEquals("split:1+s", StrategyFamilies.keyOf("-X -s 1+s"))
        // Стратегия без техники ключа не имеет.
        assertNull(StrategyFamilies.keyOf("-X -I 0.0.0.0"))
    }

    // ------------------------------------------------------------- cache mechanics

    @Test
    fun `success updates similar entry instead of duplicating`() {
        val cache = WinnersCache()
        val now = 1_000L
        cache.recordSuccess("-X -s 1+s", "split", result("-X -s 1+s", "a.com" to (2 to 2), kbps = 100.0), now)
        cache.recordSuccess("-X -s 1+s -a 64", "split", result("-X -s 1+s -a 64", "a.com" to (2 to 2), kbps = 50.0), now + 1)

        val entries = cache.entriesView()
        assertEquals(1, entries.size) // сходство: split + позиция 1+s
        assertEquals(2, entries[0].successCount)
        assertEquals(100.0, entries[0].speedKbps, 1e-9) // скорость — максимум
    }

    @Test
    fun `three strikes removes the entry`() {
        val cache = WinnersCache()
        cache.recordSuccess("-X -s 1+s", "split", result("-X -s 1+s", "a.com" to (2 to 2)), 0)
        assertFalse(cache.markFailed("-X -s 1+s")) // 1
        assertFalse(cache.markFailed("-X -s 1+s")) // 2
        assertTrue(cache.markFailed("-X -s 1+s")) // 3 → удалена
        assertTrue(cache.entriesView().isEmpty())
        // Страйки чужой стратегии не трогают кэш.
        assertFalse(cache.markFailed("-X -s 9+s"))
    }

    @Test
    fun `success resets strikes`() {
        val cache = WinnersCache()
        cache.recordSuccess("-X -s 1+s", "split", result("-X -s 1+s", "a.com" to (2 to 2)), 0)
        cache.markFailed("-X -s 1+s")
        cache.markFailed("-X -s 1+s")
        cache.recordSuccess("-X -s 1+s", "split", result("-X -s 1+s", "a.com" to (2 to 2)), 1)
        assertEquals(0, cache.entriesView()[0].failedRuns)
        assertEquals(2, cache.entriesView()[0].successCount)
    }

    @Test
    fun `overflow evicts the least successful`() {
        val cache = WinnersCache()
        // 51 запись: у первой — 1 успех и старый lastSuccess, у остальных больше.
        cache.recordSuccess("-X -s 1+s", "split", result("-X -s 1+s", "a" to (1 to 1)), 1L)
        for (i in 2..51) {
            cache.recordSuccess("-X -s $i+s", "split", result("-X -s $i+s", "a" to (1 to 1)), (1000 + i).toLong())
        }
        assertEquals(WinnersCache.MAX_ENTRIES, cache.entriesView().size)
        assertTrue(cache.entriesView().none { it.strategy == "-X -s 1+s" })
    }

    @Test
    fun `candidates ordered and filtered`() {
        val cache = WinnersCache()
        fun win(s: String, ok: Int, failed: Int, speed: Double) {
            cache.recordSuccess(s, "split", result(s, "a" to (1 to 1), kbps = speed), ok.toLong())
            repeat(failed) { cache.markFailed(s) }
        }
        win("-X -s 1+s", 1, 0, 10.0)
        win("-X -s 2+s", 5, 0, 90.0)
        win("-X -s 3+s", 2, 0, 90.0)
        win("-X -s 4+s", 1, 1, 90.0)

        val cands = cache.candidates(emptySet(), 10).map { it.strategy }
        // Сначала без страйков: по успехам, потом по скорости.
        assertEquals(listOf("-X -s 2+s", "-X -s 3+s", "-X -s 1+s", "-X -s 4+s"), cands)
        // Проверенные исключаются.
        assertEquals(3, cache.candidates(setOf("-X -s 2+s"), 10).size)
        // Лимит respected.
        assertEquals(1, cache.candidates(emptySet(), 1).size)
    }

    // ------------------------------------------------------------- learnRun

    @Test
    fun `learnRun saves winner on a blocked site only`() {
        val cache = WinnersCache()
        val winner = result("-X -s 1+s", "blocked.com" to (2 to 2), "free.com" to (2 to 2))
        val loser = result("-X -d 3+s", "blocked.com" to (0 to 2), "free.com" to (2 to 2))

        val outcome = cache.learnRun(
            listOf(winner, loser),
            blockedSites = setOf("blocked.com")
        )
        assertEquals(1, outcome.added)
        assertEquals(1, cache.entriesView().size)
        assertEquals("-X -s 1+s", cache.entriesView()[0].strategy)
    }

    @Test
    fun `learnRun strikes only when another candidate opened the site`() {
        val cache = WinnersCache()
        cache.recordSuccess("-X -s 1+s", "split", result("-X -s 1+s", "b.com" to (2 to 2)), 0)

        // -s 1+s провалила b.com, а другой кандидат в этом же прогоне её
        // открыл → страйк по сходству ключа split:1+s.
        val bad = result("-X -s 1+s -a 64", "b.com" to (0 to 2), "f.com" to (2 to 2))
        val helper = result("-X -s 5+s", "b.com" to (2 to 2))
        val outcome1 = cache.learnRun(listOf(bad, helper), setOf("b.com"))
        assertEquals(1, outcome1.strikes)
        assertEquals(1, cache.entriesView().first { it.key == "split:1+s" }.failedRuns)

        // Провал сайта, который в этом прогоне не открыл никто → страйка нет,
        // запись split:1+s остаётся с одним страйком.
        val alone = result("-X -s 2+s", "b.com" to (0 to 2))
        val outcome2 = cache.learnRun(listOf(alone), setOf("b.com"))
        assertEquals(0, outcome2.strikes)
        assertEquals(1, cache.entriesView().first { it.key == "split:1+s" }.failedRuns)
    }

    @Test
    fun `learnRun three bad runs remove the entry`() {
        val cache = WinnersCache()
        cache.recordSuccess("-X -s 1+s", "split", result("-X -s 1+s", "b.com" to (2 to 2)), 0)
        var removed = 0
        repeat(3) {
            // Каждый прогон: старая стратегия проваливает b.com,
            // другой кандидат его открывает → страйк.
            val outcome = cache.learnRun(
                listOf(
                    result("-X -s 1+s", "b.com" to (0 to 2)),
                    result("-X -s 9+s", "b.com" to (2 to 2))
                ),
                setOf("b.com")
            )
            removed += outcome.removed
        }
        assertEquals(1, removed)
        // Хелпер split:9+s остаётся (он побеждал), проигравшая запись удалена.
        assertTrue(cache.entriesView().none { it.key == "split:1+s" })
        assertTrue(cache.entriesView().any { it.key == "split:9+s" })
    }
}