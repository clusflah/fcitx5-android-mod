/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Touch-aware neural 26-key full-pinyin typo correction engine using typo_model.int8.onnx.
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
import java.io.File

object PinyinTypoEngine {

    const val MODEL_FILE = "typo_model.int8.onnx"
    private const val BUNDLED_ASSET_DIR = "models/pinyin_typo"
    private const val STAMP_FILE = ".bundled_stamp"
    private const val MAX_SEQ_LEN = 48
    private const val IDLE_RELEASE_MS = 2 * 60 * 1000L

    sealed class TypoDecision {
        data class AutoCorrect(val original: String, val corrected: String) : TypoDecision()
        data class Suggest(val original: String, val corrected: String) : TypoDecision()
    }

    private data class TouchSample(val ch: Char, val dx: Float, val dy: Float)

    private val touchLock = Any()
    private val touchHistory = ArrayList<TouchSample>(48)

    @Volatile
    private var suppressedThisSession = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val nativeLock = Any()
    private var idleJob: Job? = null
    private var sessionHandle: Long = 0L

    @Volatile
    private var bundledAvailable: Boolean? = null

    fun dir(ctx: Context): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "models/pinyin_typo")

    private fun bundledDir(ctx: Context): File =
        File(ctx.filesDir, "bundled_models/pinyin_typo")

    fun hasImported(ctx: Context): Boolean =
        File(dir(ctx), MODEL_FILE).length() > 100_000L

    fun hasBundled(ctx: Context): Boolean {
        bundledAvailable?.let { return it }
        val ok = runCatching {
            MODEL_FILE in ctx.assets.list(BUNDLED_ASSET_DIR).orEmpty()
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
        if (stampFile.exists() && runCatching { stampFile.readText().trim() == stamp }.getOrDefault(false) &&
            modelFile.length() > 100_000L
        ) {
            return dstDir
        }
        dstDir.mkdirs()
        val tmp = File(dstDir, "$MODEL_FILE.part")
        ctx.assets.open("$BUNDLED_ASSET_DIR/$MODEL_FILE").use { input ->
            tmp.outputStream().use { out -> input.copyTo(out) }
        }
        if (modelFile.exists()) modelFile.delete()
        if (!tmp.renameTo(modelFile)) {
            tmp.copyTo(modelFile, overwrite = true)
            tmp.delete()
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
        val targetUri = picked[MODEL_FILE]
            ?: picked.entries.find { it.key.endsWith(".onnx", true) }?.value
            ?: return@withContext "没有选到纠错模型文件（$MODEL_FILE）"

        release()
        val d = dir(ctx).apply { mkdirs() }
        val tmp = File(d, "$MODEL_FILE.part")
        ctx.contentResolver.openInputStream(targetUri)?.use { input ->
            tmp.outputStream().use { input.copyTo(it) }
        }
        val dest = File(d, MODEL_FILE)
        if (dest.exists()) dest.delete()
        tmp.renameTo(dest)

        if (isReady(ctx)) "导入完成（${sizeMb(ctx)} MB）"
        else "导入的文件无效，请选择 $MODEL_FILE"
    }

    fun recordKeyTouch(ch: Char, dx: Float, dy: Float) {
        val lc = ch.lowercaseChar()
        if (lc !in 'a'..'z' && lc != '\'') return
        synchronized(touchLock) {
            if (touchHistory.size >= 96) {
                touchHistory.removeAt(0)
            }
            touchHistory.add(TouchSample(lc, dx.coerceIn(-0.6f, 0.6f), dy.coerceIn(-0.6f, 0.6f)))
        }
    }

    fun onBackspace() {
        synchronized(touchLock) {
            if (touchHistory.isNotEmpty()) {
                touchHistory.removeAt(touchHistory.lastIndex)
            }
        }
    }

    /**
     * Synchronizes [touchHistory] after auto-correct or pill suggestion replaces the
     * trailing [expectedTail] with [replacement], keeping subsequent touch alignment accurate.
     */
    fun onPreeditReplaced(expectedTail: String, replacement: String) {
        synchronized(touchLock) {
            val drop = minOf(expectedTail.length, touchHistory.size)
            repeat(drop) {
                touchHistory.removeAt(touchHistory.lastIndex)
            }
            for (ch in replacement.lowercase()) {
                if (ch in 'a'..'z' || ch == '\'') {
                    if (touchHistory.size >= 96) {
                        touchHistory.removeAt(0)
                    }
                    touchHistory.add(TouchSample(ch, 0f, 0f))
                }
            }
        }
    }

    internal fun alignTouchCoordsForTest(raw: String, touchAware: Boolean): FloatArray =
        alignTouchCoords(raw, touchAware)

    fun resetSession() {
        suppressedThisSession = false
        synchronized(touchLock) {
            touchHistory.clear()
        }
    }

    fun suppressAutoCorrectForSession() {
        suppressedThisSession = true
    }

    /**
     * Extracts the currently composing lowercase ASCII pinyin tail from Rime's preedit
     * (stripping already-selected Chinese prefix and Rime's syllable separator spaces).
     */
    fun extractAsciiTail(preedit: String): String {
        if (preedit.isEmpty()) return ""
        val tail = preedit.takeLastWhile { it == ' ' || it == '\'' || it in 'a'..'z' }
        return tail.replace(" ", "")
    }

    private fun alignTouchCoords(raw: String, touchAware: Boolean): FloatArray {
        val len = raw.length
        val xy = FloatArray(len * 2)
        if (!touchAware || len == 0) return xy
        synchronized(touchLock) {
            if (touchHistory.size >= len) {
                val offset = touchHistory.size - len
                var allMatch = true
                for (i in 0 until len) {
                    if (touchHistory[offset + i].ch != raw[i]) {
                        allMatch = false
                        break
                    }
                }
                if (allMatch) {
                    for (i in 0 until len) {
                        val s = touchHistory[offset + i]
                        xy[i * 2] = s.dx
                        xy[i * 2 + 1] = s.dy
                    }
                    return xy
                }
            }
            // Partial right-to-left suffix match when cursor/prefix shifted
            var hi = touchHistory.lastIndex
            for (i in len - 1 downTo 0) {
                if (hi >= 0 && touchHistory[hi].ch == raw[i]) {
                    xy[i * 2] = touchHistory[hi].dx
                    xy[i * 2 + 1] = touchHistory[hi].dy
                    hi--
                }
            }
        }
        return xy
    }

    private fun ensureLoadedLocked(ctx: Context): Long {
        if (sessionHandle != 0L) return sessionHandle
        val activeDir = when {
            hasImported(ctx) -> dir(ctx)
            hasBundled(ctx) -> ensureBundledExtractedLocked(ctx)
            else -> throw AiException("尚未导入离线拼音纠错模型")
        }
        val threads = 2
        val h = PinyinTypoNative.nativeCreate(File(activeDir, MODEL_FILE).absolutePath, threads)
        sessionHandle = h
        return h
    }

    private fun releaseLocked() {
        idleJob?.cancel()
        idleJob = null
        if (sessionHandle != 0L) {
            runCatching { PinyinTypoNative.nativeRelease(sessionHandle) }
            sessionHandle = 0L
        }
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

    suspend fun evaluate(
        ctx: Context,
        rawPinyin: String,
        touchAware: Boolean,
        autoCorrect: Boolean
    ): TypoDecision? = withContext(Dispatchers.Default) {
        val clean = rawPinyin.lowercase()
        if (clean.length < 3 || clean.length > MAX_SEQ_LEN) return@withContext null
        if (clean.any { it !in 'a'..'z' && it != '\'' }) return@withContext null
        if (PinyinSyllableValidator.isShortAbbrevPinyin(clean)) return@withContext null

        val appCtx = ctx.applicationContext
        if (!isReady(appCtx)) return@withContext null

        val charIds = LongArray(clean.length) { i ->
            val c = clean[i]
            if (c == '\'') PinyinSyllableValidator.APOS_ID else (c - 'a').toLong()
        }
        val touchXy = alignTouchCoords(clean, touchAware)

        val packedOut = synchronized(nativeLock) {
            val handle = ensureLoadedLocked(appCtx)
            try {
                PinyinTypoNative.nativeRun(handle, charIds, touchXy, clean.length)
            } finally {
                idleJob?.cancel()
                idleJob = scope.launch { delay(IDLE_RELEASE_MS); release() }
            }
        }

        val isOriginalValid = PinyinSyllableValidator.isValidFullPinyin(clean, allowIncompleteTail = true)
        if (!isOriginalValid) {
            val (cand, conf) = PinyinSyllableValidator.reconstructEdit(
                clean, packedOut, subThreshold = 0.55f, delThreshold = 0.65f, insThreshold = 0.65f
            )
            if (cand == clean || cand.isEmpty()) return@withContext null
            if (!PinyinSyllableValidator.isValidFullPinyin(cand, allowIncompleteTail = true)) {
                return@withContext null
            }
            return@withContext if (autoCorrect && !suppressedThisSession && conf >= 0.72f) {
                TypoDecision.AutoCorrect(clean, cand)
            } else if (conf >= 0.55f) {
                TypoDecision.Suggest(clean, cand)
            } else null
        } else {
            // Original is already valid full pinyin: NEVER auto-overwrite; only suggest when
            // strong touch/context evidence points to a different complete full-pinyin sequence.
            val (cand, conf) = PinyinSyllableValidator.reconstructEdit(
                clean, packedOut, subThreshold = 0.78f, delThreshold = 0.85f, insThreshold = 0.85f
            )
            if (cand == clean || cand.isEmpty()) return@withContext null
            if (!PinyinSyllableValidator.isCompleteFullPinyin(cand)) return@withContext null
            if (conf >= 0.78f) TypoDecision.Suggest(clean, cand) else null
        }
    }
}
