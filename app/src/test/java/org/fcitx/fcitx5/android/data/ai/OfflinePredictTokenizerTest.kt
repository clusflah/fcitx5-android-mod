/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.io.StringReader

class OfflinePredictTokenizerTest {

    @Test
    fun viterbiAndEscapingMiniVocab() {
        val tsv = """
            0	<unk>	0.0
            1	<s>	0.0
            2	</s>	0.0
            3	<pad>	0.0
            4	我们	-3.0
            5	我	-4.0
            6	们	-4.5
            7	一起	-3.2
            8	▁	-2.5
            9	go	-4.0
            10	\t	-5.0
            11	\\	-6.0
        """.trimIndent()
        val tok = UnigramTokenizer.fromReader(StringReader(tsv))

        // "我们" (-3.0) beats "我" + "们" (-8.5)
        assertArrayEquals(intArrayOf(4), tok.encode("我们"))
        // Space maps to ▁ (id 8), consecutive unknown chars collapse into one UNK (id 0)
        assertArrayEquals(intArrayOf(4, 8, 7, 8, 9, 0), tok.encode("我们 一起 go??"))
        assertEquals("我们 一起 go", tok.decode(intArrayOf(4, 8, 7, 8, 9)))
        assertArrayEquals(intArrayOf(10, 11), tok.encode("\t\\"))
    }

    @Test
    fun colabSentencePieceGoldenParity() {
        val candidates = listOf(
            File("tools/offline-predict/output"),
            File("../tools/offline-predict/output")
        )
        val outDir = candidates.firstOrNull {
            File(it, "vocab.tsv").isFile && File(it, "tokenizer_golden.json").isFile
        } ?: return

        val tok = UnigramTokenizer.fromFile(File(outDir, "vocab.tsv"))
        val golden = Json.parseToJsonElement(
            File(outDir, "tokenizer_golden.json").readText(Charsets.UTF_8)
        ).jsonArray
        assertEquals(20, golden.size)
        for (elem in golden) {
            val obj = elem.jsonObject
            val text = obj.getValue("text").jsonPrimitive.content
            val expected = obj.getValue("ids").jsonArray.map { it.jsonPrimitive.int }.toIntArray()
            assertArrayEquals("Mismatch for prompt: $text", expected, tok.encode(text))
        }
    }
}
