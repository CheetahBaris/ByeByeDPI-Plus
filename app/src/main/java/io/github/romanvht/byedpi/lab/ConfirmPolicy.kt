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
 * Меньше 3/3 на любом сайте основного прогона — demote: стратегия помечается
 * «not reproducible», вместо неё берётся следующий кандидат по score.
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
     * Стратегия подтверждена, если каждый сайт с `ok > 0` в результатах
     * основного прогона [main] при подтверждении прошёл все [RETRIES] попыток.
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
        return mainOk.all { site ->
            val st = confirm.perSite[site]
            st != null && st.total >= RETRIES && st.ok >= RETRIES
        }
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