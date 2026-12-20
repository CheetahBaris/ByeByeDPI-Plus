package io.github.romanvht.byedpi.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Фаза подтверждения (шаг 5 автопилота, b4 confirm.go): 3/3 на сайтах,
 * которые открылись в основном прогоне; заблокированные в основном прогоне
 * сайты подтверждение не блокируют; demote и выбор следующего кандидата.
 */
class ConfirmPolicyTest {

    private fun stat(ok: Int, total: Int) = SiteStat(ok = ok, total = total)

    private fun result(
        strategy: String,
        vararg sites: Pair<String, Pair<Int, Int>>,
        engineError: String? = null
    ) = StrategyResult(
        strategy = strategy,
        perSite = LinkedHashMap<String, SiteStat>().apply {
            sites.forEach { (site, okTotal) -> put(site, stat(okTotal.first, okTotal.second)) }
        },
        engineError = engineError
    )

    @Test
    fun `constants match b4 confirm`() {
        assertEquals(3, ConfirmPolicy.RETRIES)
        assertEquals(2_000L, ConfirmPolicy.PAUSE_MS)
        assertEquals(3, ConfirmPolicy.MAX_DEMOTES)
    }

    @Test
    fun `confirmed when every main-run site passed 3 of 3`() {
        val main = result("-X -s1+s", "a.com" to (1 to 1), "b.com" to (1 to 1))
        val confirm = result("-X -s1+s", "a.com" to (3 to 3), "b.com" to (3 to 3))
        assertTrue(ConfirmPolicy.confirmed(main, confirm))
    }

    @Test
    fun `site blocked in main run does not reject the winner`() {
        // Сеть с жёстким блоком (googlevideo): в основном прогоне b.com = 0,
        // при подтверждении он так же 0/3 — стратегия всё равно воспроизводима.
        val main = result("-X -s1+s", "a.com" to (1 to 1), "b.com" to (0 to 1))
        val confirm = result("-X -s1+s", "a.com" to (3 to 3), "b.com" to (0 to 3))
        assertTrue(ConfirmPolicy.confirmed(main, confirm))
    }

    @Test
    fun `flaky main-run site still confirmed with jitter`() {
        // F4: b.com 2/3 — дребезг, но общая воспроизводимость 5/6 = 83% ≥ 60%
        // → кандидат выживает (раньше строгие 3/3 валяли его как «шум»).
        val main = result("-X -s1+s", "a.com" to (1 to 1), "b.com" to (1 to 1))
        val confirm = result("-X -s1+s", "a.com" to (3 to 3), "b.com" to (2 to 3))
        assertTrue(ConfirmPolicy.confirmed(main, confirm))
    }

    @Test
    fun `overall confirm below min score rejects the winner`() {
        // F4: ни один сайт не исчез, но общая воспроизводимость 5/9 = 56% < 60%.
        val main = result(
            "-X -s1+s",
            "a.com" to (1 to 1), "b.com" to (1 to 1), "c.com" to (1 to 1)
        )
        val confirm = result(
            "-X -s1+s",
            "a.com" to (3 to 3), "b.com" to (1 to 3), "c.com" to (1 to 3)
        )
        assertFalse(ConfirmPolicy.confirmed(main, confirm))
    }

    @Test
    fun `site that opened in main but vanished from confirm rejects`() {
        val main = result("-X -s1+s", "a.com" to (1 to 1), "b.com" to (1 to 1))
        val confirm = result("-X -s1+s", "a.com" to (3 to 3))
        assertFalse(ConfirmPolicy.confirmed(main, confirm))
    }

    @Test
    fun `without main result falls back to all-sites 3 of 3`() {
        val ok = result("-X -s1+s", "a.com" to (3 to 3), "b.com" to (3 to 3))
        assertTrue(ConfirmPolicy.confirmed(null, ok))
        val flaky = result("-X -s1+s", "a.com" to (3 to 3), "b.com" to (2 to 3))
        assertFalse(ConfirmPolicy.confirmed(null, flaky))
        // Пустой main (все сайты провалились) — тоже строгое правило.
        val emptyMain = result("-X -s1+s", "a.com" to (0 to 1))
        assertFalse(ConfirmPolicy.confirmed(emptyMain, ok))
    }

    @Test
    fun `engine error or empty result never confirms`() {
        val main = result("-X", "a.com" to (1 to 1))
        assertFalse(
            ConfirmPolicy.confirmed(
                main,
                result("-X", "a.com" to (3 to 3), engineError = "движок не поднялся")
            )
        )
        assertFalse(ConfirmPolicy.confirmed(main, StrategyResult("-X")))
        assertFalse(ConfirmPolicy.confirmed(null, StrategyResult("-X")))
    }

    @Test
    fun `next candidate is best not demoted`() {
        val results = listOf(
            result("best-but-demoted", "a.com" to (2 to 2)),
            result("second", "a.com" to (2 to 2)),
            result("third", "a.com" to (2 to 2)),
            result("broken", "a.com" to (2 to 2), engineError = "x"),
            result("", "a.com" to (2 to 2))
        )
        assertEquals(
            "second",
            ConfirmPolicy.nextCandidate(results, setOf("best-but-demoted"))
        )
    }

    @Test
    fun `next candidate returns null when everything is demoted`() {
        val results = listOf(
            result("a", "x" to (3 to 3)),
            result("b", "x" to (3 to 3))
        )
        assertNull(ConfirmPolicy.nextCandidate(results, setOf("a", "b")))
        assertNull(ConfirmPolicy.nextCandidate(emptyList(), emptySet()))
    }

    @Test
    fun `next candidate is deterministic on equal scores`() {
        val results = listOf(
            result("first", "x" to (3 to 3)),
            result("second", "x" to (3 to 3))
        )
        assertEquals("first", ConfirmPolicy.nextCandidate(results, emptySet()))
    }
}