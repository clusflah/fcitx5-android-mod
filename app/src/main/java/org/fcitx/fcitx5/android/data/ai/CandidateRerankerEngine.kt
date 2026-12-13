/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Context-cached neural Chinese Pinyin candidate reranker engine.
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
import org.fcitx.fcitx5.android.core.CandidateWord
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.Reader
import kotlin.math.ln

class RerankerCharVocab(tokens: List<String>) {
    private val tokToId = HashMap<String, Long>(tokens.size * 2)

    init {
        for (i in tokens.indices) {
            tokToId[tokens[i]] = i.toLong()
        }
    }

    val size: Int get() = tokToId.size

    fun tokenIdOf(ch: Char): Long = tokToId[ch.toString()] ?: UNK_ID

    /**
     * Counts characters in [word] that are unknown or in the rare/traditional tail of the frequency-sorted vocab.
     * Only active for full-size vocabs (>= [MIN_VOCAB_SIZE_FOR_RARE_PENALTY]) so small test vocabs are unaffected.
     */
    fun countRareOrUnknownChars(
        word: String,
        rareThreshold: Long = RARE_CHAR_VOCAB_THRESHOLD
    ): Int {
        if (size < MIN_VOCAB_SIZE_FOR_RARE_PENALTY) return 0
        var count = 0
        for (ch in word) {
            val id = tokenIdOf(ch)
            if (id == UNK_ID || id >= rareThreshold) count++
        }
        return count
    }

    fun encodeContext(contextText: String, maxLen: Int = MAX_CTX_LEN): LongArray {
        val cleaned = buildString(contextText.length) {
            for (c in contextText) {
                if (c != '\n' && c != '\r' && c != '\t' && c != ' ') append(c)
            }
        }
        val keep = (maxLen - 1).coerceAtLeast(0)
        val tail = if (cleaned.length > keep) cleaned.substring(cleaned.length - keep) else cleaned
        val out = LongArray(1 + tail.length)
        out[0] = BOS_ID
        for (i in tail.indices) {
            out[1 + i] = tokToId[tail[i].toString()] ?: UNK_ID
        }
        return out
    }

    data class EncodedCandidates(val ids: LongArray, val mask: FloatArray, val maxLen: Int)

    fun encodeCandidates(candidates: List<String>, maxCandLen: Int = MAX_CAND_LEN): EncodedCandidates {
        val maxL = (candidates.maxOfOrNull { it.length } ?: 1).coerceIn(1, maxCandLen)
        val n = candidates.size
        val ids = LongArray(n * maxL) { PAD_ID }
        val mask = FloatArray(n * maxL)
        for (k in 0 until n) {
            val w = candidates[k]
            val limit = minOf(w.length, maxL)
            val base = k * maxL
            for (j in 0 until limit) {
                ids[base + j] = tokToId[w[j].toString()] ?: UNK_ID
                mask[base + j] = 1f
            }
        }
        return EncodedCandidates(ids, mask, maxL)
    }

    companion object {
        const val PAD_ID = 0L
        const val UNK_ID = 1L
        const val BOS_ID = 2L
        const val EOS_ID = 3L
        const val MAX_CTX_LEN = 48
        const val MAX_CAND_LEN = 16
        const val RARE_CHAR_VOCAB_THRESHOLD = 4500L
        const val MIN_VOCAB_SIZE_FOR_RARE_PENALTY = 5000

        fun fromFile(file: File): RerankerCharVocab =
            file.bufferedReader(Charsets.UTF_8).use { fromReader(it) }

        fun fromReader(reader: Reader): RerankerCharVocab {
            val list = ArrayList<String>(8600)
            BufferedReader(reader).forEachLine { ln ->
                val tok = ln.trimEnd('\r', '\n')
                if (tok.isNotEmpty()) list.add(tok)
            }
            return RerankerCharVocab(list)
        }
    }
}

object RerankerPolicy {
    fun isPureHanzi(s: String): Boolean {
        if (s.isEmpty()) return false
        for (ch in s) {
            if (ch !in '\u4e00'..'\u9fff') return false
        }
        return true
    }

    /**
     * Collects original candidate indices matching the leading candidate's length (1..12) when pure Hanzi.
     * Avoids mixing partial-syllable shorter words ahead of full-phrase candidates.
     */
    fun extractEligibleSlots(candidates: List<String>, maxCheck: Int = 12): IntArray {
        if (candidates.size < 2) return IntArray(0)
        val head = candidates[0]
        if (!isPureHanzi(head) || head.length !in 1..12) return IntArray(0)
        val targetLen = head.length
        val limit = minOf(candidates.size, maxCheck)
        val slots = ArrayList<Int>(limit)
        for (i in 0 until limit) {
            val w = candidates[i]
            if (w.length == targetLen && isPureHanzi(w)) {
                slots.add(i)
            }
        }
        return if (slots.size >= 2) slots.toIntArray() else IntArray(0)
    }

    /** Extracts already-selected Chinese prefix left of ASCII syllables in Rime's preedit. */
    fun extractHanziPreeditPrefix(preedit: String): String {
        if (preedit.isEmpty()) return ""
        return preedit.takeWhile { it in '\u4e00'..'\u9fff' || it == ' ' }.replace(" ", "")
    }

    /**
     * Strips the currently composing [clientPreedit] from the end of [editorBefore] returned by
     * `InputConnection.getTextBeforeCursor()`, so the reranker never treats the currently typed
     * candidate itself as preceding context (which would make the model strongly penalize the true
     * top candidate for repeating itself, e.g. "在在" / "而而").
     */
    fun stripComposingSuffix(editorBefore: String, clientPreedit: String): String {
        if (editorBefore.isEmpty() || clientPreedit.isEmpty()) return editorBefore
        return if (editorBefore.endsWith(clientPreedit)) {
            editorBefore.substring(0, editorBefore.length - clientPreedit.length)
        } else {
            editorBefore
        }
    }

    /**
     * Returns true only when [contextText] provides meaningful Chinese context for reranking [targetLen]-char candidates.
     * - Empty / non-Hanzi context: skip reranking entirely and preserve Rime's frequency order.
     * - Single-char candidates right after clause/sentence punctuation (e.g. "，", "。"): skip reranking,
     *   since weak boundary context can let rare/traditional single chars outscore high-frequency chars.
     */
    fun hasUsableContext(contextText: String, targetLen: Int): Boolean {
        val trimmed = contextText.trimEnd()
        if (trimmed.isEmpty()) return false
        var hasHanzi = false
        for (ch in trimmed) {
            if (ch in '\u4e00'..'\u9fff') {
                hasHanzi = true
                break
            }
        }
        if (!hasHanzi) return false
        if (targetLen <= 1) {
            val last = trimmed.last()
            if (last !in '\u4e00'..'\u9fff' && !last.isDigit()) return false
        }
        return true
    }

    /**
     * Blends neural context score with Rime frequency rank prior (`-alpha * ln(rank + 1)`) and optional
     * per-candidate [penalties] (e.g. for rare/traditional tail-vocab characters).
     * Never overrides candidate #0 unless another slot beats #0 by at least [margin].
     * Returns the reordered array of original candidate indices, or null if unchanged.
     */
    fun selectRerankedOrder(
        eligibleOrigIndices: IntArray,
        rawScores: FloatArray,
        alpha: Float,
        margin: Float,
        penalties: FloatArray? = null
    ): IntArray? {
        val m = eligibleOrigIndices.size
        if (m < 2 || rawScores.size != m) return null
        val fused = FloatArray(m) { i ->
            val pen = if (penalties != null && i < penalties.size) penalties[i] else 0f
            rawScores[i] - alpha * ln(eligibleOrigIndices[i].toFloat() + 1f) - pen
        }
        var bestSlot = 0
        for (i in 1 until m) {
            if (fused[i] > fused[bestSlot]) bestSlot = i
        }
        val promoteTop = bestSlot != 0 && fused[bestSlot] >= fused[0] + margin
        val sortedRest = if (promoteTop) {
            (0 until m).sortedByDescending { fused[it] }
        } else {
            listOf(0) + (1 until m).sortedByDescending { fused[it] }
        }
        var changed = false
        val out = IntArray(m)
        for (i in 0 until m) {
            out[i] = eligibleOrigIndices[sortedRest[i]]
            if (out[i] != eligibleOrigIndices[i]) changed = true
        }
        return if (changed) out else null
    }
}

object CandidateRerankerEngine {
    const val MODEL_CTX_FILE = "reranker_ctx.int8.onnx"
    const val MODEL_SCORE_FILE = "reranker_score.int8.onnx"
    const val VOCAB_FILE = "reranker_vocab.txt"
    const val META_FILE = "reranker_meta.json"

    private const val BUNDLED_ASSET_DIR = "models/reranker"
    private const val STAMP_FILE = ".bundled_stamp"
    private const val IDLE_RELEASE_MS = 5 * 60 * 1000L

    internal var DEFAULT_ALPHA = 0.0f
    internal var DEFAULT_MARGIN = 0.20f

    private const val SINGLE_CHAR_MIN_ALPHA = 0.45f
    private const val PHRASE_MIN_ALPHA = 0.15f
    private const val SINGLE_CHAR_MIN_MARGIN = 0.35f
    private const val RARE_SINGLE_CHAR_PENALTY = 100.0f
    private const val RARE_PHRASE_CHAR_PENALTY = 1.2f

    data class RerankResult(
        val reorderedCandidates: Array<CandidateWord>,
        val reorderedOrigIndices: IntArray,
        val topOrigIndex: Int,
        val elapsedMs: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val nativeLock = Any()
    private var idleJob: Job? = null
    private var sessionHandle: Long = 0L
    private var vocab: RerankerCharVocab? = null
    private var activeAlpha: Float = DEFAULT_ALPHA
    private var activeMargin: Float = DEFAULT_MARGIN

    @Volatile
    private var bundledAvailable: Boolean? = null

    fun dir(ctx: Context): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "models/reranker")

    private fun bundledDir(ctx: Context): File =
        File(ctx.filesDir, "bundled_models/reranker")

    fun hasImported(ctx: Context): Boolean {
        val d = dir(ctx)
        return File(d, MODEL_CTX_FILE).length() > 100_000L &&
            File(d, MODEL_SCORE_FILE).length() > 100_000L &&
            File(d, VOCAB_FILE).length() > 1_000L
    }

    fun hasBundled(ctx: Context): Boolean {
        bundledAvailable?.let { return it }
        val ok = runCatching {
            val list = ctx.assets.list(BUNDLED_ASSET_DIR)?.toSet().orEmpty()
            MODEL_CTX_FILE in list && MODEL_SCORE_FILE in list && VOCAB_FILE in list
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
        for (name in listOf(MODEL_CTX_FILE, MODEL_SCORE_FILE, VOCAB_FILE, META_FILE)) {
            picked[name]?.let { targets[name] = it }
        }
        if (targets.isEmpty()) {
            return@withContext "没有选到需要的重排模型文件（$MODEL_CTX_FILE、$MODEL_SCORE_FILE、$VOCAB_FILE）"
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
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        }
        val missing = listOf(MODEL_CTX_FILE, MODEL_SCORE_FILE, VOCAB_FILE).filter {
            File(d, it).length() <= 1_000L
        }
        when {
            hasImported(ctx) -> "导入完成（${sizeMb(ctx)} MB）"
            missing.isNotEmpty() -> "已复制部分文件，还缺少：${missing.joinToString("、")}"
            else -> "导入的文件无效，请重新选择 $MODEL_CTX_FILE、$MODEL_SCORE_FILE 和 $VOCAB_FILE"
        }
    }

    private fun appStamp(ctx: Context): String = runCatching {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        "${info.versionName}:${info.lastUpdateTime}"
    }.getOrDefault("builtin")

    private fun ensureBundledExtractedLocked(ctx: Context): File {
        val dstDir = bundledDir(ctx)
        val stamp = appStamp(ctx)
        val stampFile = File(dstDir, STAMP_FILE)
        val ctxF = File(dstDir, MODEL_CTX_FILE)
        val scF = File(dstDir, MODEL_SCORE_FILE)
        val vocF = File(dstDir, VOCAB_FILE)
        if (stampFile.exists() && runCatching { stampFile.readText().trim() == stamp }.getOrDefault(false) &&
            ctxF.length() > 100_000L && scF.length() > 100_000L && vocF.length() > 1_000L
        ) {
            return dstDir
        }
        dstDir.mkdirs()
        val assetSet = runCatching { ctx.assets.list(BUNDLED_ASSET_DIR)?.toSet().orEmpty() }.getOrDefault(emptySet())
        val files = listOf(MODEL_CTX_FILE, MODEL_SCORE_FILE, VOCAB_FILE, META_FILE).filter { it in assetSet }
        for (name in files) {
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

    private fun loadMetaLocked(d: File) {
        val metaFile = File(d, META_FILE)
        if (!metaFile.exists()) {
            activeAlpha = DEFAULT_ALPHA
            activeMargin = DEFAULT_MARGIN
            return
        }
        runCatching {
            val obj = JSONObject(metaFile.readText())
            activeAlpha = obj.optDouble("alpha", DEFAULT_ALPHA.toDouble()).toFloat()
            activeMargin = obj.optDouble("margin", DEFAULT_MARGIN.toDouble()).toFloat()
        }.onFailure {
            activeAlpha = DEFAULT_ALPHA
            activeMargin = DEFAULT_MARGIN
        }
    }

    private fun ensureLoadedLocked(ctx: Context): Pair<Long, RerankerCharVocab> {
        val h = sessionHandle
        val v = vocab
        if (h != 0L && v != null) return h to v
        releaseLocked()
        val d = when {
            hasImported(ctx) -> dir(ctx)
            hasBundled(ctx) -> ensureBundledExtractedLocked(ctx)
            else -> throw AiException("尚未导入候选重排模型")
        }
        loadMetaLocked(d)
        val loadedVocab = RerankerCharVocab.fromFile(File(d, VOCAB_FILE))
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 3)
        val loadedHandle = CandidateRerankerNative.nativeCreate(
            File(d, MODEL_CTX_FILE).absolutePath,
            File(d, MODEL_SCORE_FILE).absolutePath,
            threads
        )
        sessionHandle = loadedHandle
        vocab = loadedVocab
        return loadedHandle to loadedVocab
    }

    private fun releaseLocked() {
        idleJob?.cancel()
        idleJob = null
        if (sessionHandle != 0L) {
            runCatching { CandidateRerankerNative.nativeRelease(sessionHandle) }
            sessionHandle = 0L
        }
        vocab = null
    }

    fun isSessionLoaded(): Boolean = sessionHandle != 0L && vocab != null

    fun preExtractIfNeeded(ctx: Context) {
        val appCtx = ctx.applicationContext
        if (hasImported(appCtx) || !hasBundled(appCtx)) return
        synchronized(nativeLock) {
            ensureBundledExtractedLocked(appCtx)
        }
    }

    fun warmup(ctx: Context) {
        val appCtx = ctx.applicationContext
        if (!isReady(appCtx)) return
        synchronized(nativeLock) {
            ensureLoadedLocked(appCtx)
            idleJob?.cancel()
            idleJob = scope.launch { delay(IDLE_RELEASE_MS); release() }
        }
    }

    fun release() {
        synchronized(nativeLock) { releaseLocked() }
    }

    suspend fun prewarmContext(ctx: Context, contextText: String) = withContext(Dispatchers.Default) {
        val appCtx = ctx.applicationContext
        if (!isReady(appCtx)) return@withContext
        synchronized(nativeLock) {
            val (handle, v) = ensureLoadedLocked(appCtx)
            try {
                val ids = v.encodeContext(contextText)
                CandidateRerankerNative.nativePrewarmContext(handle, ids)
            } finally {
                idleJob?.cancel()
                idleJob = scope.launch { delay(IDLE_RELEASE_MS); release() }
            }
        }
    }

    suspend fun rerank(
        ctx: Context,
        contextText: String,
        candidates: Array<CandidateWord>
    ): RerankResult? = withContext(Dispatchers.Default) {
        val appCtx = ctx.applicationContext
        if (candidates.size < 2 || !isReady(appCtx)) return@withContext null

        val previewCount = minOf(candidates.size, 12)
        val previewTexts = List(previewCount) { candidates[it].text }
        val eligibleOrig = RerankerPolicy.extractEligibleSlots(previewTexts, previewCount)
        if (eligibleOrig.size < 2) return@withContext null

        val targetLen = candidates[eligibleOrig[0]].text.length
        if (!RerankerPolicy.hasUsableContext(contextText, targetLen)) return@withContext null

        val eligibleTexts = List(eligibleOrig.size) { candidates[eligibleOrig[it]].text }
        val t0 = System.nanoTime()

        val (rawScores, penalties) = synchronized(nativeLock) {
            val (handle, v) = ensureLoadedLocked(appCtx)
            try {
                val ctxIds = v.encodeContext(contextText)
                val enc = v.encodeCandidates(eligibleTexts)
                val scores = CandidateRerankerNative.nativeScore(
                    handle, ctxIds, enc.ids, enc.mask, eligibleTexts.size, enc.maxLen
                )
                val perCharPenalty = if (targetLen <= 1) RARE_SINGLE_CHAR_PENALTY else RARE_PHRASE_CHAR_PENALTY
                val pen = FloatArray(eligibleTexts.size) { idx ->
                    v.countRareOrUnknownChars(eligibleTexts[idx]) * perCharPenalty
                }
                scores to pen
            } finally {
                idleJob?.cancel()
                idleJob = scope.launch { delay(IDLE_RELEASE_MS); release() }
            }
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

        val effectiveAlpha = maxOf(
            activeAlpha,
            if (targetLen <= 1) SINGLE_CHAR_MIN_ALPHA else PHRASE_MIN_ALPHA
        )
        val effectiveMargin = if (targetLen <= 1) maxOf(activeMargin, SINGLE_CHAR_MIN_MARGIN) else activeMargin

        val reorderedEligible = RerankerPolicy.selectRerankedOrder(
            eligibleOrig, rawScores, effectiveAlpha, effectiveMargin, penalties
        ) ?: return@withContext null

        // Build full reordered list preserving original indices for ineligible slots and tail items
        val fullCandidates = candidates.copyOf()
        val fullOrigIndices = IntArray(candidates.size) { it }
        for (i in eligibleOrig.indices) {
            val slot = eligibleOrig[i]
            val srcIdx = reorderedEligible[i]
            fullCandidates[slot] = candidates[srcIdx]
            fullOrigIndices[slot] = srcIdx
        }
        RerankResult(
            reorderedCandidates = fullCandidates,
            reorderedOrigIndices = fullOrigIndices,
            topOrigIndex = fullOrigIndices[0],
            elapsedMs = elapsedMs
        )
    }
}
