package io.github.romanvht.byedpi.lab

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.card.MaterialCardView
import io.github.romanvht.byedpi.R

/**
 * «Умный» журнал подбора: не простыня текста, а карточки по этапам прогона.
 *
 * Каждая карточка = один этап (Конфигурация, Раунд N, LLM-анализ,
 * Подтверждение, Итог). В свёрнутом виде видны только essentials:
 * статусная точка (цвет = статус), название и сводка — лучший результат
 * (A4.1: «лучшая: N/M · % · стратегия»; у Baseline — свой процент) и
 * счётчик ошибок. Строки результатов с ADVICE получают чипы счётчиков
 * (A4.3; torst/redirect подсвечиваются при высоких значениях). Развёрнутая карточка показывает детализацию
 * строками с цветовой подсветкой (ошибки — красным, успех — зелёным,
 * предупреждения — янтарным).
 *
 * Питается теми же строками, что и технический лог ([LabActivity.appendLog]),
 * поэтому не требует изменений в [LabRunner]: классификация по формату строк.
 */
class LabJournal(
    private val context: Context,
    private val container: LinearLayout
) {

    private enum class Status { INFO, RUNNING, SUCCESS, WARN, ERROR }

    private data class Card(
        val title: String,
        val view: MaterialCardView,
        val dot: View,
        val summary: TextView,
        val chevron: TextView,
        val body: LinearLayout,
        var status: Status = Status.INFO,
        var expanded: Boolean,
        var errors: Int = 0,
        var bestPct: Double = -1.0,
        var bestOk: Int = 0,
        var bestTotal: Int = 0,
        var bestStrategy: String = ""
    )

    private var current: Card? = null

    private val errorColor = 0xFFEF5350.toInt()
    private val warnColor = 0xFFFFB74D.toInt()
    private val successColor = 0xFF66BB6A.toInt()
    private val infoColor = resolveAttr(android.R.attr.colorPrimary)
    private val neutralColor = resolveAttr(android.R.attr.textColorSecondary)
    private val bodyTextColor = resolveAttr(android.R.attr.textColorPrimary)
    /** F5: тонированный фон обычных ADVICE-чипов. */
    private val surfaceColor = resolveAttr(
        com.google.android.material.R.attr.colorSurface
    )

    /**
     * Тема отдаёт textColor* не literal-цветом, а ссылкой на ColorStateList:
     * в этом случае TypedValue.data содержит ID ресурса, а не цвет (и текст
     * рендерится «мусорным» цветом). Поэтому ресурс грузим через ContextCompat —
     * он корректно разбирает ColorStateList и учитывает values-night.
     */
    private fun resolveAttr(attr: Int): Int {
        val tv = TypedValue()
        if (!context.theme.resolveAttribute(attr, tv, true)) return 0x757575
        if (tv.resourceId != 0) {
            return runCatching { ContextCompat.getColor(context, tv.resourceId) }
                .getOrDefault(tv.data)
        }
        return tv.data
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()

    // ------------------------------------------------------------- построение

    fun clear() {
        container.removeAllViews()
        current = null
    }

    fun addLine(line: String) {
        when {
            line.startsWith("════") && line.contains("Конфигурация") ->
                openCard("Конфигурация запуска", expanded = false)

            line.startsWith("── Раунд") -> {
                val n = Regex("""Раунд\s+(\d+)""").find(line)?.groupValues?.get(1) ?: "?"
                openCard("Раунд $n", expanded = true).status = Status.RUNNING
            }

            line.startsWith("────") -> {
                // Промпты/ответы LLM, резюме — подробные блоки, свёрнуты.
                val title = when {
                    line.contains("резюме") -> "LLM: резюме прогона"
                    line.contains("user prompt") -> "LLM: запрос раунда"
                    line.contains("system prompt") -> "LLM: системный промпт"
                    line.contains("ответ") -> "LLM: ответ модели"
                    else -> "LLM: детали"
                }
                openCard(title, expanded = false)
            }

            line.startsWith("baseline:") -> {
                if (current?.title != "Baseline") openCard("Baseline (без обхода)", expanded = false)
            }

            line.startsWith("Подтверждено:") -> {
                openCard("Подтверждение 3/3", expanded = true).status = Status.SUCCESS
            }

            line.startsWith("Не воспроизводимо") -> {
                if (current?.title != "Подтверждение 3/3") {
                    openCard("Подтверждение 3/3", expanded = true)
                }
                current?.status = Status.WARN
            }

            line.startsWith("Вердикт:") || line.startsWith("Готово (") ||
                line.startsWith("ИТОГ:") || line.startsWith("Причина остановки") ||
                line.startsWith("Ни одна стратегия не подтверждена") ||
                line.startsWith("Топ стратегий") -> {
                if (current?.title != "Итог прогона") openCard("Итог прогона", expanded = true)
            }

            line.startsWith("Не обходятся на этой сети") -> {
                // Остаётся в текущей карточке, но подсвечивается как предупреждение.
            }

            else -> Unit
        }
        appendBody(line)
    }

    private fun openCard(title: String, expanded: Boolean): Card {
        // Предыдущую карточку сворачиваем: развёрнутым остаётся только новая.
        current?.let { if (it.expanded) collapse(it) }
        val card = buildCard(title, expanded)
        container.addView(card.view)
        current = card
        // Появление: плавный выезд снизу.
        card.view.alpha = 0f
        card.view.translationY = dp(10).toFloat()
        card.view.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(200)
            .setInterpolator(DecelerateInterpolator())
            .start()
        return card
    }

    private fun buildCard(title: String, expanded: Boolean): Card {
        val card = MaterialCardView(context).apply {
            cardElevation = 0f
            radius = dp(12).toFloat()
            // В material 1.13.0 strokeWidth — целые пиксели.
            setStrokeWidth(dp(1))
            // Цвета из ресурсов: values-night переключает палитру под тёмную тему.
            strokeColor = ContextCompat.getColor(context, R.color.lab_card_stroke)
            setCardBackgroundColor(ContextCompat.getColor(context, R.color.lab_journal_bg))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = dp(8)
            layoutParams = lp
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Шапка: точка статуса + заголовок + сводка + шеврон.
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(12), dp(12))
            isClickable = true
        }
        val dot = View(context).apply {
            val size = dp(10)
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginEnd = dp(10)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(infoColor)
            }
        }
        val titleView = TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(bodyTextColor)
        }
        val summary = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(neutralColor)
            gravity = Gravity.END
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginEnd = dp(6) }
        }
        val chevron = TextView(context).apply {
            text = "▾"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(neutralColor)
        }
        header.addView(dot)
        header.addView(titleView)
        header.addView(summary)
        header.addView(chevron)

        // Тело: строки деталей.
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(14), dp(4))
            visibility = if (expanded) View.VISIBLE else View.GONE
        }

        box.addView(header)
        box.addView(body)
        card.addView(box)

        val obj = Card(
            title = title,
            view = card,
            dot = dot,
            summary = summary,
            chevron = chevron,
            body = body,
            expanded = expanded
        )
        header.setOnClickListener { toggle(obj) }
        applyStatus(obj)
        updateSummary(obj)
        if (expanded) chevron.text = "▴"
        return obj
    }

    private fun toggle(card: Card) {
        if (card.expanded) collapse(card) else expand(card)
    }

    private fun expand(card: Card) {
        card.expanded = true
        card.chevron.text = "▴"
        card.body.measure(
            View.MeasureSpec.makeMeasureSpec(container.width.coerceAtLeast(1), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.UNSPECIFIED
        )
        val target = card.body.measuredHeight.coerceAtLeast(1)
        card.body.visibility = View.VISIBLE
        ValueAnimator.ofFloat(0f, target.toFloat()).apply {
            duration = 180
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val lp = card.body.layoutParams
                lp.height = (it.animatedValue as Float).toInt()
                card.body.layoutParams = lp
            }
            start()
        }.also { card.view.postDelayed({
            val lp = card.body.layoutParams
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
            card.body.layoutParams = lp
        }, 200) }
    }

    private fun collapse(card: Card) {
        card.expanded = false
        card.chevron.text = "▾"
        val from = card.body.height
        ValueAnimator.ofFloat(from.toFloat(), 0f).apply {
            duration = 150
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val lp = card.body.layoutParams
                lp.height = (it.animatedValue as Float).toInt()
                card.body.layoutParams = lp
            }
            start()
        }.also { card.view.postDelayed({
            card.body.visibility = View.GONE
        }, 170) }
    }

    // ------------------------------------------------------------ содержимое

    private fun appendBody(line: String) {
        val card = current ?: openCard("Подбор", expanded = true)
        // A8: цитата модели (карточка «LLM: …») — её текст не системные ошибки:
        // в резюме модели легитимно встречаются «проваливаются/ошибка/таймаут».
        // Не считаем их ошибками и не красим красным — иначе карточка выглядит
        // провалившейся, хотя модель ответила нормально.
        val isQuote = card.title.startsWith("LLM:")
        val color = when {
            !isQuote && ERROR_RE.containsMatchIn(line) -> {
                card.errors++
                errorColor
            }
            !isQuote && WARN_RE.containsMatchIn(line) -> warnColor
            SUCCESS_RE.containsMatchIn(line) -> successColor
            LLM_RE.containsMatchIn(line) -> infoColor
            else -> bodyTextColor
        }
        // Сводка раунда (A4.1): лучший результат (N/M · % · стратегия),
        // а не счётчики строк.
        RESULT_RE.find(line)?.let { m ->
            val pctv = m.groupValues[3].toDoubleOrNull()
            if (pctv != null && pctv > card.bestPct) {
                card.bestPct = pctv
                card.bestOk = m.groupValues[1].toIntOrNull() ?: 0
                card.bestTotal = m.groupValues[2].toIntOrNull() ?: 0
                card.bestStrategy = m.groupValues[4].trim()
                if (pctv >= 100.0) {
                    if (card.status == Status.RUNNING) card.status = Status.SUCCESS
                }
            }
        }
        // Карточка Baseline (A4.1): свой процент из строки «baseline: N/M (X%)».
        BASELINE_RE.find(line)?.let { m ->
            if (card.title.startsWith("Baseline")) {
                card.bestOk = m.groupValues[1].toIntOrNull() ?: 0
                card.bestTotal = m.groupValues[2].toIntOrNull() ?: 0
                card.bestPct = m.groupValues[3].toDoubleOrNull() ?: -1.0
            }
        }
        if (line.startsWith("↑ Новый лучший")) {
            card.status = Status.SUCCESS
        }
        if (line.startsWith("Вердикт:")) {
            card.status = when {
                line.contains("НАЙДЕНО", true) || line.contains("найдена", true) -> Status.SUCCESS
                ERROR_RE.containsMatchIn(line) -> Status.WARN
                else -> card.status
            }
        }
        val adviceMatch = ADVICE_RE.find(line)
        if (adviceMatch != null && RESULT_RE.containsMatchIn(line)) {
            // F5: вертикальный стек — сверху полный текст результата (на всю
            // ширину), снизу отдельная строка ADVICE-чипов (wrap).
            val stack = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            stack.addView(bodyLine(line.substringBefore("  ADVICE:"), color))
            val chips = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(2), 0, 0)
            }
            for ((key, value) in parseAdvicePairs(adviceMatch.groupValues[1])) {
                chips.addView(adviceChip(key, value))
            }
            stack.addView(chips)
            card.body.addView(stack)
        } else {
            card.body.addView(bodyLine(line, color))
        }
        applyStatus(card)
        updateSummary(card)
    }

    private fun bodyLine(line: String, color: Int): TextView = TextView(context).apply {
        text = line
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTextColor(color)
        typeface = Typeface.MONOSPACE
        setPadding(0, dp(1), 0, dp(1))
    }

    /**
     * Чип ADVICE-счётчика (A4.3 + F5): единый стиль — скруглённые, тонированный
     * фон (hot: warnColor с тёмным текстом; обычный: surface + обводка),
     * одинаковые паддинги и отступы.
     */
    private fun adviceChip(key: String, value: Int): TextView {
        val hot = (key == "torst" || key == "redirect") && value >= 3
        return TextView(context).apply {
            text = "$key:$value"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            typeface = Typeface.MONOSPACE
            setTextColor(if (hot) 0xFF1B1B1B.toInt() else neutralColor)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                if (hot) {
                    setColor(warnColor)
                } else {
                    setColor(surfaceColor)
                    setStroke(dp(1), neutralColor)
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(4) }
        }
    }

    private fun parseAdvicePairs(raw: String): List<Pair<String, Int>> =
        ADVICE_PAIR_RE.findAll(raw)
            .map { it.groupValues[1] to (it.groupValues[2].toIntOrNull() ?: 0) }
            .toList()

    private fun applyStatus(card: Card) {
        // A8: карточка-цитата модели всегда держит infoColor — её текст (даже
        // со словами «провал/ошибка») не должен красить точку в красный или
        // янтарный: это ответ модели, а не сбой системы.
        if (card.title.startsWith("LLM:")) {
            (card.dot.background as? GradientDrawable)?.setColor(infoColor)
            return
        }
        val color = when {
            card.errors > 0 && card.status == Status.RUNNING -> Status.WARN
            else -> card.status
        }
        val dotColor = when (color) {
            Status.SUCCESS -> successColor
            Status.WARN -> warnColor
            Status.ERROR -> errorColor
            Status.RUNNING -> infoColor
            Status.INFO -> neutralColor
        }
        (card.dot.background as? GradientDrawable)?.setColor(dotColor)
    }

    private fun updateSummary(card: Card) {
        val parts = ArrayList<String>()
        if (card.bestTotal > 0) {
            // F5: свёрнутая сводка — только «лучшая: N/M · P%» без стратегии
            // (не влезает в одну строку; в развёрнутой карточке видна полностью).
            val isBaseline = card.title.startsWith("Baseline")
            buildString {
                if (!isBaseline) append("лучшая: ")
                append(card.bestOk).append("/").append(card.bestTotal)
                if (card.bestPct >= 0) append(" · ").append(card.bestPct.toInt()).append("%")
            }.let { parts.add(it) }
        }
        if (card.errors > 0) parts.add("${card.errors} ош.")
        card.summary.text = parts.joinToString(" · ")
    }

    companion object {
        private val RESULT_RE =
            Regex("""^\s+(\d+)/(\d+)\s+(\d+(?:\.\d+)?)%\s+(\S.*?)\s+\d+с""")
        private val BASELINE_RE = Regex("""^baseline:\s*(\d+)/(\d+)\s+\((\d+(?:\.\d+)?)%\)""")
        private val ADVICE_RE = Regex("""ADVICE:\s*(.+)$""")
        private val ADVICE_PAIR_RE = Regex("""(\w+)=(\d+)""")
        private val ERROR_RE =
            Regex("ошибк|таймаут|не удалось|провал|❌|не открылся|СТОП|вылет")
        private val WARN_RE =
            Regex("внимание|предупреждени|⚠|не воспроизвод|demote|не обход|не подтвержд|отключ")
        private val SUCCESS_RE =
            Regex("подтверждено|новый лучший|↑|применена|готово|✅|найдено")
        private val LLM_RE =
            Regex("(?i)^─{0,4}\\s*(LLM|Модель|Probe)|резюме модели|LLM ")
    }
}
