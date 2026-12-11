/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Unified background warmup and memory-pressure governance for offline ONNX models.
 */
package org.fcitx.fcitx5.android.data.ai

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.data.prefs.AppPrefs

object AiMemoryTrimPolicy {
    // Values mirror android.content.ComponentCallbacks2 so unit tests stay pure-JVM.
    const val TRIM_MEMORY_RUNNING_LOW = 10
    const val TRIM_MEMORY_RUNNING_CRITICAL = 15
    const val TRIM_MEMORY_UI_HIDDEN = 20
    const val TRIM_MEMORY_BACKGROUND = 40
    const val TRIM_MEMORY_MODERATE = 60
    const val TRIM_MEMORY_COMPLETE = 80

    enum class TrimAction {
        NONE,
        RELEASE_PREDICT,
        RELEASE_PREDICT_AND_TYPO,
        RELEASE_ALL
    }

    /**
     * Maps an Android `onTrimMemory(level)` signal to a tiered release plan.
     * Note: `TRIM_MEMORY_UI_HIDDEN` (20) > `TRIM_MEMORY_RUNNING_CRITICAL` (15), so
     * levels are matched explicitly rather than by a single monotonic threshold.
     */
    fun actionForTrimLevel(level: Int): TrimAction = when {
        level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_COMPLETE ->
            TrimAction.RELEASE_ALL
        level == TRIM_MEMORY_RUNNING_LOW || level >= TRIM_MEMORY_BACKGROUND ->
            TrimAction.RELEASE_PREDICT_AND_TYPO
        level == TRIM_MEMORY_UI_HIDDEN ->
            TrimAction.RELEASE_PREDICT
        else ->
            TrimAction.NONE
    }
}

object AiModelLifecycle {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val warmupLock = Any()
    private var warmupJob: Job? = null

    @Volatile
    private var extractedOnce = false

    /**
     * Triggered when the soft keyboard opens. Pre-extracts bundled model assets off the main
     * thread once per process and warms the latency-critical reranker session so the very first
     * word typed hits the neural reranker within its 65 ms anti-flicker SLA.
     */
    fun onInputViewStarted(ctx: Context) {
        val appCtx = ctx.applicationContext
        val rerankEnabled = runCatching {
            AppPrefs.getInstance().keyboard.candidateRerankEnabled.getValue()
        }.getOrDefault(false)
        if (extractedOnce && (!rerankEnabled || CandidateRerankerEngine.isSessionLoaded())) {
            return
        }
        synchronized(warmupLock) {
            if (warmupJob?.isActive == true) return
            warmupJob = scope.launch {
                if (!extractedOnce) {
                    val kb = runCatching { AppPrefs.getInstance().keyboard }.getOrNull()
                    if (kb == null || kb.candidateRerankEnabled.getValue()) {
                        runCatching { CandidateRerankerEngine.preExtractIfNeeded(appCtx) }
                    }
                    if (kb == null || kb.pinyinTypoEnabled.getValue()) {
                        runCatching { PinyinTypoEngine.preExtractIfNeeded(appCtx) }
                    }
                    if (kb == null || kb.aiPredictAuto.getValue()) {
                        runCatching { OfflinePredict.preExtractIfNeeded(appCtx) }
                    }
                    extractedOnce = true
                }
                if (rerankEnabled && CandidateRerankerEngine.isReady(appCtx)) {
                    runCatching { CandidateRerankerEngine.warmup(appCtx) }
                }
            }
        }
    }

    fun onTrimMemory(level: Int) {
        when (AiMemoryTrimPolicy.actionForTrimLevel(level)) {
            AiMemoryTrimPolicy.TrimAction.NONE -> Unit
            AiMemoryTrimPolicy.TrimAction.RELEASE_PREDICT -> {
                OfflinePredict.release()
            }
            AiMemoryTrimPolicy.TrimAction.RELEASE_PREDICT_AND_TYPO -> {
                OfflinePredict.release()
                PinyinTypoEngine.release()
            }
            AiMemoryTrimPolicy.TrimAction.RELEASE_ALL -> {
                releaseAll()
            }
        }
    }

    fun onLowMemory() {
        releaseAll()
    }

    fun releaseAll() {
        synchronized(warmupLock) {
            warmupJob?.cancel()
            warmupJob = null
        }
        OfflinePredict.release()
        PinyinTypoEngine.release()
        CandidateRerankerEngine.release()
    }
}
