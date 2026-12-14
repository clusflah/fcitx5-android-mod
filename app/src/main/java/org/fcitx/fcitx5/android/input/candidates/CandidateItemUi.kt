/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.candidates

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.text.style.RelativeSizeSpan
import androidx.core.graphics.ColorUtils
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import androidx.core.text.inSpans
import org.fcitx.fcitx5.android.core.CandidateWord
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.AutoScaleTextView
import org.fcitx.fcitx5.android.input.glass.Glass
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import org.fcitx.fcitx5.android.input.keyboard.T9Pinyin
import org.fcitx.fcitx5.android.utils.pressHighlightDrawable
import splitties.dimensions.dp
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.gravityCenter
import kotlin.math.max

class CandidateItemUi(
    override val ctx: Context,
    val theme: Theme,
    textSizeSp: Float = 20f
) : Ui {

    companion object {
        /** mod: hide pure '*' / '＊' completion markers; flip to false for faint scaled '*' */
        private const val HIDE_STAR_COMMENT = true
    }

    private var currentTextSizeSp = textSizeSp
    private var currentIsPrimary = false
    private var currentIsSecondary = false

    private val normalFgColor: Int = theme.candidateTextColor
    private val secondaryFgColor: Int = ColorUtils.setAlphaComponent(
        theme.candidateTextColor,
        if (theme.isDark) 0xA8 else 0x9E
    )
    private val primaryFgColor: Int = run {
        val accentRgb = theme.accentKeyBackgroundColor or (0xFF shl 24)
        if (theme.isDark) {
            ColorUtils.blendARGB(theme.candidateTextColor, 0xFFFFFFFF.toInt(), 0.25f)
        } else {
            ColorUtils.blendARGB(theme.candidateTextColor, accentRgb, 0.35f)
        }
    }
    private val commentFgColor: Int = theme.candidateCommentColor
    private val secondaryCommentFgColor: Int = ColorUtils.setAlphaComponent(
        theme.candidateCommentColor,
        if (theme.isDark) 0x99 else 0x8C
    )
    private val faintStarFgColor: Int = ColorUtils.setAlphaComponent(theme.candidateCommentColor, 0x66)

    private val normalBackground: Drawable = buildNormalBackground()

    /** mod: lazy accent pill so secondary-row and expanded-window ViewHolders never allocate it */
    private val primaryBackground: Drawable by lazy { buildPrimaryBackground() }

    private val text = view(::AutoScaleTextView) {
        scaleMode = AutoScaleTextView.Mode.Proportional
        textSize = textSizeSp // sp
        isSingleLine = true
        gravity = gravityCenter
        setTextColor(normalFgColor)
        Glass.applyKeyTextShadow(this, theme)
    }

    private fun buildNormalBackground(): Drawable {
        val glassStyle = Glass.style(theme)
        return if (glassStyle.enabled && glassStyle.targetCandidates) {
            StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    InsetDrawable(
                        GradientDrawable().apply {
                            cornerRadius = ctx.dp(10f)
                            setColor(theme.keyPressHighlightColor)
                        },
                        ctx.dp(1), ctx.dp(3), ctx.dp(1), ctx.dp(3)
                    )
                )
            }
        } else {
            pressHighlightDrawable(theme.keyPressHighlightColor)
        }
    }

    private fun buildPrimaryBackground(): Drawable {
        val radius = ctx.dp(10f)
        val hInset = ctx.dp(1)
        val vInset = ctx.dp(3)
        val rgbAccent = theme.genericActiveBackgroundColor or (0xFF shl 24)
        val glassActive = Glass.isActive(theme)

        val pillFillColor = when {
            glassActive -> Glass.activeTint(theme)
            theme.isDark -> ColorUtils.setAlphaComponent(rgbAccent, 0x42)
            else -> ColorUtils.setAlphaComponent(rgbAccent, 0x30)
        }

        fun makePillShape(): GradientDrawable = GradientDrawable().apply {
            cornerRadius = radius
            setColor(pillFillColor)
            if (glassActive) {
                val strokeAlpha = if (theme.isDark) 0x55 else 0x40
                setStroke(
                    max(1, ctx.dp(0.75f).toInt()),
                    ColorUtils.setAlphaComponent(rgbAccent, strokeAlpha)
                )
            }
        }

        val normalLayer = InsetDrawable(makePillShape(), hInset, vInset, hInset, vInset)
        val pressOverlay = InsetDrawable(
            GradientDrawable().apply {
                cornerRadius = radius
                setColor(theme.keyPressHighlightColor)
            },
            hInset, vInset, hInset, vInset
        )
        val pressedLayer = LayerDrawable(
            arrayOf(InsetDrawable(makePillShape(), hInset, vInset, hInset, vInset), pressOverlay)
        )

        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressedLayer)
            addState(intArrayOf(), normalLayer)
        }
    }

    fun setTextSize(sp: Float) {
        if (currentTextSizeSp != sp) {
            currentTextSizeSp = sp
            text.textSize = sp
        }
    }

    override val root = view(::CustomGestureView) {
        background = normalBackground

        /**
         * candidate long press feedback is handled by [org.fcitx.fcitx5.android.input.BaseInputView.showCandidateActionMenu]
         */
        longPressFeedbackEnabled = false

        add(text, lParams(wrapContent, matchParent) {
            gravity = gravityCenter
        })
    }

    fun updateCandidate(
        candidate: CandidateWord,
        isPrimary: Boolean = false,
        isSecondary: Boolean = false
    ) {
        val effectivePrimary = isPrimary && !isSecondary
        if (currentIsPrimary != effectivePrimary || currentIsSecondary != isSecondary) {
            currentIsPrimary = effectivePrimary
            currentIsSecondary = isSecondary
            root.background = if (effectivePrimary) primaryBackground else normalBackground
            text.typeface = if (effectivePrimary) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }

        val fg = when {
            effectivePrimary -> primaryFgColor
            isSecondary -> secondaryFgColor
            else -> normalFgColor
        }
        text.setTextColor(fg)

        val altFg = if (isSecondary) secondaryCommentFgColor else commentFgColor
        text.text = buildSpannedString {
            color(fg) {
                append(candidate.text)
            }
            // mod: pinyin hints are not shown next to each word (the preedit line already has them)
            val rawComment = candidate.comment
            if (rawComment.isNotBlank() && !T9Pinyin.hidesComment(rawComment)) {
                val trimmed = rawComment.trim()
                val isPureStar = trimmed == "*" || trimmed == "＊"
                if (isPureStar) {
                    if (!HIDE_STAR_COMMENT) {
                        append("\u2009")
                        inSpans(RelativeSizeSpan(0.65f)) {
                            color(faintStarFgColor) {
                                append(trimmed)
                            }
                        }
                    }
                } else {
                    if (candidate.spaceBetweenComment) {
                        append(" ")
                    }
                    color(altFg) {
                        append(rawComment)
                    }
                }
            }
        }
    }
}
