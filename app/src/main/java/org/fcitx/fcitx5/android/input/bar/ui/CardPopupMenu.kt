/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * mod: a menu drawn in the keyboard theme instead of the system PopupMenu: a rounded card in the
 * popup color, one row per item, the current item green with a ✓. It opens upwards over the app,
 * since its anchors sit at the top of the keyboard.
 */
package org.fcitx.fcitx5.android.input.bar.ui

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemePresetMod
import org.fcitx.fcitx5.android.input.glass.Glass
import splitties.dimensions.dp

object CardPopupMenu {

    /**
     * @param selected index of the item in use, or -1
     * @param onPick called with the index of the tapped item
     * @return the window, e.g. to dismiss it when the anchor goes away
     */
    fun show(
        anchor: View,
        theme: Theme,
        labels: List<String>,
        selected: Int,
        width: Int = anchor.dp(200),
        header: String? = null,
        columns: Int = 1,
        onPick: (Int) -> Unit
    ): PopupWindow {
        val ctx = anchor.context
        val colCount = columns.coerceAtLeast(1)
        val effectiveWidth = minOf(width, ctx.resources.displayMetrics.widthPixels - ctx.dp(16))
        lateinit var window: PopupWindow
        fun createItem(i: Int, label: String): TextView {
            val isSelected = i == selected
            val multiCol = colCount > 1
            val hPad = ctx.dp(if (multiCol) 12 else 18)
            val insetH = ctx.dp(if (multiCol) 3 else 6)
            return TextView(ctx).apply {
                text = if (isSelected) "$label  ✓" else label
                textSize = if (multiCol) 14f else 15f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                if (isSelected) typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (isSelected) ThemePresetMod.JADE else theme.popupTextColor)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(hPad, 0, hPad, 0)
                Glass.applyKeyTextShadow(this, theme)
                background = StateListDrawable().apply {
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        InsetDrawable(
                            GradientDrawable().apply {
                                cornerRadius = ctx.dp(10f)
                                setColor(theme.keyPressHighlightColor)
                            },
                            insetH, ctx.dp(2), insetH, ctx.dp(2)
                        )
                    )
                }
                setOnClickListener {
                    window.dismiss()
                    onPick(i)
                }
            }
        }
        val list = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, ctx.dp(6), 0, ctx.dp(6))
            if (!header.isNullOrBlank()) {
                addView(TextView(ctx).apply {
                    text = header
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(ThemePresetMod.JADE)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(ctx.dp(18), ctx.dp(6), ctx.dp(18), ctx.dp(6))
                    Glass.applyKeyTextShadow(this, theme)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(View(ctx).apply {
                    setBackgroundColor(theme.dividerColor)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(1)).apply {
                    setMargins(ctx.dp(12), ctx.dp(2), ctx.dp(12), ctx.dp(2))
                })
            }
            if (colCount == 1) {
                labels.forEachIndexed { i, label ->
                    addView(
                        createItem(i, label),
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(44))
                    )
                }
            } else {
                for (rowStart in labels.indices step colCount) {
                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(ctx.dp(4), 0, ctx.dp(4), 0)
                    }
                    for (c in 0 until colCount) {
                        val idx = rowStart + c
                        val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                        if (idx < labels.size) {
                            row.addView(createItem(idx, labels[idx]), lp)
                        } else {
                            row.addView(View(ctx), lp)
                        }
                    }
                    addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(44)))
                }
            }
        }
        val content = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            Glass.attachStandaloneBackdrop(this, theme)
            Glass.attachScrollInvalidator(this, theme)
            background = Glass.popupBackground(this, theme, ctx.dp(16f)) ?: GradientDrawable().apply {
                cornerRadius = ctx.dp(16f)
                setColor(theme.popupBackgroundColor)
                setStroke(ctx.dp(1), theme.dividerColor)
            }
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
            addView(list)
        }
        list.measure(
            View.MeasureSpec.makeMeasureSpec(effectiveWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.UNSPECIFIED
        )
        val height = minOf(list.measuredHeight, ctx.dp(320))
        // not focusable: a focusable window would take the focus from the app's text field, and the
        // keyboard closes with it; a tap outside still dismisses it
        window = PopupWindow(content, effectiveWidth, height, false).apply {
            elevation = ctx.dp(8f)
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        window.showAsDropDown(anchor, 0, -(anchor.height + height + ctx.dp(4)))
        Glass.animatePopupIn(content, theme)
        // keep the item in use in view
        val selectedRow = if (selected >= 0) selected / colCount else -1
        val targetIdx = if (!header.isNullOrBlank() && selectedRow >= 0) selectedRow + 2 else selectedRow
        if (targetIdx > 0 && targetIdx < list.childCount) {
            content.post { content.scrollTo(0, list.getChildAt(targetIdx).top - ctx.dp(6)) }
        }
        return window
    }
}
