/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * JNI bridge for Context-Cached Neural Pinyin Candidate Reranker (reranker_ctx + reranker_score).
 */
package org.fcitx.fcitx5.android.data.ai

import androidx.annotation.Keep

@Keep
object CandidateRerankerNative {
    init {
        System.loadLibrary("native-lib")
    }

    external fun nativeCreate(ctxModelPath: String, scoreModelPath: String, numThreads: Int): Long

    external fun nativePrewarmContext(handle: Long, ctxIds: LongArray)

    external fun nativeScore(
        handle: Long,
        ctxIds: LongArray,
        candIds: LongArray,
        candMask: FloatArray,
        numCands: Int,
        maxCandLen: Int
    ): FloatArray

    external fun nativeRelease(handle: Long)
}
