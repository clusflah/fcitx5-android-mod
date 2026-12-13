/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.ai

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader

class CandidateRerankerTest {

    @Test
    fun vocabEncodingContextAndCandidates() {
        val vocabText = listOf("<pad>", "<unk>", "<bos>", "<eos>", "把", "代", "码", "推", "到", "仓", "库", "苍", "酷")
            .joinToString("\n")
        val vocab = RerankerCharVocab.fromReader(StringReader(vocabText))
        assertEquals(13, vocab.size)

        val ctxIds = vocab.encodeContext("把代码 推到", maxLen = 4)
        // Keeps last 3 chars ("代码推"? Wait: cleaned="把代码推到", last 3="代码推"? No, last 3="代码到"? Let's check!)
        // Wait: "把代码推到".substring(5-3) = "码推到"
        assertArrayEquals(longArrayOf(RerankerCharVocab.BOS_ID, 6L, 7L, 8L), ctxIds)

        val emptyCtx = vocab.encodeContext("")
        assertArrayEquals(longArrayOf(RerankerCharVocab.BOS_ID), emptyCtx)

        val enc = vocab.encodeCandidates(listOf("仓库", "在", "苍酷"))
        assertEquals(2, enc.maxLen)
        // "仓库" -> [9, 10], "在" -> [UNK, PAD], "苍酷" -> [11, 12]
        assertArrayEquals(longArrayOf(9L, 10L, RerankerCharVocab.UNK_ID, RerankerCharVocab.PAD_ID, 11L, 12L), enc.ids)
        assertArrayEquals(floatArrayOf(1f, 1f, 1f, 0f, 1f, 1f), enc.mask, 1e-6f)
    }

    @Test
    fun eligibleSlotsAndHanziPreeditExtraction() {
        assertEquals("我今天想吃", RerankerPolicy.extractHanziPreeditPrefix("我今天想吃 huo guo"))
        assertEquals("", RerankerPolicy.extractHanziPreeditPrefix("ni hao"))

        // Head is 2-char pure Hanzi -> collect matching 2-char Hanzi candidates only
        val slots = RerankerPolicy.extractEligibleSlots(listOf("仓库", "苍酷", "仓", "abc", "藏库"))
        assertArrayEquals(intArrayOf(0, 1, 4), slots)

        // Head is ASCII -> ineligible
        assertEquals(0, RerankerPolicy.extractEligibleSlots(listOf("git", "仓库")).size)

        // Only 1 matching pure Hanzi candidate -> ineligible
        assertEquals(0, RerankerPolicy.extractEligibleSlots(listOf("仓库", "仓", "酷")).size)
    }

    @Test
    fun rerankOrderRespectsMarginAndPrior() {
        val slots = intArrayOf(0, 1, 2)
        // Neural prefers #1 strongly -> beats prior + margin -> promotes #1
        val promo = RerankerPolicy.selectRerankedOrder(
            slots,
            rawScores = floatArrayOf(1.0f, 2.5f, 0.2f),
            alpha = 0.2f,
            margin = 0.2f
        )
        assertArrayEquals(intArrayOf(1, 0, 2), promo)

        // Neural prefers #1 by tiny amount < margin + prior -> keeps #0 at front
        val blocked = RerankerPolicy.selectRerankedOrder(
            slots,
            rawScores = floatArrayOf(2.0f, 2.15f, 0.5f),
            alpha = 0.25f,
            margin = 0.25f
        )
        assertNull(blocked)

        // #0 stays first, but #2 clearly outscores #1 among non-top candidates -> keeps #0, swaps #2 and #1
        val tailSwap = RerankerPolicy.selectRerankedOrder(
            slots,
            rawScores = floatArrayOf(4.0f, 0.1f, 2.5f),
            alpha = 0.2f,
            margin = 0.2f
        )
        assertTrue(tailSwap != null)
        assertArrayEquals(intArrayOf(0, 2, 1), tailSwap)
    }

    @Test
    fun contextGuardAndRareCharPenalty() {
        // Strip composing text returned by getTextBeforeCursor()
        assertEquals("", RerankerPolicy.stripComposingSuffix("在", "在"))
        assertEquals("为什么排在上面一行。", RerankerPolicy.stripComposingSuffix("为什么排在上面一行。而", "而"))
        assertEquals("我今天", RerankerPolicy.stripComposingSuffix("我今天", ""))

        // Empty or non-Hanzi context skips reranking
        assertEquals(false, RerankerPolicy.hasUsableContext("", 1))
        assertEquals(false, RerankerPolicy.hasUsableContext("   ", 2))
        assertEquals(false, RerankerPolicy.hasUsableContext("hello 123", 1))
        assertEquals(false, RerankerPolicy.hasUsableContext("hello 123", 2))

        // Trailing punctuation skips single-char reranking, but allows multi-char phrases
        assertEquals(false, RerankerPolicy.hasUsableContext("为什么生僻字排得很靠前，", 1))
        assertEquals(true, RerankerPolicy.hasUsableContext("为什么生僻字排得很靠前，", 2))

        // Hanzi tail allows both single-char and phrase reranking
        assertEquals(true, RerankerPolicy.hasUsableContext("我今天", 1))
        assertEquals(true, RerankerPolicy.hasUsableContext("我今天", 2))

        // Rare-char penalty prevents rare/traditional single char at slot #3 from overtaking common #0
        val slots = intArrayOf(0, 1, 2, 3)
        val blockedRare = RerankerPolicy.selectRerankedOrder(
            slots,
            rawScores = floatArrayOf(1.2f, 1.0f, 0.9f, 2.2f),
            alpha = 0.45f,
            margin = 0.35f,
            penalties = floatArrayOf(0f, 0f, 0f, 2.0f)
        )
        assertNull(blockedRare)
    }
}
