package io.github.romanvht.byedpi.lab

import android.content.Context
import io.github.romanvht.byedpi.core.ByeDpiProxyCmdPreferences

/**
 * Сид-стратегии для прогонов лаборатории.
 *
 * Встроенный список (`proxytest_strategies.list`) содержит макросы `{sni}`,
 * `{blob:…}`, `{listfile:…}`. `{sni}` подставляет сам [StrategyArgs.parse];
 * blob/listfile-макросы раскрываются ДО парсинга через
 * [ByeDpiProxyCmdPreferences.expandMacros] — ровно так их видит движок:
 * сид с раскрывшимся blob — валидная стратегия, а строка с нераскрытым
 * `{blob:…}` без файла отбрасывается вместе с опцией (движок так же делает
 * в [io.github.romanvht.byedpi.utility.testConfiguration]).
 *
 * Дедупликация — по нормализованной строке парсера: порядок сохраняется,
 * невалидные строки отбрасываются.
 */
object SeedLoader {

    /**
     * Встроенные сиды: asset-список → раскрытие макросов → парсинг → дедуп.
     * Пустой/недоступный asset даёт пустой список (прогон продолжится на
     * своих/редакторских стратегиях и кандидатах каталога).
     */
    fun bundled(ctx: Context, sni: String = "google.com"): List<String> {
        val raw = runCatching {
            ctx.assets.open("proxytest_strategies.list").bufferedReader().use { it.readText() }
        }.getOrDefault("")
        return dedupeSeeds(raw.lines(), sni, ctx)
    }

    /**
     * Дедупликация сырых строк: ключ = [StrategyArgs.parse].normalized.
     * Пустые строки и комментарии (`#`) пропускаются; невалидные — отбрасываются.
     *
     * @param ctx если задан, `{blob:}`/`{listfile:}`-макросы раскрываются до
     *   парсинга; без ctx строки с макросами переживут дедуп только если
     *   парсер их принял бы (для `{blob:…}` это не так — нужен ctx).
     */
    fun dedupeSeeds(raw: List<String>, sni: String = "google.com", ctx: Context? = null): List<String> {
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (line in raw) {
            var text = line.trim()
            if (text.isEmpty() || text.startsWith("#")) continue
            if (ctx != null) {
                text = runCatching { ByeDpiProxyCmdPreferences.expandMacros(text, ctx) }
                    .getOrDefault(text)
            }
            val p = StrategyArgs.parse(text, sni)
            if (!p.ok || p.normalized.isBlank()) continue
            if (seen.add(p.normalized)) out.add(p.normalized)
        }
        return out
    }
}