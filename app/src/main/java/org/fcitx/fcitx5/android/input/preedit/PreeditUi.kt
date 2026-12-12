/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.preedit

import android.content.Context
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.text.Spanned
import android.text.SpannedString
import android.text.style.DynamicDrawableSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.text.buildSpannedString
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.data.theme.Theme
import splitties.dimensions.dp
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalLayout

open class PreeditUi(
    override val ctx: Context,
    private val theme: Theme,
    private val setupTextView: (TextView.() -> Unit)? = null
) : Ui {

    class CursorSpan(ctx: Context, @ColorInt color: Int, metrics: Paint.FontMetricsInt) :
        DynamicDrawableSpan() {
        private val drawable = ShapeDrawable(RectShape()).apply {
            paint.color = color
            setBounds(0, metrics.ascent, ctx.dp(1), metrics.bottom)
        }

        override fun getDrawable() = drawable
    }

    private val cursorSpan by lazy {
        CursorSpan(ctx, theme.keyTextColor, upView.paint.fontMetricsInt)
    }

    private fun createTextView() = textView {
        setTextColor(theme.keyTextColor)
        textSize = 16f
        org.fcitx.fcitx5.android.input.glass.Glass.applyKeyTextShadow(this, theme)
        setupTextView?.invoke(this)
    }

    private val upView = createTextView()

    private val downView = createTextView()

    private val typoPillView = TextView(ctx).apply {
        textSize = 13f
        gravity = Gravity.CENTER
        minHeight = ctx.dp(26)
        setTextColor(theme.genericActiveForegroundColor)
        background = GradientDrawable().apply {
            setColor(theme.genericActiveBackgroundColor)
            cornerRadius = ctx.dp(12f)
        }
        setPadding(ctx.dp(10), ctx.dp(3), ctx.dp(10), ctx.dp(3))
        visibility = View.GONE
        isClickable = true
        isFocusable = false
    }

    private val typoPillLocation = intArrayOf(0, 0)

    /** Window-relative bounds of the visible typo pill so IME insets can include it as touchable. */
    fun typoPillBounds(out: Rect): Rect? {
        if (root.visibility != View.VISIBLE ||
            typoPillView.visibility != View.VISIBLE ||
            !typoPillView.isLaidOut ||
            typoPillView.width <= 0 ||
            typoPillView.height <= 0
        ) return null
        typoPillView.getLocationInWindow(typoPillLocation)
        out.set(
            typoPillLocation[0],
            typoPillLocation[1],
            typoPillLocation[0] + typoPillView.width,
            typoPillLocation[1] + typoPillView.height
        )
        return out
    }

    var visible = false
        private set

    override val root: View = verticalLayout {
        add(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            add(upView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            add(typoPillView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = ctx.dp(6)
            })
        }, lParams())
        add(downView, lParams())
    }

    fun updateTypoPill(label: String?, onClick: (() -> Unit)?) {
        if (label.isNullOrEmpty() || onClick == null) {
            typoPillView.visibility = View.GONE
            typoPillView.setOnClickListener(null)
        } else {
            typoPillView.text = label
            typoPillView.setOnClickListener { onClick() }
            typoPillView.visibility = View.VISIBLE
        }
        root.requestLayout()
        root.invalidate()
    }

    private fun updateTextView(view: TextView, str: CharSequence, visible: Boolean) {
        view.text = str
        view.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun update(inputPanel: FcitxEvent.InputPanelEvent.Data) {
        val activeBkg = theme.genericActiveBackgroundColor
        val upString: SpannedString
        val upCursor: Int
        if (inputPanel.auxUp.isEmpty()) {
            upString = inputPanel.preedit.toSpannedString(activeBkg)
            upCursor = inputPanel.preedit.cursor
        } else {
            upString = buildSpannedString {
                append(inputPanel.auxUp.toSpannedString(activeBkg))
                append(inputPanel.preedit.toSpannedString(activeBkg))
            }
            upCursor = inputPanel.preedit.cursor.let {
                if (it < 0) it
                else inputPanel.auxUp.length + it
            }
        }
        val downString = inputPanel.auxDown.toSpannedString(activeBkg)
        val hasUp = upString.isNotEmpty()
        val hasDown = downString.isNotEmpty()
        visible = hasUp || hasDown
        if (!visible) {
            updateTextView(upView, "", false)
            updateTextView(downView, "", false)
            return
        }
        val upStringWithCursor = if (upCursor < 0 || upCursor == upString.length) {
            upString
        } else buildSpannedString {
            if (upCursor > 0) append(upString, 0, upCursor)
            append('|')
            setSpan(cursorSpan, upCursor, upCursor + 1, Spanned.SPAN_INCLUSIVE_EXCLUSIVE)
            append(upString, upCursor, upString.length)
        }
        updateTextView(upView, upStringWithCursor, hasUp)
        updateTextView(downView, downString, hasDown)
    }
}
