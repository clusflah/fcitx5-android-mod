/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Offline next-word / short-phrase prediction using a compact INT8 ONNX Transformer
 * executed on-device via libonnxruntime.so (bundled with sherpa-onnx).
 */
package org.fcitx.fcitx5.android.data.ai

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.Reader
import java.text.Normalizer
import kotlin.math.exp

/**
 * SentencePiece Unigram Viterbi tokenizer compatible with the exported vocab.tsv.
 * Pure JVM (no Android dependencies) so it can be unit-tested directly.
 */
class UnigramTokenizer(
    private val pieces: Array<String>,
    scores: FloatArray
) {
    private class TrieNode {
        val children = HashMap<Char, TrieNode>()
        var tokenId: Int = -1
        var score: Float = 0f
    }

    private val root = TrieNode()
    private val unkScore: Double

    init {
        var minScore = 0f
        for (id in 4 until pieces.size) {
            val s = scores[id]
            if (s < minScore) minScore = s
            var node = root
            for (ch in pieces[id]) {
                node = node.children.getOrPut(ch) { TrieNode() }
            }
            node.tokenId = id
            node.score = s
        }
        unkScore = minScore - 10.0
    }

    fun encode(text: String): IntArray {
        if (text.isEmpty()) return IntArray(0)
        val norm = Normalizer.normalize(text, Normalizer.Form.NFKC).replace(' ', '\u2581')
        val n = norm.length
        val bestScore = DoubleArray(n + 1) { -1e30 }
        val bestLen = IntArray(n + 1) { 1 }
        val bestId = IntArray(n + 1) { UNK_ID }
        bestScore[0] = 0.0

        for (i in 0 until n) {
            if (bestScore[i] <= -1e29) continue
            var node: TrieNode? = root
            var j = i
            while (j < n && node != null) {
                node = node.children[norm[j]]
                if (node == null) break
                j++
                if (node.tokenId >= 0) {
                    val cand = bestScore[i] + node.score
                    if (cand > bestScore[j]) {
                        bestScore[j] = cand
                        bestLen[j] = j - i
                        bestId[j] = node.tokenId
                    }
                }
            }
            val candUnk = bestScore[i] + unkScore
            if (candUnk > bestScore[i + 1]) {
                bestScore[i + 1] = candUnk
                bestLen[i + 1] = 1
                bestId[i + 1] = UNK_ID
            }
        }

        val rev = ArrayList<Int>(n)
        var pos = n
        while (pos > 0) {
            val tid = bestId[pos]
            val step = bestLen[pos]
            if (!(tid == UNK_ID && rev.isNotEmpty() && rev.last() == UNK_ID)) {
                rev.add(tid)
            }
            pos -= step
        }
        val out = IntArray(rev.size)
        for (i in rev.indices) {
            out[i] = rev[rev.size - 1 - i]
        }
        return out
    }

    fun decodePiece(id: Int): String {
        if (id < 4 || id >= pieces.size) return ""
        return pieces[id].replace('\u2581', ' ')
    }

    fun decode(ids: IntArray): String {
        val sb = StringBuilder()
        for (id in ids) {
            if (id in 4 until pieces.size) {
                sb.append(pieces[id])
            }
        }
        return sb.toString().replace('\u2581', ' ')
    }

    companion object {
        const val UNK_ID = 0
        const val BOS_ID = 1
        const val EOS_ID = 2
        const val PAD_ID = 3

        fun fromFile(file: File): UnigramTokenizer =
            file.bufferedReader(Charsets.UTF_8).use { fromReader(it) }

        fun fromReader(reader: Reader): UnigramTokenizer {
            val pieces = ArrayList<String>(16384)
            val scores = ArrayList<Float>(16384)
            BufferedReader(reader).forEachLine { raw ->
                if (raw.isEmpty()) return@forEachLine
                val tab1 = raw.indexOf('\t')
                if (tab1 <= 0) return@forEachLine
                val tab2 = raw.lastIndexOf('\t')
                if (tab2 <= tab1) return@forEachLine
                val esc = raw.substring(tab1 + 1, tab2)
                val score = raw.substring(tab2 + 1).toFloatOrNull() ?: 0f
                pieces.add(unescapePiece(esc))
                scores.add(score)
            }
            return UnigramTokenizer(pieces.toTypedArray(), scores.toFloatArray())
        }

        private fun unescapePiece(s: String): String {
            if ('\\' !in s) return s
            val sb = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (s[i + 1]) {
                        '\\' -> { sb.append('\\'); i += 2 }
                        't' -> { sb.append('\t'); i += 2 }
                        'n' -> { sb.append('\n'); i += 2 }
                        'r' -> { sb.append('\r'); i += 2 }
                        else -> { sb.append(c); i++ }
                    }
                } else {
                    sb.append(c)
                    i++
                }
            }
            return sb.toString()
        }
    }
}

object OfflinePredict {

    const val MODEL_FILE = "model.int8.onnx"
    const val VOCAB_FILE = "vocab.tsv"
    private const val BUNDLED_ASSET_DIR = "models/ime_predict"
    private const val STAMP_FILE = ".bundled_stamp"
    private const val MAX_SEQ_LEN = 64
    private const val MAX_INPUT_CHARS = 96
    private const val IDLE_RELEASE_MS = 2 * 60 * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val nativeLock = Any()
    private var idleJob: Job? = null
    private var sessionHandle: Long = 0L
    private var tokenizer: UnigramTokenizer? = null

    @Volatile
    private var bundledAvailable: Boolean? = null

    fun dir(ctx: Context): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "models/ime_predict")

    private fun bundledDir(ctx: Context): File =
        File(ctx.filesDir, "bundled_models/ime_predict")

    fun hasImported(ctx: Context): Boolean {
        val d = dir(ctx)
        return File(d, MODEL_FILE).length() > 100_000L && File(d, VOCAB_FILE).length() > 1_000L
    }

    fun hasBundled(ctx: Context): Boolean {
        bundledAvailable?.let { return it }
        val ok = runCatching {
            val list = ctx.assets.list(BUNDLED_ASSET_DIR)?.toSet().orEmpty()
            MODEL_FILE in list && VOCAB_FILE in list
        }.getOrDefault(false)
        bundledAvailable = ok
        return ok
    }

    fun isReady(ctx: Context): Boolean = hasImported(ctx) || hasBundled(ctx)

    fun sizeMb(ctx: Context): Long {
        val d = when {
            hasImported(ctx) -> dir(ctx)
            bundledDir(ctx).exists() -> bundledDir(ctx)
            else -> return 0L
        }
        return (d.listFiles()?.sumOf { it.length() } ?: 0L) / 1_048_576
    }

    private fun appStamp(ctx: Context): String = runCatching {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        "${info.versionName}:${info.lastUpdateTime}"
    }.getOrDefault("builtin")

    private fun ensureBundledExtractedLocked(ctx: Context): File {
        val dstDir = bundledDir(ctx)
        val stamp = appStamp(ctx)
        val stampFile = File(dstDir, STAMP_FILE)
        val modelFile = File(dstDir, MODEL_FILE)
        val vocabFile = File(dstDir, VOCAB_FILE)
        if (stampFile.exists() && runCatching { stampFile.readText().trim() == stamp }.getOrDefault(false) &&
            modelFile.length() > 100_000L && vocabFile.length() > 1_000L
        ) {
            return dstDir
        }
        dstDir.mkdirs()
        for (name in listOf(MODEL_FILE, VOCAB_FILE)) {
            val tmp = File(dstDir, "$name.part")
            ctx.assets.open("$BUNDLED_ASSET_DIR/$name").use { input ->
                tmp.outputStream().use { out -> input.copyTo(out) }
            }
            val dest = File(dstDir, name)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        }
        stampFile.writeText(stamp)
        return dstDir
    }

    fun delete(ctx: Context) {
        release()
        dir(ctx).deleteRecursively()
    }

    suspend fun import(ctx: Context, uris: List<Uri>): String = withContext(Dispatchers.IO) {
        fun fileName(u: Uri): String = ctx.contentResolver.query(
            u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { if (it.moveToFirst()) it.getString(0) else null } ?: u.lastPathSegment.orEmpty()

        val picked = uris.associateBy { fileName(it) }
        val targets = mutableMapOf<String, Uri>()
        picked[MODEL_FILE]?.let { targets[MODEL_FILE] = it }
            ?: picked.entries.find { it.key.endsWith(".onnx", true) }?.let { targets[MODEL_FILE] = it.value }
        picked[VOCAB_FILE]?.let { targets[VOCAB_FILE] = it }
            ?: picked.entries.find { it.key.endsWith(".tsv", true) || it.key.endsWith(".txt", true) }
                ?.let { targets[VOCAB_FILE] = it.value }

        if (targets.isEmpty()) {
            return@withContext "没有选到需要的模型文件（$MODEL_FILE 和 $VOCAB_FILE）"
        }
        release()
        val d = dir(ctx).apply { mkdirs() }
        targets.forEach { (target, uri) ->
            val tmp = File(d, "$target.part")
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            val dest = File(d, target)
            if (dest.exists()) dest.delete()
            tmp.renameTo(dest)
        }
        val missing = listOf(MODEL_FILE, VOCAB_FILE).filter { File(d, it).length() <= 1000L }
        when {
            isReady(ctx) -> "导入完成（${sizeMb(ctx)} MB）"
            missing.isNotEmpty() -> "已复制部分文件，还缺少：${missing.joinToString("、")}"
            else -> "导入的文件无效，请重新选择 $MODEL_FILE 和 $VOCAB_FILE"
        }
    }

    private fun ensureLoadedLocked(ctx: Context): Pair<Long, UnigramTokenizer> {
        val h = sessionHandle
        val tok = tokenizer
        if (h != 0L && tok != null) return h to tok
        releaseLocked()
        val d = when {
            hasImported(ctx) -> dir(ctx)
            hasBundled(ctx) -> ensureBundledExtractedLocked(ctx)
            else -> throw AiException("请先在 设置 → 大模型助手 导入离线联想模型")
        }
        val loadedTok = UnigramTokenizer.fromFile(File(d, VOCAB_FILE))
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 3)
        val loadedHandle = OfflinePredictNative.nativeCreate(File(d, MODEL_FILE).absolutePath, threads)
        sessionHandle = loadedHandle
        tokenizer = loadedTok
        return loadedHandle to loadedTok
    }

    private fun releaseLocked() {
        idleJob?.cancel()
        idleJob = null
        if (sessionHandle != 0L) {
            runCatching { OfflinePredictNative.nativeRelease(sessionHandle) }
            sessionHandle = 0L
        }
        tokenizer = null
    }

    fun preExtractIfNeeded(ctx: Context) {
        val appCtx = ctx.applicationContext
        if (hasImported(appCtx) || !hasBundled(appCtx)) return
        synchronized(nativeLock) {
            ensureBundledExtractedLocked(appCtx)
        }
    }

    fun release() {
        synchronized(nativeLock) { releaseLocked() }
    }

    private data class Candidate(val text: String, val score: Double, val tokenId: Int)

    private fun unpackRow(packed: LongArray, offset: Int, count: Int): List<Pair<Int, Float>> {
        val out = ArrayList<Pair<Int, Float>>(count)
        for (i in 0 until count) {
            val v = packed[offset + i]
            val tid = (v ushr 32).toInt()
            val logit = java.lang.Float.intBitsToFloat(v.toInt())
            out.add(tid to logit)
        }
        return out
    }

    private fun softmaxTop(items: List<Pair<Int, Float>>): List<Pair<Int, Double>> {
        if (items.isEmpty()) return emptyList()
        val maxLogit = items[0].second.toDouble()
        var sum = 0.0
        val exps = DoubleArray(items.size)
        for (i in items.indices) {
            val e = exp((items[i].second.toDouble() - maxLogit).coerceAtLeast(-40.0))
            exps[i] = e
            sum += e
        }
        val inv = if (sum > 0.0) 1.0 / sum else 0.0
        return items.indices.map { i -> items[i].first to (exps[i] * inv) }
    }

    private fun isPurePunctOrBlank(s: String): Boolean {
        val trimmed = s.trim()
        if (trimmed.isEmpty()) return true
        return trimmed.all { ch ->
            val type = Character.getType(ch)
            ch.isWhitespace() ||
                type == Character.CONNECTOR_PUNCTUATION.toInt() ||
                type == Character.DASH_PUNCTUATION.toInt() ||
                type == Character.START_PUNCTUATION.toInt() ||
                type == Character.END_PUNCTUATION.toInt() ||
                type == Character.INITIAL_QUOTE_PUNCTUATION.toInt() ||
                type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
                type == Character.OTHER_PUNCTUATION.toInt() ||
                type == Character.MATH_SYMBOL.toInt() ||
                type == Character.OTHER_SYMBOL.toInt()
        }
    }

    suspend fun predict(ctx: Context, before: String, variant: Int = 0): List<String> =
        withContext(Dispatchers.Default) {
            val appCtx = ctx.applicationContext
            val contextText = before.takeLast(MAX_INPUT_CHARS)
            if (contextText.isBlank()) return@withContext emptyList()
            synchronized(nativeLock) {
                val (handle, tok) = ensureLoadedLocked(appCtx)
                try {
                    val encoded = tok.encode(contextText)
                    val keepCount = minOf(encoded.size, MAX_SEQ_LEN - 1)
                    val seqLen = 1 + keepCount
                    val inputIds = LongArray(seqLen)
                    inputIds[0] = UnigramTokenizer.BOS_ID.toLong()
                    val startOffset = encoded.size - keepCount
                    for (i in 0 until keepCount) {
                        inputIds[1 + i] = encoded[startOffset + i].toLong()
                    }

                    // Pass 1: top-24 next tokens
                    val topK1 = 24
                    val packed1 = OfflinePredictNative.nativeRunTopK(handle, inputIds, 1, seqLen, topK1)
                    val probs1 = softmaxTop(unpackRow(packed1, 0, packed1.size))

                    val baseCandidates = ArrayList<Candidate>()
                    val expandSeeds = ArrayList<Candidate>()
                    for ((tid, prob) in probs1) {
                        if (tid < 4) continue
                        val piece = tok.decodePiece(tid)
                        val trimmed = piece.trim()
                        if (trimmed.isEmpty() || trimmed.length > 16 || isPurePunctOrBlank(trimmed)) continue
                        val c = Candidate(piece, prob, tid)
                        baseCandidates.add(c)
                        if (expandSeeds.size < 4 && trimmed.length <= 2) {
                            expandSeeds.add(c)
                        }
                        if (baseCandidates.size >= 14) break
                    }

                    // Pass 2: single batched forward call for short-phrase continuation
                    val phrases = ArrayList<Candidate>()
                    if (expandSeeds.isNotEmpty()) {
                        val batchSize = expandSeeds.size
                        val nextSeqLen = minOf(seqLen + 1, MAX_SEQ_LEN)
                        val batchBuf = LongArray(batchSize * nextSeqLen)
                        for (b in 0 until batchSize) {
                            val dstOff = b * nextSeqLen
                            if (seqLen < MAX_SEQ_LEN) {
                                System.arraycopy(inputIds, 0, batchBuf, dstOff, seqLen)
                                batchBuf[dstOff + seqLen] = expandSeeds[b].tokenId.toLong()
                            } else {
                                // Keep BOS at index 0 and shift the rest left by 1
                                batchBuf[dstOff] = UnigramTokenizer.BOS_ID.toLong()
                                System.arraycopy(inputIds, 2, batchBuf, dstOff + 1, MAX_SEQ_LEN - 2)
                                batchBuf[dstOff + MAX_SEQ_LEN - 1] = expandSeeds[b].tokenId.toLong()
                            }
                        }
                        val topK2 = 8
                        val packed2 = OfflinePredictNative.nativeRunTopK(
                            handle, batchBuf, batchSize, nextSeqLen, topK2
                        )
                        for (b in 0 until batchSize) {
                            val seed = expandSeeds[b]
                            val probs2 = softmaxTop(unpackRow(packed2, b * topK2, topK2))
                            var addedForSeed = 0
                            for ((ntid, nprob) in probs2) {
                                if (ntid < 4) continue
                                if (nprob < 0.08) break
                                val nextPiece = tok.decodePiece(ntid)
                                if (nextPiece.isBlank() || isPurePunctOrBlank(nextPiece)) continue
                                val combined = (seed.text + nextPiece).trim()
                                if (combined.length in 2..8) {
                                    phrases.add(Candidate(combined, seed.score * nprob, ntid))
                                    addedForSeed++
                                    if (addedForSeed >= 2) break
                                }
                            }
                        }
                    }

                    val merged = ArrayList<String>()
                    val seen = HashSet<String>()
                    for (c in (phrases + baseCandidates).sortedByDescending { it.score }) {
                        val text = c.text.trim()
                        if (text.isNotEmpty() && text.length <= 16 && seen.add(text)) {
                            merged.add(text)
                        }
                    }
                    if (merged.isEmpty()) return@withContext emptyList()
                    val offset = if (variant > 0 && merged.size > 5) (variant * 5) % merged.size else 0
                    val rotated = if (offset == 0) merged else merged.drop(offset) + merged.take(offset)
                    rotated.take(5)
                } finally {
                    idleJob?.cancel()
                    idleJob = scope.launch { delay(IDLE_RELEASE_MS); release() }
                }
            }
        }
}
