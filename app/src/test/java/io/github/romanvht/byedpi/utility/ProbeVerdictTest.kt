package io.github.romanvht.byedpi.utility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/**
 * Регресс-тесты проб (шаг 1 автопилота): ложный «успех» на заглушке ТСПУ
 * был главной дырой старых результатов — здесь он запрещён. Логика — чистая
 * (ProbeVerdict), поэтому гоняется на JVM без Android. 1:1 порт из source.
 */
class ProbeVerdictTest {

    private fun bytes(s: String): ByteArray = s.toByteArray(Charsets.UTF_8)

    private fun facts(
        status: Int = 200,
        declared: Long = -1,
        body: String = "",
        finalUrl: String = "https://example.com/",
        ms: Long = 1000
    ): ProbeFacts {
        val b = bytes(body)
        return ProbeFacts(
            status = status,
            declaredLength = declared,
            actualBytes = b.size.toLong(),
            bodyPrefix = b.copyOf(minOf(b.size, ProbeVerdict.BLOCK_BODY_PREFIX_BYTES)),
            tail = b.copyOfRange(maxOf(0, b.size - 64), b.size),
            finalUrl = finalUrl,
            elapsedMs = ms
        )
    }

    // ------------------------------------------------- заглушки блокировок

    /** Главный регресс: HTTP 403-заглушка ТСПУ НЕ может быть успехом. */
    @Test
    fun `403 stub is not success`() {
        val out = ProbeVerdict.classify(
            facts(status = 403, body = "<html><body>Доступ ограничен</body></html>")
        )
        assertTrue(out is ProbeOutcome.Failure)
    }

    @Test
    fun `block page signature in body fails even with 200`() {
        val out = ProbeVerdict.classify(
            facts(status = 200, body = "<html>Сайт заблокирован Роскомнадзором. " + "x".repeat(2000) + "</html>")
        )
        assertTrue(out is ProbeOutcome.Failure)
        assertEquals(ProbeFailureKind.BLOCK_PAGE, (out as ProbeOutcome.Failure).kind)
    }

    @Test
    fun `cp1251 encoded block page is detected`() {
        val cp1251 = java.nio.charset.Charset.forName("windows-1251")
        val body = ("<html>Доступ к сайту заблокирован в соответствии с законодательством РФ</html>").toByteArray(cp1251)
        val out = ProbeVerdict.classify(
            ProbeFacts(
                status = 200,
                declaredLength = -1,
                actualBytes = body.size.toLong(),
                bodyPrefix = body.copyOf(minOf(body.size, ProbeVerdict.BLOCK_BODY_PREFIX_BYTES)),
                tail = body.copyOfRange(maxOf(0, body.size - 64), body.size),
                finalUrl = "https://example.com/",
                elapsedMs = 500
            )
        )
        assertTrue(out is ProbeOutcome.Failure)
        assertEquals(ProbeFailureKind.BLOCK_PAGE, (out as ProbeOutcome.Failure).kind)
    }

    @Test
    fun `redirect to block domain is block page`() {
        assertTrue(ProbeVerdict.isBlockRedirect("https://rkn.gov.ru/blocked/"))
        assertTrue(ProbeVerdict.isBlockRedirect("https://isp.example/lawfilter?page=1"))
        assertTrue(ProbeVerdict.isBlockRedirect("https://eais.rkn.gov.ru/warning"))
        assertFalse(ProbeVerdict.isBlockRedirect("https://example.com/"))
        assertFalse(ProbeVerdict.isBlockRedirect(""))

        val out = ProbeVerdict.classify(
            facts(status = 200, body = "y".repeat(5000), finalUrl = "https://blocklist.example/")
        )
        assertEquals(ProbeFailureKind.BLOCK_PAGE, (out as ProbeOutcome.Failure).kind)
    }

    // ------------------------------------------------- коды ответа

    @Test
    fun `http 400 means strategy corrupted the request`() {
        val out = ProbeVerdict.classify(facts(status = 400, body = "z".repeat(5000)))
        assertEquals(ProbeFailureKind.CORRUPTED, (out as ProbeOutcome.Failure).kind)
    }

    @Test
    fun `http 451 is block page`() {
        val out = ProbeVerdict.classify(facts(status = 451, body = "z".repeat(5000)))
        assertEquals(ProbeFailureKind.BLOCK_PAGE, (out as ProbeOutcome.Failure).kind)
    }

    /**
     * P0-фикс метрики (прогон 2026-12-17): дошли до origin, но ответ не 2xx —
     * это НЕ провал. API/CDN-домены штатно отдают 403/404 даже без DPI.
     */
    @Test
    fun `4xx 5xx after reaching origin is success`() {
        assertTrue(ProbeVerdict.classify(facts(status = 502, body = "z".repeat(5000))) is ProbeOutcome.Success)
        assertTrue(ProbeVerdict.classify(facts(status = 404, body = "z".repeat(5000))) is ProbeOutcome.Success)
        assertTrue(ProbeVerdict.classify(facts(status = 403, body = "<html><body>Forbidden</body></html>")) is ProbeOutcome.Success)
    }

    /** ...но 4xx с пустым телом (типичный ответ CDN) — всё равно успех. */
    @Test
    fun `4xx with empty body is success`() {
        val out = ProbeVerdict.classify(facts(status = 404))
        assertTrue(out is ProbeOutcome.Success)
        assertEquals(0L, (out as ProbeOutcome.Success).bytes)
    }

    /** Блок-страница остаётся провалом при любом коде ответа. */
    @Test
    fun `block page in error body still fails`() {
        assertEquals(
            ProbeFailureKind.BLOCK_PAGE,
            (ProbeVerdict.classify(facts(status = 403, body = "<html><body>Доступ ограничен</body></html>")) as ProbeOutcome.Failure).kind
        )
    }

    // ------------------------------------------------- полнота ответа

    @Test
    fun `complete html tail is success`() {
        val body = "a".repeat(3000) + "</body></html>"
        val out = ProbeVerdict.classify(facts(status = 200, body = body))
        assertTrue(out.toString(), out is ProbeOutcome.Success)
        val s = out as ProbeOutcome.Success
        assertEquals(body.length.toLong(), s.bytes)
        assertTrue(s.kbps > 0.0)
        assertEquals(1000L, s.ms)
    }

    @Test
    fun `truncated response fails`() {
        val out = ProbeVerdict.classify(
            facts(status = 200, declared = 100_000, body = "a".repeat(50_000))
        )
        assertEquals(ProbeFailureKind.TRUNCATED, (out as ProbeOutcome.Failure).kind)
    }

    @Test
    fun `90 percent of content length passes truncation check`() {
        val body = "a".repeat(9500)
        val out = ProbeVerdict.classify(
            facts(status = 200, declared = 10_000, body = body)
        )
        assertTrue(out is ProbeOutcome.Success)
    }

    @Test
    fun `tiny body without tail is too small`() {
        val out = ProbeVerdict.classify(facts(status = 200, body = "hello".repeat(100)))
        // 500 байт < 1024 → Too Small, а не «успех».
        assertEquals(ProbeFailureKind.TOO_SMALL, (out as ProbeOutcome.Failure).kind)
    }

    @Test
    fun `tiny body with complete tail is success`() {
        val out = ProbeVerdict.classify(facts(status = 200, body = "<html>ok</body></html>"))
        assertTrue(out is ProbeOutcome.Success)
    }

    // ------------------------------------------------- исключения сети

    @Test
    fun `exception mapping`() {
        assertEquals(
            ProbeFailureKind.DNS_FAIL,
            (ProbeVerdict.mapException(UnknownHostException("nxdomain"), false) as ProbeOutcome.Failure).kind
        )
        assertEquals(
            ProbeFailureKind.CONNECT_TIMEOUT,
            (ProbeVerdict.mapException(SocketTimeoutException("connect timed out"), false) as ProbeOutcome.Failure).kind
        )
        assertEquals(
            ProbeFailureKind.STALLED,
            (
                ProbeVerdict.mapException(
                    SocketTimeoutException("Read timed out"), gotResponse = true, partialBytes = 4096
                ) as ProbeOutcome.Failure
            ).kind
        )
        assertEquals(
            ProbeFailureKind.RST_IMMED,
            (ProbeVerdict.mapException(SocketException("Connection reset by peer"), false) as ProbeOutcome.Failure).kind
        )
        assertEquals(
            ProbeFailureKind.TLS_ERROR,
            (ProbeVerdict.mapException(SSLHandshakeException("handshake failed"), true) as ProbeOutcome.Failure).kind
        )
    }
}