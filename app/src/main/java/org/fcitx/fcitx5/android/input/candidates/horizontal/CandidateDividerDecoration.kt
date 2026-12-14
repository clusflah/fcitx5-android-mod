/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * mod: pure whitespace spacing between candidates in the scrolling candidate bar (no drawn lines).
 */
package org.fcitx.fcitx5.android.input.candidates.horizontal

import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.RecyclerView

class CandidateDividerDecoration(private val gapPx: Int) : RecyclerView.ItemDecoration() {

    private fun ltr(parent: RecyclerView) = parent.layoutDirection != View.LAYOUT_DIRECTION_RTL

    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val pos = parent.getChildAdapterPosition(view)
        if (pos <= 0) {
            outRect.set(0, 0, 0, 0)
            return
        }
        if (ltr(parent)) outRect.set(gapPx, 0, 0, 0)
        else outRect.set(0, 0, gapPx, 0)
    }
}
