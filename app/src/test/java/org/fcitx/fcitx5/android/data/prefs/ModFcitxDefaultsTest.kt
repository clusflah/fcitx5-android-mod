/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.prefs

import org.fcitx.fcitx5.android.core.Action
import org.fcitx.fcitx5.android.input.status.StatusSwitchLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModFcitxDefaultsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun action(
        name: String,
        icon: String = "",
        shortText: String = "",
        isChecked: Boolean = false,
    ) = Action(
        id = 1,
        isSeparator = false,
        isCheckable = true,
        isChecked = isChecked,
        name = name,
        icon = icon,
        shortText = shortText,
        longText = shortText,
        menu = null,
    )

    @Test
    fun ensureIniKeyWritesMissingFileAndUpdatesTopLevelOnly() {
        val missing = tmp.root.resolve("config/conf/pinyin.conf")
        ModFcitxDefaults.ensureIniKey(missing, "Prediction", "False")
        assertEquals("Prediction=False\n", missing.readText(Charsets.UTF_8))

        val existingWithTrue = tmp.root.resolve("config/conf/pinyin2.conf")
        existingWithTrue.parentFile.mkdirs()
        existingWithTrue.writeText(
            """
            # comment
            PageSize=7
            Prediction=True

            [Fuzzy]
            VE_UE=True
            """.trimIndent() + "\n",
            Charsets.UTF_8
        )
        ModFcitxDefaults.ensureIniKey(existingWithTrue, "Prediction", "False")
        val updatedText = existingWithTrue.readText(Charsets.UTF_8)
        assertTrue(updatedText.contains("Prediction=False"))
        assertTrue(!updatedText.contains("Prediction=True"))
        assertTrue(updatedText.indexOf("Prediction=False") < updatedText.indexOf("[Fuzzy]"))

        val withoutKey = tmp.root.resolve("config/conf/table.conf")
        withoutKey.writeText(
            """
            OrderPolicy=Fast

            [Other]
            Prediction=True
            """.trimIndent() + "\n",
            Charsets.UTF_8
        )
        ModFcitxDefaults.ensureIniKey(withoutKey, "Prediction", "False")
        val insertedText = withoutKey.readText(Charsets.UTF_8)
        assertTrue(insertedText.indexOf("Prediction=False") < insertedText.indexOf("[Other]"))
        assertTrue(insertedText.contains("[Other]\nPrediction=True"))
    }

    @Test
    fun builtinPredictionActionsAreDetectedAndHidden() {
        assertTrue(ModFcitxDefaults.isBuiltinPredictionAction("pinyin-prediction"))
        assertTrue(ModFcitxDefaults.isBuiltinPredictionAction("table-prediction"))
        assertTrue(ModFcitxDefaults.isBuiltinPredictionAction("jyutping-prediction"))
        assertTrue(ModFcitxDefaults.isBuiltinPredictionAction("fcitx-rime-rime_ice-prediction"))
        assertTrue(ModFcitxDefaults.isBuiltinPredictionAction("fcitx-rime-luna_pinyin-predict"))

        assertFalse(ModFcitxDefaults.isBuiltinPredictionAction("chttrans"))
        assertFalse(ModFcitxDefaults.isBuiltinPredictionAction("fcitx-rime-rime_frost-traditionalization"))
        assertFalse(ModFcitxDefaults.isBuiltinPredictionAction("fcitx-rime-rime_frost-emoji"))

        assertTrue(StatusSwitchLabel.hidden("pinyin-prediction"))
        assertTrue(StatusSwitchLabel.hidden("table-prediction"))
        assertTrue(StatusSwitchLabel.hidden("jyutping-prediction"))
        assertTrue(StatusSwitchLabel.hidden("fcitx-rime-rime_ice-prediction"))
        assertTrue(StatusSwitchLabel.hidden("fcitx-rime-rime_frost-pin_cand"))
        assertFalse(StatusSwitchLabel.hidden("fcitx-rime-rime_frost-traditionalization"))
    }

    @Test
    fun builtinPredictionActiveStateDetection() {
        assertTrue(
            ModFcitxDefaults.isBuiltinPredictionActive(
                action("pinyin-prediction", icon = "fcitx-remind-active")
            )
        )
        assertFalse(
            ModFcitxDefaults.isBuiltinPredictionActive(
                action("pinyin-prediction", icon = "fcitx-remind-inactive")
            )
        )
        assertTrue(
            ModFcitxDefaults.isBuiltinPredictionActive(
                action("fcitx-rime-rime_ice-prediction", shortText = "开启预测 → 关闭预测")
            )
        )
        assertFalse(
            ModFcitxDefaults.isBuiltinPredictionActive(
                action("fcitx-rime-rime_ice-prediction", shortText = "关闭预测 → 开启预测")
            )
        )
        assertFalse(
            ModFcitxDefaults.isBuiltinPredictionActive(
                action("fcitx-rime-rime_frost-chinese_english", shortText = "翻译开 → 翻译关")
            )
        )
    }

    @Test
    fun defaultRimeProfileEnablesRimeAndKeyboardUs() {
        val profile = ModFcitxDefaults.DEFAULT_RIME_PROFILE
        assertTrue(profile.contains("DefaultIM=rime"))
        assertTrue(profile.contains("Name=keyboard-us"))
        assertTrue(profile.contains("Name=rime"))
    }
}
