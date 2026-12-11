/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Settings page for the LLM assistant (大模型): API keys / models / endpoints, image generation
 * and custom prompts. Model names can be picked from the provider's model list.
 */
package org.fcitx.fcitx5.android.ui.main

import android.os.Bundle
import android.text.InputType
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.ai.AiConfig
import org.fcitx.fcitx5.android.data.ai.AiPrompt
import org.fcitx.fcitx5.android.data.ai.AiProvider
import org.fcitx.fcitx5.android.data.ai.AiTranslate
import org.fcitx.fcitx5.android.data.ai.TranslateEngine
import org.fcitx.fcitx5.android.data.ai.CandidateRerankerEngine
import org.fcitx.fcitx5.android.data.ai.CloudConsent
import org.fcitx.fcitx5.android.data.ai.OfflinePredict
import org.fcitx.fcitx5.android.data.ai.PinyinTypoEngine
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import splitties.dimensions.dp

class AiSettingsActivity : AppCompatActivity() {

    private lateinit var providerSpinner: Spinner
    private lateinit var predictSpinner: Spinner
    private lateinit var translateSpinner: Spinner
    private lateinit var targetSpinner: Spinner
    private lateinit var fields: Map<AiProvider, Triple<EditText, EditText, EditText>>
    private lateinit var predictAutoBox: android.widget.CheckBox
    private lateinit var predictDestination: TextView
    private lateinit var translateDestination: TextView

    private companion object {
        val PREDICT_DELAYS = listOf(50, 100, 200, 400, 600, 800, 1000)
        val PREDICT_CHAINS = listOf(0, 1, 2, 3, 5)
    }
    private lateinit var predictDelaySpinner: Spinner
    private var updatingPredictDelayUi = false
    private lateinit var promptList: LinearLayout
    private var prompts = mutableListOf<AiPrompt>()

    /** AI 联想 model name per provider; the field below the spinner edits the selected provider's entry */
    private lateinit var predictModelField: EditText
    private lateinit var predictListButton: Button
    private lateinit var predictApiHint: TextView
    private lateinit var offlinePredictBox: LinearLayout
    private lateinit var offlineStatusLabel: TextView
    private lateinit var offlineDeleteBtn: Button
    private lateinit var typoStatusLabel: TextView
    private lateinit var typoDeleteBtn: Button
    private lateinit var rerankStatusLabel: TextView
    private lateinit var rerankDeleteBtn: Button
    private val predictModels = mutableMapOf<AiProvider, String>()
    private var shownPredictProvider: AiProvider? = null

    private val pickOfflinePredictFiles = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            val msg = OfflinePredict.import(this@AiSettingsActivity, uris)
            refreshOfflineStatus()
            Toast.makeText(this@AiSettingsActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    private val pickTypoModelFiles = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            val msg = PinyinTypoEngine.import(this@AiSettingsActivity, uris)
            refreshTypoStatus()
            Toast.makeText(this@AiSettingsActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    private val pickRerankModelFiles = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            val msg = CandidateRerankerEngine.import(this@AiSettingsActivity, uris)
            refreshRerankStatus()
            Toast.makeText(this@AiSettingsActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    /** image generation model per provider, edited the same way as the AI 联想 model */
    private lateinit var imageSpinner: Spinner
    private lateinit var imageModelField: EditText
    private val imageModels = mutableMapOf<AiProvider, String>()
    private var shownImageProvider: AiProvider? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prompts = AiConfig.prompts(this)
        val pad = dp(16)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(4), pad, pad)
        }

        box.addView(header("默认模型"))
        providerSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                AiProvider.entries.map { it.label })
            setSelection(AiConfig.provider(context).ordinal)
        }
        box.addView(providerSpinner)

        box.addView(header("AI 联想"))
        val kb = AppPrefs.getInstance().keyboard
        predictAutoBox = android.widget.CheckBox(this).apply {
            text = "打字停顿后自动联想"
            isChecked = kb.aiPredictAuto.getValue()
            setOnCheckedChangeListener { _, checked ->
                if (checked) save()
                if (checked && !isOfflinePredictSelected() && !CloudConsent.granted(context, CloudConsent.Kind.AiPredict)) {
                    // the notice switches it on when accepted (onResume picks that up)
                    isChecked = false
                    CloudConsent.request(context, CloudConsent.Kind.AiPredict)
                } else kb.aiPredictAuto.setValue(checked)
            }
        }
        box.addView(predictAutoBox)
        run {
            val initialDelay = if (AiConfig.predictIsLocalOrOffline(this)) {
                kb.aiPredictLocalDelay.getValue()
            } else {
                kb.aiPredictDelay.getValue()
            }
            val initialIdx = PREDICT_DELAYS.indexOf(
                PREDICT_DELAYS.minByOrNull { kotlin.math.abs(it - initialDelay) }
            ).coerceAtLeast(0)
            var ignoreInitialCallback = true
            predictDelaySpinner = Spinner(this).apply {
                adapter = ArrayAdapter(
                    context, android.R.layout.simple_spinner_dropdown_item,
                    PREDICT_DELAYS.map { "$it 毫秒" }
                )
                setSelection(initialIdx, false)
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                        if (ignoreInitialCallback) {
                            ignoreInitialCallback = false
                            return
                        }
                        if (updatingPredictDelayUi) return
                        val delayMs = PREDICT_DELAYS[position]
                        if (isLocalOrOfflinePredictSelected()) {
                            kb.aiPredictLocalDelay.setValue(delayMs)
                        } else {
                            kb.aiPredictDelay.setValue(delayMs)
                        }
                    }

                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
            }
            box.addView(LinearLayout(this).apply {
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(
                    TextView(context).apply { text = "停顿多久后联想"; textSize = 14f },
                    LinearLayout.LayoutParams(0, -2, 1f)
                )
                addView(predictDelaySpinner)
            })
        }
        box.addView(choiceRow("连续点选几次后暂停", PREDICT_CHAINS.map { if (it == 0) "不限" else "$it 次" },
            PREDICT_CHAINS.indexOf(kb.aiPredictChainLimit.getValue()).coerceAtLeast(0)
        ) { kb.aiPredictChainLimit.setValue(PREDICT_CHAINS[it]) })
        box.addView(TextView(this).apply { text = "使用的模型"; textSize = 13f; setPadding(0, dp(8), 0, 0) })
        predictSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("与默认模型相同") + AiProvider.entries.map { it.label } + listOf("离线 ONNX 模型（本地不联网）")
            )
            setSelection(
                if (AiConfig.predictUseOffline(context)) AiProvider.entries.size + 1
                else AiConfig.predictProvider(context)?.let { it.ordinal + 1 } ?: 0
            )
        }
        box.addView(predictSpinner)
        AiProvider.entries.forEach { p ->
            predictModels[p] = AiConfig.rawPredictModel(this, p).takeUnless { AiConfig.isRetired(it.trim()) } ?: ""
        }
        predictModelField = field("", "")
        box.addView(predictModelField)
        predictListButton = listButton {
            val p = selectedPredictProvider()
            pickModel(p, image = false) { predictModelField.setText(it) }
        }
        box.addView(predictListButton)
        predictApiHint = TextView(this).apply {
            textSize = 12f
            text = "联想要求快，留空时默认使用该服务最快的模型；助手默认使用最好的模型。" +
                    "本地模型留空时与下面填写的模型相同。"
        }
        box.addView(predictApiHint)
        offlineStatusLabel = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(4), 0, dp(4))
        }
        offlineDeleteBtn = Button(this, null, android.R.attr.buttonStyleSmall).apply {
            text = "删除模型"
            isAllCaps = false
            setOnClickListener {
                OfflinePredict.delete(this@AiSettingsActivity)
                refreshOfflineStatus()
                val msg = if (OfflinePredict.hasBundled(this@AiSettingsActivity)) {
                    "已删除自定义模型，恢复使用内置模型"
                } else {
                    "已删除离线联想模型"
                }
                Toast.makeText(this@AiSettingsActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
        offlinePredictBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(offlineStatusLabel)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(Button(context, null, android.R.attr.buttonStyleSmall).apply {
                    text = "导入模型文件"
                    isAllCaps = false
                    setOnClickListener { pickOfflinePredictFiles.launch(arrayOf("*/*")) }
                })
                addView(offlineDeleteBtn)
            })
        }
        box.addView(offlinePredictBox)
        refreshOfflineStatus()
        predictDestination = destinationLabel()
        box.addView(predictDestination)

        // ---- 拼音打字纠错（离线 ONNX） ----
        box.addView(header("拼音打字纠错（离线 ONNX）"))
        box.addView(android.widget.CheckBox(this).apply {
            text = "启用 26 键全拼误触纠错"
            isChecked = kb.pinyinTypoEnabled.getValue()
            setOnCheckedChangeListener { _, checked -> kb.pinyinTypoEnabled.setValue(checked) }
        })
        box.addView(android.widget.CheckBox(this).apply {
            text = "非法拼音自动纠错（稳妥模式，附带撤销按钮）"
            isChecked = kb.pinyinTypoAutoCorrect.getValue()
            setOnCheckedChangeListener { _, checked -> kb.pinyinTypoAutoCorrect.setValue(checked) }
        })
        box.addView(android.widget.CheckBox(this).apply {
            text = "结合触控落点坐标判断邻键误触（增强模式）"
            isChecked = kb.pinyinTypoTouchAware.getValue()
            setOnCheckedChangeListener { _, checked -> kb.pinyinTypoTouchAware.setValue(checked) }
        })
        typoStatusLabel = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(4), 0, dp(4))
        }
        typoDeleteBtn = Button(this, null, android.R.attr.buttonStyleSmall).apply {
            text = "删除模型"
            isAllCaps = false
            setOnClickListener {
                PinyinTypoEngine.delete(this@AiSettingsActivity)
                refreshTypoStatus()
                val msg = if (PinyinTypoEngine.hasBundled(this@AiSettingsActivity)) {
                    "已删除自定义模型，恢复使用内置模型"
                } else {
                    "已删除离线纠错模型"
                }
                Toast.makeText(this@AiSettingsActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
        box.addView(typoStatusLabel)
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(Button(context, null, android.R.attr.buttonStyleSmall).apply {
                text = "导入纠错模型"
                isAllCaps = false
                setOnClickListener { pickTypoModelFiles.launch(arrayOf("*/*")) }
            })
            addView(typoDeleteBtn)
        })
        box.addView(TextView(this).apply {
            textSize = 12f
            text = "仅用于 26 键中文全拼（如白霜拼音），全部在本地运行，不联网。" +
                    "遇到明显拼错会自动修正并可一键撤销；若本身是合法拼音但疑似误触，仅在拼音旁提示点击替换。"
        })
        refreshTypoStatus()

        // ---- 拼音候选词语义重排（离线 ONNX） ----
        box.addView(header("拼音候选词语义重排（离线 ONNX）"))
        box.addView(android.widget.CheckBox(this).apply {
            text = "结合上文语境用神经网络重排中文候选词"
            isChecked = kb.candidateRerankEnabled.getValue()
            setOnCheckedChangeListener { _, checked -> kb.candidateRerankEnabled.setValue(checked) }
        })
        rerankStatusLabel = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(4), 0, dp(4))
        }
        rerankDeleteBtn = Button(this, null, android.R.attr.buttonStyleSmall).apply {
            text = "删除模型"
            isAllCaps = false
            setOnClickListener {
                CandidateRerankerEngine.delete(this@AiSettingsActivity)
                refreshRerankStatus()
                val msg = if (CandidateRerankerEngine.hasBundled(this@AiSettingsActivity)) {
                    "已删除自定义重排模型，恢复使用内置模型"
                } else {
                    "已删除离线重排模型"
                }
                Toast.makeText(this@AiSettingsActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
        box.addView(rerankStatusLabel)
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(Button(context, null, android.R.attr.buttonStyleSmall).apply {
                text = "导入重排模型"
                isAllCaps = false
                setOnClickListener { pickRerankModelFiles.launch(arrayOf("*/*")) }
            })
            addView(rerankDeleteBtn)
        })
        box.addView(TextView(this).apply {
            textSize = 12f
            text = "结合光标前已输入的句子和当前同音候选词做本地语义重排，解决长距上下文同音字词排序问题；" +
                    "密码框、无痕模式及非中文输入自动停用，全部在手机本地运行。"
        })
        refreshRerankStatus()

        // ---- 图片生成 ----
        box.addView(header("图片生成"))
        imageSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                AiProvider.entries.map { it.label })
            setSelection(AiConfig.imageProvider(context).ordinal)
        }
        box.addView(imageSpinner)
        AiProvider.entries.forEach { p -> imageModels[p] = AiConfig.rawImageModel(this, p) }
        imageModelField = field("", "")
        box.addView(imageModelField)
        box.addView(listButton {
            val p = AiProvider.entries[imageSpinner.selectedItemPosition]
            pickModel(p, image = true) { imageModelField.setText(it) }
        })
        box.addView(TextView(this).apply {
            textSize = 12f
            text = "在大模型对话框里点“画图”，按输入的描述生成图片，使用下面填写的 API Key 和接口地址。" +
                    "Gemini 用图片模型（Nano Banana 系列，按张收费）；其他服务走 OpenAI 兼容的 /images/generations 接口，" +
                    "DeepSeek 和 Kimi 官方没有图片接口，把它们的接口地址改成支持生图的中转服务才能用。" +
                    "模型名经常更新，建议点“获取模型列表”选择。"
        })

        // ---- 中外互译 ----
        box.addView(header("中外互译"))
        box.addView(TextView(this).apply { text = "翻译使用"; textSize = 13f })
        translateSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                TranslateEngine.all.map { it.label })
            setSelection(TranslateEngine.all.indexOfFirst { it.id == AiTranslate.engine(context).id }.coerceAtLeast(0))
        }
        box.addView(translateSpinner)
        translateDestination = destinationLabel()
        box.addView(translateDestination)
        box.addView(TextView(this).apply { text = "中文翻译成"; textSize = 13f; setPadding(0, dp(8), 0, 0) })
        targetSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, AiTranslate.TARGETS)
            setSelection(AiTranslate.TARGETS.indexOf(AiTranslate.target(context)).coerceAtLeast(0))
        }
        box.addView(targetSpinner)
        // same setting as on the 语音模型 page; covers both voice and translation
        box.addView(android.widget.CheckBox(this).apply {
            text = "在线翻译不可用时改用离线翻译（需要已安装 Offline Translator）"
            val pref = org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().voice.offlineFallback
            isChecked = pref.getValue()
            setOnCheckedChangeListener { _, checked -> pref.setValue(checked) }
        })
        box.addView(TextView(this).apply {
            textSize = 12f
            text = "外文一律翻译成简体中文。Index-Translate 是 B 站开源的翻译模型，免费、不需要 API Key；" +
                    "翻译时文字会发送到 B 站的服务器，不可用时自动改用默认模型。" +
                    "离线翻译需要另外安装开源的 Offline Translator App（GitHub: DavidVentura/offline-translator）" +
                    "并在其中下载语言包，文字不会离开手机。" +
                    "工具栏“文A”：点按打开翻译窗口，长按把输入框里的文字（或选中的文字）直接替换成译文。"
        })

        fields = AiProvider.entries.associateWith { p ->
            box.addView(header(p.label))
            if (p == AiProvider.Local) box.addView(TextView(this).apply {
                textSize = 12f
                text = "OpenAI 兼容的本地服务，例如 Pocket LLM：在它的 LAN Server 里设置密码并启动，" +
                        "这里的 API Key 填该密码，模型填 /v1/models 返回的模型 id（如 qwen3_litert）。"
            })
            val key = field(if (p == AiProvider.Local) "密码 / API Key" else "API Key", AiConfig.apiKey(this, p), password = true)
            // a shut-down model name is ignored (the default is used), so don't show it
            val model = field(
                "模型（默认 ${p.defaultModel}）",
                AiConfig.rawModel(this, p).takeUnless { AiConfig.isRetired(it.trim()) } ?: ""
            )
            val url = field("接口地址（默认 ${p.defaultBaseUrl}）", AiConfig.rawBaseUrl(this, p))
            box.addView(key); box.addView(model)
            box.addView(listButton { pickModel(p, image = false) { model.setText(it) } })
            box.addView(url)
            Triple(key, model, url)
        }

        box.addView(header("Prompt"))
        box.addView(TextView(this).apply {
            textSize = 12f
            text = "点按编辑，长按排序或删除。Prompt 中可用 {{input}} 表示输入内容的位置；" +
                    "不含 {{input}} 时，Prompt 作为系统指令发送。"
        })
        promptList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(promptList)
        box.addView(Button(this).apply {
            text = "添加 Prompt"
            setOnClickListener { editPrompt(null) }
        })

        setContentWithToolbar(ScrollView(this).apply { addView(box) }, "大模型设置")
        renderPrompts()

        val onSelect = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) =
                refreshPredictModelField()
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        providerSpinner.onItemSelectedListener = onSelect
        predictSpinner.onItemSelectedListener = onSelect
        refreshPredictModelField()
        translateSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) =
                refreshDestinations()
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        refreshDestinations()
        imageSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) =
                refreshImageModelField()
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        refreshImageModelField()
    }

    private fun refreshImageModelField() {
        shownImageProvider?.let { imageModels[it] = imageModelField.text.toString() }
        val p = AiProvider.entries[imageSpinner.selectedItemPosition]
        if (p == shownImageProvider) return
        shownImageProvider = p
        imageModelField.hint = if (p == AiProvider.Gemini) "${p.label} 图片模型（默认 ${AiConfig.DEFAULT_GEMINI_IMAGE_MODEL}）"
        else "${p.label} 图片模型（必填，如 gpt-image-1）"
        imageModelField.setText(imageModels[p].orEmpty())
    }

    private fun listButton(onClick: () -> Unit) =
        Button(this, null, android.R.attr.buttonStyleSmall).apply {
            text = "获取模型列表"; isAllCaps = false
            setOnClickListener { onClick() }
        }

    /** Fetches with the key / URL currently typed in, so it works before saving. */
    private fun pickModel(p: AiProvider, image: Boolean, onPick: (String) -> Unit) {
        val f = fields[p] ?: return
        AiModelPicker.show(this, p, f.third.text.toString(), f.first.text.toString(), image, onPick)
    }

    private fun isOfflinePredictSelected(): Boolean =
        predictSpinner.selectedItemPosition == AiProvider.entries.size + 1

    private fun selectedPredictProvider(): AiProvider =
        predictSpinner.selectedItemPosition
            .takeIf { it in 1..AiProvider.entries.size }
            ?.let { AiProvider.entries[it - 1] }
            ?: AiProvider.entries[providerSpinner.selectedItemPosition]

    private fun isLocalOrOfflinePredictSelected(): Boolean {
        if (isOfflinePredictSelected()) return true
        val p = selectedPredictProvider()
        if (p == AiProvider.Local) return true
        val typed = if (::fields.isInitialized) fields[p]?.third?.text?.toString()?.trim().orEmpty() else ""
        val url = typed.ifEmpty { AiConfig.baseUrl(this, p) }
        val host = runCatching { android.net.Uri.parse(url).host }.getOrNull()
        return host == "127.0.0.1" || host == "localhost" || host == "::1"
    }

    private fun refreshPredictDelaySpinner() {
        if (!::predictDelaySpinner.isInitialized) return
        val kb = AppPrefs.getInstance().keyboard
        val cur = if (isLocalOrOfflinePredictSelected()) kb.aiPredictLocalDelay.getValue()
        else kb.aiPredictDelay.getValue()
        val idx = PREDICT_DELAYS.indexOf(
            PREDICT_DELAYS.minByOrNull { kotlin.math.abs(it - cur) }
        ).coerceAtLeast(0)
        updatingPredictDelayUi = true
        predictDelaySpinner.setSelection(idx, false)
        predictDelaySpinner.post { updatingPredictDelayUi = false }
    }

    private fun refreshOfflineStatus() {
        if (!::offlineStatusLabel.isInitialized) return
        val imported = OfflinePredict.hasImported(this)
        val bundled = OfflinePredict.hasBundled(this)
        offlineStatusLabel.text = when {
            imported -> "状态：已导入自定义模型（${OfflinePredict.sizeMb(this)} MB，${OfflinePredict.MODEL_FILE} + ${OfflinePredict.VOCAB_FILE}）"
            bundled -> "状态：已内置（开箱即用，也可导入新模型覆盖）"
            else -> "状态：尚未导入模型文件（请同时选择 ${OfflinePredict.MODEL_FILE} 和 ${OfflinePredict.VOCAB_FILE}）"
        }
        offlineDeleteBtn.text = if (bundled) "恢复内置模型" else "删除模型"
        offlineDeleteBtn.visibility = if (imported) View.VISIBLE else View.GONE
    }

    private fun refreshTypoStatus() {
        if (!::typoStatusLabel.isInitialized) return
        val imported = PinyinTypoEngine.hasImported(this)
        val bundled = PinyinTypoEngine.hasBundled(this)
        typoStatusLabel.text = when {
            imported -> "状态：已导入自定义模型（${PinyinTypoEngine.sizeMb(this)} MB，${PinyinTypoEngine.MODEL_FILE}）"
            bundled -> "状态：已内置（开箱即用，也可导入新模型覆盖）"
            else -> "状态：尚未导入纠错模型（需要 ${PinyinTypoEngine.MODEL_FILE}）"
        }
        typoDeleteBtn.text = if (bundled) "恢复内置模型" else "删除模型"
        typoDeleteBtn.visibility = if (imported) View.VISIBLE else View.GONE
    }

    private fun refreshRerankStatus() {
        if (!::rerankStatusLabel.isInitialized) return
        val imported = CandidateRerankerEngine.hasImported(this)
        val bundled = CandidateRerankerEngine.hasBundled(this)
        rerankStatusLabel.text = when {
            imported -> "状态：已导入自定义模型（${CandidateRerankerEngine.sizeMb(this)} MB，${CandidateRerankerEngine.MODEL_CTX_FILE} + ${CandidateRerankerEngine.MODEL_SCORE_FILE} + ${CandidateRerankerEngine.VOCAB_FILE}）"
            bundled -> "状态：已内置（开箱即用，也可导入新模型覆盖）"
            else -> "状态：尚未导入重排模型（需要 ${CandidateRerankerEngine.MODEL_CTX_FILE}、${CandidateRerankerEngine.MODEL_SCORE_FILE} 和 ${CandidateRerankerEngine.VOCAB_FILE}）"
        }
        rerankDeleteBtn.text = if (bundled) "恢复内置模型" else "删除模型"
        rerankDeleteBtn.visibility = if (imported) View.VISIBLE else View.GONE
    }

    private fun destinationLabel() = TextView(this).apply {
        textSize = 12f
        setPadding(0, dp(4), 0, 0)
    }

    /** where the text goes for the provider [p], with the address typed in above (not saved yet) */
    private fun destinationOf(p: AiProvider): String {
        val typed = fields[p]?.third?.text?.toString()?.trim().orEmpty()
        val url = typed.ifEmpty { p.defaultBaseUrl }
        val host = runCatching { android.net.Uri.parse(url).host }.getOrNull() ?: url
        return if (host == "127.0.0.1" || host == "localhost") "数据去向：只在这台手机上（$host）"
        else "数据去向：发到 ${p.label}（$host），按你的 API 额度计费"
    }

    private fun refreshDestinations() {
        if (!::fields.isInitialized) return
        predictDestination.text = if (isOfflinePredictSelected()) {
            "数据去向：只在这台手机上（离线 ONNX 模型，不联网、不耗费额度）"
        } else {
            destinationOf(selectedPredictProvider())
        }
        translateDestination.text = when (val e = TranslateEngine.all[translateSpinner.selectedItemPosition]) {
            TranslateEngine.IndexTranslate -> "数据去向：发到 B 站（index-translate.bilibili.com），免费，没有公布隐私政策；只在你点翻译时发送"
            TranslateEngine.Offline -> "数据去向：只在这台手机上（Offline Translator App）"
            is TranslateEngine.Provider -> destinationOf(e.provider)
        }
    }

    override fun onResume() {
        super.onResume()
        // the AI 联想 notice may have switched it on
        if (::predictAutoBox.isInitialized) {
            predictAutoBox.isChecked = AppPrefs.getInstance().keyboard.aiPredictAuto.getValue()
        }
    }

    /** a label and a dropdown, saved as soon as an item is picked */
    private fun choiceRow(label: String, items: List<String>, selected: Int, onPick: (Int) -> Unit) =
        LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { text = label; textSize = 14f }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(Spinner(context).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, items)
                setSelection(selected.coerceAtLeast(0))
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) =
                        onPick(position)
                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
            })
        }

    /** Show the AI 联想 model of the provider currently selected for prediction. */
    private fun refreshPredictModelField() {
        refreshDestinations()
        refreshPredictDelaySpinner()
        val offline = isOfflinePredictSelected()
        predictModelField.visibility = if (offline) View.GONE else View.VISIBLE
        predictListButton.visibility = if (offline) View.GONE else View.VISIBLE
        predictApiHint.visibility = if (offline) View.GONE else View.VISIBLE
        offlinePredictBox.visibility = if (offline) View.VISIBLE else View.GONE
        if (offline) {
            refreshOfflineStatus()
            return
        }
        shownPredictProvider?.let { predictModels[it] = predictModelField.text.toString() }
        val p = selectedPredictProvider()
        if (p == shownPredictProvider) return
        shownPredictProvider = p
        predictModelField.hint = p.defaultPredictModel?.let { "${p.label} 联想模型（默认 $it）" }
            ?: "${p.label} 联想模型（留空则与下面的模型相同）"
        predictModelField.setText(predictModels[p].orEmpty())
    }

    private fun header(text: String) = TextView(this).apply {
        this.text = text; textSize = 16f
        setPadding(0, dp(18), 0, dp(4))
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun field(hint: String, value: String, password: Boolean = false, multi: Boolean = false) =
        EditText(this).apply {
            this.hint = hint; setText(value)
            inputType = InputType.TYPE_CLASS_TEXT or when {
                password -> InputType.TYPE_TEXT_VARIATION_PASSWORD
                multi -> InputType.TYPE_TEXT_FLAG_MULTI_LINE
                else -> 0
            }
            if (!password && !multi) {
                // wrap long hints / URLs instead of cutting them off. The input type stays single-line
                // (no MULTI_LINE flag), so Enter still can't insert a newline.
                setHorizontallyScrolling(false)
                maxLines = 4
            }
        }

    private fun save() {
        AiConfig.setProvider(this, AiProvider.entries[providerSpinner.selectedItemPosition])
        val offline = isOfflinePredictSelected()
        AiConfig.setPredictUseOffline(this, offline)
        if (!offline) {
            AiConfig.setPredictProvider(
                this,
                predictSpinner.selectedItemPosition
                    .takeIf { it in 1..AiProvider.entries.size }
                    ?.let { AiProvider.entries[it - 1] }
            )
        }
        fields.forEach { (p, f) ->
            AiConfig.saveProvider(this, p, f.first.text.toString(), f.second.text.toString(), f.third.text.toString())
        }
        shownPredictProvider?.let { predictModels[it] = predictModelField.text.toString() }
        predictModels.forEach { (p, m) -> AiConfig.setPredictModel(this, p, m) }
        AiConfig.setImageProvider(this, AiProvider.entries[imageSpinner.selectedItemPosition])
        shownImageProvider?.let { imageModels[it] = imageModelField.text.toString() }
        imageModels.forEach { (p, m) -> AiConfig.setImageModel(this, p, m) }
        AiTranslate.setEngine(this, TranslateEngine.all[translateSpinner.selectedItemPosition])
        AiTranslate.setTarget(this, AiTranslate.TARGETS[targetSpinner.selectedItemPosition])
        AiConfig.savePrompts(this, prompts)
    }

    override fun onPause() {
        super.onPause()
        save() // auto-save when leaving
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "保存").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == 1) {
            save(); Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show(); return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun renderPrompts() {
        promptList.removeAllViews()
        prompts.forEach { p ->
            promptList.addView(TextView(this).apply {
                text = if (p.content.isBlank()) p.name else "${p.name}：${p.content.take(40)}"
                textSize = 15f
                maxLines = 2
                setPadding(0, dp(10), 0, dp(10))
                val a = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
                background = a.getDrawable(0); a.recycle()
                setOnClickListener { editPrompt(p) }
                setOnLongClickListener { promptMenu(p); true }
            })
        }
    }

    private fun editPrompt(p: AiPrompt?) {
        val name = field("名称，如：润色", p?.name ?: "")
        val content = field("Prompt 内容，可用 {{input}} 占位", p?.content ?: "", multi = true).apply { minLines = 3 }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0)
            addView(name); addView(content)
        }
        AlertDialog.Builder(this).setTitle(if (p == null) "新建 Prompt" else "编辑 Prompt").setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val n = name.text.toString().trim()
                if (n.isEmpty()) return@setPositiveButton
                if (p == null) prompts.add(AiPrompt(name = n, content = content.text.toString()))
                else { p.name = n; p.content = content.text.toString() }
                AiConfig.savePrompts(this, prompts); renderPrompts()
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun promptMenu(p: AiPrompt) {
        AlertDialog.Builder(this).setTitle(p.name)
            .setItems(arrayOf("编辑", "上移", "下移", "删除")) { _, which ->
                val i = prompts.indexOf(p)
                when (which) {
                    0 -> { editPrompt(p); return@setItems }
                    1 -> if (i > 0) prompts.add(i - 1, prompts.removeAt(i))
                    2 -> if (i < prompts.lastIndex) prompts.add(i + 1, prompts.removeAt(i))
                    3 -> prompts.remove(p)
                }
                AiConfig.savePrompts(this, prompts); renderPrompts()
            }.show()
    }
}
