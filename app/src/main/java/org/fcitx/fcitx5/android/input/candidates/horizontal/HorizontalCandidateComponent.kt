/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.candidates.horizontal

import android.content.res.Configuration
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.os.Build
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.StaggeredGridLayoutManager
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

private const val T9_CANDIDATES_PER_ROW = 5

class HorizontalCandidateComponent :
    UniqueViewComponent<HorizontalCandidateComponent, RecyclerView>(), InputBroadcastReceiver {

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

    val adapter: HorizontalCandidateViewAdapter by lazy {
        object : HorizontalCandidateViewAdapter(theme) {
            init {
                textSizeSp = candidateFontSizePref.toFloat()
            }

            override fun onBindViewHolder(holder: CandidateViewHolder, position: Int) {
                super.onBindViewHolder(holder, position)
                holder.itemView.minimumWidth = max(holder.itemView.dp(28), layoutMinWidth)
                holder.itemView.updateLayoutParams<RecyclerView.LayoutParams> {
                    width = RecyclerView.LayoutParams.WRAP_CONTENT
                    height = RecyclerView.LayoutParams.MATCH_PARENT
                }
                // mod: two-row bar is flipped vertically (see applyRowFlip); flip items back upright
                holder.itemView.scaleY = if (isTwoRowActive) -1f else 1f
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
    }

    private val singleRowLayoutManager: LinearLayoutManager by lazy {
        object : LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false) {
            override fun onLayoutCompleted(state: RecyclerView.State) {
                super.onLayoutCompleted(state)
                val cnt = childCount
                if (layoutFlexGrow > 0f && !stretched && cnt > 0 && cnt == itemCount) {
                    // everything fits: spread the free space over the candidates (once; changing
                    // LayoutParams here lays out again and calls this again)
                    var used = 0
                    for (i in 0 until cnt) used += getDecoratedMeasuredWidth(getChildAt(i)!!)
                    val extra = width - paddingLeft - paddingRight - used
                    if (extra > 0) {
                        stretched = true
                        for (i in 0 until cnt) {
                            val child = getChildAt(i)!!
                            child.updateLayoutParams<RecyclerView.LayoutParams> {
                                width = child.measuredWidth + extra / cnt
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

    private val twoRowLayoutManager: StaggeredGridLayoutManager by lazy {
        object : StaggeredGridLayoutManager(2, HORIZONTAL) {
            init {
                gapStrategy = GAP_HANDLING_NONE
            }

            override fun onLayoutCompleted(state: RecyclerView.State?) {
                super.onLayoutCompleted(state)
                val count = itemCount
                if (count <= 0) {
                    refreshExpanded(0)
                    return
                }
                val lastPositions = findLastCompletelyVisibleItemPositions(null).filter { it >= 0 }
                if (lastPositions.isEmpty()) {
                    refreshExpanded(0)
                    return
                }
                val maxPos = lastPositions.max()
                val minPos = lastPositions.min()
                val visibleCount = if (maxPos >= count - 1 && (minPos >= count - 2 || count <= 1)) {
                    count
                } else {
                    (minPos + 1).coerceAtLeast(1)
                }
                refreshExpanded(visibleCount)
            }
        }
    }

    private val activeLayoutManager: RecyclerView.LayoutManager
        get() = if (isTwoRowActive) twoRowLayoutManager else singleRowLayoutManager

    /**
     * mod: StaggeredGridLayoutManager always fills the top row first. Flipping the bar vertically
     * (and each item back, in onBindViewHolder) puts the first / most frequent candidates on the
     * bottom row, nearer the keys. Touches and popup anchors follow the view transforms.
     */
    private fun applyRowFlip() {
        val flip = if (isTwoRowActive) -1f else 1f
        view.scaleY = flip
        for (i in 0 until view.childCount) view.getChildAt(i).scaleY = flip
    }

    @Suppress("NotifyDataSetChanged")
    fun refreshLayoutStyle() {
        val wantTwoRow = twoRowCandidatesPref
        val wantSize = candidateFontSizePref.toFloat()
        val sizeChanged = adapter.textSizeSp != wantSize
        adapter.textSizeSp = wantSize
        val modeChanged = isTwoRowActive != wantTwoRow
        if (modeChanged) {
            isTwoRowActive = wantTwoRow
            view.layoutManager = activeLayoutManager
            applyRowFlip()
            if (isTwoRowActive) {
                layoutMinWidth = 0
                layoutFlexGrow = 0f
                twoRowLayoutManager.invalidateSpanAssignments()
            }
        }
        if ((modeChanged || sizeChanged) && adapter.itemCount > 0) {
            stretched = false
            adapter.notifyDataSetChanged()
            view.scrollToPosition(0)
        }
    }

    private val dividerDrawable by lazy {
        ShapeDrawable(RectShape()).apply {
            val intrinsicSize = max(1, context.dp(1))
            intrinsicWidth = intrinsicSize
            intrinsicHeight = intrinsicSize
            paint.color = theme.dividerColor
        }
    }

    private fun singleRowAutoMinWidth(w: Int, maxSpanCount: Int): Int {
        val perSlot = w / maxSpanCount - dividerDrawable.intrinsicWidth
        return if (T9Pinyin.active) perSlot else minOf(perSlot, view.dp(42))
    }

    override val view by lazy {
        object : RecyclerView(context) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (!isTwoRowActive && fillStyle == AutoFillWidth) {
                    layoutMinWidth = singleRowAutoMinWidth(w, maxSpanCount())
                }
            }
        }.apply {
            id = R.id.candidate_view
            itemAnimator = null
            adapter = this@HorizontalCandidateComponent.adapter
            layoutManager = activeLayoutManager
            addItemDecoration(CandidateDividerDecoration(dividerDrawable))
            addOnScrollListener(CandidateScrollLoader(fcitx, this@HorizontalCandidateComponent.adapter))
            org.fcitx.fcitx5.android.input.glass.Glass.attachScrollInvalidator(this, theme)
            scaleY = if (isTwoRowActive) -1f else 1f
        }
    }

    override fun onCandidateUpdate(data: FcitxEvent.CandidateListEvent.Data) {
        val candidates = data.candidates
        val total = data.total
        val maxSpanCount = maxSpanCount()
        adapter.textSizeSp = candidateFontSizePref.toFloat()
        if (isTwoRowActive) {
            layoutMinWidth = 0
            layoutFlexGrow = 0f
            twoRowLayoutManager.invalidateSpanAssignments()
        } else {
            when (fillStyle) {
                NeverFillWidth -> {
                    layoutMinWidth = 0
                    layoutFlexGrow = 0f
                }
                AutoFillWidth -> {
                    layoutMinWidth = singleRowAutoMinWidth(view.width, maxSpanCount)
                    layoutFlexGrow = if (candidates.size < maxSpanCount) 0f else 1f
                }
                AlwaysFillWidth -> {
                    layoutMinWidth = 0
                    layoutFlexGrow = 1f
                }
            }
        }
        rerankJob?.cancel()
        rerankedTop = null
        stretched = false
        adapter.updateCandidates(candidates, total)
        // mod: a new list starts scrolled to its first candidate
        view.scrollToPosition(0)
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
            val editorBefore = runCatching {
                service.currentInputConnection?.getTextBeforeCursor(48, 0)?.toString()
            }.getOrNull().orEmpty()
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
            val scrolledRight = when (val lm = view.layoutManager) {
                is LinearLayoutManager -> lm.findFirstCompletelyVisibleItemPosition() > 0
                is StaggeredGridLayoutManager -> (lm.findFirstCompletelyVisibleItemPositions(null).filter { it >= 0 }.minOrNull() ?: 0) > 0
                else -> false
            }
            if (scrolledRight) return@launch

            stretched = false
            if (isTwoRowActive) twoRowLayoutManager.invalidateSpanAssignments()
            adapter.applyRerankedOrder(res.reorderedCandidates, res.reorderedOrigIndices)
            view.scrollToPosition(0)
            preedit.onRerankedFirstCandidate(res.reorderedCandidates[0])
            rerankedTop = RerankedTopSnapshot(
                preedit = preeditSnapshot,
                origIndex = res.topOrigIndex,
                text = res.reorderedCandidates[0].text
            )
        }
    }
}
