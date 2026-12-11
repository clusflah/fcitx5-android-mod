/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.candidates.expanded

import kotlinx.coroutines.runBlocking
import org.fcitx.fcitx5.android.core.CandidateWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RerankedExpandedMapperTest {

    private fun word(s: String) = CandidateWord("", s, "")

    @Test
    fun returnsNullWhenOrderIsIdentity() {
        val words = arrayOf(word("A"), word("B"), word("C"))
        assertNull(RerankedExpandedMapper.from(words, intArrayOf(0, 1, 2)))
    }

    @Test
    fun mapsPrefixAndTailWithoutDuplicatesOrGaps() = runBlocking {
        // Original Fcitx order: 0=A, 1=B, 2=C, 3=D, 4=E, 5=F, 6=G
        // Reranker permuted 0..3 -> [D(3), A(0), B(1), C(2)]
        val reordered = arrayOf(word("D"), word("A"), word("B"), word("C"))
        val origIdx = intArrayOf(3, 0, 1, 2)
        val mapper = RerankedExpandedMapper.from(reordered, origIdx)
        assertNotNull(mapper)
        mapper!!

        val fullTail = arrayOf(word("E"), word("F"), word("G"))
        var fetchedOffset = -1
        var fetchedLimit = -1

        // Horizontal bar displayed offset=2 items: D(3), A(0).
        // Expanded window loads from startIndex=2, pageSize=4 -> should get B(1), C(2), E(4), F(5).
        val page1 = mapper.loadPage(startIndex = 2, pageSize = 4) { off, lim ->
            fetchedOffset = off
            fetchedLimit = lim
            fullTail.sliceArray(0 until minOf(lim, fullTail.size))
        }

        assertEquals(listOf("B", "C", "E", "F"), page1.map { it.text })
        assertEquals(4, fetchedOffset)
        assertEquals(2, fetchedLimit)

        // Check original Fcitx indices for every display slot 0..6
        assertEquals(3, mapper.origIndexOf(0))
        assertEquals(0, mapper.origIndexOf(1))
        assertEquals(1, mapper.origIndexOf(2))
        assertEquals(2, mapper.origIndexOf(3))
        assertEquals(4, mapper.origIndexOf(4))
        assertEquals(5, mapper.origIndexOf(5))
        assertEquals(6, mapper.origIndexOf(6))

        // Loading purely beyond prefix delegates directly to Fcitx
        val page2 = mapper.loadPage(startIndex = 5, pageSize = 2) { off, lim ->
            assertEquals(5, off)
            assertEquals(2, lim)
            arrayOf(word("F"), word("G"))
        }
        assertEquals(listOf("F", "G"), page2.map { it.text })
    }
}
