/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Exact bijection mapper keeping expanded candidate pages synchronized with neural reranking.
 */
package org.fcitx.fcitx5.android.input.candidates.expanded

import org.fcitx.fcitx5.android.core.CandidateWord

class RerankedExpandedMapper(
    private val prefixWords: Array<CandidateWord>,
    private val prefixOrigIndices: IntArray
) {
    val prefixSize: Int get() = prefixWords.size

    fun origIndexOf(displayIndex: Int): Int =
        if (displayIndex in prefixOrigIndices.indices) prefixOrigIndices[displayIndex] else displayIndex

    suspend fun loadPage(
        startIndex: Int,
        pageSize: Int,
        fetchTail: suspend (offset: Int, limit: Int) -> Array<CandidateWord>
    ): List<CandidateWord> {
        if (pageSize <= 0) return emptyList()
        if (startIndex >= prefixWords.size) {
            return fetchTail(startIndex, pageSize).toList()
        }
        val prefixEnd = minOf(startIndex + pageSize, prefixWords.size)
        val out = ArrayList<CandidateWord>(pageSize)
        for (i in startIndex until prefixEnd) {
            out.add(prefixWords[i])
        }
        val remaining = pageSize - out.size
        if (remaining > 0) {
            val tail = fetchTail(prefixWords.size, remaining)
            for (w in tail) {
                out.add(w)
            }
        }
        return out
    }

    companion object {
        /**
         * Returns a mapper only when [origIndices] actually permutes [words] (zero overhead otherwise).
         */
        fun from(words: Array<CandidateWord>, origIndices: IntArray): RerankedExpandedMapper? {
            if (words.isEmpty() || words.size != origIndices.size) return null
            var changed = false
            for (i in origIndices.indices) {
                if (origIndices[i] != i) {
                    changed = true
                    break
                }
            }
            return if (changed) RerankedExpandedMapper(words, origIndices) else null
        }
    }
}
