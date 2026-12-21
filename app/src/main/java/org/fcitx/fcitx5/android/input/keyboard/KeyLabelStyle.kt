/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * mod: Keeps 26-key & T9 main letters crisp at refined sizes while dimming AltText sub-labels so
 * candidates remain the primary visual focus without washing out key letters.
 */
package org.fcitx.fcitx5.android.input.keyboard

import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.util.TypedValue
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemePresetMod
import org.fcitx.fcitx5.android.input.glass.Glass
import org.fcitx.fcitx5.android.input.keyboard.KeyDef.Appearance.Variant
import kotlin.math.roundToInt

object KeyLabelStyle {

    private const val ALPHABET_REFINED_SIZE_DP = 18.5f
    private const val SWITCH_KEY_REFINED_SIZE_DP = 15.0f
    private const val T9_LETTER_REFINED_SIZE_DP = 17.5f
    private const val ALT_TEXT_DIM_SIZE_DP = 8.5f
    private const val ALT_TEXT_CLEAR_SIZE_DP = 9.0f
    private const val MAIN_LETTER_WEIGHT = 480

    private enum class SurfaceTier {
        StandardLight,
        StandardDark,
        GlassLight,
        GlassDark,
        CustomBackground
    }

    @Volatile
    private var cachedBaseTypeface: Typeface? = null

    @Volatile
    private var cachedCrispTypeface: Typeface? = null

    /**
     * Applies refined main-label sizing with full-depth strokes (never dimmed) and optional
     * sub-label dimming based on the exact [KeyDef] subclass so number pad keys, space labels,
     * and icons are never affected.
     */
    fun apply(view: KeyView, def: KeyDef, theme: Theme) {
        val dimSubLabels = ThemeManager.prefs.dimKeyLetters.getValue()
        val tier = resolveSurfaceTier(theme)
        when (def) {
            is AlphabetKey, is AlphabetDigitKey -> {
                val altView = view as? AltTextKeyView ?: return
                applyMainLetterStyle(altView, theme, ALPHABET_REFINED_SIZE_DP)
                applySubLabelStyle(altView, def.appearance.variant, theme, tier, dimSubLabels)
            }
            is CommaPeriodKey -> {
                val altView = view as? AltTextKeyView ?: return
                applyMainLetterStyle(altView, theme, ALPHABET_REFINED_SIZE_DP)
                applySubLabelStyle(altView, def.appearance.variant, theme, tier, dimSubLabels)
            }
            is SymbolKey -> {
                val textView = view as? TextKeyView ?: return
                applyMainLetterStyle(textView, theme, ALPHABET_REFINED_SIZE_DP)
            }
            is NumberSymbolSwitchKey -> {
                // Keep "!?#" crisp; refine size and optionally soften the "123" sub-label.
                val altView = view as? AltTextKeyView ?: return
                applyMainLetterStyle(altView, theme, SWITCH_KEY_REFINED_SIZE_DP)
                applySubLabelStyle(altView, def.appearance.variant, theme, tier, dimSubLabels)
            }
            is T9Key -> {
                val textView = view as? TextKeyView ?: return
                applyMainLetterStyle(textView, theme, T9_LETTER_REFINED_SIZE_DP)
            }
        }
    }

    private fun applyMainLetterStyle(
        view: TextKeyView,
        theme: Theme,
        textSizeDp: Float
    ) {
        val main = view.mainText
        main.setTextSize(TypedValue.COMPLEX_UNIT_DIP, textSizeDp)
        val textStyle = (view.def as? KeyDef.Appearance.Text)?.textStyle ?: Typeface.NORMAL
        main.typeface = if (textStyle == Typeface.BOLD) {
            Typeface.DEFAULT_BOLD
        } else {
            crispTypeface(main.typeface)
        }
        val baseColor = when (view.def.variant) {
            Variant.Normal -> reinforceMainTextColor(theme.keyTextColor, theme.isDark)
            Variant.AltForeground, Variant.Alternative -> ColorUtils.setAlphaComponent(theme.altKeyTextColor, 0xff)
            Variant.Accent -> ColorUtils.setAlphaComponent(theme.accentKeyTextColor, 0xff)
        }
        main.setTextColor(baseColor)
        Glass.applyKeyTextShadow(main, theme, 1f)
    }

    @ColorInt
    private fun reinforceMainTextColor(@ColorInt color: Int, isDark: Boolean): Int {
        val opaque = ColorUtils.setAlphaComponent(color, 0xff)
        return if (isDark) {
            ColorUtils.blendARGB(opaque, Color.WHITE, 0.25f)
        } else {
            ColorUtils.blendARGB(opaque, Color.BLACK, 0.35f)
        }
    }

    private fun crispTypeface(base: Typeface?): Typeface {
        val targetBase = base ?: Typeface.DEFAULT
        if (cachedBaseTypeface === targetBase) {
            cachedCrispTypeface?.let { return it }
        }
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(targetBase, MAIN_LETTER_WEIGHT, false)
        } else {
            Typeface.create("sans-serif-medium", Typeface.NORMAL) ?: Typeface.DEFAULT
        }
        cachedBaseTypeface = targetBase
        cachedCrispTypeface = resolved
        return resolved
    }

    private fun applySubLabelStyle(
        view: AltTextKeyView,
        variant: Variant,
        theme: Theme,
        tier: SurfaceTier,
        dimEnabled: Boolean
    ) {
        val alt = view.altText
        val sizeDp = if (dimEnabled) ALT_TEXT_DIM_SIZE_DP else ALT_TEXT_CLEAR_SIZE_DP
        val isAltSurface = variant == Variant.Alternative || variant == Variant.Accent
        val alphaRatio = when {
            isAltSurface && dimEnabled -> altFunctionAlphaRatio(tier)
            isAltSurface -> 0.80f
            dimEnabled -> altAlphaRatio(tier)
            else -> 0.72f
        }
        alt.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp)
        // Always remove hardcoded bold; Regular (400) keeps 9.5dp glyphs sharp on OLED screens.
        alt.typeface = Typeface.DEFAULT
        val baseColor = when (variant) {
            Variant.Normal, Variant.AltForeground, Variant.Alternative -> theme.altKeyTextColor
            Variant.Accent -> theme.accentKeyTextColor
        }
        alt.setTextColor(scaleAlpha(baseColor, alphaRatio))
        Glass.applyKeyTextShadow(alt, theme, alphaRatio)
    }

    private fun resolveSurfaceTier(theme: Theme): SurfaceTier = when {
        theme is Theme.Custom -> SurfaceTier.CustomBackground
        ThemePresetMod.isGlassPreset(theme) || Glass.isActive(theme) ->
            if (theme.isDark) SurfaceTier.GlassDark else SurfaceTier.GlassLight
        theme.isDark -> SurfaceTier.StandardDark
        else -> SurfaceTier.StandardLight
    }

    private fun altAlphaRatio(tier: SurfaceTier): Float = when (tier) {
        SurfaceTier.StandardLight -> 0.42f
        SurfaceTier.StandardDark -> 0.46f
        SurfaceTier.GlassLight -> 0.48f
        SurfaceTier.GlassDark -> 0.50f
        SurfaceTier.CustomBackground -> 0.50f
    }

    private fun altFunctionAlphaRatio(tier: SurfaceTier): Float = when (tier) {
        SurfaceTier.StandardLight -> 0.62f
        SurfaceTier.StandardDark,
        SurfaceTier.GlassLight,
        SurfaceTier.GlassDark,
        SurfaceTier.CustomBackground -> 0.65f
    }

    @ColorInt
    private fun scaleAlpha(@ColorInt color: Int, ratio: Float): Int {
        val alpha = (Color.alpha(color) * ratio).roundToInt().coerceIn(0, 255)
        return ColorUtils.setAlphaComponent(color, alpha)
    }
}
