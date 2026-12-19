package io.github.romanvht.byedpi.lab

/**
 * Память победителей (шаг 6 автопилота, аналог src/discovery/cache.go из b4).
 *
 * Отличия от b4, адаптированные к нашему пайплайну:
 *  - сходство = семейство + существенный параметр (pos/ttl/msize/…);
 *    «-s 1+s» и «-s 2+s» — разные записи, «-s 1+s» из разных прогонов — одна;
 *  - победа сразу сбрасывает страйки (у b4 это два вызова, MarkPassed + AddEntry);
 *  - страйк начисляется, только если кандидат провалил сайт, который
 *    другой кандидат в этом же прогоне открыл, и этот сайт не открылся
 *    на baseline (иначе страйк — это проблема сайта, а не стратегии);
 *  - 3 страйка подряд → запись удалена.
 */
data class Winner(
    val key: String = "",
    val family: String = "",
    val strategy: String = "",
    val successCount: Int = 0,
    val failedRuns: Int = 0,
    val lastSuccess: Long = 0L,
    val originDomain: String = "",
    val speedKbps: Double = 0.0
)

/** Итог обучения кэша по одному прогону — для логов и тестов. */
data class LearnOutcome(
    val added: Int = 0,
    val strikes: Int = 0,
    val removed: Int = 0
)

class WinnersCache(initial: List<Winner> = emptyList()) {

    private val entries: MutableList<Winner> = initial.toMutableList()

    /** Победители, годные к прогону: не проверены, отсортированы как в b4. */
    fun candidates(tried: Set<String>, limit: Int): List<Winner> =
        entries
            .filter { it.strategy.isNotBlank() && it.strategy !in tried && it.failedRuns < MAX_FAILED_RUNS }
            .sortedWith(
                compareBy<Winner> { it.failedRuns }
                    .thenByDescending { it.successCount }
                    .thenByDescending { it.speedKbps }
                    .thenByDescending { it.lastSuccess }
            )
            .take(limit)

    /**
     * Обучение по прогону: победы → в кэш, провалы на «чужих» сайтах → страйки.
     *
     * @param results результаты раунда (без baseline)
     * @param blockedSites сайты, которые не открылись на baseline
     */
    fun learnRun(
        results: List<StrategyResult>,
        blockedSites: Set<String>,
        now: Long = System.currentTimeMillis()
    ): LearnOutcome {
        var added = 0
        var strikes = 0
        var removed = 0

        // Кто открыл какой заблокированный сайт в этом прогоне.
        val openedBy = HashMap<String, MutableSet<String>>()
        for (r in results) {
            if (r.engineError != null || r.strategy.isBlank()) continue
            for ((site, stat) in r.perSite) {
                if (site in blockedSites && stat.ok > 0) {
                    openedBy.getOrPut(site) { HashSet() }.add(r.strategy)
                }
            }
        }

        for (r in results) {
            if (r.engineError != null || r.strategy.isBlank() || r.total == 0) continue
            val family = StrategyFamilies.familyOf(r.strategy) ?: continue

            // Победа: открыл всё, включая хотя бы один заблокированный сайт.
            val wonBlocked = r.perSite.any { (site, stat) ->
                site in blockedSites && stat.ok >= stat.total
            }
            if (r.ok == r.total && wonBlocked) {
                if (recordSuccess(r.strategy, family.id, r, now)) added++
                continue
            }

            // Провал на заблокированном сайте, который кто-то другой открыл → страйк.
            var anyStrike = false
            for ((site, stat) in r.perSite) {
                if (site !in blockedSites || stat.ok > 0) continue
                val others = openedBy[site] ?: continue
                if (others.any { it != r.strategy }) anyStrike = true
            }
            if (anyStrike) {
                strikes++
                if (markFailed(r.strategy)) removed++
            }
        }

        evictOverflow()
        return LearnOutcome(added, strikes, removed)
    }

    /** Победа: существующая запись по сходству обновляется, иначе новая. */
    fun recordSuccess(
        strategy: String,
        family: String,
        result: StrategyResult,
        now: Long = System.currentTimeMillis()
    ): Boolean {
        val key = StrategyFamilies.keyOf(strategy) ?: return false
        val speed = result.perSite.values.mapNotNull { it.kbps }.average()
            .takeIf { !it.isNaN() } ?: 0.0
        val domain = result.perSite.keys.firstOrNull() ?: ""

        val i = indexOfKey(key)
        if (i >= 0) {
            entries[i] = entries[i].copy(
                successCount = entries[i].successCount + 1,
                failedRuns = 0, // победа сбрасывает страйки
                lastSuccess = now,
                speedKbps = maxOf(entries[i].speedKbps, speed),
                originDomain = domain
            )
            return true
        }
        entries.add(
            Winner(
                key = key,
                family = family,
                strategy = strategy,
                successCount = 1,
                lastSuccess = now,
                originDomain = domain,
                speedKbps = speed
            )
        )
        evictOverflow() // как AddEntry в b4: вытеснение сразу при переполнении
        return true
    }

    /** Страйк: true, если запись достигла [MAX_FAILED_RUNS] и удалена. */
    fun markFailed(strategy: String): Boolean {
        val key = StrategyFamilies.keyOf(strategy) ?: return false
        val i = indexOfKey(key)
        if (i < 0) return false
        val e = entries[i]
        if (e.failedRuns + 1 < MAX_FAILED_RUNS) {
            entries[i] = e.copy(failedRuns = e.failedRuns + 1)
            return false
        }
        entries.removeAt(i)
        return true
    }

    private fun indexOfKey(key: String): Int =
        entries.indexOfFirst { it.key == key }

    /** Вытеснение наименее успешной записи, как evictLeastSuccessful в b4. */
    private fun evictOverflow() {
        while (entries.size > MAX_ENTRIES) {
            var worst = 0
            for (i in 1 until entries.size) {
                val a = entries[i]
                val b = entries[worst]
                if (a.failedRuns > b.failedRuns ||
                    (a.failedRuns == b.failedRuns &&
                        (a.successCount < b.successCount ||
                            (a.successCount == b.successCount && a.lastSuccess < b.lastSuccess)))
                ) worst = i
            }
            entries.removeAt(worst)
        }
    }

    fun entriesView(): List<Winner> = entries.toList()

    companion object {
        /** Кап кэша (b4 maxCacheEntries). */
        const val MAX_ENTRIES = 50

        /** Страйков до удаления (b4 maxFailedRuns). */
        const val MAX_FAILED_RUNS = 3
    }
}