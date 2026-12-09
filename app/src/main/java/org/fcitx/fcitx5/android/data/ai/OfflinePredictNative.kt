/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.ai

import androidx.annotation.Keep

/**
 * JNI bridge to the bundled libonnxruntime.so (from sherpa-onnx) via libnative-lib.so.
 */
@Keep
object OfflinePredictNative {

    init {
        System.loadLibrary("native-lib")
    }

    @Keep
    external fun nativeCreate(modelPath: String, numThreads: Int): Long

    @Keep
    external fun nativeRunTopK(
        handle: Long,
        inputIds: LongArray,
        batchSize: Int,
        seqLen: Int,
        topK: Int
    ): LongArray

    @Keep
    external fun nativeRelease(handle: Long)
}
