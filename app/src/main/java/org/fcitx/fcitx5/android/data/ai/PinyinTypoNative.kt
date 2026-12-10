/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.ai

import androidx.annotation.Keep

/**
 * JNI bridge to libonnxruntime.so (via libnative-lib.so) for PinyinTypoNet.
 */
@Keep
object PinyinTypoNative {

    init {
        System.loadLibrary("native-lib")
    }

    @Keep
    external fun nativeCreate(modelPath: String, numThreads: Int): Long

    @Keep
    external fun nativeRun(
        handle: Long,
        charIds: LongArray,
        touchXy: FloatArray,
        seqLen: Int
    ): FloatArray

    @Keep
    external fun nativeRelease(handle: Long)
}
