/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.candidates.horizontal

import android.content.res.Configuration
import android.os.Build
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.LinearLayoutManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.CapabilityFlag
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.core.CandidateWord
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.core.InputMethodEntry
import org.fcitx.fcitx5.android.daemon.launchOnReady
import org.fcitx.fcitx5.android.data.ai.CandidateRerankerEngine
import org.fcitx.fcitx5.android.data.ai.RerankerPolicy
import org.fcitx.fcitx5.android.data.otp.OtpCodeManager
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.BooleanKey.ExpandedCandidatesEmpty
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.TransitionEvent.ExpandedCandidatesUpdated
import org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.candidates.CandidateViewHolder
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode.AlwaysFillWidth
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode.AutoFillWidth
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode.NeverFillWidth
import org.fcitx.fcitx5.android.input.keyboard.T9Pinyin
import org.fcitx.fcitx5.android.input.preedit.PreeditComponent
import org.fcitx.fcitx5.android.input.dependency.UniqueViewComponent
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.fcitx
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.inputView
import org.fcitx.fcitx5.android.input.dependency.theme
import org.mechdancer.dependency.manager.must
import splitties.dimensions.dp
import kotlin.math.max
import kotlin.math.min

private const val T9_CANDIDATES_PER_ROW = 5
private const val TWO_ROW_CANDIDATES_PER_ROW = 6
private const val CANDIDATE_ITEM_GAP_DP = 4
private const val TWO_ROW_VERTICAL_GAP_DP = 2

private fun secondaryRowTextSize(primarySp: Float): Float =
    min(primarySp - 1.5f, primarySp * 0.875f).coerceAtLeast(11f)

private fun isBottomBlockIndex(globalIdx: Int): Boolean =
    (globalIdx / TWO_ROW_CANDIDATES_PER_ROW) % 2 == 0

private fun bottomPosToGlobalIndex(pos: Int): Int {
    val block = pos / TWO_ROW_CANDIDATES_PER_ROW
    val offset = pos % TWO_ROW_CANDIDATES_PER_ROW
    return block * (TWO_ROW_CANDIDATES_PER_ROW * 2) + offset
}

private fun topPosToGlobalIndex(pos: Int): Int {
    val block = pos / TWO_ROW_CANDIDATES_PER_ROW
    val offset = pos % TWO_ROW_CANDIDATES_PER_ROW
    return block * (TWO_ROW_CANDIDATES_PER_ROW * 2) + TWO_ROW_CANDIDATES_PER_ROW + offset
}

class HorizontalCandidateComponent :
    UniqueViewComponent<HorizontalCandidateComponent, LinearLayout>(), InputBroadcastReceiver {

    private val context by manager.context()
    private val fcitx by manager.fcitx()
    private val theme by manager.theme()
    private val inputView by manager.inputView()
    private val service by manager.inputMethodService()
    private val bar: KawaiiBarComponent by manager.must()
    private val preedit: PreeditComponent by manager.must()

    private data class RerankedTopSnapshot(val preedit: String, val origIndex: Int, val text: String)

    private var fieldBlocked = false
    private var isChineseIme = true
    private var currentPreedit = ""
    private var currentClientPreedit = ""
    private var rerankJob: Job? = null
    private var prewarmJob: Job? = null
    @Volatile
    private var rerankedTop: RerankedTopSnapshot? = null

    fun rerankedTopIndexFor(preedit: String): Int {
        val snap = rerankedTop ?: return -1
        return if (snap.preedit == preedit && snap.origIndex > 0) snap.origIndex else -1
    }

    override fun onStartInput(info: EditorInfo, capFlags: CapabilityFlags) {
        val klass = info.inputType and InputType.TYPE_MASK_CLASS
        val variation = info.inputType and InputType.TYPE_MASK_VARIATION
        val isAccountOrSecret = (klass == InputType.TYPE_CLASS_TEXT && (
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
                variation == InputType.TYPE_TEXT_VARIATION_URI
            ))
        val noPersonalized = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            (info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        fieldBlocked = capFlags.has(CapabilityFlag.Password) ||
            noPersonalized ||
            OtpCodeManager.looksLikeCodeField(info) ||
            klass == InputType.TYPE_CLASS_NUMBER ||
            klass == InputType.TYPE_CLASS_PHONE ||
            isAccountOrSecret
        rerankJob?.cancel()
        prewarmJob?.cancel()
        rerankedTop = null
    }

    override fun onImeUpdate(ime: InputMethodEntry) {
        isChineseIme = ime.languageCode.startsWith("zh")
        if (!isChineseIme) {
            rerankJob?.cancel()
            rerankedTop = null
        }
    }

    override fun onClientPreeditUpdate(data: org.fcitx.fcitx5.android.core.FormattedText) {
        currentClientPreedit = data.toString()
    }

    override fun onInputPanelUpdate(data: FcitxEvent.InputPanelEvent.Data) {
        currentPreedit = data.preedit.toString()
        if (currentPreedit.isEmpty()) {
            rerankJob?.cancel()
            rerankedTop = null
        }
    }

    override fun onSelectionUpdate(start: Int, end: Int) {
        if (fieldBlocked || !isChineseIme || currentPreedit.isNotEmpty()) return
        if (!AppPrefs.getInstance().keyboard.candidateRerankEnabled.getValue()) return
        if (!CandidateRerankerEngine.isReady(context)) return
        prewarmJob?.cancel()
        prewarmJob = service.lifecycleScope.launch {
            delay(80)
            if (currentPreedit.isNotEmpty() || fieldBlocked) return@launch
            val before = runCatching {
                service.currentInputConnection?.getTextBeforeCursor(48, 0)?.toString()
            }.getOrNull().orEmpty()
            runCatching { CandidateRerankerEngine.prewarmContext(context, before) }
        }
    }

    private val fillStylePref by AppPrefs.getInstance().keyboard.horizontalCandidateStyle
    private val candidateFontSizePref by AppPrefs.getInstance().keyboard.candidateFontSize
    private val twoRowCandidatesPref by AppPrefs.getInstance().keyboard.twoRowCandidates

    // mod: the 九宫格 shows five candidates per row in single-row mode, like other nine-key keypads
    private val fillStyle get() = if (T9Pinyin.active) AutoFillWidth else fillStylePref
    private var isTwoRowActive = AppPrefs.getInstance().keyboard.twoRowCandidates.getValue()
    private val maxSpanCountPref by lazy {
        AppPrefs.getInstance().keyboard.run {
            if (context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT)
                expandedCandidateGridSpanCount
            else
                expandedCandidateGridSpanCountLandscape
        }
    }

    private fun maxSpanCount() = if (T9Pinyin.active) T9_CANDIDATES_PER_ROW else maxSpanCountPref.getValue()

    private var layoutMinWidth = 0
    private var layoutFlexGrow = 1f

    /**
     * mod: the candidates are one row that scrolls sideways (LinearLayoutManager). When they all fit
     * and [layoutFlexGrow] asks for it, a second layout pass widens them to fill the bar.
     */
    private var stretched = false

    // Since expanded candidate window is created once the expand button was clicked,
    // we need to replay the last offset
    private val _expandedCandidateOffset = MutableSharedFlow<Int>(
        replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    val expandedCandidateOffset = _expandedCandidateOffset.asSharedFlow()

    private fun refreshExpanded(childCount: Int) {
        _expandedCandidateOffset.tryEmit(childCount)
        bar.expandButtonStateMachine.push(
            ExpandedCandidatesUpdated,
            ExpandedCandidatesEmpty to (adapter.total == childCount)
        )
    }

    private fun createRowAdapter(
        highlightFirstItem: Boolean,
        isSecondaryRow: Boolean
    ): HorizontalCandidateViewAdapter =
        object : HorizontalCandidateViewAdapter(theme, highlightFirstItem, isSecondaryRow) {
            init {
                val primarySp = candidateFontSizePref.toFloat()
                textSizeSp = if (isSecondaryRow) secondaryRowTextSize(primarySp) else primarySp
            }

            override fun onBindViewHolder(holder: CandidateViewHolder, position: Int) {
                super.onBindViewHolder(holder, position)
                holder.itemView.minimumWidth = max(holder.itemView.dp(28), layoutMinWidth)
                holder.itemView.updateLayoutParams<RecyclerView.LayoutParams> {
                    width = RecyclerView.LayoutParams.WRAP_CONTENT
                    height = RecyclerView.LayoutParams.MATCH_PARENT
                }
                holder.itemView.setOnClickListener {
                    fcitx.launchOnReady { it.select(holder.idx) }
                }
                holder.itemView.setOnLongClickListener {
                    inputView.showCandidateActionMenu(holder.idx, holder.candidate.text, holder.ui.root)
                    true
                }
            }

            override fun onViewRecycled(holder: CandidateViewHolder) {
                holder.itemView.setOnClickListener(null)
                holder.itemView.setOnLongClickListener(null)
                super.onViewRecycled(holder)
            }
        }

    /** Canonical adapter holding all candidates in display order (used directly in 1-row mode & by expanded window). */
    val adapter: HorizontalCandidateViewAdapter by lazy {
        createRowAdapter(highlightFirstItem = true, isSecondaryRow = false).apply {
            onAppended = { start, more ->
                if (isTwoRowActive) appendToTwoRows(start, more)
            }
        }
    }

    private val bottomAdapter: HorizontalCandidateViewAdapter by lazy {
        createRowAdapter(highlightFirstItem = true, isSecondaryRow = false)
    }
    private val topAdapter: HorizontalCandidateViewAdapter by lazy {
        createRowAdapter(highlightFirstItem = false, isSecondaryRow = true)
    }

    private fun refreshExpandedForTwoRows() {
        val totalLoaded = adapter.candidates.size
        if (totalLoaded <= 0) {
            refreshExpanded(0)
            return
        }
        val bLast = bottomLayoutManager.findLastCompletelyVisibleItemPosition()
        val tLast = topLayoutManager.findLastCompletelyVisibleItemPosition()
        val bAllFit = bLast >= bottomAdapter.itemCount - 1
        val tAllFit = topAdapter.itemCount == 0 || tLast >= topAdapter.itemCount - 1
        if (bAllFit && tAllFit) {
            refreshExpanded(totalLoaded)
            return
        }
        val bNextPos = if (bLast >= 0) bLast + 1 else 0
        val tNextPos = if (tLast >= 0) tLast + 1 else 0
        val bFirstUnseen = if (bNextPos < bottomAdapter.itemCount) bottomPosToGlobalIndex(bNextPos) else totalLoaded
        val tFirstUnseen = if (tNextPos < topAdapter.itemCount) topPosToGlobalIndex(tNextPos) else totalLoaded
        refreshExpanded(minOf(bFirstUnseen, tFirstUnseen).coerceIn(1, totalLoaded))
    }

    private val bottomLayoutManager: LinearLayoutManager by lazy {
        object : LinearLayoutManager(context, HORIZONTAL, false) {
            override fun onLayoutCompleted(state: RecyclerView.State) {
                super.onLayoutCompleted(state)
                if (isTwoRowActive) {
                    refreshExpandedForTwoRows()
                    return
                }
                val cnt = childCount
                if (layoutFlexGrow > 0f && !stretched && cnt > 0 && cnt == itemCount) {
                    // everything fits: spread the free space over the candidates (once; changing
                    // LayoutParams here lays out again and calls this again)
                    var used = 0
                    for (i in 0 until cnt) used += getDecoratedMeasuredWidth(getChildAt(i)!!)
                    val extra = width - paddingLeft - paddingRight - used
                    if (extra > 0) {
                        stretched = true
                        val baseAdd = extra / cnt
                        val remainder = extra % cnt
                        for (i in 0 until cnt) {
                            val child = getChildAt(i)!!
                            val add = baseAdd + if (i < remainder) 1 else 0
                            child.updateLayoutParams<RecyclerView.LayoutParams> {
                                width = child.measuredWidth + add
                            }
                        }
                        return
                    }
                }
                // the expanded list continues after the candidates fully in view
                refreshExpanded(findLastCompletelyVisibleItemPosition() + 1)
            }
        }
    }

    private val topLayoutManager: LinearLayoutManager by lazy {
        object : LinearLayoutManager(context, HORIZONTAL, false) {
            override fun onLayoutCompleted(state: RecyclerView.State) {
                super.onLayoutCompleted(state)
                if (isTwoRowActive) refreshExpandedForTwoRows()
            }
        }
    }

    private fun syncTwoRowSlices() {
        val (words, origIds) = adapter.snapshotOrder()
        val bWords = ArrayList<CandidateWord>((words.size + TWO_ROW_CANDIDATES_PER_ROW) / 2)
        val bIds = ArrayList<Int>((words.size + TWO_ROW_CANDIDATES_PER_ROW) / 2)
        val tWords = ArrayList<CandidateWord>(words.size / 2)
        val tIds = ArrayList<Int>(words.size / 2)
        for (i in words.indices) {
            if (isBottomBlockIndex(i)) {
                bWords.add(words[i]); bIds.add(origIds[i])
            } else {
                tWords.add(words[i]); tIds.add(origIds[i])
            }
        }
        val primarySp = adapter.textSizeSp
        bottomAdapter.textSizeSp = primarySp
        topAdapter.textSizeSp = secondaryRowTextSize(primarySp)
        bottomAdapter.updateSlice(bWords.toTypedArray(), bIds.toIntArray())
        topAdapter.updateSlice(tWords.toTypedArray(), tIds.toIntArray())
    }

    private fun appendToTwoRows(start: Int, more: Array<CandidateWord>) {
        if (more.isEmpty()) return
        val bWords = ArrayList<CandidateWord>(more.size)
        val bIds = ArrayList<Int>(more.size)
        val tWords = ArrayList<CandidateWord>(more.size)
        val tIds = ArrayList<Int>(more.size)
        for (i in more.indices) {
            val idx = start + i
            if (isBottomBlockIndex(idx)) {
                bWords.add(more[i]); bIds.add(idx)
            } else {
                tWords.add(more[i]); tIds.add(idx)
            }
        }
        if (bWords.isNotEmpty()) bottomAdapter.appendSlice(bWords.toTypedArray(), bIds.toIntArray())
        if (tWords.isNotEmpty()) topAdapter.appendSlice(tWords.toTypedArray(), tIds.toIntArray())
    }

    @Suppress("NotifyDataSetChanged")
    fun refreshLayoutStyle() {
        val wantTwoRow = twoRowCandidatesPref
        val wantPrimarySize = candidateFontSizePref.toFloat()
        val wantSecondarySize = secondaryRowTextSize(wantPrimarySize)
        val sizeChanged = adapter.textSizeSp != wantPrimarySize
        adapter.textSizeSp = wantPrimarySize
        bottomAdapter.textSizeSp = wantPrimarySize
        topAdapter.textSizeSp = wantSecondarySize
        val modeChanged = isTwoRowActive != wantTwoRow
        if (modeChanged) {
            isTwoRowActive = wantTwoRow
            topRecyclerView.visibility = if (isTwoRowActive) View.VISIBLE else View.GONE
            bottomRecyclerView.adapter = if (isTwoRowActive) bottomAdapter else adapter
            if (isTwoRowActive) {
                layoutMinWidth = twoRowSlotMinWidth(bottomRecyclerView.width)
                layoutFlexGrow = 0f
                syncTwoRowSlices()
            } else {
                updateSingleRowLayoutParams(adapter.candidates.size)
            }
        }
        if ((modeChanged || sizeChanged) && adapter.candidates.isNotEmpty()) {
            stretched = false
            if (isTwoRowActive) {
                syncTwoRowSlices()
                topRecyclerView.scrollToPosition(0)
                bottomRecyclerView.scrollToPosition(0)
            } else {
                adapter.notifyDataSetChanged()
                bottomRecyclerView.scrollToPosition(0)
            }
        }
    }

    private val itemGapPx by lazy { context.dp(CANDIDATE_ITEM_GAP_DP) }

    private fun twoRowSlotMinWidth(w: Int): Int {
        val avail = w - bottomRecyclerView.paddingLeft - bottomRecyclerView.paddingRight
        if (avail <= 0) return 0
        val totalGaps = itemGapPx * (TWO_ROW_CANDIDATES_PER_ROW - 1)
        return max(0, (avail - totalGaps) / TWO_ROW_CANDIDATES_PER_ROW)
    }

    private fun singleRowAutoMinWidth(w: Int, maxSpanCount: Int): Int {
        val avail = w - bottomRecyclerView.paddingLeft - bottomRecyclerView.paddingRight
        if (avail <= 0 || maxSpanCount <= 0) return 0
        val totalGaps = itemGapPx * (maxSpanCount - 1)
        val perSlot = max(0, (avail - totalGaps) / maxSpanCount)
        return if (T9Pinyin.active) perSlot else minOf(perSlot, context.dp(42))
    }

    private fun updateSingleRowLayoutParams(candidateCount: Int) {
        val maxSpanCount = maxSpanCount()
        when (fillStyle) {
            NeverFillWidth -> {
                layoutMinWidth = 0
                layoutFlexGrow = 0f
            }
            AutoFillWidth -> {
                layoutMinWidth = singleRowAutoMinWidth(bottomRecyclerView.width, maxSpanCount)
                layoutFlexGrow = if (candidateCount < maxSpanCount) 0f else 1f
            }
            AlwaysFillWidth -> {
                layoutMinWidth = 0
                layoutFlexGrow = 1f
            }
        }
    }

    private fun applyMinWidthToChildren(rv: RecyclerView) {
        val minW = max(rv.dp(28), layoutMinWidth)
        var changed = false
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            if (child.minimumWidth != minW) {
                child.minimumWidth = minW
                changed = true
            }
        }
        if (changed) {
            rv.post { rv.requestLayout() }
        }
    }

    private var syncingScroll = false

    private val scrollLoader by lazy { CandidateScrollLoader(fcitx, adapter) }

    private val topRecyclerView: RecyclerView by lazy {
        RecyclerView(context).apply {
            itemAnimator = null
            clipToPadding = false
            setPaddingRelative(context.dp(6), 0, context.dp(4), 0)
            adapter = topAdapter
            layoutManager = topLayoutManager
            addItemDecoration(CandidateDividerDecoration(itemGapPx))
            addOnScrollListener(scrollLoader)
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (!isTwoRowActive || dx == 0 || syncingScroll) return
                    syncingScroll = true
                    bottomRecyclerView.scrollBy(dx, 0)
                    syncingScroll = false
                }
            })
            org.fcitx.fcitx5.android.input.glass.Glass.attachScrollInvalidator(this, theme)
            visibility = if (isTwoRowActive) View.VISIBLE else View.GONE
        }
    }

    private val bottomRecyclerView: RecyclerView by lazy {
        object : RecyclerView(context) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                val newMinWidth = when {
                    isTwoRowActive -> twoRowSlotMinWidth(w)
                    fillStyle == AutoFillWidth -> singleRowAutoMinWidth(w, maxSpanCount())
                    else -> return
                }
                if (newMinWidth != layoutMinWidth) {
                    layoutMinWidth = newMinWidth
                    if (isTwoRowActive) {
                        applyMinWidthToChildren(topRecyclerView)
                    }
                    applyMinWidthToChildren(this)
                }
            }
        }.apply {
            id = R.id.candidate_view
            itemAnimator = null
            clipToPadding = false
            setPaddingRelative(context.dp(6), 0, context.dp(4), 0)
            adapter = if (isTwoRowActive) bottomAdapter else this@HorizontalCandidateComponent.adapter
            layoutManager = bottomLayoutManager
            addItemDecoration(CandidateDividerDecoration(itemGapPx))
            addOnScrollListener(scrollLoader)
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (!isTwoRowActive || dx == 0 || syncingScroll) return
                    syncingScroll = true
                    topRecyclerView.scrollBy(dx, 0)
                    syncingScroll = false
                }
            })
            org.fcitx.fcitx5.android.input.glass.Glass.attachScrollInvalidator(this, theme)
        }
    }

    override val view: LinearLayout by lazy {
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                topRecyclerView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.46f).apply {
                    bottomMargin = context.dp(TWO_ROW_VERTICAL_GAP_DP)
                }
            )
            addView(
                bottomRecyclerView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.54f)
            )
        }
    }

    override fun onCandidateUpdate(data: FcitxEvent.CandidateListEvent.Data) {
        val candidates = data.candidates
        val total = data.total
        adapter.textSizeSp = candidateFontSizePref.toFloat()
        if (isTwoRowActive) {
            layoutMinWidth = twoRowSlotMinWidth(bottomRecyclerView.width)
            layoutFlexGrow = 0f
        } else {
            updateSingleRowLayoutParams(candidates.size)
        }
        rerankJob?.cancel()
        rerankedTop = null
        stretched = false
        adapter.updateCandidates(candidates, total)
        if (isTwoRowActive) {
            syncTwoRowSlices()
            topRecyclerView.scrollToPosition(0)
            bottomRecyclerView.scrollToPosition(0)
        } else {
            // mod: a new list starts scrolled to its first candidate
            bottomRecyclerView.scrollToPosition(0)
        }
        // empty candidates don't trigger `onLayoutCompleted()`
        if (candidates.isEmpty()) {
            refreshExpanded(0)
        } else {
            scheduleRerank(candidates)
        }
    }

    private fun scheduleRerank(candidates: Array<CandidateWord>) {
        if (!AppPrefs.getInstance().keyboard.candidateRerankEnabled.getValue()) return
        if (fieldBlocked || !isChineseIme || candidates.size < 2) return
        val preeditSnapshot = currentPreedit
        if (preeditSnapshot.isEmpty() || !CandidateRerankerEngine.isReady(context)) return

        rerankJob = service.lifecycleScope.launch {
            val rawEditorBefore = runCatching {
                service.currentInputConnection?.getTextBeforeCursor(48, 0)?.toString()
            }.getOrNull().orEmpty()
            val editorBefore = RerankerPolicy.stripComposingSuffix(rawEditorBefore, currentClientPreedit)
            val hanziPrefix = RerankerPolicy.extractHanziPreeditPrefix(preeditSnapshot)
            val fullCtx = editorBefore + hanziPrefix
            val res = try {
                CandidateRerankerEngine.rerank(context, fullCtx, candidates)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return@launch

            if (adapter.candidates !== candidates) return@launch
            if (currentPreedit != preeditSnapshot) return@launch
            // Anti-flicker SLA: ignore late updates or if user already scrolled horizontally
            if (res.elapsedMs > 65L) return@launch
            val scrolledRight = bottomLayoutManager.findFirstCompletelyVisibleItemPosition() > 0 ||
                (isTwoRowActive && topLayoutManager.findFirstCompletelyVisibleItemPosition() > 0)
            if (scrolledRight) return@launch

            stretched = false
            adapter.applyRerankedOrder(res.reorderedCandidates, res.reorderedOrigIndices)
            if (isTwoRowActive) {
                syncTwoRowSlices()
                topRecyclerView.scrollToPosition(0)
                bottomRecyclerView.scrollToPosition(0)
            } else {
                bottomRecyclerView.scrollToPosition(0)
            }
            preedit.onRerankedFirstCandidate(res.reorderedCandidates[0])
            rerankedTop = RerankedTopSnapshot(
                preedit = preeditSnapshot,
                origIndex = res.topOrigIndex,
                text = res.reorderedCandidates[0].text
            )
        }
    }
}
