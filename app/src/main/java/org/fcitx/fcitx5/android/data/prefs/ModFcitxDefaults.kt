/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * mod: fcitx config defaults and built-in prediction removal helpers.
 */
package org.fcitx.fcitx5.android.data.prefs

import android.content.Context
import org.fcitx.fcitx5.android.core.Action
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.input.status.StatusSwitchLabel
import java.io.File

object ModFcitxDefaults {

    /** fcitx5-chinese-addons / jyutping config keys belonging to built-in prediction */
    val HIDDEN_PREDICTION_CONFIG_KEYS = setOf(
        "Prediction",
        "PredictionSize",
        "KeepCurrentContext",
        "BackspaceBehaviorOnPrediction",
    )

    private val BUILTIN_PREDICTION_ACTIONS = setOf(
        "pinyin-prediction",
        "table-prediction",
        "jyutping-prediction",
    )

    private val BUILTIN_PREDICTION_RIME_OPTIONS = setOf(
        "prediction",
        "predict",
    )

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

    fun applyBeforeStartup(
        ctx: Context,
        extDataDir: File,
        hasRime: Boolean,
        hasJyutping: Boolean = false,
    ) {
        val configConfDir = File(extDataDir, "config/conf")
        ensureIniKey(File(configConfDir, "pinyin.conf"), "Prediction", "False")
        ensureIniKey(File(configConfDir, "table.conf"), "Prediction", "False")
        val jyutpingConf = File(configConfDir, "jyutping.conf")
        if (hasJyutping || jyutpingConf.exists()) {
            ensureIniKey(jyutpingConf, "Prediction", "False")
        }
        if (hasRime) {
            val profileFile = File(extDataDir, "config/profile")
            if (!profileFile.exists()) {
                profileFile.parentFile?.mkdirs()
                profileFile.writeText(DEFAULT_RIME_PROFILE, Charsets.UTF_8)
            }
            val rimeDir = File(extDataDir, "data/rime")
            org.fcitx.fcitx5.android.data.rime.RimeRadicalLookup.applyDefaultOnce(ctx, rimeDir)
            org.fcitx.fcitx5.android.data.rime.RimeSimplified.applyDefaultOnce(ctx, rimeDir)
        }
    }

    /** True if [actionName] is a built-in engine prediction toggle (pinyin / table / jyutping / Rime). */
    fun isBuiltinPredictionAction(actionName: String): Boolean {
        if (actionName in BUILTIN_PREDICTION_ACTIONS) return true
        if (actionName.startsWith("fcitx-rime-")) {
            val option = actionName.substringAfterLast('-')
            if (option in BUILTIN_PREDICTION_RIME_OPTIONS) return true
        }
        return false
    }

    /** True if a built-in prediction status action is currently enabled and should be turned off. */
    fun isBuiltinPredictionActive(action: Action): Boolean {
        if (!isBuiltinPredictionAction(action.name)) return false
        if (action.icon == "fcitx-remind-active" || action.isChecked) return true
        if (action.name.startsWith("fcitx-rime-")) {
            return StatusSwitchLabel.of(action.shortText, action.name).on == true
        }
        return false
    }

    /** True when the engine is presenting candidates without any composing preedit or aux prompt. */
    fun isBuiltinPredictionCandidate(fcitx: FcitxAPI): Boolean =
        fcitx.clientPreeditCached.isEmpty() &&
                fcitx.inputPanelCached.preedit.isEmpty() &&
                fcitx.inputPanelCached.auxUp.isEmpty() &&
                fcitx.inputPanelCached.auxDown.isEmpty() &&
                fcitx.candidateTotalCached > 0

    /**
     * Sets top-level [key]=[value] (before the first `[Section]` header) in an ini config file.
     * Avoids rewriting the file if the top-level value already matches.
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
                if (trimmed.substring(eq + 1).trim() == value && lines[i] == "$key=$value") {
                    return
                }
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
