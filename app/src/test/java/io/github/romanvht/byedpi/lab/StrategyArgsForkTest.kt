package io.github.romanvht.byedpi.lab

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Проверка словаря стратегий Lab против getopt-таблицы форка (main.c options[]).
 * Главный гейт: все 24 сид-стратегии из proxytest_strategies.list должны разбираться.
 */
class StrategyArgsForkTest {

    private fun loadForkSeeds(): List<String> {
        val candidates = listOf(
            "src/main/assets/proxytest_strategies.list",
            "app/src/main/assets/proxytest_strategies.list"
        )
        val file = candidates.map(::File).firstOrNull { it.isFile }
        assertNotNull("proxytest_strategies.list не найден (cwd=" + File(".").absolutePath + ")", file)
        return file!!.readLines().filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
    }

    private fun expandBlob(line: String) = line.replace(Regex("""\{blob:[^}]+}"""), "/data/data/x")

    @Test
    fun allForkSeedStrategiesParse() {
        val seeds = loadForkSeeds()
        assertTrue("список стратегий пуст", seeds.isNotEmpty())
        for ((idx, raw) in seeds.withIndex()) {
            val res = StrategyArgs.parse(expandBlob(raw))
            assertTrue("сид #${idx + 1} не разобрался: ${res.error}", res.ok)
        }
    }

    @Test
    fun hrrFlagAccepted() {
        assertTrue(StrategyArgs.parse("-J").ok)
        assertTrue(StrategyArgs.parse("--hrr").ok)
        assertTrue(StrategyArgs.parse("-NJ").ok)
        assertFalse(StrategyArgs.parse("--hrr=1").ok)
    }

    @Test
    fun retTriggerAcceptedInAutoList() {
        assertTrue(StrategyArgs.parse("-At,ret=1").ok)
        assertTrue(StrategyArgs.parse("-Ar,s,ret=3").ok)
        assertTrue(StrategyArgs.parse("-At,r,s,c,p=2.5").ok)
        assertTrue(StrategyArgs.parse("-At,ret=1,p=2.5").ok)
        assertTrue(StrategyArgs.parse("-An").ok)
        assertFalse(StrategyArgs.parse("-Aret=x").ok)
        assertFalse(StrategyArgs.parse("-At,ret=").ok)
        assertFalse(StrategyArgs.parse("-Aq").ok)
        assertFalse(StrategyArgs.parse("-At,").ok)
    }

    @Test
    fun segDelayRules() {
        assertTrue(StrategyArgs.parse("--seg-delay 1:30").ok)
        assertTrue(StrategyArgs.parse("--seg-delay 64:5000").ok)
        assertTrue(StrategyArgs.parse("--seg-delay 1:30 --seg-delay 2:40").ok)
        assertFalse(StrategyArgs.parse("--seg-delay 65:30").ok)
        assertFalse(StrategyArgs.parse("--seg-delay 1:5001").ok)
        assertFalse(StrategyArgs.parse("--seg-delay 0:30").ok)
        assertFalse(StrategyArgs.parse("--seg-delay 1:0").ok)
        assertFalse(StrategyArgs.parse("--seg-delay 1").ok)
        assertFalse(StrategyArgs.parse("--seg-delay 1:30:5").ok)
        val eight = (1..8).joinToString(" ") { "--seg-delay $it:30" }
        assertTrue(StrategyArgs.parse(eight).ok)
        assertFalse(StrategyArgs.parse("$eight 9:30").ok)
    }

    @Test
    fun fixSegRules() {
        assertTrue(StrategyArgs.parse("--fix-seg 100").ok)
        assertTrue(StrategyArgs.parse("--fix-seg 1").ok)
        assertTrue(StrategyArgs.parse("--fix-seg 2000").ok)
        assertFalse(StrategyArgs.parse("--fix-seg 0").ok)
        assertFalse(StrategyArgs.parse("--fix-seg 2001").ok)
    }

    @Test
    fun forkFlagRangesMatchEngine() {
        assertTrue(StrategyArgs.parse("--tls-pad 1500").ok)
        assertFalse(StrategyArgs.parse("--tls-pad 15001").ok)
        assertFalse(StrategyArgs.parse("--tls-pad 0").ok)
        assertTrue(StrategyArgs.parse("--autottl 2").ok)
        assertTrue(StrategyArgs.parse("--autottl 2:3-12").ok)
        assertTrue(StrategyArgs.parse("--autottl 2:20").ok)
        assertFalse(StrategyArgs.parse("--autottl 65").ok)
        assertFalse(StrategyArgs.parse("--autottl 0").ok)
        assertFalse(StrategyArgs.parse("--autottl 2:0").ok)
        assertFalse(StrategyArgs.parse("--autottl 2:3-2").ok)
        assertFalse(StrategyArgs.parse("--autottl 2:3-256").ok)
        assertTrue(StrategyArgs.parse("--disorder-ttl 255").ok)
        assertFalse(StrategyArgs.parse("--disorder-ttl 256").ok)
        assertFalse(StrategyArgs.parse("--disorder-ttl 0").ok)
        assertTrue(StrategyArgs.parse("--udp-ttl 0").ok)
        assertTrue(StrategyArgs.parse("--udp-ttl 255").ok)
        assertFalse(StrategyArgs.parse("--udp-ttl 256").ok)
        assertTrue(StrategyArgs.parse("--udp-pad 0").ok)
        assertTrue(StrategyArgs.parse("--udp-pad 32:1200:1300").ok)
        assertTrue(StrategyArgs.parse("--udp-pad 1400:1450:1450").ok)
        assertFalse(StrategyArgs.parse("--udp-pad 1401").ok)
        assertFalse(StrategyArgs.parse("--udp-pad 32:1500").ok)
        assertFalse(StrategyArgs.parse("--udp-pad 32:1200:1500").ok)
        assertTrue(StrategyArgs.parse("--tamper-window 100000000").ok)
        assertFalse(StrategyArgs.parse("--tamper-window 100000001").ok)
        assertFalse(StrategyArgs.parse("--tamper-window 0").ok)
        assertTrue(StrategyArgs.parse("--udp-fake2 0").ok)
        assertTrue(StrategyArgs.parse("--udp-fake2 2147483647").ok)
        assertFalse(StrategyArgs.parse("--udp-fake2 -1").ok)
        assertTrue(StrategyArgs.parse("--fake-data2 aGVzZA==").ok)
        assertFalse(StrategyArgs.parse("--fake-data2").ok)
        assertTrue(StrategyArgs.parse("--drop-quic").ok)
        assertTrue(StrategyArgs.parse("--quic-upgrade").ok)
        assertTrue(StrategyArgs.parse("--quic-rand").ok)
        assertTrue(StrategyArgs.parse("--rst").ok)
        assertFalse(StrategyArgs.parse("--drop-quic=1").ok)
    }

    @Test
    fun hostCacheTolerated() {
        assertTrue(StrategyArgs.parse("--host-cache").ok)
        assertTrue(StrategyArgs.parse("--host-cache-file /data/x").ok)
        assertFalse(StrategyArgs.parse("--host-cache-file").ok)
    }

    @Test
    fun forbiddenAndUnknownRejected() {
        assertFalse(StrategyArgs.parse("-E").ok)
        assertFalse(StrategyArgs.parse("-D").ok)
        assertFalse(StrategyArgs.parse("-B1").ok)
        assertFalse(StrategyArgs.parse("-Csocks5").ok)
        assertFalse(StrategyArgs.parse("-i1.2.3.4").ok)
        assertFalse(StrategyArgs.parse("-p1080").ok)
        assertFalse(StrategyArgs.parse("--rcvbuf 4096").ok)
        assertFalse(StrategyArgs.parse("--bogus").ok)
        assertFalse(StrategyArgs.parse("--timeout 3").ok)
        assertTrue(StrategyArgs.parse("--tcp-timeout 3").ok)
    }

    @Test
    fun csvGrammarsMatchEngine() {
        // fork main.c: -K items [t,h,u,i,q,d]; -Q items [r,o,d,h] + m=<int>; -M [r,h,d]; -L [o,s,n]
        assertTrue(StrategyArgs.parse("-Kq").ok)
        assertTrue(StrategyArgs.parse("-Kq,h,t,u,d,i").ok)
        assertFalse(StrategyArgs.parse("-Kz").ok)
        assertFalse(StrategyArgs.parse("-Kt,").ok)
        assertTrue(StrategyArgs.parse("-Qr,d").ok)
        assertTrue(StrategyArgs.parse("-Qr,h").ok)
        assertTrue(StrategyArgs.parse("-Qr,m=100,h").ok)
        assertFalse(StrategyArgs.parse("-Qx").ok)
        assertFalse(StrategyArgs.parse("-Qm=").ok)
        assertTrue(StrategyArgs.parse("-Mh").ok)
        assertTrue(StrategyArgs.parse("-Mr,d,h").ok)
        assertFalse(StrategyArgs.parse("-Mz").ok)
        assertTrue(StrategyArgs.parse("-Ls").ok)
        assertTrue(StrategyArgs.parse("-Lon,s").ok)
        assertFalse(StrategyArgs.parse("-Lx").ok)
        assertTrue(StrategyArgs.parse("-V443").ok)
        assertTrue(StrategyArgs.parse("-V80-443").ok)
        assertFalse(StrategyArgs.parse("-V0").ok)
        assertTrue(StrategyArgs.parse("-R1-3").ok)
        assertFalse(StrategyArgs.parse("-R0").ok)
    }

    @Test
    fun quotedTokensAndSni() {
        val res = StrategyArgs.parse("-n \"www.google.com\" -Qr,d", sni = "youtube.com")
        assertTrue(res.error.toString(), res.ok)
        assertTrue(res.argv.contains("www.google.com"))
        assertFalse(StrategyArgs.parse("-n \"unclosed").ok)
        val sniRes = StrategyArgs.parse("-n {sni} -Qr,d", sni = "youtube.com")
        assertTrue(sniRes.ok)
        assertTrue(sniRes.argv.contains("youtube.com"))
    }
}