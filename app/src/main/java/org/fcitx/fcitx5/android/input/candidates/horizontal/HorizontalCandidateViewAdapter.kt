/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2024 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.candidates.horizontal

import android.annotation.SuppressLint
import android.view.ViewGroup
import androidx.annotation.CallSuper
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.core.CandidateWord
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.candidates.CandidateItemUi
import org.fcitx.fcitx5.android.input.candidates.CandidateViewHolder
import splitties.dimensions.dp
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.wrapContent
import splitties.views.setPaddingDp

open class HorizontalCandidateViewAdapter(
    val theme: Theme,
    val highlightFirstItem: Boolean = false,
    val isSecondaryRow: Boolean = false
) : RecyclerView.Adapter<CandidateViewHolder>() {

    init {
        setHasStableIds(true)
    }

    var candidates: Array<CandidateWord> = arrayOf()
        private set

    private var origIndices: IntArray = IntArray(0)

    var total = -1
        private set

    var textSizeSp: Float = 16f

    var onAppended: ((start: Int, more: Array<CandidateWord>) -> Unit)? = null

    @SuppressLint("NotifyDataSetChanged")
    fun updateCandidates(data: Array<CandidateWord>, total: Int) {
        this.candidates = data
        this.origIndices = IntArray(data.size) { it }
        this.total = total
        notifyDataSetChanged()
    }

    /** mod: apply neural reranked display order while preserving true Fcitx candidate indices */
    @SuppressLint("NotifyDataSetChanged")
    fun applyRerankedOrder(reordered: Array<CandidateWord>, newOrigIndices: IntArray) {
        this.candidates = reordered
        this.origIndices = newOrigIndices
        notifyDataSetChanged()
    }

    /** mod: populate a row slice with explicit original Fcitx indices */
    @SuppressLint("NotifyDataSetChanged")
    fun updateSlice(data: Array<CandidateWord>, origIds: IntArray) {
        this.candidates = data
        this.origIndices = origIds
        this.total = data.size
        notifyDataSetChanged()
    }

    /** mod: append items with explicit original Fcitx indices to a row slice */
    fun appendSlice(more: Array<CandidateWord>, moreOrigIds: IntArray) {
        if (more.isEmpty()) return
        val start = candidates.size
        candidates += more
        origIndices += moreOrigIds
        total = candidates.size
        notifyItemRangeInserted(start, more.size)
    }

    /** mod: immutable snapshot of current display order and original Fcitx indices */
    fun snapshotOrder(): Pair<Array<CandidateWord>, IntArray> =
        candidates.copyOf() to origIndices.copyOf()

    /** mod: more candidates fetched while scrolling the bar (CandidateScrollLoader) */
    fun appendCandidates(more: Array<CandidateWord>) {
        val start = candidates.size
        candidates += more
        origIndices += IntArray(more.size) { start + it }
        notifyItemRangeInserted(start, more.size)
        onAppended?.invoke(start, more)
    }

    override fun getItemCount() = candidates.size

    override fun getItemId(position: Int) = candidates.getOrNull(position).hashCode().toLong()

    @CallSuper
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CandidateViewHolder {
        val ui = CandidateItemUi(parent.context, theme, textSizeSp)
        ui.root.apply {
            minimumWidth = dp(28)
            setPaddingDp(8, 0, 8, 0)
            layoutParams = RecyclerView.LayoutParams(wrapContent, matchParent)
        }
        return CandidateViewHolder(ui)
    }

    @CallSuper
    override fun onBindViewHolder(holder: CandidateViewHolder, position: Int) {
        val isPrimary = highlightFirstItem && position == 0
        val hPad = if (isPrimary) 10 else 8
        holder.ui.root.setPaddingDp(hPad, 0, hPad, 0)
        holder.ui.setTextSize(textSizeSp)
        holder.update(
            newIndex = origIndices.getOrElse(position) { position },
            newCandidate = candidates[position],
            isPrimary = isPrimary,
            isSecondary = isSecondaryRow
        )
    }

    @CallSuper
    override fun onViewRecycled(holder: CandidateViewHolder) {
        holder.clear()
    }

}
