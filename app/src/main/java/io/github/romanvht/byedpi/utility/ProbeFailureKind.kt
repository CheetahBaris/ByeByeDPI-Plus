package io.github.romanvht.byedpi.utility

import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.Charset
import javax.net.ssl.SSLException
import kotlin.math.round

/**
 * Вердикт одной пробы сайта. Порт логики success/fail из fetch.go b4
 * (DanielLavrushin/b4, src/discovery + src/netprobe/markers):
 * 400 = стратегия испортила запрос, 451 = провал, block-страницы (редиректы
 * и тело, включая тела ошибок) ловятся по маркерам. Прочие 4xx/5xx — НЕ провал:
 * дошли до origin, DPI пропустил (API/CDN-домены штатно отдают 403/404).
 * Дальше как в b4: хвост </body></html> = успех, <90% Content-Length =
 * truncated, <1024 байт = мало.
 *
 * Файл намеренно без android-зависимостей: вся логика покрывается
 * JVM-юнит-тестами (ProbeVerdictTest).
 */
sealed class ProbeOutcome {
    /** Страница реально открыта: сколько байт, скорость КБ/с, время мс. */
    data class Success(val bytes: Long, val kbps: Double, val ms: Long) : ProbeOutcome()

    /** Провал: классифицированный тип + деталь для логов и run-*.json. */
    data class Failure(val kind: ProbeFailureKind, val detail: String) : ProbeOutcome()
}

enum class ProbeFailureKind {
    DNS_FAIL,
    CONNECT_TIMEOUT,
    STALLED,

    /** RST сразу после соединения — классическая работа DPI (b4 FailureRSTImmediate). */
    RST_IMMED,
    TLS_ERROR,

    /** Block-страница: маркеры в теле или редирект на известный домен блокировки. */
    BLOCK_PAGE,
    HTTP_ERROR,

    /** HTTP 400: наша стратегия повредила поток — это НЕ успех. */
    CORRUPTED,
    TRUNCATED,
    TOO_SMALL,
    UNKNOWN
}

/** Факты одного успешного-на-первый-взгляд HTTP-обмена для [ProbeVerdict.classify]. */
data class ProbeFacts(
    val status: Int,
    /** Content-Length; -1 если неизвестен. */
    val declaredLength: Long,
    val actualBytes: Long,
    /** Первые 4KB тела — по ним ищем сигнатуры block-страниц. */
    val bodyPrefix: ByteArray,
    /** Последние 64 байта тела — ищем </body></html>. */
    val tail: ByteArray,
    /** Финальный URL после редиректов. */
    val finalUrl: String,
    val elapsedMs: Long
)

object ProbeVerdict {
    const val MIN_SUCCESS_BYTES = 1024L
    const val BLOCK_BODY_PREFIX_BYTES = 4096
    const val MIN_COMPLETE_RATIO_PERCENT = 90

    /** Тело страницы (b4 markers.json, body_markers). */
    val BODY_MARKERS = listOf(
        "заблокирован", "запрещён", "запрещен", "ограничен",
        "единый реестр", "роскомнадзор", "rkn.gov.ru", "nap.gov.ru",
        "eais.rkn.gov.ru", "warning.rt.ru", "решению суда"
    )

    /** Редиректы на страницы блокировки (b4 markers.json, redirect_markers). */
    val REDIRECT_MARKERS = listOf(
        "lawfilter", "warning.rt.ru", "blocked", "access-denied", "eais",
        "zapret-info", "rkn.gov.ru", "mvd.ru", "blocklist"
    )

    private val CP1251: Charset =
        runCatching { Charset.forName("windows-1251") }.getOrDefault(Charsets.ISO_8859_1)

    /** Редирект на известный домен/путь блокировки. */
    fun isBlockRedirect(location: String): Boolean {
        if (location.isBlank()) return false
        val lower = location.lowercase()
        return REDIRECT_MARKERS.any { lower.contains(it) }
    }

    /**
     * Сигнатура block-страницы в первых байтах тела. Проверяем и UTF-8,
     * и CP1251: страницы РKN/провайдеров встречаются в обеих кодировках.
     */
    fun detectBlockBody(bodyPrefix: ByteArray): Boolean {
        if (bodyPrefix.isEmpty()) return false
        val utf8 = String(bodyPrefix, Charsets.UTF_8).lowercase()
        val cp1251 = String(bodyPrefix, CP1251).lowercase()
        return BODY_MARKERS.any { utf8.contains(it) || cp1251.contains(it) }
    }

    /** Хвост страницы: </body> и </html> = контент дочитан до конца. */
    fun looksComplete(tail: ByteArray): Boolean {
        if (tail.isEmpty()) return false
        val lower = String(tail, Charsets.ISO_8859_1).lowercase()
        return lower.contains("</body>") && lower.contains("</html>")
    }

    /** Главный вердикт по фактам одного обмена. Порядок правил — как в b4 fetch.go. */
    fun classify(facts: ProbeFacts): ProbeOutcome {
        val status = facts.status

        // 400: сервер ответил, но запрос уже испорчен нашей стратегией.
        if (status == 400) {
            return ProbeOutcome.Failure(ProbeFailureKind.CORRUPTED, "HTTP 400: стратегия испортила запрос")
        }
        // 451: явная страница блокировки.
        if (status == 451) {
            return ProbeOutcome.Failure(ProbeFailureKind.BLOCK_PAGE, "HTTP 451")
        }

        // Маркеры блокировки ищем всегда, в том числе в телах ошибок.
        if (isBlockRedirect(facts.finalUrl)) {
            return ProbeOutcome.Failure(ProbeFailureKind.BLOCK_PAGE, "редирект на блокировку: ${facts.finalUrl}")
        }
        if (detectBlockBody(facts.bodyPrefix)) {
            return ProbeOutcome.Failure(ProbeFailureKind.BLOCK_PAGE, "block-страница в теле ответа")
        }

        // Дошли до origin, но ответ не 2xx — DPI запрос пропустил, а origin
        // ответил сам. Для API/CDN-доменов (ytimg, googleapis, googleusercontent,
        // ggpht и т.п.) 403/404 — их обычное состояние даже без DPI (прогон
        // 2026-12-17: потолок 4/64 из-за этого был артефактом метрики).
        // Провалом это считать нельзя: соединение и TLS прошли через прокси.
        if (status >= 400) {
            return success(facts)
        }

        if (looksComplete(facts.tail)) {
            return success(facts)
        }
        if (facts.declaredLength > 0 &&
            facts.actualBytes * 100 < facts.declaredLength * MIN_COMPLETE_RATIO_PERCENT
        ) {
            return ProbeOutcome.Failure(
                ProbeFailureKind.TRUNCATED,
                "truncated: ${facts.actualBytes}/${facts.declaredLength} байт"
            )
        }
        if (facts.actualBytes < MIN_SUCCESS_BYTES) {
            return ProbeOutcome.Failure(
                ProbeFailureKind.TOO_SMALL,
                "мало данных: ${facts.actualBytes} байт (< $MIN_SUCCESS_BYTES)"
            )
        }
        return success(facts)
    }

    private fun success(facts: ProbeFacts): ProbeOutcome.Success {
        val seconds = facts.elapsedMs.coerceAtLeast(1) / 1000.0
        val kbps = round(facts.actualBytes / 1024.0 / seconds * 10) / 10
        return ProbeOutcome.Success(facts.actualBytes, kbps, facts.elapsedMs)
    }

    /**
     * Маппинг сетевого исключения в тип провала.
     * [gotResponse] — успели ли получить HTTP-ответ (для разделения
     * CONNECT_TIMEOUT и STALLED); [partialBytes] — сколько байт уже читали.
     */
    fun mapException(
        e: Throwable,
        gotResponse: Boolean,
        partialBytes: Long = 0
    ): ProbeOutcome.Failure {
        val msg = e.message ?: e.javaClass.simpleName
        return when {
            e is UnknownHostException ->
                ProbeOutcome.Failure(ProbeFailureKind.DNS_FAIL, "DNS: $msg")
            e is SSLException ->
                ProbeOutcome.Failure(ProbeFailureKind.TLS_ERROR, msg)
            e is SocketException && (msg.contains("reset", true) || msg.contains("abort", true)) ->
                ProbeOutcome.Failure(ProbeFailureKind.RST_IMMED, "reset: $msg")
            e is SocketTimeoutException ->
                if (gotResponse && partialBytes > 0) {
                    ProbeOutcome.Failure(ProbeFailureKind.STALLED, "зависло после $partialBytes байт")
                } else {
                    ProbeOutcome.Failure(ProbeFailureKind.CONNECT_TIMEOUT, "таймаут соединения: $msg")
                }
            else ->
                ProbeOutcome.Failure(ProbeFailureKind.UNKNOWN, msg)
        }
    }
}