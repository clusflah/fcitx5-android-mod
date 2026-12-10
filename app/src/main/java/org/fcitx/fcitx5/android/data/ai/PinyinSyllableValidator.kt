/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Deterministic Mandarin full-pinyin DP validator & edit reconstructor for PinyinTypoNet.
 */
package org.fcitx.fcitx5.android.data.ai

object PinyinSyllableValidator {

    private val TABLE = listOf(
        "" to "a ai an ang ao e ei en eng er o ou",
        "b" to "a ai an ang ao ei en eng i ian iao ie in ing o u",
        "p" to "a ai an ang ao ei en eng i ian iao ie in ing o ou u",
        "m" to "a ai an ang ao e ei en eng i ian iao ie in ing iu o ou u",
        "f" to "a an ang ei en eng o ou u",
        "d" to "a ai an ang ao e ei en eng i ia ian iao ie ing iu ong ou u uan ui un uo",
        "t" to "a ai an ang ao e ei eng i ian iao ie ing ong ou u uan ui un uo",
        "n" to "a ai an ang ao e ei en eng i ian iang iao ie in ing iu ong ou u uan un uo v ve",
        "l" to "a ai an ang ao e ei eng i ia ian iang iao ie in ing iu o ong ou u uan un uo v ve",
        "g" to "a ai an ang ao e ei en eng ong ou u ua uai uan uang ui un uo",
        "k" to "a ai an ang ao e ei en eng ong ou u ua uai uan uang ui un uo",
        "h" to "a ai an ang ao e ei en eng ong ou u ua uai uan uang ui un uo",
        "j" to "i ia ian iang iao ie in ing iong iu u uan ue un",
        "q" to "i ia ian iang iao ie in ing iong iu u uan ue un",
        "x" to "i ia ian iang iao ie in ing iong iu u uan ue un",
        "zh" to "a ai an ang ao e ei en eng i ong ou u ua uai uan uang ui un uo",
        "ch" to "a ai an ang ao e en eng i ong ou u ua uai uan uang ui un uo",
        "sh" to "a ai an ang ao e ei en eng i ou u ua uai uan uang ui un uo",
        "r" to "an ang ao e en eng i ong ou u ua uan ui un uo",
        "z" to "a ai an ang ao e ei en eng i ong ou u uan ui un uo",
        "c" to "a ai an ang ao e en eng i ong ou u uan ui un uo",
        "s" to "a ai an ang ao e en eng i ong ou u uan ui un uo",
        "y" to "a an ang ao e i in ing o ong ou u uan ue un",
        "w" to "a ai an ang ei en eng o u",
    )

    val SYLLABLES: Set<String> = TABLE.flatMap { (initial, finals) ->
        finals.split(' ').map { initial + it }
    }.toHashSet()

    val SYLLABLE_PREFIXES: Set<String> = buildSet {
        for (s in SYLLABLES) {
            for (len in 1 until s.length) {
                add(s.substring(0, len))
            }
        }
    }

    private val INITIALS_BY_CHAR = setOf(
        'b', 'p', 'm', 'f', 'd', 't', 'n', 'l',
        'g', 'k', 'h', 'j', 'q', 'x', 'z', 'c', 's', 'r', 'y', 'w'
    )

    /**
     * Returns true when [raw] can be segmented into complete Mandarin full-pinyin syllables
     * (with optional apostrophes `'`); when [allowIncompleteTail] is true, the final trailing
     * segment may be an unfinished syllable prefix.
     */
    fun isValidFullPinyin(raw: String, allowIncompleteTail: Boolean = true): Boolean {
        if (raw.isEmpty()) return false
        val s = raw.lowercase()
        if (s.any { it !in 'a'..'z' && it != '\'' }) return false
        val parts = s.split('\'')
        for (idx in parts.indices) {
            val part = parts[idx]
            if (part.isEmpty()) return false
            val allowTailHere = allowIncompleteTail && idx == parts.lastIndex
            if (!isValidSegment(part, allowTailHere)) return false
        }
        return true
    }

    fun isCompleteFullPinyin(raw: String): Boolean =
        isValidFullPinyin(raw, allowIncompleteTail = false)

    /**
     * Guards short 2..4 char pure-initial abbreviations (简拼, e.g., "nh", "wm", "sm", "xzl")
     * from ever being auto-overwritten.
     */
    fun isShortAbbrevPinyin(raw: String): Boolean {
        if (raw.length !in 2..4) return false
        return raw.all { it in INITIALS_BY_CHAR }
    }

    private fun isValidSegment(seg: String, allowIncompleteTail: Boolean): Boolean {
        val n = seg.length
        // dp[i] = true iff seg[0 until i] is covered by complete syllables
        val dp = BooleanArray(n + 1)
        dp[0] = true
        for (i in 0 until n) {
            if (!dp[i]) continue
            val maxLen = minOf(6, n - i)
            for (len in 1..maxLen) {
                val sub = seg.substring(i, i + len)
                if (sub in SYLLABLES) {
                    dp[i + len] = true
                }
            }
            if (allowIncompleteTail && i + maxLen == n) {
                val tail = seg.substring(i, n)
                if (tail in SYLLABLE_PREFIXES) return true
            }
        }
        return dp[n]
    }

    const val APOS_ID = 26L
    const val PAD_ID = 27L
    const val SUB_DELETE_ID = 27

    /**
     * Reconstructs the edited pinyin string from packed C++ JNI output (8 floats per position):
     * [bestSubId, bestSubProb, origCharProb, secondSubId, secondSubProb, bestInsId, bestInsProb, insNoneProb]
     */
    fun reconstructEdit(
        raw: String,
        packedOut: FloatArray,
        subThreshold: Float = 0.55f,
        delThreshold: Float = 0.65f,
        insThreshold: Float = 0.65f
    ): Pair<String, Float> {
        val n = raw.length
        if (n == 0 || packedOut.size < n * 8) return raw to 0f
        val sb = StringBuilder(n + 4)
        var editCount = 0
        var minEditProb = 1.0f

        for (i in 0 until n) {
            val ch = raw[i]
            val off = i * 8
            val bestSub = packedOut[off + 0].toInt()
            val bestSubProb = packedOut[off + 1]
            val bestIns = packedOut[off + 5].toInt()
            val bestInsProb = packedOut[off + 6]

            if (ch == '\'') {
                sb.append('\'')
                continue
            }
            val origId = ch - 'a'
            when {
                bestSub == SUB_DELETE_ID && bestSubProb >= delThreshold -> {
                    editCount++
                    minEditProb = minOf(minEditProb, bestSubProb)
                }
                bestSub in 0..25 && bestSub != origId && bestSubProb >= subThreshold -> {
                    sb.append(('a' + bestSub))
                    editCount++
                    minEditProb = minOf(minEditProb, bestSubProb)
                }
                else -> sb.append(ch)
            }
            if (bestIns in 1..26 && bestInsProb >= insThreshold) {
                sb.append(('a' + bestIns - 1))
                editCount++
                minEditProb = minOf(minEditProb, bestInsProb)
            }
        }
        val result = sb.toString()
        val conf = if (editCount == 0 || result == raw) 0f else minEditProb
        return result to conf
    }
}
