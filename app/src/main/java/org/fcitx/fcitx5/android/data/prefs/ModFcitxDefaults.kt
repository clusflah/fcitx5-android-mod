/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * mod: first-run fcitx config defaults applied before native startupFcitx().
 */
package org.fcitx.fcitx5.android.data.prefs

import android.content.Context
import java.io.File

object ModFcitxDefaults {

    private const val PREF_FILE = "mod_ux"
    private const val KEY_BUILTIN_PREDICTION_DISABLED = "disable_builtin_prediction_v1"

    internal val DEFAULT_RIME_PROFILE = """
        [Groups/0]
        Name=Default
        Default Layout=us
        DefaultIM=rime

        [Groups/0/Items/0]
        Name=keyboard-us

        [Groups/0/Items/1]
        Name=rime

        [GroupOrder]
        0=Default
        """.trimIndent() + "\n"

    fun applyBeforeStartup(ctx: Context, extDataDir: File, hasRime: Boolean) {
        val sp = runCatching {
            ctx.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        }.getOrNull()
        if (sp == null || !sp.getBoolean(KEY_BUILTIN_PREDICTION_DISABLED, false)) {
            val configConfDir = File(extDataDir, "config/conf")
            ensureIniKey(File(configConfDir, "pinyin.conf"), "Prediction", "False")
            ensureIniKey(File(configConfDir, "table.conf"), "Prediction", "False")
            sp?.edit()?.putBoolean(KEY_BUILTIN_PREDICTION_DISABLED, true)?.apply()
        }
        if (hasRime) {
            val profileFile = File(extDataDir, "config/profile")
            if (!profileFile.exists()) {
                profileFile.parentFile?.mkdirs()
                profileFile.writeText(DEFAULT_RIME_PROFILE, Charsets.UTF_8)
            }
        }
    }

    /**
     * Sets top-level [key]=[value] (before the first `[Section]` header) in an ini config file.
     * Existing user modifications after the one-time init flag remain untouched.
     */
    internal fun ensureIniKey(file: File, key: String, value: String) {
        file.parentFile?.mkdirs()
        if (!file.exists()) {
            file.writeText("$key=$value\n", Charsets.UTF_8)
            return
        }
        val lines = file.readLines(Charsets.UTF_8).toMutableList()
        val firstSectionIdx = lines.indexOfFirst { it.trimStart().startsWith("[") }
        val limit = if (firstSectionIdx >= 0) firstSectionIdx else lines.size
        var replaced = false
        for (i in 0 until limit) {
            val trimmed = lines[i].trimStart()
            if (trimmed.startsWith("#") || trimmed.startsWith(";")) continue
            val eq = trimmed.indexOf('=')
            if (eq > 0 && trimmed.substring(0, eq).trim() == key) {
                lines[i] = "$key=$value"
                replaced = true
                break
            }
        }
        if (!replaced) {
            lines.add(limit, "$key=$value")
        }
        file.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
    }
}
