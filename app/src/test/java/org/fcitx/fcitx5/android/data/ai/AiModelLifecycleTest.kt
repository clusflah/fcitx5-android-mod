/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class AiModelLifecycleTest {

    @Test
    fun trimLevelsMapToExpectedTieredReleaseActions() {
        assertEquals(
            AiMemoryTrimPolicy.TrimAction.NONE,
            AiMemoryTrimPolicy.actionForTrimLevel(5)
        )
        assertEquals(
            AiMemoryTrimPolicy.TrimAction.RELEASE_PREDICT,
            AiMemoryTrimPolicy.actionForTrimLevel(AiMemoryTrimPolicy.TRIM_MEMORY_UI_HIDDEN)
        )
        assertEquals(
            AiMemoryTrimPolicy.TrimAction.RELEASE_PREDICT_AND_TYPO,
            AiMemoryTrimPolicy.actionForTrimLevel(AiMemoryTrimPolicy.TRIM_MEMORY_RUNNING_LOW)
        )
        assertEquals(
            AiMemoryTrimPolicy.TrimAction.RELEASE_PREDICT_AND_TYPO,
            AiMemoryTrimPolicy.actionForTrimLevel(AiMemoryTrimPolicy.TRIM_MEMORY_BACKGROUND)
        )
        assertEquals(
            AiMemoryTrimPolicy.TrimAction.RELEASE_PREDICT_AND_TYPO,
            AiMemoryTrimPolicy.actionForTrimLevel(AiMemoryTrimPolicy.TRIM_MEMORY_MODERATE)
        )
        assertEquals(
            AiMemoryTrimPolicy.TrimAction.RELEASE_ALL,
            AiMemoryTrimPolicy.actionForTrimLevel(AiMemoryTrimPolicy.TRIM_MEMORY_RUNNING_CRITICAL)
        )
        assertEquals(
            AiMemoryTrimPolicy.TrimAction.RELEASE_ALL,
            AiMemoryTrimPolicy.actionForTrimLevel(AiMemoryTrimPolicy.TRIM_MEMORY_COMPLETE)
        )
    }
}
