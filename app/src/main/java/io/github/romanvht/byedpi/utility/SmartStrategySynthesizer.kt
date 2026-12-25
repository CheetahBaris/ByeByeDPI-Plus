package io.github.romanvht.byedpi.utility

import android.content.Context
import android.util.Log
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.services.NativeEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class SynthProgress(
    val phase: Int,
    val totalPhases: Int,
    val phaseTitle: String,
    val detail: String,
    val percent: Int,
)

data class SynthResult(
    val command: String,
    val youtubeWinner: String,
    val generalWinner: String,
    val quicMode: String,
    val stunOk: Boolean,
    val youtubeScore: String,
    val generalScore: String,
    val avgLatencyMs: Long,
)

class SmartStrategySynthesizer(private val context: Context) {

    private data class TcpCandidateScore(
        val candidate: String,
        val okCount: Int,
        val totalCount: Int,
        val throttledCount: Int,
        val avgLatencyMs: Long,
        val avgThroughputKbps: Long,
    ) : Comparable<TcpCandidateScore> {
        override fun compareTo(other: TcpCandidateScore): Int {
            // Higher OK count wins
            if (okCount != other.okCount) return other.okCount.compareTo(okCount)
            // Fewer 16KB throttles wins
            if (throttledCount != other.throttledCount) return throttledCount.compareTo(other.throttledCount)
            // Lower average latency wins (when at least one OK)
            if (okCount > 0 && avgLatencyMs != other.avgLatencyMs) {
                return avgLatencyMs.compareTo(other.avgLatencyMs)
            }
            // Higher throughput wins
            return other.avgThroughputKbps.compareTo(avgThroughputKbps)
        }

        fun formatScore(): String = buildString {
            append("$okCount/$totalCount")
            if (throttledCount > 0) append(" (${throttledCount}x 16KB)")
            if (okCount > 0 && avgLatencyMs in 1L until Long.MAX_VALUE) append(" · ${avgLatencyMs}ms")
        }
    }

    companion object {
        private const val TAG = "SmartSynthesizer"
        private const val TOTAL_PHASES = 3
        private const val ENGINE_STARTUP_DELAY_MS = 350L
        private const val DEFAULT_TCP_TIMEOUT_SEC = 4L
        private const val DEFAULT_UDP_TIMEOUT_MS = 2500

        private const val SAFE_TIMERS_FLAGS = "-T1.5:16384 -W0.8:2:16384 --host-cache"
        private const val DEFAULT_PRIMARY_TCP = "-r1+sl -d1 -s3+s"
        private const val DEFAULT_FALLBACK_TCP = "-o1 -r1+sl"
        private const val ALT_FALLBACK_TCP = "-r1+sl -d1 -d0+sl"
        const val PURE_TCP_SNI_PROXY_GROUP = "-d1 -s3+s"
        const val UDP_443_RST_GROUP = "-Ku -V443 --rst"

        // Universal YouTube / GoogleVideo endpoints that resolve cleanly on any Russian ISP
        // (avoids ISP-specific rr1---sn-* GGC clusters that may be unreachable on other ISPs).
        val YOUTUBE_SITES: List<String> = listOf(
            "youtube.com",
            "www.youtube.com",
            "i.ytimg.com",
            "yt3.ggpht.com",
            "manifest.googlevideo.com",
            "youtubei.googleapis.com",
        )

        val GENERAL_SITES: List<String> = listOf(
            "discord.com",
            "discord.gg",
            "discord.media",
            "cloudflare.com",
            "cloudflare-ech.com",
            "rutracker.org",
        )

        @Volatile
        var isRunning: Boolean = false
            internal set

        // Full-speed candidates only (no --rcvbuf 2048 wscale=0 throttle cap).
        val YOUTUBE_CANDIDATES: List<String> = listOf(
            "-o1 -s1+s -d3+s -r1+sl",
            "-r1+sl -d1 -s3+s",
            PURE_TCP_SNI_PROXY_GROUP,
            "-r1+sl -d1 -d0+sl",
            "-n www.google.com -Qr,d -l {blob:tls_google3} -r1+sl -s0+sd -s3+sd -s-1+se -f-1 --autottl 2:3-12",
            "-n www.google.com -Qr,h -s0+s -f0+se --autottl 2:3-12",
            "-n www.google.com -Qr,d -l {blob:tls_sochi_park} -d1 -d0+sl --disorder-ttl 2 -f-1 -t5",
            "-n www.google.com -Qr,d -l {blob:tls_google} --tls-pad 1500 -r1+sl -s0+sl -f-1 --autottl 2:3-12 -t6",
        )

        val GENERAL_CANDIDATES: List<String> = listOf(
            "-r1+sl -d1 -s3+s",
            PURE_TCP_SNI_PROXY_GROUP,
            "-r1+sl -s0+sd -s3+sd -s-1+se",
            "-n www.google.com -Qr,d -l {blob:tls_sferum} -d1 -d0+sl -f-1 --autottl 2:3-12",
            "-n mail.ru -Qr,h -s0+s -f0+se -t5",
            "-n www.google.com -Qr,d -l {blob:tls_max} -r1+sl -s0+sl -f-1 -t6",
            "-o1 -r1+sl -d0+sl --disorder-ttl 2",
            "-o1 -r-5+se",
        )

        val QUIC_CANDIDATES: List<Pair<String, String>> = listOf(
            "QUIC Google2 + Pad" to "-Kq --udp-ttl 0 --quic-rand -l {blob:quic_google2} -a4 --quic-upgrade --udp-pad 32:1200:1300",
            "QUIC Rutube" to "-Kq --udp-ttl 0 --quic-rand -l {blob:quic_rutube} -a5 --quic-upgrade",
        )

        const val QUIC_DROP_GROUP = "-Kq --drop-quic"
        const val QUIC_DROP_LABEL = "Drop QUIC + UDP:443 RST (TCP)"
        const val DISCORD_UDP_GROUP = "-Kd --udp-ttl 0 -l {blob:active_discord} -a6"

        fun composeStrategy(
            youtubeTcp: String,
            generalTcp: String,
            generalFallbackTcp: String,
            quicGroup: String,
            discordUdpGroup: String,
        ): String {
            val cleanYt = normalizeTcpGroup(youtubeTcp)
            val cleanGeneral = normalizeTcpGroup(generalTcp)
            val primaryTcp = cleanGeneral.ifEmpty { cleanYt.ifEmpty { DEFAULT_PRIMARY_TCP } }
            val cleanFallback = normalizeTcpGroup(generalFallbackTcp).let { fb ->
                when {
                    fb.isNotEmpty() && fb != primaryTcp -> fb
                    primaryTcp != DEFAULT_FALLBACK_TCP -> DEFAULT_FALLBACK_TCP
                    else -> ALT_FALLBACK_TCP
                }
            }
            val cleanQuic = normalizeUdpGroup(quicGroup, "-Kq", QUIC_DROP_GROUP)
            val cleanDiscord = normalizeUdpGroup(discordUdpGroup, "-Kd", DISCORD_UDP_GROUP)

            val segments = mutableListOf<String>()
            segments += SAFE_TIMERS_FLAGS
            segments += "-Kh -V80 -Mh -s1+h"
            segments += "-An $cleanQuic"
            // Drop stray 50-byte QUIC 1-RTT Short Header packets on UDP:443 when dropping QUIC
            if (cleanQuic.contains("--drop-quic")) {
                segments += "-An $UDP_443_RST_GROUP"
            }
            segments += "-An $cleanDiscord"

            if (cleanYt.isNotEmpty() && cleanYt != primaryTcp) {
                val hasHostFilter = Regex("""(?:^|\s)(?:-H|--hosts)(?:\s|$)""").containsMatchIn(cleanYt)
                val ytSpec = if (hasHostFilter) cleanYt else "-H {listfile:flowseal_google} $cleanYt"
                segments += "-An -Kt $ytSpec"
                segments += "-At,s -Kt -H {listfile:flowseal_google} $primaryTcp"
                if (cleanFallback != primaryTcp && cleanFallback != cleanYt) {
                    segments += "-At,s -Kt -H {listfile:flowseal_google} $cleanFallback"
                }
            }

            // Build General TCP cascade: primary -> guaranteed SNI-proxy/AI pure TCP -> fallback
            // Keep TTL-fake groups last so close-hop GGC servers never abort on fake certs.
            val tcpCascade = LinkedHashSet<String>()
            val nonFake = mutableListOf<String>()
            val ttlFakes = mutableListOf<String>()

            fun enqueue(group: String) {
                if (group.isBlank()) return
                if (isTtlFakeGroup(group)) ttlFakes += group else nonFake += group
            }

            enqueue(primaryTcp)
            enqueue(cleanFallback)
            val hasPureSniProxyGroup = (nonFake + ttlFakes).any { isPureTcpSniProxySafe(it) }
            if (!hasPureSniProxyGroup) {
                enqueue(PURE_TCP_SNI_PROXY_GROUP)
            }

            tcpCascade.addAll(nonFake)
            tcpCascade.addAll(ttlFakes)

            tcpCascade.forEachIndexed { idx, group ->
                val prefix = if (idx == 0) "-An -Kt" else "-At,s -Kt"
                segments += "$prefix $group"
            }

            return segments.joinToString(" ").replace(Regex("""\s+"""), " ").trim()
        }

        private fun isTtlFakeGroup(group: String): Boolean {
            val padded = " $group "
            return padded.contains(" -f") ||
                padded.contains(" --autottl") ||
                Regex("""\s-t\d+""").containsMatchIn(padded)
        }

        private fun isPureTcpSniProxySafe(group: String): Boolean {
            val padded = " $group "
            return !padded.contains(" -r") &&
                !padded.contains(" -o") &&
                !isTtlFakeGroup(group)
        }

        private fun normalizeTcpGroup(raw: String): String {
            var s = raw.trim().replace(Regex("""\s+"""), " ")
            s = s.replace(Regex("""^-A[^\s]*\s*"""), "")
            s = s.replace(Regex("""^-L[^\s]*\s*"""), "")
            s = s.replace(Regex("""^-Kt(?:\s+|$)"""), "")
            return s.trim()
        }

        private fun normalizeUdpGroup(raw: String, requiredFlag: String, defaultGroup: String): String {
            var s = raw.trim().replace(Regex("""\s+"""), " ")
            s = s.replace(Regex("""^-A[^\s]*\s*"""), "").trim()
            if (s.isEmpty()) return defaultGroup
            val hasProtoFlag = s.startsWith(requiredFlag) ||
                Regex("""(?:^|\s)-K[a-zA-Z,]+(?:\s|$)""").containsMatchIn(s)
            return if (hasProtoFlag) s else "$requiredFlag $s"
        }
    }

    private val appContext = context.applicationContext
    private val engineMutex = Mutex()
    private var activeEngine: NativeEngine? = null

    suspend fun synthesize(
        tcpTimeoutSec: Long = DEFAULT_TCP_TIMEOUT_SEC,
        udpTimeoutMs: Int = DEFAULT_UDP_TIMEOUT_MS,
        youtubeSites: List<String> = YOUTUBE_SITES,
        generalSites: List<String> = GENERAL_SITES,
        onProgress: (suspend (SynthProgress) -> Unit)? = null,
    ): SynthResult {
        isRunning = true
        val prefs = appContext.getPreferences()
        val listenHost = prefs.getStringNotNull("byedpi_proxy_ip", "127.0.0.1")
        val listenPort = prefs.getIntStringNotNull("byedpi_proxy_port", 1080)
        val probeHost = normalizeProbeHost(listenHost)

        val totalSteps = YOUTUBE_CANDIDATES.size + GENERAL_CANDIDATES.size + QUIC_CANDIDATES.size + 1
        var completedSteps = 0

        suspend fun report(phase: Int, title: String, detail: String) {
            val pct = ((completedSteps * 100) / totalSteps).coerceIn(0, 99)
            onProgress?.invoke(SynthProgress(phase, TOTAL_PHASES, title, detail, pct))
        }

        try {
            BlobUtils.syncBlobs(appContext)
            DomainListUtils.syncLists(appContext)
            // Phase 1: YouTube / GoogleVideo TCP + 16KB/64KB throttle detector
            val phase1Title = "Фаза 1/3 · YouTube TCP"
            val ytScores = mutableListOf<TcpCandidateScore>()
            for ((idx, candidate) in YOUTUBE_CANDIDATES.withIndex()) {
                currentCoroutineContext().ensureActive()
                report(1, phase1Title, "Кандидат ${idx + 1}/${YOUTUBE_CANDIDATES.size}: $candidate")
                val score = benchmarkTcpCandidate(
                    candidate = candidate,
                    sites = youtubeSites,
                    listenHost = listenHost,
                    probeHost = probeHost,
                    port = listenPort,
                    timeoutSec = tcpTimeoutSec,
                )
                ytScores += score
                completedSteps++
                report(1, phase1Title, "Кандидат ${idx + 1}/${YOUTUBE_CANDIDATES.size} → ${score.formatScore()}")
            }
            val ytWinner = ytScores.sorted().firstOrNull()
                ?: TcpCandidateScore(YOUTUBE_CANDIDATES.first(), 0, youtubeSites.size, 0, 0L, 0L)

            // Phase 2: Discord / Cloudflare / General TCP
            val phase2Title = "Фаза 2/3 · Discord и сайты"
            val generalScores = mutableListOf<TcpCandidateScore>()
            for ((idx, candidate) in GENERAL_CANDIDATES.withIndex()) {
                currentCoroutineContext().ensureActive()
                report(2, phase2Title, "Кандидат ${idx + 1}/${GENERAL_CANDIDATES.size}: $candidate")
                val score = benchmarkTcpCandidate(
                    candidate = candidate,
                    sites = generalSites,
                    listenHost = listenHost,
                    probeHost = probeHost,
                    port = listenPort,
                    timeoutSec = tcpTimeoutSec,
                )
                generalScores += score
                completedSteps++
                report(2, phase2Title, "Кандидат ${idx + 1}/${GENERAL_CANDIDATES.size} → ${score.formatScore()}")
            }
            val sortedGeneral = generalScores.sorted()
            val generalWinner = sortedGeneral.firstOrNull()
                ?: TcpCandidateScore(GENERAL_CANDIDATES.first(), 0, generalSites.size, 0, 0L, 0L)
            val generalFallback = sortedGeneral.firstOrNull { it.candidate != generalWinner.candidate }
                ?.candidate ?: DEFAULT_FALLBACK_TCP

            // Phase 3: QUIC & Discord Voice UDP via UdpCheckUtils
            val phase3Title = "Фаза 3/3 · QUIC и Discord Voice"
            var quicWinnerGroup = QUIC_DROP_GROUP
            var quicModeLabel = QUIC_DROP_LABEL

            for ((idx, entry) in QUIC_CANDIDATES.withIndex()) {
                currentCoroutineContext().ensureActive()
                val (label, groupCmd) = entry
                report(3, phase3Title, "QUIC ${idx + 1}/${QUIC_CANDIDATES.size}: $label")
                val quicOk = runWithEngine(groupCmd, listenHost, listenPort) {
                    UdpCheckUtils(probeHost, listenPort).probeQuic(
                        host = "www.google.com",
                        port = 443,
                        timeoutMs = udpTimeoutMs,
                    )
                } ?: false
                completedSteps++
                if (quicOk) {
                    quicWinnerGroup = groupCmd
                    quicModeLabel = label
                    completedSteps += (QUIC_CANDIDATES.size - 1 - idx)
                    report(3, phase3Title, "QUIC OK: $label")
                    break
                } else {
                    report(3, phase3Title, "QUIC недоступен ($label) → откат на TCP")
                }
            }

            currentCoroutineContext().ensureActive()
            report(3, phase3Title, "Проверка Discord Voice STUN UDP…")
            val stunOk = runWithEngine(DISCORD_UDP_GROUP, listenHost, listenPort) {
                UdpCheckUtils(probeHost, listenPort).probeStun(
                    host = "stun.l.google.com",
                    port = 19302,
                    timeoutMs = udpTimeoutMs,
                )
            } ?: false
            completedSteps++

            val composed = composeStrategy(
                youtubeTcp = ytWinner.candidate,
                generalTcp = generalWinner.candidate,
                generalFallbackTcp = generalFallback,
                quicGroup = quicWinnerGroup,
                discordUdpGroup = DISCORD_UDP_GROUP,
            )

            val latencies = listOf(ytWinner, generalWinner)
                .filter { it.okCount > 0 && it.avgLatencyMs in 1L until Long.MAX_VALUE }
                .map { it.avgLatencyMs }
            val avgLatency = if (latencies.isNotEmpty()) latencies.average().toLong() else 0L

            onProgress?.invoke(
                SynthProgress(
                    phase = TOTAL_PHASES,
                    totalPhases = TOTAL_PHASES,
                    phaseTitle = "Стратегия собрана",
                    detail = "QUIC: $quicModeLabel · STUN: ${if (stunOk) "OK" else "FAIL"}",
                    percent = 100,
                )
            )

            return SynthResult(
                command = composed,
                youtubeWinner = ytWinner.candidate,
                generalWinner = generalWinner.candidate,
                quicMode = quicModeLabel,
                stunOk = stunOk,
                youtubeScore = ytWinner.formatScore(),
                generalScore = generalWinner.formatScore(),
                avgLatencyMs = avgLatency,
            )
        } finally {
            stopActiveEngine()
            isRunning = false
        }
    }

    private suspend fun benchmarkTcpCandidate(
        candidate: String,
        sites: List<String>,
        listenHost: String,
        probeHost: String,
        port: Int,
        timeoutSec: Long,
    ): TcpCandidateScore {
        val probeCmd = "-Kt ${normalizeTcpGroup(candidate)}"
        val results = runWithEngine(probeCmd, listenHost, port) {
            SiteCheckUtils(probeHost, port).probeSitesDetailed(
                sites = sites,
                timeoutSec = timeoutSec,
                concurrentRequests = sites.size.coerceIn(1, 8),
                streamingThrottleCheck = true,
            )
        }.orEmpty()

        val okResults = results.filter { it.status == CheckStatus.OK }
        val throttledCount = results.count { it.status == CheckStatus.THROTTLED_16KB }
        val avgLatency = if (okResults.isNotEmpty()) {
            okResults.map { it.latencyMs }.average().toLong()
        } else {
            Long.MAX_VALUE
        }
        val avgThroughput = if (okResults.isNotEmpty()) {
            okResults.map { it.throughputKbps }.average().toLong()
        } else {
            0L
        }

        return TcpCandidateScore(
            candidate = candidate,
            okCount = okResults.size,
            totalCount = sites.size,
            throttledCount = throttledCount,
            avgLatencyMs = avgLatency,
            avgThroughputKbps = avgThroughput,
        )
    }

    private suspend fun <T> runWithEngine(
        command: String,
        listenHost: String,
        port: Int,
        probe: suspend () -> T,
    ): T? {
        stopActiveEngine()
        val configuration = testConfiguration(appContext, command, listenHost, port)
        return try {
            val engine = startEngine(configuration)
            try {
                supervisorScope {
                    val engineExit = async {
                        try {
                            engine.awaitExit()
                        } catch (_: Exception) {
                            // Engine exited early
                        }
                        null
                    }
                    val probeJob = async {
                        delay(ENGINE_STARTUP_DELAY_MS)
                        probe()
                    }
                    try {
                        select<T?> {
                            engineExit.onAwait { null }
                            probeJob.onAwait { it }
                        }
                    } finally {
                        engineExit.cancel()
                        probeJob.cancel()
                    }
                }
            } finally {
                stopActiveEngine()
            }
        } catch (e: CancellationException) {
            stopActiveEngine()
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Probe failed for command [$command]: ${e.message}")
            stopActiveEngine()
            null
        }
    }

    private suspend fun startEngine(configuration: io.github.romanvht.byedpi.data.Configuration): NativeEngine =
        engineMutex.withLock {
            val current = NativeEngine(appContext, Mode.Proxy, foreground = false)
            activeEngine = current
            current.start(configuration)
            current
        }

    private suspend fun stopActiveEngine() = withContext(NonCancellable) {
        engineMutex.withLock {
            val current = activeEngine ?: return@withLock
            var stopped = false
            for (attempt in 1..3) {
                try {
                    current.stop()
                    stopped = true
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "Stop engine attempt $attempt failed: ${e.message}")
                    if (attempt >= 2) {
                        try {
                            current.abort()
                        } catch (_: Exception) {
                        }
                    }
                    delay(250L)
                }
            }
            if (!stopped) {
                try {
                    current.abort()
                } catch (_: Exception) {
                }
            }
            activeEngine = null
        }
    }

    private fun normalizeProbeHost(host: String): String = when (host) {
        "0.0.0.0" -> "127.0.0.1"
        "::", "[::]" -> "::1"
        else -> host.removeSurrounding("[", "]")
    }
}
