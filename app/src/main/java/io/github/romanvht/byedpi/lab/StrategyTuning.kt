package io.github.romanvht.byedpi.lab

import kotlin.math.abs

/**
 * Фаза 2 «Tuning» автопилота (аналог src/discovery/optimize.go из b4).
 *
 * Работает только вокруг уже найденного победителя и сужает пространство:
 *  - fake_ttl: линейный sweep TTL (двоичный поиск нельзя — окно ограничено
 *    с двух сторон, как в b4); первый работающий TTL = победитель семейства;
 *  - split/disorder/tlsrec: двоичный поиск минимальной работающей позиции
 *    (успех → граница опускается вниз), как findOptimalPosition в b4;
 *  - остальные семейства: точечно не трогаем — их варианты уже в каталоге.
 *
 * Всё детерминировано: никакой LLM, один новый кандидат на двоичный шаг.
 * Порт 1:1 (источник).
 */
object StrategyTuning {

    /** Порядок sweep'а TTL: от рабочего диапазона ciadpi к краям. */
    val TTL_ORDER: List<Int> = listOf(3, 4, 5, 6, 7, 8, 9, 10, 12, 15)

    /** Диапазоны позиций: -d 1 запрещён (0/36 на мобильном), у -r позиции отрицательные. */
    private data class PosRange(
        val opt: String,
        val lo: Int,
        val hi: Int,
        val format: (Int) -> String
    )

    private val POSITIONS = mapOf(
        "-s" to PosRange("-s", 1, 8) { "$it+s" },
        "-d" to PosRange("-d", 2, 8) { "$it+s" },
        "-r" to PosRange("-r", 1, 10) { "-$it+se" }
    )

    /**
     * Кандидаты tuning'а вокруг победителя [best].
     *
     * @param run раунд с результатами: по ним восстанавливаем, какие позиции
     *        уже проверены (иначе двоичный поиск пошёл бы по кругу).
     * @param tried уже опробованные стратегии (нормализованные).
     */
    fun candidates(
        cfg: LabConfig,
        run: LabRun,
        best: String,
        tried: Set<String>,
        limit: Int = 2
    ): List<String> {
        if (best.isBlank() || limit <= 0) return emptyList()
        val argv = StrategyArgs.parse(best, cfg.sni).argv
        if (argv.isEmpty()) return emptyList()

        // fake_ttl → линейный sweep (приоритет: -f и -t одновременно).
        if ("-t" in argv && "-f" in argv) {
            return ttlCandidates(cfg, argv, tried, limit)
        }

        // Позиционные семейства → один шаг двоичного поиска.
        val (opt, range) = POSITIONS.entries.firstOrNull { it.key in argv } ?: return emptyList()
        val pos = positionOf(argv[argv.indexOf(opt) + 1]) ?: return emptyList()

        // Известные позиции из раунда: та же техника, открыла всё — «работает».
        val known = HashMap<Int, Boolean>()
        for (r in run.results) {
            if (r.engineError != null) continue
            val rargv = StrategyArgs.parse(r.strategy, cfg.sni).argv
            val idx = rargv.indexOf(opt)
            if (idx < 0 || idx + 1 >= rargv.size) continue
            val p = positionOf(rargv[idx + 1]) ?: continue
            known[p] = r.score >= 0.999 && r.total > 0
        }
        known[pos] = known[pos] ?: (bestScore(run, best) >= 0.999)

        val next = PositionTuner(range.lo, range.hi).next(known) ?: return emptyList()
        val newValue = range.format(next)
        return listOfNotNull(withOpt(cfg, argv, opt, newValue, tried))
    }

    /** Линейный sweep TTL: следующий ещё не проверенный TTL по порядку. */
    fun ttlCandidates(
        cfg: LabConfig,
        argv: List<String>,
        tried: Set<String>,
        limit: Int
    ): List<String> {
        val out = ArrayList<String>()
        for (t in TTL_ORDER) {
            if (out.size >= limit) break
            val cand = withOpt(cfg, argv, "-t", t.toString(), tried) ?: continue
            out.add(cand)
        }
        return out
    }

    private fun bestScore(run: LabRun, strategy: String): Double =
        run.results.firstOrNull { it.strategy == strategy }?.score ?: 0.0

    /** Подставляет новое значение опции в argv и валидирует через StrategyArgs. */
    private fun withOpt(
        cfg: LabConfig,
        argv: List<String>,
        opt: String,
        value: String,
        tried: Set<String>
    ): String? {
        val i = argv.indexOf(opt)
        if (i < 0 || i + 1 >= argv.size) return null
        val copy = argv.toMutableList()
        copy[i + 1] = value
        val p = StrategyArgs.parse(copy.joinToString(" "), cfg.sni)
        if (!p.ok || p.normalized.isBlank()) return null
        if (p.normalized in tried) return null
        return p.normalized
    }

    /** Позиция из значения ciadpi: "3+s" → 3, "-5+se" → 5 (модуль). */
    private fun positionOf(value: String): Int? {
        val m = Regex("""^(-?\d+)""").find(value) ?: return null
        return m.groupValues[1].toIntOrNull()?.let { abs(it) }
    }

    /**
     * Двоичный поиск минимальной работающей позиции (b4 findOptimalPosition):
     * позиция работает → граница [lo..pos]; не работает → [pos+1..hi].
     * Чистая функция: состояние приходит снаружи, повторных кандидатов не даёт.
     */
    class PositionTuner(private val lo: Int, private val hi: Int) {

        fun next(known: Map<Int, Boolean>): Int? {
            var low = lo
            var high = hi
            for ((pos, ok) in known) {
                if (pos < lo || pos > hi) continue
                if (ok) high = minOf(high, pos) else low = maxOf(low, pos + 1)
            }
            if (low > high) return null

            var mid = low + (high - low) / 2
            // Защита от повторного замера той же позиции.
            while (known.containsKey(mid)) {
                if (known[mid] == true) {
                    if (mid == low) return null // уже нашли минимум
                    high = mid - 1
                } else {
                    low = mid + 1
                }
                if (low > high) return null
                mid = low + (high - low) / 2
            }
            return mid
        }
    }
}