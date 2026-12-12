/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.preedit

import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.core.Action
import org.fcitx.fcitx5.android.core.CapabilityFlag
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.core.FcitxKeyMapping
import org.fcitx.fcitx5.android.core.FormattedText
import org.fcitx.fcitx5.android.core.InputMethodEntry
import org.fcitx.fcitx5.android.core.KeyStates
import org.fcitx.fcitx5.android.core.KeySym
import org.fcitx.fcitx5.android.data.ai.PinyinTypoEngine
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.fcitx
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.input.keyboard.RimeT9
import org.fcitx.fcitx5.android.input.keyboard.T9Pinyin
import org.mechdancer.dependency.Dependent
import org.mechdancer.dependency.UniqueComponent
import org.mechdancer.dependency.manager.ManagedHandler
import org.mechdancer.dependency.manager.managedHandler
import org.mechdancer.dependency.manager.must
import splitties.dimensions.dp
import splitties.views.backgroundColor
import splitties.views.horizontalPadding

class PreeditComponent : UniqueComponent<PreeditComponent>(), Dependent, InputBroadcastReceiver,
    ManagedHandler by managedHandler() {

    private val context by manager.context()
    private val theme by manager.theme()
    private val fcitx by manager.fcitx()
    private val service by manager.inputMethodService()
    private val bar: KawaiiBarComponent by manager.must()
    private val prefs = AppPrefs.getInstance()

    val ui by lazy {
        val keyBorder = ThemeManager.prefs.keyBorder.getValue()
        val bkgColor =
            if (!keyBorder && theme is Theme.Builtin) theme.barColor else theme.backgroundColor
        PreeditUi(context, theme, setupTextView = {
            background = org.fcitx.fcitx5.android.input.glass.Glass.candidateBackground(
                this, theme, dp(6f), bkgColor
            ) ?: android.graphics.drawable.ColorDrawable(bkgColor)
            if (org.fcitx.fcitx5.android.input.glass.Glass.style(theme).let { it.enabled && it.targetCandidates }) {
                setPadding(dp(8), dp(2), dp(8), dp(2))
            } else {
                horizontalPadding = dp(8)
            }
        }).apply {
            // TODO make it customizable
            root.alpha = if (org.fcitx.fcitx5.android.input.glass.Glass.style(theme).let { it.enabled && it.targetCandidates }) 1f else 0.8f
            root.visibility = View.INVISIBLE
        }
    }

    // mod: on the 九宫格 the preedit shows the first candidate's pinyin instead of digits;
    // when PreeditTone is enabled, tone marks are added based on the first candidate
    private var lastPanel = FcitxEvent.InputPanelEvent.Data()
    private var firstCandidate: CandidateWordAlias? = null

    private var isChineseIme = true
    private var isFullPinyinSchema = true
    private var fieldBlocked = false
    private var typoJob: Job? = null
    private var undoPair: Pair<String, String>? = null
    private var pendingReplacementTarget: String? = null
    private var pendingReplacementTimeout: Job? = null

    private fun updateTypoPill(label: String?, onClick: (() -> Unit)?) {
        ui.updateTypoPill(label, onClick)
        bar.updateTypoPill(label, onClick)
    }

    private fun beginPendingReplacement(target: String) {
        pendingReplacementTarget = target
        pendingReplacementTimeout?.cancel()
        pendingReplacementTimeout = service.lifecycleScope.launch {
            delay(600)
            if (pendingReplacementTarget == target) {
                pendingReplacementTarget = null
            }
        }
    }

    private fun clearPendingReplacement() {
        pendingReplacementTarget = null
        pendingReplacementTimeout?.cancel()
        pendingReplacementTimeout = null
    }

    override fun onStartInput(info: EditorInfo, capFlags: CapabilityFlags) {
        val klass = info.inputType and InputType.TYPE_MASK_CLASS
        val variation = info.inputType and InputType.TYPE_MASK_VARIATION
        fieldBlocked = capFlags.has(CapabilityFlag.Password) ||
            klass == InputType.TYPE_CLASS_NUMBER ||
            klass == InputType.TYPE_CLASS_PHONE ||
            (klass == InputType.TYPE_CLASS_TEXT && (
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
                    variation == InputType.TYPE_TEXT_VARIATION_URI
                ))
        typoJob?.cancel()
        clearPendingReplacement()
        undoPair = null
        updateTypoPill(null, null)
        PinyinTypoEngine.resetSession()
    }

    override fun onImeUpdate(ime: InputMethodEntry) {
        isChineseIme = ime.languageCode.startsWith("zh")
        if (!isChineseIme) {
            typoJob?.cancel()
            clearPendingReplacement()
            undoPair = null
            updateTypoPill(null, null)
        }
    }

    override fun onStatusAreaUpdate(actions: Array<Action>) {
        val schema = RimeT9.currentSchema(actions) ?: return
        isFullPinyinSchema = NON_FULL_PINYIN_SCHEMAS.none { schema.contains(it, ignoreCase = true) }
    }

    override fun onCandidateUpdate(data: FcitxEvent.CandidateListEvent.Data) {
        firstCandidate = data.candidates.firstOrNull()
        if (T9Pinyin.active || PreeditTone.enabled) show(lastPanel)
    }

    /** mod: keep tone-marked preedit / T9 display synced when neural reranker promotes a new #0 */
    fun onRerankedFirstCandidate(candidate: CandidateWordAlias) {
        if (firstCandidate?.text == candidate.text && firstCandidate?.comment == candidate.comment) return
        firstCandidate = candidate
        if ((T9Pinyin.active || PreeditTone.enabled) && lastPanel.preedit.isNotEmpty()) {
            show(lastPanel)
        }
    }

    override fun onInputPanelUpdate(data: FcitxEvent.InputPanelEvent.Data) {
        lastPanel = data
        show(data)
        scheduleTypoCheck(data)
    }

    private fun scheduleTypoCheck(data: FcitxEvent.InputPanelEvent.Data) {
        typoJob?.cancel()
        val rawPreedit = data.preedit.toString()
        val cursor = data.preedit.cursor
        val tail = PinyinTypoEngine.extractAsciiTail(rawPreedit)

        val pending = pendingReplacementTarget
        if (pending != null) {
            if (tail == pending) {
                clearPendingReplacement()
            } else {
                // Intermediate backspace / re-typing while applying correction or undo
                return
            }
        }

        if (cursor in 0 until rawPreedit.length) {
            updateTypoPill(null, null)
            return
        }
        if (rawPreedit.isEmpty() || tail.isEmpty()) {
            undoPair = null
            updateTypoPill(null, null)
            if (rawPreedit.isEmpty()) PinyinTypoEngine.resetSession()
            return
        }

        val currentUndo = undoPair
        if (currentUndo != null) {
            val (corrected, original) = currentUndo
            if (tail.startsWith(corrected)) {
                updateTypoPill("撤销: $original") {
                    PinyinTypoEngine.suppressAutoCorrectForSession()
                    undoPair = null
                    updateTypoPill(null, null)
                    val curTail = PinyinTypoEngine.extractAsciiTail(lastPanel.preedit.toString())
                    if (curTail.startsWith(corrected)) {
                        val restored = original + curTail.removePrefix(corrected)
                        beginPendingReplacement(restored)
                        replacePreeditTail(curTail, restored)
                    }
                }
                if (tail == corrected) return
            } else {
                undoPair = null
                updateTypoPill(null, null)
            }
        } else {
            updateTypoPill(null, null)
        }

        val kb = prefs.keyboard
        if (!kb.pinyinTypoEnabled.getValue() ||
            T9Pinyin.active ||
            !isChineseIme ||
            !isFullPinyinSchema ||
            fieldBlocked ||
            tail.length < 3 ||
            !PinyinTypoEngine.isReady(context)
        ) return

        val touchAware = kb.pinyinTypoTouchAware.getValue()
        val autoCorrect = kb.pinyinTypoAutoCorrect.getValue()
        typoJob = service.lifecycleScope.launch {
            delay(45)
            val decision = try {
                PinyinTypoEngine.evaluate(context, tail, touchAware = touchAware, autoCorrect = autoCorrect)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return@launch

            // Re-verify preedit didn't change while running inference
            if (PinyinTypoEngine.extractAsciiTail(lastPanel.preedit.toString()) != tail) return@launch

            when (decision) {
                is PinyinTypoEngine.TypoDecision.AutoCorrect -> {
                    undoPair = decision.corrected to decision.original
                    beginPendingReplacement(decision.corrected)
                    updateTypoPill(null, null)
                    replacePreeditTail(decision.original, decision.corrected)
                }
                is PinyinTypoEngine.TypoDecision.Suggest -> {
                    if (undoPair == null) {
                        updateTypoPill("→ ${decision.corrected}") {
                            undoPair = decision.corrected to decision.original
                            beginPendingReplacement(decision.corrected)
                            updateTypoPill(null, null)
                            replacePreeditTail(decision.original, decision.corrected)
                        }
                    }
                }
            }
        }
    }

    private fun replacePreeditTail(expectedTail: String, replacement: String) {
        service.postFcitxJob {
            val actualTail = PinyinTypoEngine.extractAsciiTail(inputPanelCached.preedit.toString())
            if (actualTail != expectedTail) {
                service.lifecycleScope.launch {
                    clearPendingReplacement()
                    undoPair = null
                    updateTypoPill(null, null)
                }
                return@postFcitxJob
            }
            repeat(expectedTail.length) {
                sendKey(KeySym(FcitxKeyMapping.FcitxKey_BackSpace), KeyStates.Virtual)
            }
            replacement.forEach { ch ->
                sendKey(ch, KeyStates.Virtual.states)
            }
            PinyinTypoEngine.onPreeditReplaced(expectedTail, replacement)
        }
    }

    private fun show(data: FcitxEvent.InputPanelEvent.Data) {
        val candidate = firstCandidate
        val pinyin = if (T9Pinyin.active)
            T9Pinyin.displayPreedit(
                data.preedit.toString(),
                data.preedit.cursor.takeIf { it >= 0 } ?: data.preedit.toString().length,
                candidate?.comment
            ) else null
        val base = if (pinyin == null) data
        else data.copy(preedit = FormattedText(arrayOf(pinyin.first), intArrayOf(0), pinyin.second))
        val toned = if (PreeditTone.enabled && base.preedit.isNotEmpty()) {
            PreeditTone.ensureLoaded { if (lastPanel.preedit.isNotEmpty()) show(lastPanel) }
            base.copy(preedit = PreeditTone.apply(base.preedit, candidate?.text))
        } else base
        ui.update(toned)
        ui.root.visibility = if (ui.visible) View.VISIBLE else View.INVISIBLE
    }

    companion object {
        private val NON_FULL_PINYIN_SCHEMAS = listOf(
            "双拼", "五笔", "仓颉", "笔画", "注音", "九键", "九宮", "九宫", "T9"
        )
    }
}

private typealias CandidateWordAlias = org.fcitx.fcitx5.android.core.CandidateWord
