package io.github.romanvht.byedpi.lab

import io.github.romanvht.byedpi.data.AdviceStats
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PromptBuilder ADVICE integration + fork flag surface (Part A/F).
 *
 * Verifies the two things the fork added on top of the upstream prompt:
 *  - per-strategy engine ADVICE counters are rendered into the round prompt
 *    (user) and the run summary (summaryUser), nonzero only;
 *  - the system prompt documents the full ciadpi 17.3-max flag surface, so the
 *    model can actually propose the fork's flagship flags.
 */
class PromptBuilderTest {

    private fun result(strategy: String, advice: AdviceStats): StrategyResult {
        val perSite = LinkedHashMap<String, SiteStat>()
        perSite["youtube.com"] = SiteStat(ok = 2, total = 2)
        return StrategyResult(strategy = strategy, perSite = perSite, advice = advice)
    }

    private fun run(vararg results: StrategyResult): LabRun = LabRun(
        id = "1",
        created = "2026-12-19",
        sites = listOf("youtube.com"),
        repeats = 2,
        baseline = result("<baseline>", AdviceStats(torst = 1)),
        results = results.toList(),
        network = "WIFI"
    )

    @Test
    fun userPromptContainsAdviceCounters() {
        val r = run(
            result(
                "-X -I 0.0.0.0 -s1+s",
                AdviceStats(torst = 3, tlsErr = 1, redirect = 2, connect = 0, ret = 5)
            )
        )
        val prompt = PromptBuilder.user(r, emptyList(), "", 0.0, emptyList())
        assertTrue(prompt.contains("torst=3"))
        assertTrue(prompt.contains("tls_err=1"))
        assertTrue(prompt.contains("redirect=2"))
        assertTrue(prompt.contains("ret=5"))
        assertTrue(prompt.contains("-X -I 0.0.0.0 -s1+s"))
        // connect=0 must be omitted (nonzero-only token).
        assertFalse(prompt.contains("connect=0"))
    }

    @Test
    fun allowedSectionListsForkFlags() {
        val core = PromptBuilder.defaultSystemPrompt()
        val flags = listOf(
            "--seg-delay", "--fix-seg", "--tamper-window", "-J", "ret=",
            "--tls-pad", "--drop-quic", "--autottl"
        )
        for (flag in flags) {
            assertTrue("system prompt missing $flag", core.contains(flag))
        }
    }

    @Test
    fun summaryUserContainsBaselineAndBestAdvice() {
        val baseline = result("<baseline>", AdviceStats(torst = 4, redirect = 1))
        val prompt = PromptBuilder.summaryUser(
            network = "WIFI",
            baseline = baseline,
            sites = listOf("youtube.com"),
            best = "-X -s1+s",
            bestScore = 0.9,
            confirmed = null,
            confirmedSites = emptyList(),
            verdictText = "not confirmed",
            stopReason = "max rounds",
            rounds = 3,
            seconds = 120,
            bestAdvice = AdviceStats(torst = 1, ret = 2)
        )
        assertTrue(prompt.contains("torst=4"))
        assertTrue(prompt.contains("redirect=1"))
        assertTrue(prompt.contains("ret=2"))
    }
}