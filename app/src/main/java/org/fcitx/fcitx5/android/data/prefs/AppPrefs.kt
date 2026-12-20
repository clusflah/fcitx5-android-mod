/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.prefs

import android.content.SharedPreferences
import android.os.Build
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.InputFeedbacks.InputFeedbackMode
import org.fcitx.fcitx5.android.input.candidates.expanded.ExpandedCandidateStyle
import org.fcitx.fcitx5.android.input.candidates.floating.FloatingCandidatesMode
import org.fcitx.fcitx5.android.input.candidates.floating.FloatingCandidatesOrientation
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode
import org.fcitx.fcitx5.android.input.keyboard.KeyboardHeightPercentBase
import org.fcitx.fcitx5.android.input.keyboard.LangSwitchBehavior
import org.fcitx.fcitx5.android.input.keyboard.SpaceLongPressBehavior
import org.fcitx.fcitx5.android.input.keyboard.SwipeSymbolDirection
import org.fcitx.fcitx5.android.input.picker.PickerWindow
import org.fcitx.fcitx5.android.input.popup.EmojiModifier
import org.fcitx.fcitx5.android.utils.DeviceUtil
import org.fcitx.fcitx5.android.utils.appContext
import org.fcitx.fcitx5.android.utils.vibrator

class AppPrefs(private val sharedPreferences: SharedPreferences) {

    inner class Internal : ManagedPreferenceInternal(sharedPreferences) {
        val firstRun = bool("first_run", true)
        val lastSymbolLayout = string("last_symbol_layout", PickerWindow.Key.Symbol.name)
        val lastPickerType = string("last_picker_type", PickerWindow.Key.Emoji.name)
        // mod: Rime schema to restore when leaving the 九宫格 (blank = not switched)
        val t9PreviousSchema = string("t9_previous_schema", "")
        val verboseLog = bool("verbose_log", false)
        val pid = int("pid", 0)
        val editorInfoInspector = bool("editor_info_inspector", false)
        val needNotifications = bool("need_notifications", true)
    }

    inner class Advanced : ManagedPreferenceCategory(R.string.advanced, sharedPreferences) {
        val ignoreSystemCursor = switch(R.string.ignore_sys_cursor, "ignore_system_cursor", false)
        val hideKeyConfig = switch(R.string.hide_key_config, "hide_key_config", true)
        val disableAnimation = switch(R.string.disable_animation, "disable_animation", false)
        val vivoKeypressWorkaround = switch(
            R.string.vivo_keypress_workaround,
            "vivo_keypress_workaround",
            // there's some feedback that this workaround is no longer necessary on Origin OS 4, which based on Android 14
            Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE && DeviceUtil.isVivoOriginOS
        )
        val ignoreSystemWindowInsets = switch(
            R.string.ignore_system_window_insets, "ignore_system_window_insets", false
        )
        val keyboardHeightPercentBase = enumList(
            R.string.keyboard_height_percent_base,
            "keyboard_height_percent_base",
            KeyboardHeightPercentBase.DisplayMetrics
        )
    }

    inner class Keyboard : ManagedPreferenceCategory(R.string.virtual_keyboard, sharedPreferences) {
        val hapticOnKeyPress =
            enumList(
                R.string.button_haptic_feedback,
                "haptic_on_keypress",
                InputFeedbackMode.FollowingSystem
            )
        val hapticOnKeyUp = switch(
            R.string.button_up_haptic_feedback,
            "haptic_on_keyup",
            false
        ) { hapticOnKeyPress.getValue() != InputFeedbackMode.Disabled }
        val hapticOnRepeat = switch(R.string.haptic_on_repeat, "haptic_on_repeat", false)

        val buttonPressVibrationMilliseconds: ManagedPreference.PInt
        val buttonLongPressVibrationMilliseconds: ManagedPreference.PInt

        init {
            val (primary, secondary) = twinInt(
                R.string.button_vibration_milliseconds,
                R.string.button_press,
                "button_vibration_press_milliseconds",
                0,
                R.string.button_long_press,
                "button_vibration_long_press_milliseconds",
                0,
                0,
                100,
                "ms",
                defaultLabel = R.string.system_default
            ) { hapticOnKeyPress.getValue() != InputFeedbackMode.Disabled }
            buttonPressVibrationMilliseconds = primary
            buttonLongPressVibrationMilliseconds = secondary
        }

        val buttonPressVibrationAmplitude: ManagedPreference.PInt
        val buttonLongPressVibrationAmplitude: ManagedPreference.PInt

        init {
            val (primary, secondary) = twinInt(
                R.string.button_vibration_amplitude,
                R.string.button_press,
                "button_vibration_press_amplitude",
                0,
                R.string.button_long_press,
                "button_vibration_long_press_amplitude",
                0,
                0,
                255,
                defaultLabel = R.string.system_default
            ) {
                (hapticOnKeyPress.getValue() != InputFeedbackMode.Disabled)
                        // hide this if using default duration
                        && (buttonPressVibrationMilliseconds.getValue() != 0 || buttonLongPressVibrationMilliseconds.getValue() != 0)
                        && (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && appContext.vibrator.hasAmplitudeControl())
            }
            buttonPressVibrationAmplitude = primary
            buttonLongPressVibrationAmplitude = secondary
        }

        val soundOnKeyPress = enumList(
            R.string.button_sound,
            "sound_on_keypress",
            InputFeedbackMode.FollowingSystem
        )
        val soundOnKeyPressVolume = int(
            R.string.button_sound_volume,
            "button_sound_volume",
            0,
            0,
            100,
            "%",
            defaultLabel = R.string.system_default
        ) {
            soundOnKeyPress.getValue() != InputFeedbackMode.Disabled
        }
        val focusChangeResetKeyboard =
            switch(R.string.reset_keyboard_on_focus_change, "reset_keyboard_on_focus_change", true)
        val expandToolbarByDefault =
            switch(R.string.expand_toolbar_by_default, "expand_toolbar_by_default", false)
        // mod: AI 联想's switch, delay and chain limit are edited on the 大模型 page (AiSettingsActivity),
        // the voice switches on the 语音模型 page; this page only links there
        val aiPredictAuto =
            ManagedPreference.PBool(sharedPreferences, "ai_predict_auto", true).apply { register() }

        // mod: offline touch-aware 26-key full-pinyin typo correction (PinyinTypoEngine)
        val pinyinTypoEnabled =
            ManagedPreference.PBool(sharedPreferences, "pinyin_typo_enabled", true).apply { register() }
        val pinyinTypoAutoCorrect =
            ManagedPreference.PBool(sharedPreferences, "pinyin_typo_auto_correct", true).apply { register() }
        val pinyinTypoTouchAware =
            ManagedPreference.PBool(sharedPreferences, "pinyin_typo_touch_aware", true).apply { register() }
        // mod: context-aware neural Chinese pinyin candidate reranker (CandidateRerankerEngine)
        val candidateRerankEnabled =
            ManagedPreference.PBool(sharedPreferences, "candidate_rerank_enabled", true).apply { register() }

        init {
            ManagedPreferenceUi.Link(
                R.string.ai_predict_link, "ai_predict_link", R.string.ai_predict_link_summary,
                "org.fcitx.fcitx5.android.ui.main.AiSettingsActivity"
            ).registerUi()
            ManagedPreferenceUi.Link(
                R.string.voice_input_link, "voice_input_link", R.string.voice_input_link_summary,
                "org.fcitx.fcitx5.android.ui.main.OfflineVoiceActivity"
            ).registerUi()
        }

        val otpCodeEnabled =
            switch(R.string.otp_code_enabled, "otp_code_enabled", false, R.string.otp_code_enabled_summary)
        val otpClipboard =
            switch(R.string.otp_clipboard, "otp_clipboard", true, R.string.otp_clipboard_summary)
        val otpAutoFill =
            switch(R.string.otp_auto_fill, "otp_auto_fill", false, R.string.otp_auto_fill_summary)
        val otpMarkRead =
            switch(R.string.otp_mark_read, "otp_mark_read", false, R.string.otp_mark_read_summary)
        // ---- toolbar shortcuts: shown / hidden and ordered on one page (ToolbarButtonsActivity) ----
        private fun toolbarSwitch(key: String) =
            ManagedPreference.PBool(sharedPreferences, key, true).apply { register() }

        val showUndoButton = toolbarSwitch("show_undo_button")
        val showRedoButton = toolbarSwitch("show_redo_button")
        val showCursorMoveButton = toolbarSwitch("show_cursor_move_button")
        val showClipboardButton = toolbarSwitch("show_clipboard_button")
        val showAiAssistButton = toolbarSwitch("show_ai_assist_button")
        val showAiPredictButton = toolbarSwitch("show_ai_predict_button")
        val showTranslateButton = toolbarSwitch("show_translate_button")
        val showT9Button = toolbarSwitch("show_t9_button")
        val showPasswordManagerButton = toolbarSwitch("show_password_manager_button")
        val showMoreButton = toolbarSwitch("show_more_button")
        val showFloatingButton = toolbarSwitch("show_floating_button")

        /** mod: the toolbar 🎤; records with the mod's own voice input */
        val showVoiceInputButton =
            ManagedPreference.PBool(sharedPreferences, "show_voice_input_button", false).apply { register() }

        /** comma-separated ToolbarButton ids; ids missing from it go at the end */
        val toolbarButtonOrder =
            ManagedPreference.PString(sharedPreferences, "toolbar_button_order", "").apply { register() }

        /** comma-separated ToolbarButton ids kept left of the hide-keyboard button even when the toolbar is collapsed */
        val toolbarPinnedButtons =
            ManagedPreference.PString(sharedPreferences, "toolbar_pinned_buttons", "").apply { register() }

        init {
            ManagedPreferenceUi.Link(
                R.string.toolbar_buttons, "toolbar_buttons_link", R.string.toolbar_buttons_summary,
                "org.fcitx.fcitx5.android.ui.main.ToolbarButtonsActivity"
            ).registerUi()
        }

        // mod: 400 ms (was 50): one request per pause for cloud; offline/local defaults to 50 ms
        val aiPredictDelay =
            ManagedPreference.PInt(sharedPreferences, "ai_predict_delay", 400).apply { register() }
        val aiPredictLocalDelay =
            ManagedPreference.PInt(sharedPreferences, "ai_predict_local_delay", 50).apply { register() }
        val aiPredictChainLimit =
            ManagedPreference.PInt(sharedPreferences, "ai_predict_chain_limit", 2).apply { register() }
        val inlineSuggestions = switch(R.string.inline_suggestions, "inline_suggestions", true)
        val toolbarNumRowOnPassword =
            switch(R.string.toolbar_num_row_on_password, "toolbar_num_row_on_password", true)
        val popupOnKeyPress = switch(R.string.popup_on_key_press, "popup_on_key_press", true)
        val keepLettersUppercase = switch(
            R.string.keep_keyboard_letters_uppercase,
            "keep_keyboard_letters_uppercase",
            false
        )

        // mod: only meaningful for switching to a system voice IME, which the mic no longer does;
        // keep the value but don't show it in settings
        val preferredVoiceInput =
            ManagedPreference.PString(sharedPreferences, "preferred_voice_input", "").apply { register() }

        /** mod: shown on the 语音模型 page ([Voice]) */
        val azureVoiceEnabled =
            ManagedPreference.PBool(sharedPreferences, "azure_voice_enabled", false).apply { register() }

        val expandKeypressArea =
            switch(R.string.expand_keypress_area, "expand_keypress_area", false)
        val swipeSymbolDirection = enumList(
            R.string.swipe_symbol_behavior,
            "swipe_symbol_behavior",
            SwipeSymbolDirection.Down
        )
        val longPressDelay = int(
            R.string.keyboard_long_press_delay,
            "keyboard_long_press_delay",
            300,
            100,
            700,
            "ms",
            10
        )
        val spaceKeyLongPressBehavior = enumList(
            R.string.space_long_press_behavior,
            "space_long_press_behavior",
            SpaceLongPressBehavior.None
        )
        val spaceSwipeMoveCursor =
            switch(R.string.space_swipe_move_cursor, "space_swipe_move_cursor", true)
        // mod: 九宫格 (T9Keyboard)
        val t9Keyboard = switch(R.string.t9_keyboard, "t9_keyboard", false, R.string.t9_keyboard_summary)
        // mod: show tone marks on preedit pinyin (PreeditTone)
        val preeditPinyinTone = switch(
            R.string.preedit_pinyin_tone, "preedit_pinyin_tone", true, R.string.preedit_pinyin_tone_summary
        )
        val preeditPinyinToneCommitOnEnter = switch(
            R.string.preedit_pinyin_tone_commit_on_enter,
            "preedit_pinyin_tone_commit_on_enter",
            false,
            R.string.preedit_pinyin_tone_commit_on_enter_summary
        ) { preeditPinyinTone.getValue() }
        val showLangSwitchKey =
            switch(R.string.show_lang_switch_key, "show_lang_switch_key", true)
        val langSwitchKeyBehavior = enumList(
            R.string.lang_switch_key_behavior,
            "lang_switch_key_behavior",
            LangSwitchBehavior.Enumerate
        ) { showLangSwitchKey.getValue() }

        val keyboardHeightPercent: ManagedPreference.PInt
        val keyboardHeightPercentLandscape: ManagedPreference.PInt

        init {
            val (primary, secondary) = twinInt(
                R.string.keyboard_height,
                R.string.portrait,
                "keyboard_height_percent",
                28, // mod: was 30
                R.string.landscape,
                "keyboard_height_percent_landscape",
                49,
                10,
                90,
                "%"
            )
            keyboardHeightPercent = primary
            keyboardHeightPercentLandscape = secondary
        }

        val keyboardSidePadding: ManagedPreference.PInt
        val keyboardSidePaddingLandscape: ManagedPreference.PInt

        init {
            val (primary, secondary) = twinInt(
                R.string.keyboard_side_padding,
                R.string.portrait,
                "keyboard_side_padding",
                0,
                R.string.landscape,
                "keyboard_side_padding_landscape",
                0,
                0,
                300,
                "dp"
            )
            keyboardSidePadding = primary
            keyboardSidePaddingLandscape = secondary
        }

        val keyboardBottomPadding: ManagedPreference.PInt
        val keyboardBottomPaddingLandscape: ManagedPreference.PInt

        init {
            val (primary, secondary) = twinInt(
                R.string.keyboard_bottom_padding,
                R.string.portrait,
                "keyboard_bottom_padding",
                0,
                R.string.landscape,
                "keyboard_bottom_padding_landscape",
                0,
                0,
                100,
                "dp"
            )
            keyboardBottomPadding = primary
            keyboardBottomPaddingLandscape = secondary
        }

        /** mod: floating keyboard over the app in portrait & landscape, see input/FloatingKeyboard.kt */
        val floatingKeyboardPortrait = switch(
            R.string.floating_keyboard_portrait, "floating_keyboard_portrait", false,
            R.string.floating_keyboard_portrait_summary
        )
        val floatingKeyboardLandscape = switch(
            R.string.floating_keyboard_landscape, "floating_keyboard_landscape", false,
            R.string.floating_keyboard_landscape_summary
        )
        val floatingKeyboardOpacity = int(
            R.string.floating_keyboard_opacity,
            "floating_keyboard_opacity",
            55,
            20,
            100,
            "%",
            5
        )

        // where the floating keyboard sits and how big it is, in px; -1 until the user moves or resizes it
        val floatingKeyboardPortraitX =
            ManagedPreference.PInt(sharedPreferences, "floating_keyboard_portrait_x", -1).apply { register() }
        val floatingKeyboardPortraitBottom =
            ManagedPreference.PInt(sharedPreferences, "floating_keyboard_portrait_bottom", -1).apply { register() }
        val floatingKeyboardPortraitWidth =
            ManagedPreference.PInt(sharedPreferences, "floating_keyboard_portrait_width", -1).apply { register() }
        val floatingKeyboardPortraitHeight =
            ManagedPreference.PInt(sharedPreferences, "floating_keyboard_portrait_height", -1).apply { register() }

        val floatingKeyboardX =
            ManagedPreference.PInt(sharedPreferences, "floating_keyboard_x", -1).apply { register() }
        val floatingKeyboardBottom =
            ManagedPreference.PInt(sharedPreferences, "floating_keyboard_bottom", -1).apply { register() }
        val floatingKeyboardWidth =
            ManagedPreference.PInt(sharedPreferences, "floating_keyboard_width", -1).apply { register() }
        val floatingKeyboardHeight =
            ManagedPreference.PInt(sharedPreferences, "floating_keyboard_height", -1).apply { register() }

        val candidateFontSize = int(
            R.string.candidate_font_size,
            "candidate_font_size",
            18,
            12,
            24,
            "sp"
        )
        val twoRowCandidates = switch(
            R.string.two_row_candidates,
            "two_row_candidates",
            false,
            R.string.two_row_candidates_summary
        )
        val horizontalCandidateStyle = enumList(
            R.string.horizontal_candidate_style,
            "horizontal_candidate_style",
            HorizontalCandidateMode.AutoFillWidth
        ) { !twoRowCandidates.getValue() }
        val expandedCandidateStyle = enumList(
            R.string.expanded_candidate_style,
            "expanded_candidate_style",
            ExpandedCandidateStyle.Keypad // mod
        )

        val expandedCandidateGridSpanCount: ManagedPreference.PInt
        val expandedCandidateGridSpanCountLandscape: ManagedPreference.PInt

        init {
            val (primary, secondary) = twinInt(
                R.string.expanded_candidate_grid_span_count,
                R.string.portrait,
                "expanded_candidate_grid_span_count_portrait",
                6,
                R.string.landscape,
                "expanded_candidate_grid_span_count_landscape",
                8,
                4,
                12,
                enableUiOn = {
                    expandedCandidateStyle.getValue() == ExpandedCandidateStyle.Grid ||
                        (!twoRowCandidates.getValue() && horizontalCandidateStyle.getValue() == HorizontalCandidateMode.AutoFillWidth)
                }
            )
            expandedCandidateGridSpanCount = primary
            expandedCandidateGridSpanCountLandscape = secondary
        }

    }

    inner class Candidates :
        ManagedPreferenceCategory(R.string.candidates_window, sharedPreferences) {
        val mode = enumList(
            R.string.show_candidates_window,
            "show_candidates_window",
            FloatingCandidatesMode.InputDevice
        )

        val orientation = enumList(
            R.string.candidates_orientation,
            "candidates_window_orientation",
            FloatingCandidatesOrientation.Automatic
        )

        val windowMinWidth = int(
            R.string.candidates_window_min_width,
            "candidates_window_min_width",
            0,
            0,
            640,
            "dp",
            10
        )

        val windowPadding =
            int(R.string.candidates_window_padding, "candidates_window_padding", 4, 0, 32, "dp")

        val fontSize =
            int(R.string.candidates_font_size, "candidates_window_font_size", 20, 4, 64, "sp")

        val windowRadius =
            int(R.string.candidates_window_radius, "candidates_window_radius", 0, 0, 48, "dp")

        val itemPaddingVertical: ManagedPreference.PInt
        val itemPaddingHorizontal: ManagedPreference.PInt

        init {
            val (primary, secondary) = twinInt(
                R.string.candidates_padding,
                R.string.vertical,
                "candidates_item_padding_vertical",
                2,
                R.string.horizontal,
                "candidates_item_padding_horizontal",
                4,
                0,
                64,
                "dp"
            )
            itemPaddingVertical = primary
            itemPaddingHorizontal = secondary
        }
    }

    inner class Clipboard : ManagedPreferenceCategory(R.string.clipboard, sharedPreferences) {
        val clipboardListening = switch(R.string.clipboard_listening, "clipboard_enable", true)
        val clipboardHistoryLimit = int(
            R.string.clipboard_limit,
            "clipboard_limit",
            10,
        ) { clipboardListening.getValue() }
        val clipboardSuggestion = switch(
            R.string.clipboard_suggestion, "clipboard_suggestion", true
        ) { clipboardListening.getValue() }
        val clipboardItemTimeout = int(
            R.string.clipboard_suggestion_timeout,
            "clipboard_item_timeout",
            30,
            -1,
            Int.MAX_VALUE,
            "s"
        ) { clipboardListening.getValue() && clipboardSuggestion.getValue() }
        val clipboardReturnAfterPaste = switch(
            R.string.clipboard_return_after_paste, "clipboard_return_after_paste", false
        ) { clipboardListening.getValue() }
        val clipboardMaskSensitive = switch(
            R.string.clipboard_mask_sensitive, "clipboard_mask_sensitive", true
        ) { clipboardListening.getValue() }
    }

    inner class Symbols : ManagedPreferenceCategory(R.string.emoji_and_symbols, sharedPreferences) {
        val hideUnsupportedEmojis = switch(
            R.string.hide_unsupported_emojis,
            "hide_unsupported_emojis",
            true
        )

        val defaultEmojiSkinTone = enumList(
            R.string.default_emoji_skin_tone,
            "default_emoji_skin_tone",
            EmojiModifier.SkinTone.Default,
        )
    }

    /**
     * mod: 语音模型 page — recognition engine and Azure settings (keys unchanged from when they were
     * in [Keyboard], so existing values carry over). SenseVoice download items are added by the page.
     */
    inner class Voice : ManagedPreferenceCategory(R.string.offline_voice, sharedPreferences) {
        init {
            // mod: the two ways to start voice input, kept as Keyboard prefs (same keys) but edited here
            ManagedPreferenceUi.Switch(
                R.string.azure_voice_enabled, "azure_voice_enabled", false, R.string.azure_voice_enabled_summary
            ).registerUi()
            ManagedPreferenceUi.Switch(
                R.string.voice_toolbar_button, "show_voice_input_button", false, R.string.voice_toolbar_button_summary
            ).registerUi()
        }

        /** Azure (cloud) or SenseVoice (offline) */
        val voiceEngine = enumList(
            R.string.voice_engine, "voice_engine",
            org.fcitx.fcitx5.android.input.voice.VoiceEngine.Azure
        )
        /** when an online service fails, use the offline one (voice: SenseVoice, translation: Offline Translator) */
        val offlineFallback =
            switch(R.string.offline_fallback, "offline_fallback", true, R.string.offline_fallback_summary)
        /** mod: fix the recognized text with the default LLM before typing it (AiVoiceCorrect) */
        val aiCorrect =
            switch(R.string.voice_ai_correct, "voice_ai_correct", false, R.string.voice_ai_correct_summary)
        val azureSpeechKey = string(R.string.azure_speech_key, "azure_speech_key", "", true)
        val azureSpeechRegion = string(R.string.azure_speech_region, "azure_speech_region", "eastasia")
        val azureSttLanguage = string(R.string.azure_stt_language, "azure_stt_language", "zh-CN")
        val azureSttEndpoint = string(R.string.azure_stt_endpoint, "azure_stt_endpoint", "")
        val azureTtsEnabled = switch(
            R.string.azure_tts_enabled, "azure_tts_enabled", false, R.string.azure_tts_enabled_summary
        )
        val azureTtsVoice = string(R.string.azure_tts_voice, "azure_tts_voice", "zh-CN-XiaoxiaoNeural")
        val azureTtsEndpoint = string(R.string.azure_tts_endpoint, "azure_tts_endpoint", "")
    }

    /** mod: offline model choice and the other cloud engines' settings, edited on the 语音模型 page */
    inner class VoiceMore : ManagedPreferenceInternal(sharedPreferences) {
        /** OfflineVoice.Model id */
        val offlineModel = string("offline_voice_model", "sensevoice")
        val doubaoAppId = string("voice_doubao_app_id", "")
        val doubaoKey = string("voice_doubao_key", "")
        val qwenKey = string("voice_qwen_key", "")
        val qwenBaseUrl = string("voice_qwen_base_url", "https://dashscope.aliyuncs.com/compatible-mode/v1")
        val qwenModel = string("voice_qwen_model", "qwen3-asr-flash")
        val qwenLanguage = string("voice_qwen_language", "")
        val elevenKey = string("voice_eleven_key", "")
        val elevenModel = string("voice_eleven_model", "scribe_v2")
        val elevenLanguage = string("voice_eleven_language", "")
        val deepgramKey = string("voice_deepgram_key", "")
        val deepgramModel = string("voice_deepgram_model", "nova-3")
        val deepgramLanguage = string("voice_deepgram_language", "multi")
        val openaiKey = string("voice_openai_key", "")
        val openaiBaseUrl = string("voice_openai_base_url", "https://api.openai.com/v1")
        val openaiModel = string("voice_openai_model", "whisper-1")
        val openaiLanguage = string("voice_openai_language", "")
    }

    private val providers = mutableListOf<ManagedPreferenceProvider>()

    fun <T : ManagedPreferenceProvider> registerProvider(
        providerF: (SharedPreferences) -> T
    ): T {
        val provider = providerF(sharedPreferences)
        providers.add(provider)
        return provider
    }

    private fun <T : ManagedPreferenceProvider> T.register() = this.apply {
        registerProvider { this }
    }

    val internal = Internal().register()
    val keyboard = Keyboard().register()
    val voice = Voice().register()
    val voiceMore = VoiceMore().register()
    val candidates = Candidates().register()
    val clipboard = Clipboard().register()
    val symbols = Symbols().register()
    val advanced = Advanced().register()

    @Keep
    private val onSharedPreferenceChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null) return@OnSharedPreferenceChangeListener
            providers.forEach {
                it.fireChange(key)
            }
        }

    @RequiresApi(Build.VERSION_CODES.N)
    fun syncToDeviceEncryptedStorage() {
        val ctx = appContext.createDeviceProtectedStorageContext()
        val sp = PreferenceManager.getDefaultSharedPreferences(ctx)
        sp.edit {
            listOf(
                internal.verboseLog,
                internal.editorInfoInspector,
                advanced.ignoreSystemCursor,
                advanced.disableAnimation,
                advanced.vivoKeypressWorkaround
            ).forEach {
                it.putValueTo(this@edit)
            }
            listOf(
                keyboard,
                candidates,
                clipboard
            ).forEach { category ->
                category.managedPreferences.forEach {
                    it.value.putValueTo(this@edit)
                }
            }
        }
    }

    companion object {
        private var instance: AppPrefs? = null

        /**
         * MUST call before use
         */
        fun init(sharedPreferences: SharedPreferences) {
            if (instance != null)
                return
            instance = AppPrefs(sharedPreferences)
            sharedPreferences.registerOnSharedPreferenceChangeListener(getInstance().onSharedPreferenceChangeListener)
        }

        fun getInstance() = instance!!
    }
}