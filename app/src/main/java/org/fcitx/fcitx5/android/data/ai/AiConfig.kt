/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * LLM assistant (大模型) configuration: providers, API keys, custom prompts.
 */
package org.fcitx.fcitx5.android.data.ai

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * [defaultModel]: the provider's strongest model, used by the assistant.
 * [defaultPredictModel]: its fastest model, used by AI 联想; null = same as the assistant's model.
 */
enum class AiProvider(
    val label: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val defaultPredictModel: String?
) {
    Gemini(
        "Gemini", "https://generativelanguage.googleapis.com/v1beta",
        "gemini-3.1-pro-preview", "gemini-3.5-flash-lite"
    ),
    DeepSeek("DeepSeek", "https://api.deepseek.com", "deepseek-v4-pro", "deepseek-flash"),
    Kimi("Kimi", "https://api.moonshot.cn/v1", "kimi-k3", "kimi-k2.6"),

    /** Any OpenAI-compatible server, e.g. Pocket LLM's LAN server running on this phone */
    Local("本地模型", "http://127.0.0.1:8080/v1", "qwen3_litert", null);
}

data class AiPrompt(
    val id: String = UUID.randomUUID().toString(),
    var name: String,
    var content: String
)

object AiConfig {

    private fun sp(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences("ai_assist", Context.MODE_PRIVATE)

    fun provider(ctx: Context): AiProvider =
        runCatching { AiProvider.valueOf(sp(ctx).getString("provider", null)!!) }
            .getOrDefault(AiProvider.DeepSeek)

    fun setProvider(ctx: Context, p: AiProvider) = sp(ctx).edit().putString("provider", p.name).apply()

    /** Model used by AI 联想; null = same as the default model */
    fun predictProvider(ctx: Context): AiProvider? =
        runCatching { AiProvider.valueOf(sp(ctx).getString("predict_provider", null)!!) }.getOrNull()

    fun setPredictProvider(ctx: Context, p: AiProvider?) =
        sp(ctx).edit().putString("predict_provider", p?.name).apply()

    fun predictUseOffline(ctx: Context): Boolean {
        val p = sp(ctx)
        if (p.contains("predict_use_offline")) return p.getBoolean("predict_use_offline", true)
        return p.getString("predict_provider", null) == null
    }

    fun setPredictUseOffline(ctx: Context, enabled: Boolean) =
        sp(ctx).edit().putBoolean("predict_use_offline", enabled).apply()

    fun predictIsLocalOrOffline(ctx: Context): Boolean {
        if (predictUseOffline(ctx)) return true
        val p = predictProvider(ctx) ?: provider(ctx)
        return p == AiProvider.Local || CloudConsent.isOnDevice(ctx, p)
    }

    fun predictDelayMs(ctx: Context): Int {
        val kb = org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().keyboard
        return if (predictIsLocalOrOffline(ctx)) kb.aiPredictLocalDelay.getValue()
        else kb.aiPredictDelay.getValue()
    }

    private const val KS_PROVIDER = "AndroidKeyStore"
    private const val KS_ALIAS = "fcitx5_ai_assist_key_v1"
    private const val ENC_PREFIX = "enc:v1:"

    @Synchronized
    private fun keystoreKey(): javax.crypto.SecretKey {
        val ks = java.security.KeyStore.getInstance(KS_PROVIDER).apply { load(null) }
        (ks.getKey(KS_ALIAS, null) as? javax.crypto.SecretKey)?.let { return it }
        val gen = javax.crypto.KeyGenerator.getInstance(
            android.security.keystore.KeyProperties.KEY_ALGORITHM_AES,
            KS_PROVIDER
        )
        gen.init(
            android.security.keystore.KeyGenParameterSpec.Builder(
                KS_ALIAS,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                    android.security.keystore.KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encryptApiKey(plain: String): String {
        if (plain.isEmpty() || plain.startsWith(ENC_PREFIX)) return plain
        return runCatching {
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, keystoreKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val out = ByteArray(1 + iv.size + ct.size)
            out[0] = iv.size.toByte()
            System.arraycopy(iv, 0, out, 1, iv.size)
            System.arraycopy(ct, 0, out, 1 + iv.size, ct.size)
            ENC_PREFIX + android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP)
        }.getOrDefault(plain)
    }

    private fun decryptApiKey(stored: String?): String {
        if (stored.isNullOrEmpty()) return ""
        if (!stored.startsWith(ENC_PREFIX)) return stored
        return runCatching {
            val raw = android.util.Base64.decode(stored.removePrefix(ENC_PREFIX), android.util.Base64.NO_WRAP)
            if (raw.size < 2) return ""
            val ivLen = raw[0].toInt() and 0xFF
            if (ivLen <= 0 || raw.size <= 1 + ivLen) return ""
            val iv = raw.copyOfRange(1, 1 + ivLen)
            val ct = raw.copyOfRange(1 + ivLen, raw.size)
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, keystoreKey(), javax.crypto.spec.GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun apiKey(ctx: Context, p: AiProvider) = decryptApiKey(sp(ctx).getString("key_${p.name}", ""))
    fun model(ctx: Context, p: AiProvider) =
        sp(ctx).getString("model_${p.name}", "")!!.trim()
            .takeUnless { it.isBlank() || isRetired(it) } ?: p.defaultModel

    /**
     * Model names the providers have shut down; requests with them fail, so fall back to the default.
     * DeepSeek: deepseek-chat / deepseek-reasoner (2026-07-24).
     * Kimi: kimi-latest, kimi-thinking-preview, kimi-k2-* series, kimi-k2.5, moonshot-v1-* (2025-11 – 2026-08).
     */
    fun isRetired(model: String): Boolean {
        val m = model.lowercase()
        return m == "deepseek-chat" || m == "deepseek-reasoner" ||
                m == "kimi-latest" || m == "kimi-thinking-preview" || m == "kimi-k2.5" ||
                m.startsWith("kimi-k2-") || m.startsWith("moonshot-v1-")
    }
    fun baseUrl(ctx: Context, p: AiProvider) =
        sp(ctx).getString("url_${p.name}", "")!!.ifBlank { p.defaultBaseUrl }
    fun rawModel(ctx: Context, p: AiProvider) = sp(ctx).getString("model_${p.name}", "")!!

    /** Model used by AI 联想 on this provider; blank = the provider's fastest model (local: same as [model]) */
    fun predictModel(ctx: Context, p: AiProvider) =
        rawPredictModel(ctx, p).trim().takeUnless { it.isBlank() || isRetired(it) }
            ?: p.defaultPredictModel ?: model(ctx, p)
    fun rawPredictModel(ctx: Context, p: AiProvider) = sp(ctx).getString("predict_model_${p.name}", "")!!
    fun setPredictModel(ctx: Context, p: AiProvider, model: String) =
        sp(ctx).edit().putString("predict_model_${p.name}", model.trim()).apply()
    fun rawBaseUrl(ctx: Context, p: AiProvider) = sp(ctx).getString("url_${p.name}", "")!!

    fun saveProvider(ctx: Context, p: AiProvider, key: String, model: String, url: String) {
        val cleanKey = key.trim()
        sp(ctx).edit()
            .putString("key_${p.name}", if (cleanKey.isEmpty()) "" else encryptApiKey(cleanKey))
            .putString("model_${p.name}", model.trim())
            .putString("url_${p.name}", url.trim())
            .apply()
    }


    /**
     * Image generation (生成图片): its own provider and model per provider. Only Gemini has a default;
     * DeepSeek / Kimi have no image API, but their entry works with an OpenAI-compatible URL.
     */
    const val DEFAULT_GEMINI_IMAGE_MODEL = "gemini-nano-banana-2.1"

    fun imageProvider(ctx: Context): AiProvider =
        runCatching { AiProvider.valueOf(sp(ctx).getString("image_provider", null)!!) }
            .getOrDefault(AiProvider.Gemini)
    fun setImageProvider(ctx: Context, p: AiProvider) = sp(ctx).edit().putString("image_provider", p.name).apply()
    fun rawImageModel(ctx: Context, p: AiProvider) = sp(ctx).getString("image_model_${p.name}", "")!!
    fun imageModel(ctx: Context, p: AiProvider) =
        rawImageModel(ctx, p).trim().ifBlank { if (p == AiProvider.Gemini) DEFAULT_GEMINI_IMAGE_MODEL else "" }
    fun setImageModel(ctx: Context, p: AiProvider, model: String) =
        sp(ctx).edit().putString("image_model_${p.name}", model.trim()).apply()

    fun lastPrompt(ctx: Context) = sp(ctx).getString("last_prompt", null)
    fun setLastPrompt(ctx: Context, id: String?) = sp(ctx).edit().putString("last_prompt", id).apply()

    /** How the assistant shows replies: 0 = plain text, 1 = rich text, 2 = raw Markdown */
    fun outputFormat(ctx: Context) = sp(ctx).getInt("output_format", 0)
    fun setOutputFormat(ctx: Context, f: Int) = sp(ctx).edit().putInt("output_format", f).apply()

    private val defaults = listOf(
        AiPrompt(name = "润色", content = "请润色下面的文字，使其通顺自然，保持原意和语言，只输出润色后的结果。"),
        AiPrompt(name = "翻译成英文", content = "把下面的内容翻译成地道的英文，只输出译文。"),
        AiPrompt(name = "翻译成中文", content = "把下面的内容翻译成简体中文，只输出译文。"),
        AiPrompt(name = "帮我回复", content = "下面是别人发给我的消息，请帮我写一条得体、简洁的回复，只输出回复内容。"),
        AiPrompt(name = "总结", content = "用简洁的中文总结下面内容的要点。"),
        AiPrompt(name = "直接提问", content = "")
    )

    fun prompts(ctx: Context): MutableList<AiPrompt> {
        val raw = sp(ctx).getString("prompts", null) ?: return defaults.map { it.copy() }.toMutableList()
        return runCatching {
            val arr = JSONArray(raw)
            MutableList(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                AiPrompt(o.getString("id"), o.getString("name"), o.getString("content"))
            }
        }.getOrElse { defaults.map { it.copy() }.toMutableList() }
    }

    fun savePrompts(ctx: Context, list: List<AiPrompt>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("content", it.content)) }
        sp(ctx).edit().putString("prompts", arr.toString()).apply()
    }
}

/**
 * Text the assistant wants typed into the app the user came from.
 * The assistant runs in its own Activity, so the text is committed when that app's editor regains focus.
 */
object AiPendingCommit {
    /** a generated image to insert (content:// uri from AiImageStore) */
    private var image: Pair<android.net.Uri, String>? = null
    private var imageTime = 0L

    fun setImage(uri: android.net.Uri, mime: String) { image = uri to mime; imageTime = SystemClock.elapsedRealtime() }

    fun takeImage(): Pair<android.net.Uri, String>? {
        val i = image ?: return null
        image = null
        return if (SystemClock.elapsedRealtime() - imageTime < 60_000) i else null
    }

    private var text: CharSequence? = null
    private var time = 0L

    /** apps whose editor turns ![](address) lines into pictures (日迹); they get [imageText] instead */
    val IMAGE_LINK_APPS = setOf("app.birthdayreminder")

    /** the reply with its pictures as ![](address) lines, and the content:// uris among them */
    var imageText: Pair<String, List<android.net.Uri>>? = null
        private set

    /** May be styled (rich text mode); apps that support it keep bold etc. */
    fun set(t: CharSequence, withImages: Pair<String, List<android.net.Uri>>? = null) {
        text = t; imageText = withImages; time = SystemClock.elapsedRealtime()
    }

    fun take(): CharSequence? {
        val t = text ?: return null
        text = null
        return if (SystemClock.elapsedRealtime() - time < 60_000) t else null
    }

    fun takeImageText(): Pair<String, List<android.net.Uri>>? = imageText.also { imageText = null }
}
