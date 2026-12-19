package io.github.romanvht.byedpi.lab

/**
 * Вердикты прогона (шаг 7 автопилота, аналог Outcome/setverdict.go в b4).
 *
 * Ответ на вопрос «что вообще случилось с сетью», а не «какая стратегия
 * лучше»: FOUND / WORKS_WITHOUT_BYPASS / NOT_DPI_BLOCKED / BAD_LINK / NOT_FOUND.
 */
enum class Verdict {
    /** Победитель подтверждён 3/3 — можно применять. */
    FOUND,

    /** Всё открылось без обхода — блок тут не мешает. */
    WORKS_WITHOUT_BYPASS,

    /** Блок не DPI: DNS/транспорт блокируются — нужен DoH/VPN, а не фрагментация. */
    NOT_DPI_BLOCKED,

    /** Ссылки битые: сайт отдаёт ошибку без всякой стратегии. */
    BAD_LINK,

    /** Всё честно проиграло — на этой сети ничего не найдено. */
    NOT_FOUND
}

object LabVerdicts {

    /**
     * Вердикт прогона.
     *
     * @param baseline результат пустой стратегии (null — не измерялся)
     * @param confirmed победитель прошёл подтверждение 3/3
     * @param results все результаты стратегий раундов сессии
     */
    fun classify(
        baseline: StrategyResult?,
        confirmed: Boolean,
        results: List<StrategyResult>
    ): Verdict {
        // 1. Всё и так открывалось — обход не нужен.
        if (baseline != null && baseline.engineError == null &&
            baseline.total > 0 && baseline.score >= 1.0
        ) {
            return Verdict.WORKS_WITHOUT_BYPASS
        }
        // 2. Победитель подтверждён.
        if (confirmed) return Verdict.FOUND

        val sites = results.flatMap { it.perSite.keys }.toSet()
        if (sites.isEmpty()) return Verdict.NOT_FOUND

        // Сайты, которые не открыл никто.
        val blockedSites = sites.filter { site ->
            results.none { (it.perSite[site]?.ok ?: 0) > 0 }
        }
        // Что-то открывалось, но подтверждения нет — это шум, а не находка.
        if (blockedSites.isEmpty()) return Verdict.NOT_FOUND

        // 3. DNS не работает нигде и никогда → блокировка не DPI.
        val allDns = blockedSites.all { site ->
            results.all { it.perSite[site]?.failure == "DNS_FAIL" } &&
                (baseline == null || baseline.perSite[site]?.failure == "DNS_FAIL")
        }
        if (allDns) return Verdict.NOT_DPI_BLOCKED

        // 4. Одинаковая HTTP-ошибка на всех сайтах и у всех стратегий
        //    (включая baseline) → ссылки битые, dead-end из b4.
        val allHttp = blockedSites.all { site ->
            results.all { it.perSite[site]?.failure == "HTTP_ERROR" } &&
                (baseline == null || baseline.perSite[site]?.failure == "HTTP_ERROR")
        }
        if (allHttp) return Verdict.BAD_LINK

        return Verdict.NOT_FOUND
    }

    /**
     * Расшифровка диагностики заблокированного сайта (минимум из дизайна:
     * системный DNS vs DoH + прямое TCP-соединение).
     */
    fun diagnoseBlock(
        dnsResolves: Boolean,
        dohWorks: Boolean,
        tcpConnects: Boolean
    ): String = when {
        !dnsResolves && dohWorks ->
            "системный DNS блокируется, через DoH домен резолвится — DPI-фильтр по DNS"
        !dnsResolves && !dohWorks ->
            "DNS не отвечает даже через DoH — блокировка транспорта, фрагментация не поможет"
        dnsResolves && !tcpConnects ->
            "домен резолвится, но TCP не коннектится — блокируется транспорт"
        else ->
            "сайт доступен напрямую — блок только в прокси-слое (DPI режет TLS/SNI)"
    }

    /** Короткий текст вердикта для UI/отчёта. */
    fun text(v: Verdict): String = when (v) {
        Verdict.FOUND -> "НАЙДЕНО: стратегия воспроизводима — подтверждена 3/3 на сайтах, которые открыла"
        Verdict.WORKS_WITHOUT_BYPASS -> "ОБХОД НЕ НУЖЕН: всё открывается без стратегии"
        Verdict.NOT_DPI_BLOCKED -> "ЭТО НЕ DPI: блокируются DNS/транспорт — нужен DoH или VPN"
        Verdict.BAD_LINK -> "БИТЫЕ ССЫЛКИ: сайты не открываются без всякой стратегии"
        Verdict.NOT_FOUND -> "НИЧЕГО НЕ НАЙДЕНО: на этой сети обход не работает"
    }
}