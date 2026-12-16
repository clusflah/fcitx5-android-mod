/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * mod: Visual weakening for 26-key & T9 letter labels and AltText sub-labels so candidates remain
 * the primary visual focus, matching a clean light-stroke keyboard hierarchy while minimizing
 * diffs against upstream KeyView / KeyDef / KeyDefPreset.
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

    private const val ALPHABET_DIM_SIZE_DP = 19.5f
    private const val T9_LETTER_DIM_SIZE_DP = 19.0f
    private const val ALT_TEXT_DIM_SIZE_DP = 9.5f
    private const val ALT_TEXT_CLEAR_SIZE_DP = 10.0f
    private const val LIGHT_FONT_WEIGHT = 300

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
    private var cachedLightTypeface: Typeface? = null

    /**
     * Applies letter and sub-label visual styling based on the exact [KeyDef] subclass so
     * punctuation keys, number pad keys, switch keys, space labels, and icons are never affected.
     */
    fun apply(view: KeyView, def: KeyDef, theme: Theme) {
        val dimEnabled = ThemeManager.prefs.dimKeyLetters.getValue()
        val tier = resolveSurfaceTier(theme)
        when (def) {
            is AlphabetKey, is AlphabetDigitKey -> {
                val altView = view as? AltTextKeyView ?: return
                if (dimEnabled) {
                    applyMainLetterDim(altView, theme, ALPHABET_DIM_SIZE_DP, mainAlphaRatio(tier))
                }
                applySubLabelStyle(altView, def.appearance.variant, theme, tier, dimEnabled)
            }
            is CommaPeriodKey -> {
                // Keep primary punctuation crisp; only harmonize the secondary comma hint.
                val altView = view as? AltTextKeyView ?: return
                applySubLabelStyle(altView, def.appearance.variant, theme, tier, dimEnabled)
            }
            is NumberSymbolSwitchKey -> {
                // Keep "!?#" crisp; soften the "123" sub-label with higher contrast floor for grey keys.
                val altView = view as? AltTextKeyView ?: return
                applySubLabelStyle(altView, def.appearance.variant, theme, tier, dimEnabled)
            }
            is T9Key -> {
                if (!dimEnabled) return
                val textView = view as? TextKeyView ?: return
                val label = (def.appearance as? KeyDef.Appearance.Text)?.displayText ?: return
                // Only soften pure letter-group keys ("ABC".."WXYZ"); keep "@#" crisp.
                if (label.isNotEmpty() && label.all(Char::isLetter)) {
                    applyMainLetterDim(textView, theme, T9_LETTER_DIM_SIZE_DP, t9AlphaRatio(tier))
                }
            }
        }
    }

    private fun applyMainLetterDim(
        view: TextKeyView,
        theme: Theme,
        textSizeDp: Float,
        alphaRatio: Float
    ) {
        val main = view.mainText
        main.setTextSize(TypedValue.COMPLEX_UNIT_DIP, textSizeDp)
        // Assign directly to TextView.typeface (single-arg) so light weight is not reset to 400.
        main.typeface = lightTypeface(main.typeface)
        val baseColor = when (view.def.variant) {
            Variant.Normal -> theme.keyTextColor
            Variant.AltForeground, Variant.Alternative -> theme.altKeyTextColor
            Variant.Accent -> theme.accentKeyTextColor
        }
        main.setTextColor(scaleAlpha(baseColor, alphaRatio))
        // Update glass shadow AFTER setTextColor so shadow intensity matches dimmed strokes.
        Glass.applyKeyTextShadow(main, theme, alphaRatio)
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

    private fun mainAlphaRatio(tier: SurfaceTier): Float = when (tier) {
        SurfaceTier.StandardLight -> 0.70f
        SurfaceTier.StandardDark -> 0.74f
        SurfaceTier.GlassLight -> 0.78f
        SurfaceTier.GlassDark -> 0.80f
        SurfaceTier.CustomBackground -> 0.80f
    }

    private fun t9AlphaRatio(tier: SurfaceTier): Float = when (tier) {
        SurfaceTier.StandardLight -> 0.78f
        SurfaceTier.StandardDark -> 0.80f
        SurfaceTier.GlassLight -> 0.84f
        SurfaceTier.GlassDark -> 0.84f
        SurfaceTier.CustomBackground -> 0.84f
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

    private fun lightTypeface(base: Typeface?): Typeface {
        val targetBase = base ?: Typeface.DEFAULT
        if (cachedBaseTypeface === targetBase) {
            cachedLightTypeface?.let { return it }
        }
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(targetBase, LIGHT_FONT_WEIGHT, false)
        } else {
            Typeface.create("sans-serif-light", Typeface.NORMAL) ?: Typeface.DEFAULT
        }
        cachedBaseTypeface = targetBase
        cachedLightTypeface = resolved
        return resolved
    }
}
