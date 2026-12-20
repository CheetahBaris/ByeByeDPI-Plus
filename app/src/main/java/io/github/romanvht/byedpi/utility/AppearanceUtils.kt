package io.github.romanvht.byedpi.utility

import android.app.Activity
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import androidx.annotation.StyleRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.color.DynamicColors
import io.github.romanvht.byedpi.R
import java.util.Locale

enum class AppPalette(
    val id: String,
    val swatchColorHex: Int,
) {
    DYNAMIC("dynamic", 0xFF60A5FA.toInt()),
    INDIGO("indigo", 0xFF3F60D5.toInt()),
    EMERALD("emerald", 0xFF0E8A65.toInt()),
    AZURE("azure", 0xFF0284C7.toInt()),
    AMBER("amber", 0xFFD97706.toInt()),
    RUBY("ruby", 0xFFBE185D.toInt()),
    VIOLET("violet", 0xFF7C3AED.toInt()),
    GRAPHITE("graphite", 0xFF52525B.toInt());

    companion object {
        fun fromId(raw: String?): AppPalette {
            val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return entries.firstOrNull { it.id == clean } ?: DYNAMIC
        }
    }
}

enum class PowerButtonShape(val id: String) {
    CIRCLE("circle"),
    SQUIRCLE("squircle"),
    PILL("pill");

    companion object {
        fun fromId(raw: String?): PowerButtonShape {
            val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return entries.firstOrNull { it.id == clean } ?: CIRCLE
        }
    }
}

enum class CardStyle(val id: String) {
    OUTLINED("outlined"),
    TONAL("tonal"),
    ELEVATED("elevated");

    companion object {
        fun fromId(raw: String?): CardStyle {
            val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return entries.firstOrNull { it.id == clean } ?: OUTLINED
        }
    }
}

data class AppearanceConfig(
    val themeMode: String = "system",
    val amoledBlack: Boolean = false,
    val palette: AppPalette = AppPalette.DYNAMIC,
    val buttonShape: PowerButtonShape = PowerButtonShape.CIRCLE,
    val cardStyle: CardStyle = CardStyle.OUTLINED,
    val showStatusChips: Boolean = true,
    val pulseHalo: Boolean = true,
) {
    val themeSignature: String
        get() = "$themeMode|${palette.id}|$amoledBlack|${cardStyle.id}"
}

object AppearanceUtils {
    const val PREF_THEME = "app_theme"
    const val PREF_AMOLED = "appearance_amoled"
    const val PREF_PALETTE = "appearance_palette"
    const val PREF_BUTTON_SHAPE = "appearance_button_shape"
    const val PREF_CARD_STYLE = "appearance_card_style"
    const val PREF_SHOW_CHIPS = "appearance_show_chips"
    const val PREF_PULSE_HALO = "appearance_pulse_halo"

    fun read(prefs: SharedPreferences): AppearanceConfig {
        val defaultPalette = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AppPalette.DYNAMIC.id
        } else {
            AppPalette.INDIGO.id
        }
        return AppearanceConfig(
            themeMode = prefs.getString(PREF_THEME, "system").orEmpty().ifBlank { "system" },
            amoledBlack = prefs.getBoolean(PREF_AMOLED, false),
            palette = AppPalette.fromId(prefs.getString(PREF_PALETTE, defaultPalette)),
            buttonShape = PowerButtonShape.fromId(prefs.getString(PREF_BUTTON_SHAPE, PowerButtonShape.CIRCLE.id)),
            cardStyle = CardStyle.fromId(prefs.getString(PREF_CARD_STYLE, CardStyle.OUTLINED.id)),
            showStatusChips = prefs.getBoolean(PREF_SHOW_CHIPS, true),
            pulseHalo = prefs.getBoolean(PREF_PULSE_HALO, true),
        )
    }

    fun themeSignature(prefs: SharedPreferences): String = read(prefs).themeSignature

    fun reset(prefs: SharedPreferences) {
        val defaultPalette = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AppPalette.DYNAMIC.id
        } else {
            AppPalette.INDIGO.id
        }
        prefs.edit {
            putString(PREF_THEME, "system")
            putBoolean(PREF_AMOLED, false)
            putString(PREF_PALETTE, defaultPalette)
            putString(PREF_BUTTON_SHAPE, PowerButtonShape.CIRCLE.id)
            putString(PREF_CARD_STYLE, CardStyle.OUTLINED.id)
            putBoolean(PREF_SHOW_CHIPS, true)
            putBoolean(PREF_PULSE_HALO, true)
        }
    }

    /**
     * Applies night mode, palette ThemeOverlay (or Material You Dynamic Colors on API 31+),
     * and optional AMOLED pure-black overlay before [Activity.onCreate] inflates views.
     */
    fun applyTheme(activity: Activity): AppearanceConfig {
        val config = read(activity.getPreferences())
        SettingsUtils.setTheme(config.themeMode)

        val useDynamic = config.palette == AppPalette.DYNAMIC && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        if (useDynamic) {
            DynamicColors.applyToActivityIfAvailable(activity)
        } else {
            val effectivePalette = if (config.palette == AppPalette.DYNAMIC) AppPalette.INDIGO else config.palette
            activity.theme.applyStyle(paletteOverlayRes(effectivePalette), true)
        }

        if (config.amoledBlack) {
            activity.theme.applyStyle(R.style.ThemeOverlay_ByeDPI_Amoled, true)
        }

        // F6: панель навигации/жесты (HyperOS и др.) — цвет из фона приложения,
        // иконки — светлые/тёмные по light/dark. Единая точка для всех палитр
        // и оверлеев: цвет резолвится ПОСЛЕ применения overlay (AMOLED и
        // Dynamic Colors учитываются), а не статикой в теме.
        val night = when (AppCompatDelegate.getDefaultNightMode()) {
            AppCompatDelegate.MODE_NIGHT_YES -> true
            AppCompatDelegate.MODE_NIGHT_NO -> false
            else -> (activity.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
        activity.window.navigationBarColor = MaterialColors.getColor(
            activity, R.attr.appBg, ContextCompat.getColor(activity, R.color.m3_light_bg)
        )
        // Иконки области жестов: светлые на светлой панели, тёмные на тёмной
        // (androidx-обёртка работает на всех API без deprecated-флагов).
        WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            .isAppearanceLightNavigationBars = !night
        return config
    }

    @StyleRes
    fun paletteOverlayRes(palette: AppPalette): Int = when (palette) {
        AppPalette.DYNAMIC, AppPalette.INDIGO -> R.style.ThemeOverlay_ByeDPI_Palette_Indigo
        AppPalette.EMERALD -> R.style.ThemeOverlay_ByeDPI_Palette_Emerald
        AppPalette.AZURE -> R.style.ThemeOverlay_ByeDPI_Palette_Azure
        AppPalette.AMBER -> R.style.ThemeOverlay_ByeDPI_Palette_Amber
        AppPalette.RUBY -> R.style.ThemeOverlay_ByeDPI_Palette_Ruby
        AppPalette.VIOLET -> R.style.ThemeOverlay_ByeDPI_Palette_Violet
        AppPalette.GRAPHITE -> R.style.ThemeOverlay_ByeDPI_Palette_Graphite
    }

    /**
     * Applies the chosen [CardStyle] (Outlined / Tonal / Elevated) to a [MaterialCardView].
     */
    fun styleCard(card: MaterialCardView, style: CardStyle, strokeOverrideColor: Int? = null) {
        val ctx = card.context
        val density = ctx.resources.displayMetrics.density
        val cardBg = MaterialColors.getColor(
            card,
            R.attr.appCardBg,
            ContextCompat.getColor(ctx, R.color.m3_dark_card),
        )
        val tonalBg = MaterialColors.getColor(
            card,
            R.attr.appCardTonalBg,
            ContextCompat.getColor(ctx, R.color.m3_dark_card_tonal),
        )
        val strokeColor = strokeOverrideColor ?: MaterialColors.getColor(
            card,
            R.attr.appCardStroke,
            ContextCompat.getColor(ctx, R.color.m3_dark_stroke),
        )

        when (style) {
            CardStyle.OUTLINED -> {
                card.setCardBackgroundColor(cardBg)
                card.cardElevation = 0f
                card.strokeWidth = (1f * density).toInt().coerceAtLeast(1)
                card.strokeColor = strokeColor
            }
            CardStyle.TONAL -> {
                card.setCardBackgroundColor(tonalBg)
                card.cardElevation = 0f
                card.strokeWidth = if (strokeOverrideColor != null) (1.25f * density).toInt() else 0
                if (strokeOverrideColor != null) card.strokeColor = strokeOverrideColor
            }
            CardStyle.ELEVATED -> {
                card.setCardBackgroundColor(cardBg)
                card.cardElevation = 4f * density
                card.strokeWidth = if (strokeOverrideColor != null) (1.25f * density).toInt() else 0
                if (strokeOverrideColor != null) card.strokeColor = strokeOverrideColor
            }
        }
    }
}
