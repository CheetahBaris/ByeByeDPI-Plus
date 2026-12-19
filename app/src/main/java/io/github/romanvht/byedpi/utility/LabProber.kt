package io.github.romanvht.byedpi.utility

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.coroutineContext
import kotlin.math.round

/**
 * Богатый результат одной пробы сайта. 1:1 порт source data.SiteResult; fork's
 * data.SiteResult/data.TestResult НЕ переиспользуются (ruling 2 — LabProber
 * владеет своим типом результата). failure = ProbeFailureKind.name или "BAD_URL",
 * null если последняя попытка удалась.
 */
data class LabSiteResult(
    val site: String,
    val successCount: Int,
    val totalCount: Int,
    val responseTimeMs: Long? = null,
    /** Сколько байт скачано суммарно по успешным попыткам. */
    val bytes: Long = 0,
    /** Средняя скорость успешных попыток, КБ/с (цель tuning'а, как в b4). */
    val kbps: Double? = null,
    /** Тип последней неудачи (ProbeFailureKind.name), null если последняя попытка удалась. */
    val failure: String? = null
)

private fun List<Long>.median(): Long? {
    if (isEmpty()) return null
    val sorted = sorted()
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2
}

/**
 * Пробы сайтов через SOCKS-прокси движка. Порт source utility.SiteCheckUtils
 * (rich variant): класс переименован в LabProber, тип результата — LabSiteResult.
 * БЕЗ сетевого bind'а — пробы идут через дефолтную сеть телефона (Part G).
 * Вердикт по каждой попытке строится по правилам b4 (см. ProbeVerdict):
 * HTTP 400 = «стратегия испортила запрос», 451 = провал, block-страницы ловятся
 * по редиректам и первым 4KB тела, успех только при дочитанном </body></html>
 * либо достаточном (>=1KB) и неполном-но-полном (>=90% Content-Length) ответе.
 */
class LabProber(
    private val proxyIp: String,
    private val proxyPort: Int
) {

    suspend fun checkSitesAsync(
        sites: List<String>,
        requestsCount: Int,
        requestTimeout: Long,
        concurrentRequests: Int = 20,
        fullLog: Boolean,
        onSiteChecked: (suspend (LabSiteResult) -> Unit)? = null,
        /** Пауза без новых байт в потоке, мс (b4 probeStallTimeout = 2с). */
        stallMs: Long = DEFAULT_STALL_MS,
        /** Пауза между попытками на сайт, мс (b4 confirmPause = 2с). */
        attemptPauseMs: Long = 0
    ): List<LabSiteResult> {
        val semaphore = Semaphore(concurrentRequests)
        return withContext(Dispatchers.IO) {
            val sslSocketFactory = SSLContext.getInstance("TLS").apply {
                init(null, null, null)
            }.socketFactory

            sites.map { site ->
                async {
                    semaphore.withPermit {
                        val result = checkSiteAccess(
                            site, requestsCount, requestTimeout, stallMs, sslSocketFactory,
                            attemptPauseMs
                        )
                        coroutineContext.ensureActive()
                        if (fullLog) {
                            onSiteChecked?.invoke(result)
                        }
                        result
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun checkSiteAccess(
        site: String,
        requestsCount: Int,
        timeout: Long,
        stallMs: Long,
        sslSocketFactory: SSLSocketFactory,
        attemptPauseMs: Long = 0
    ): LabSiteResult = withContext(Dispatchers.IO) {
        var responseCount = 0
        val responseTimes = mutableListOf<Long>()
        var totalBytes = 0L
        val speeds = mutableListOf<Double>()
        var lastFailure: String? = null

        val formattedUrl = if (site.startsWith("http://") || site.startsWith("https://")) site
        else "https://$site"

        val url = try {
            URL(formattedUrl)
        } catch (_: Exception) {
            Log.e("LabProber", "Invalid URL: $formattedUrl")
            return@withContext LabSiteResult(site, 0, requestsCount, failure = "BAD_URL")
        }

        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(proxyIp, proxyPort))

        repeat(requestsCount) { attempt ->
            coroutineContext.ensureActive()
            // Пауза между попытками: свежий TCP-коннект и без DPI-кэша (b4 confirm).
            if (attempt > 0 && attemptPauseMs > 0) delay(attemptPauseMs)
            Log.i("LabProber", "Attempt ${attempt + 1}/$requestsCount for $site")

            when (val outcome = probeOnce(url, timeout, stallMs, proxy, sslSocketFactory)) {
                is ProbeOutcome.Success -> {
                    responseCount++
                    totalBytes += outcome.bytes
                    speeds.add(outcome.kbps)
                    responseTimes.add(outcome.ms)
                    lastFailure = null
                    Log.i(
                        "LabProber",
                        "OK $site: ${outcome.bytes} B, ${outcome.kbps} KB/s, ${outcome.ms} ms"
                    )
                }
                is ProbeOutcome.Failure -> {
                    lastFailure = outcome.kind.name
                    Log.w("LabProber", "FAIL $site: ${outcome.kind} — ${outcome.detail}")
                }
            }
        }

        LabSiteResult(
            site = site,
            successCount = responseCount,
            totalCount = requestsCount,
            responseTimeMs = responseTimes.median(),
            bytes = totalBytes,
            kbps = if (speeds.isEmpty()) null else round(speeds.average() * 10) / 10,
            failure = lastFailure
        )
    }

    /**
     * Одна проба. Редиректы крутим вручную (до [MAX_REDIRECTS]), чтобы поймать
     * редирект на block-страницу; тело читаем до [MAX_PROBE_BYTES], держим
     * первые 4KB (детект block-страницы) и хвост 64 байта (полнота).
     */
    private fun probeOnce(
        initialUrl: URL,
        timeout: Long,
        stallMs: Long,
        proxy: Proxy,
        sslSocketFactory: SSLSocketFactory
    ): ProbeOutcome {
        var current = initialUrl
        var gotResponse = false
        val start = System.nanoTime()

        repeat(MAX_REDIRECTS) {
            var connection: HttpURLConnection? = null
            try {
                connection = current.openConnection(proxy) as HttpURLConnection
                if (connection is HttpsURLConnection) {
                    connection.sslSocketFactory = sslSocketFactory
                }
                // До заголовков действует полный таймаут (DNS + connect + ответ).
                connection.connectTimeout = (timeout * 1000).toInt()
                connection.readTimeout = (timeout * 1000).toInt()
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("Connection", "close")

                val status = connection.responseCode
                gotResponse = true

                if (status in 300..399) {
                    val location = connection.getHeaderField("Location")
                    if (location.isNullOrBlank()) {
                        return ProbeOutcome.Failure(
                            ProbeFailureKind.HTTP_ERROR,
                            "редирект без Location (HTTP $status)"
                        )
                    }
                    val target = URL(current, location)
                    if (ProbeVerdict.isBlockRedirect(target.toString())) {
                        return ProbeOutcome.Failure(
                            ProbeFailureKind.BLOCK_PAGE,
                            "редирект на блокировку: $target"
                        )
                    }
                    current = target
                    return@repeat
                }

                // Тело: stall-таймер отдельно от общего (b4 probeStallTimeout).
                runCatching { connection.readTimeout = stallMs.toInt() }
                return readBody(connection, status, current.toString(), start)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return ProbeVerdict.mapException(e, gotResponse)
            } finally {
                connection?.disconnect()
            }
        }
        return ProbeOutcome.Failure(
            ProbeFailureKind.HTTP_ERROR,
            "слишком много редиректов (> $MAX_REDIRECTS)"
        )
    }

    /** Чтение тела: первые [ProbeVerdict.BLOCK_BODY_PREFIX_BYTES] + хвост 64 байта. */
    private fun readBody(
        connection: HttpURLConnection,
        status: Int,
        finalUrl: String,
        startNano: Long
    ): ProbeOutcome {
        val declared = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            connection.contentLengthLong
        } else {
            connection.contentLength.toLong()
        }

        val facts = ProbeFacts(
            status = status,
            declaredLength = declared,
            actualBytes = 0,
            bodyPrefix = ByteArray(0),
            tail = ByteArray(0),
            finalUrl = finalUrl,
            elapsedMs = (System.nanoTime() - startNano) / 1_000_000
        )

        val rawInput = if (status in 200..299) connection.inputStream else connection.errorStream
        val input = rawInput ?: return ProbeVerdict.classify(facts)

        val prefix = ByteArray(ProbeVerdict.BLOCK_BODY_PREFIX_BYTES)
        var prefixLen = 0
        val tail = ByteArray(64)
        var tailLen = 0
        var actual = 0L
        val buffer = ByteArray(8192)

        try {
            input.use { stream ->
                while (actual < MAX_PROBE_BYTES) {
                    val remaining = MAX_PROBE_BYTES - actual
                    val toRead = if (remaining > buffer.size) buffer.size else remaining.toInt()
                    val n = stream.read(buffer, 0, toRead)
                    if (n == -1) break

                    if (prefixLen < prefix.size) {
                        val take = minOf(n, prefix.size - prefixLen)
                        System.arraycopy(buffer, 0, prefix, prefixLen, take)
                        prefixLen += take
                    }
                    if (n >= tail.size) {
                        System.arraycopy(buffer, n - tail.size, tail, 0, tail.size)
                        tailLen = tail.size
                    } else {
                        val shift = minOf(tailLen, n)
                        System.arraycopy(tail, shift, tail, 0, tailLen - shift)
                        System.arraycopy(buffer, 0, tail, tailLen - shift, n)
                        tailLen += n
                    }
                    actual += n
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            // Обрыв/зависание в середине потока — это не успех, даже если
            // байты уже пришли: страницу не дочитали.
            Log.w("LabProber", "stream read error after $actual B: ${e.message}")
            return ProbeVerdict.mapException(e, gotResponse = true, partialBytes = actual)
        }

        return ProbeVerdict.classify(
            facts.copy(
                actualBytes = actual,
                bodyPrefix = prefix.copyOf(prefixLen),
                tail = tail.copyOf(tailLen),
                elapsedMs = (System.nanoTime() - startNano) / 1_000_000
            )
        )
    }

    companion object {
        private const val DEFAULT_STALL_MS = 2_000L

        /** Максимум байт тела на одну пробу (b4 maxRead = 100KB). */
        private const val MAX_PROBE_BYTES = 102_400L

        private const val MAX_REDIRECTS = 5
    }
}