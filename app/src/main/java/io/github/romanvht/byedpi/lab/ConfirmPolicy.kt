package io.github.romanvht.byedpi.lab

/**
 * Фаза 4 «Подтверждение» автопилота (аналог src/discovery/confirm.go из b4).
 *
 * Победитель считается найденным, если ВСЕ сайты, которые открылись в основном
 * прогоне, при подтверждении открылись 3 раза подряд (пауза 2 с между
 * попытками — чтобы DPI не кэшировал один и тот же ответ). Сайты, которые не
 * открылись в основном прогоне, не требуют подтверждения: на сетях с жёсткими
 * блокировками (googlevideo.com, doubleclick.net и т.п.) правило «каждый сайт
 * 3/3» недостижимо, и заведомо рабочая стратегия demote'лась как «шум» —
 * ровно это случилось в прогоне 2026-12-17 (стабильные 12/26, вердикт
 * «НИЧЕГО НЕ НАЙДЕНО», хотя youtube.com/youtu.be/yt.be открывались 3/3).
 *
 * Demote (F4, решение пользователя 2026-12-20): кандидат отклоняется, если
 * сайт основного прогона «исчез» при подтверждении (0/N или отсутствует в
 * ответе), либо если общая воспроизводимость по сайтам основного прогона
 * ниже [MIN_CONFIRM_SCORE] (60%). Дребезг 0<ok<RETRIES кандидата не валяет —
 * такие сайты помечаются [unstableSites] для отчёта («с дребезгом»).
 * До [MAX_DEMOTES] demote, потом — честный «ничего не найдено».
 */
object ConfirmPolicy {

    /** Успешных попыток подряд на сайт для подтверждения (b4 confirmNeeded). */
    const val RETRIES = 3

    /** Пауза между подтверждающими попытками, мс (b4 confirmPause = 2с). */
    const val PAUSE_MS = 2_000L

    /** Сколько кандидатов может быть demoted за один прогон. */
    const val MAX_DEMOTES = 3

    /**
     * Минимальная общая воспроизводимость подтверждения (sum ok / sum total
     * по сайтам основного прогона). На шумном LTE 1–2 сайта дают 2/3 —
     * это не «не воспроизводимо»; кандидат выживает, если ≥ 60% (F4).
     */
    const val MIN_CONFIRM_SCORE = 0.60

    /**
     * Стратегия подтверждена, если при подтверждении:
     *  - каждый сайт с `ok > 0` в [main] присутствует в [confirm] и не
     *    «исчез» (ok > 0) — исчезнувший сайт значит, что DPI пропускает
     *    трафик рандомно, а не по стратегии;
     *  - общая воспроизводимость sum(ok)/sum(total) по сайтам [main] ≥
     *    [MIN_CONFIRM_SCORE] (F4: дребезг 2/3 на шумном LTE больше не
     *    валяет кандидата с 94–99% воспроизводимости).
     *
     * Если [main] нет (null) — старое строгое правило: 3/3 на всех сайтах
     * результата [confirm]. Если в [main] не открылся ни один сайт —
     * подтверждение невозможно (false).
     */
    fun confirmed(main: StrategyResult?, confirm: StrategyResult): Boolean {
        if (confirm.engineError != null || confirm.perSite.isEmpty()) return false
        if (main == null) {
            // Нет данных основного прогона — старое строгое правило.
            return confirm.perSite.values.all { it.total >= RETRIES && it.ok >= RETRIES }
        }
        val mainOk = main.perSite.filterValues { it.ok > 0 }.keys
        // В основном прогоне не открылся ни один сайт — подтверждать нечего.
        if (mainOk.isEmpty()) return false
        var ok = 0
        var total = 0
        for (site in mainOk) {
            val st = confirm.perSite[site] ?: return false // сайт исчез
            if (st.ok == 0) return false // сайт исчез (0/N)
            ok += st.ok
            total += st.total
        }
        return total > 0 && ok.toDouble() / total >= MIN_CONFIRM_SCORE
    }

    /**
     * Сайты с дребезгом при подтверждении: 0<ok<RETRIES (F4, для отчёта —
     * «подтверждено (с дребезгом)»). Объём — сайтам основного прогона
     * (ok>0 в [main]); если [main] нет — всем сайтам [confirm].
     */
    fun unstableSites(main: StrategyResult?, confirm: StrategyResult): List<String> {
        if (confirm.engineError != null) return emptyList()
        val scope = main
            ?.perSite
            ?.filterValues { it.ok > 0 }
            ?.keys
            ?: confirm.perSite.keys
        return scope.filter { site ->
            val st = confirm.perSite[site]
            st != null && st.ok in 1 until RETRIES
        }.toList()
    }

    /**
     * Следующий кандидат после demote: лучший по score среди результатов
     * сессии, не demoted и без ошибок движка. При равенстве — первый
     * встреченный (детерминизм).
     */
    fun nextCandidate(
        results: List<StrategyResult>,
        demoted: Set<String>
    ): String? = results
        .filter {
            it.engineError == null && it.total > 0 &&
                it.strategy.isNotBlank() && it.score > 0 &&
                it.strategy !in demoted
        }
        .maxByOrNull { it.score }
        ?.strategy
}