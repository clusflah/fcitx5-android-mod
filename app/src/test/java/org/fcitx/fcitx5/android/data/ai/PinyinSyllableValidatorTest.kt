/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinyinSyllableValidatorTest {

    @Test
    fun fullPinyinValidationAndIncompleteTails() {
        assertTrue(PinyinSyllableValidator.isCompleteFullPinyin("jintian"))
        assertTrue(PinyinSyllableValidator.isCompleteFullPinyin("women"))
        assertTrue(PinyinSyllableValidator.isCompleteFullPinyin("xi'an"))
        assertTrue(PinyinSyllableValidator.isCompleteFullPinyin("nv'er"))
        assertTrue(PinyinSyllableValidator.isCompleteFullPinyin("lvxing"))
        assertTrue(PinyinSyllableValidator.isCompleteFullPinyin("diudiu"))

        // Incomplete trailing syllable is valid when allowIncompleteTail = true
        assertTrue(PinyinSyllableValidator.isValidFullPinyin("jint", allowIncompleteTail = true))
        assertFalse(PinyinSyllableValidator.isCompleteFullPinyin("jint"))

        // Typo strings are invalid full pinyin even with allowIncompleteTail = true
        assertFalse(PinyinSyllableValidator.isValidFullPinyin("jintisn", allowIncompleteTail = true))
        assertFalse(PinyinSyllableValidator.isValidFullPinyin("womrn", allowIncompleteTail = true))
        assertFalse(PinyinSyllableValidator.isValidFullPinyin("buhaoyisj", allowIncompleteTail = true))
        assertFalse(PinyinSyllableValidator.isValidFullPinyin("shnme", allowIncompleteTail = true))
        assertFalse(PinyinSyllableValidator.isCompleteFullPinyin("niaho"))
    }

    @Test
    fun shortAbbreviationGuard() {
        assertTrue(PinyinSyllableValidator.isShortAbbrevPinyin("nh"))
        assertTrue(PinyinSyllableValidator.isShortAbbrevPinyin("wm"))
        assertTrue(PinyinSyllableValidator.isShortAbbrevPinyin("xzl"))
        assertFalse(PinyinSyllableValidator.isShortAbbrevPinyin("womrn"))
        assertFalse(PinyinSyllableValidator.isShortAbbrevPinyin("shnme")) // 'e' is not an initial
        assertFalse(PinyinSyllableValidator.isShortAbbrevPinyin("a"))
    }

    @Test
    fun editReconstructionAllModes() {
        fun pack(seqLen: Int, subs: Map<Int, Pair<Int, Float>> = emptyMap(), ins: Map<Int, Pair<Int, Float>> = emptyMap()): FloatArray {
            val arr = FloatArray(seqLen * 8)
            for (i in 0 until seqLen) {
                val off = i * 8
                val s = subs[i]
                if (s != null) {
                    arr[off + 0] = s.first.toFloat()
                    arr[off + 1] = s.second
                } else {
                    arr[off + 0] = 0f
                    arr[off + 1] = 0.99f
                }
                val insPair = ins[i]
                if (insPair != null) {
                    arr[off + 5] = insPair.first.toFloat()
                    arr[off + 6] = insPair.second
                }
            }
            return arr
        }

        // Substitution: "womrn" -> "women" (r at idx 3 -> e=4)
        val rawSub = "womrn"
        val pSub = pack(rawSub.length, subs = mapOf(
            0 to (('w' - 'a') to 0.99f),
            1 to (('o' - 'a') to 0.99f),
            2 to (('m' - 'a') to 0.99f),
            3 to (('e' - 'a') to 0.94f),
            4 to (('n' - 'a') to 0.99f),
        ))
        val (outSub, confSub) = PinyinSyllableValidator.reconstructEdit(rawSub, pSub)
        assertEquals("women", outSub)
        assertEquals(0.94f, confSub, 1e-4f)

        // Transposition: "niaho" -> "nihao" (idx 2 'a'->'h', idx 3 'h'->'a')
        val rawTr = "niaho"
        val pTr = pack(rawTr.length, subs = mapOf(
            0 to (('n' - 'a') to 0.99f),
            1 to (('i' - 'a') to 0.99f),
            2 to (('h' - 'a') to 0.90f),
            3 to (('a' - 'a') to 0.91f),
            4 to (('o' - 'a') to 0.99f),
        ))
        val (outTr, confTr) = PinyinSyllableValidator.reconstructEdit(rawTr, pTr)
        assertEquals("nihao", outTr)
        assertEquals(0.90f, confTr, 1e-4f)

        // Double-tap deletion: "niihao" -> "nihao" (idx 2 -> DELETE=27)
        val rawDel = "niihao"
        val pDel = pack(rawDel.length, subs = mapOf(
            0 to (('n' - 'a') to 0.99f),
            1 to (('i' - 'a') to 0.99f),
            2 to (27 to 0.88f),
            3 to (('h' - 'a') to 0.99f),
            4 to (('a' - 'a') to 0.99f),
            5 to (('o' - 'a') to 0.99f),
        ))
        val (outDel, confDel) = PinyinSyllableValidator.reconstructEdit(rawDel, pDel)
        assertEquals("nihao", outDel)
        assertEquals(0.88f, confDel, 1e-4f)

        // Omission insertion: "jintan" -> "jintian" (insert 'i' after idx 3 't')
        val rawIns = "jintan"
        val pIns = pack(
            rawIns.length,
            subs = mapOf(
                0 to (('j' - 'a') to 0.99f),
                1 to (('i' - 'a') to 0.99f),
                2 to (('n' - 'a') to 0.99f),
                3 to (('t' - 'a') to 0.99f),
                4 to (('a' - 'a') to 0.99f),
                5 to (('n' - 'a') to 0.99f),
            ),
            ins = mapOf(3 to ((('i' - 'a') + 1) to 0.86f))
        )
        val (outIns, confIns) = PinyinSyllableValidator.reconstructEdit(rawIns, pIns)
        assertEquals("jintian", outIns)
        assertEquals(0.86f, confIns, 1e-4f)
    }
}
