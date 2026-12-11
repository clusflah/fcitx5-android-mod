/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.ai

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class PinyinTypoTouchSyncTest {

    @Test
    fun onPreeditReplacedKeepsSubsequentTouchCoordsAligned() {
        PinyinTypoEngine.resetSession()
        // User typed "nuh" with touch offsets
        PinyinTypoEngine.recordKeyTouch('n', 0.1f, -0.1f)
        PinyinTypoEngine.recordKeyTouch('u', 0.4f, 0.2f)
        PinyinTypoEngine.recordKeyTouch('h', -0.2f, 0.1f)

        // Auto-correct replaced "nuh" -> "nih"
        PinyinTypoEngine.onPreeditReplaced("nuh", "nih")
        // User continues typing "ao"
        PinyinTypoEngine.recordKeyTouch('a', 0.25f, -0.15f)
        PinyinTypoEngine.recordKeyTouch('o', -0.3f, 0.05f)

        val coords = PinyinTypoEngine.alignTouchCoordsForTest("nihao", touchAware = true)
        assertArrayEquals(
            floatArrayOf(
                0f, 0f,
                0f, 0f,
                0f, 0f,
                0.25f, -0.15f,
                -0.3f, 0.05f
            ),
            coords,
            1e-5f
        )
        PinyinTypoEngine.resetSession()
    }
}
