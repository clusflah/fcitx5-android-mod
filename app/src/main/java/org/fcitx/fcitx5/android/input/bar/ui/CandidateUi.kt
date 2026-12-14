/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.bar.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import splitties.dimensions.dp
import splitties.views.dsl.constraintlayout.after
import splitties.views.dsl.constraintlayout.before
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.wrapContent

class CandidateUi(override val ctx: Context, theme: Theme, private val horizontalView: View) : Ui {

    val typoChip = TextView(ctx).apply {
        id = View.generateViewId()
        textSize = 13.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = ctx.dp(150)
        gravity = Gravity.CENTER
        setTextColor(theme.genericActiveForegroundColor)
        background = org.fcitx.fcitx5.android.input.glass.Glass.candidateBackground(
            this, theme, ctx.dp(12f), theme.genericActiveBackgroundColor
        ) ?: GradientDrawable().apply {
            setColor(theme.genericActiveBackgroundColor)
            cornerRadius = ctx.dp(12f)
        }
        setPadding(ctx.dp(10), ctx.dp(4), ctx.dp(10), ctx.dp(4))
        visibility = View.GONE
        isClickable = true
        isFocusable = false
    }

    val expandButton = ToolButton(
        ctx,
        R.drawable.ic_baseline_expand_more_24,
        theme,
        showCircleBackground = false
    ).apply {
        id = R.id.expand_candidate_btn
        visibility = View.INVISIBLE
        elevation = 0f
        outlineProvider = null
        stateListAnimator = null
        setIconTint(
            ColorUtils.setAlphaComponent(
                theme.altKeyTextColor,
                if (theme.isDark) 0xB8 else 0xA6
            )
        )
    }

    override val root = ctx.constraintLayout {
        add(typoChip, lParams(wrapContent, wrapContent) {
            centerVertically()
            startOfParent(dp(6))
        })
        add(expandButton, lParams(dp(40), dp(40)) {
            centerVertically()
            endOfParent()
        })
        add(horizontalView, lParams {
            centerVertically()
            after(typoChip, dp(4))
            goneStartMargin = 0
            before(expandButton)
        })
    }

    fun updateTypoPill(label: String?, onClick: (() -> Unit)?) {
        if (label.isNullOrEmpty() || onClick == null) {
            typoChip.visibility = View.GONE
            typoChip.setOnClickListener(null)
        } else {
            typoChip.text = label
            typoChip.setOnClickListener { onClick() }
            typoChip.visibility = View.VISIBLE
        }
    }
}
