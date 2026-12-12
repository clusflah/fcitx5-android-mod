/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * mod: disable 白霜拼音's u-prefix radical lookup (radical_lookup) by default so typing
 * words starting with 'u' is not silently swallowed as a radical-lookup prefix.
 * Stored as a removable RimeCustomPatch block in every 白霜 <schema>.custom.yaml.
 */
package org.fcitx.fcitx5.android.data.rime

import android.content.Context
import java.io.File

object RimeRadicalLookup {

    private const val PREF_NAME = "rime_defaults"
    private const val KEY_APPLIED = "disable_u_radical_default_v1"

    private val PATCH = RimeCustomPatch(
        begin = "# >>> 关闭 u 开头拆字反查（由小企鹅输入法默认添加，可在设置 → Rime 语法模型中恢复）",
        end = "# <<< 关闭 u 开头拆字反查",
        created = "${RimeCustomPatch.CREATED_PREFIX}（关闭 u 开头拆字反查）"
    )

    private val SETTINGS = listOf(
        "\"recognizer/patterns/radical_lookup\"" to "\"\""
    )

    /** True when u-prefix radical lookup is disabled by this patch. */
    fun isDisabled(ctx: Context): Boolean =
        PATCH.read(File(RimeGrammar.rimeDir(ctx), "rime_frost.custom.yaml")) != null

    /** Disables u-prefix radical lookup across all 白霜 schemas; returns files that couldn't be patched. */
    fun disable(ctx: Context): List<String> = disableIn(RimeGrammar.rimeDir(ctx))

    fun disableIn(rimeDir: File): List<String> =
        PATCH.apply(rimeDir, RimeGrammar.SCHEMAS, SETTINGS)

    /** Removes the patch so 白霜's default u-prefix radical lookup is restored. */
    fun restore(ctx: Context) = PATCH.remove(RimeGrammar.rimeDir(ctx), RimeGrammar.SCHEMAS)

    /**
     * Applies the default patch once before fcitx starts, unless the user already manually
     * customized `recognizer/patterns/radical_lookup` in `rime_frost.custom.yaml`.
     */
    fun applyDefaultOnce(ctx: Context, rimeDir: File) {
        val sp = ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (sp.getBoolean(KEY_APPLIED, false)) return
        val frostCustom = File(rimeDir, "rime_frost.custom.yaml")
        val alreadyCustomized = frostCustom.exists() &&
            runCatching { frostCustom.readText().contains("recognizer/patterns/radical_lookup") }.getOrDefault(false)
        if (!alreadyCustomized) {
            disableIn(rimeDir)
        }
        sp.edit().putBoolean(KEY_APPLIED, true).apply()
    }
}
