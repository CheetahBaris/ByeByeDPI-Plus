package io.github.romanvht.byedpi.utility

/**
 * Классификация провала пробы сайта (порт из Source Lab ProbeOutcome.kt).
 *
 * Отдельный файл: используется и LabProber (логика вердикта), и
 * StrategyFamilies (очереди семейств под тип провала). Без android-зависимостей —
 * вся логика покрывается JVM-юнит-тестами.
 *
 * 400 = стратегия испортила запрос, 451 = провал, block-страницы ловятся по
 * маркерам. Прочие 4xx/5xx — НЕ провал: дошли до origin, DPI пропустил.
 */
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