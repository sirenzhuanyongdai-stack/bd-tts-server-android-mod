package com.github.jing332.tts_server_android.service.systts.help

import android.content.Context
import com.github.jing332.common.utils.StringUtils
import com.github.jing332.database.constants.ReplaceExecution
import com.github.jing332.database.dbm
import com.github.jing332.database.entities.SpeechRule
import com.github.jing332.database.entities.systts.SpeechRuleInfo
import com.github.jing332.tts.ConfigType
import com.github.jing332.tts.error.TextProcessorError
import com.github.jing332.tts.synthesizer.ITextProcessor
import com.github.jing332.tts.synthesizer.TextSegment
import com.github.jing332.tts.synthesizer.TtsConfiguration
import com.github.jing332.tts_server_android.conf.SystemTtsConfig
import com.github.jing332.tts_server_android.model.rhino.speech_rule.SpeechRuleEngine
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

class TextProcessor : ITextProcessor {
    private var isMultiVoice: Boolean = false

    private val isSplitSentence: Boolean
        get() = SystemTtsConfig.isSplitEnabled.value

    private val isReplaceEnabled: Boolean
        get() = SystemTtsConfig.isReplaceEnabled.value

    private lateinit var appContext: Context
    private lateinit var engine: SpeechRuleEngine

    private val textReplacer = TextReplacer()

    private var configs: List<TtsConfiguration> = emptyList()
    private var speechRules: List<SpeechRuleInfo> = emptyList()
    private val random by lazy { Random(System.currentTimeMillis()) }

    private fun trimSystemTtsLogIfNeeded(file: File) {
        val maxBytes = 10L * 1024L * 1024L
        val keepBytes = 5 * 1024 * 1024

        runCatching {
            if (!file.exists()) return
            if (file.length() <= maxBytes) return

            val bytes = file.readBytes()
            val keep = bytes.takeLast(keepBytes).toByteArray()

            file.writeText(
                "---- 日志过大，已自动裁剪，只保留最近约 5MB ----\n",
                Charsets.UTF_8
            )
            file.appendBytes(keep)
        }
    }

    private fun appendSpeechRuleLog(context: Context, message: String) {
        runCatching {
            val dir = context.getExternalFilesDir("log") ?: return
            if (!dir.exists()) dir.mkdirs()

            val file = File(dir, "system_tts.log")
            val time = SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss.SSS",
                Locale.getDefault()
            ).format(Date())

            file.appendText(
                "$time I\n[SpeechRule] $message\n",
                Charsets.UTF_8
            )

            trimSystemTtsLogIfNeeded(file)
        }
    }

    private fun normalizeSpeechRuleLookupId(ruleId: String): String {
        val value = ruleId.trim()
        if (value.isBlank()) return value

        val regex = Regex(
            pattern = """([._-](db|dev|new|test|debug|bak|backup|manual)(_\d{3})?)$""",
            option = RegexOption.IGNORE_CASE
        )

        return value.replace(regex, "")
    }

    private fun findSpeechRuleByIdWithBaseFallback(ruleId: String): SpeechRule? {
        val exact = dbm.speechRuleDao.getByRuleId(ruleId)
        if (exact != null) return exact

        val baseId = normalizeSpeechRuleLookupId(ruleId)

        return dbm.speechRuleDao.allEnabled.firstOrNull { rule ->
            normalizeSpeechRuleLookupId(rule.ruleId) == baseId
        }
    }

    override fun init(
        context: Context,
        configs: Map<Long, TtsConfiguration>,
    ): Result<Unit, TextProcessorError> {
        appContext = context.applicationContext
        isMultiVoice = SystemTtsConfig.isMultiVoiceEnabled.value

        if (isMultiVoice) {
            val ruleId = configs.values.toList().component1().speechInfo.tagRuleId
            val speechRule =
                findSpeechRuleByIdWithBaseFallback(ruleId)
                    ?: return Err(TextProcessorError.MissingRule(ruleId))

            engine = SpeechRuleEngine(context, speechRule).apply {
                console.addLogListener { entry ->
                    appendSpeechRuleLog(
                        context = appContext,
                        message = entry.message.toString()
                    )
                }

                eval()
            }

            this.configs =
                configs.entries.map {
                    it.value.copy(
                        speechInfo = it.value.speechInfo.copy(configId = it.key)
                    )
                }

            speechRules = this.configs.map { it.speechInfo }
        } else {
            this.configs = configs.values.toList()
            if (this.configs.isEmpty()) {
                return Err(TextProcessorError.MissingConfig(ConfigType.SINGLE_VOICE))
            }
        }

        loadReplacer()
        return Ok(Unit)
    }

    fun loadReplacer() {
        textReplacer.load()
    }

    private fun splitText(text: String): List<String> {
        return if (!isSplitSentence) {
            listOf(text)
        } else if (isMultiVoice) {
            try {
                engine.splitText(text).map { it.toString() }
            } catch (_: NoSuchMethodException) {
                StringUtils.splitSentences(text)
            }
        } else {
            StringUtils.splitSentences(text)
        }
    }

    private fun replace(text: String, @ReplaceExecution execution: Int): String {
        return if (isReplaceEnabled) {
            textReplacer.replace(text, execution)
        } else {
            text
        }
    }

    override fun process(
        text: String,
        presetConfig: TtsConfiguration?,
    ): Result<List<TextSegment>, TextProcessorError> {
        val resultList = mutableListOf<TextSegment>()
        val replacedText = replace(text, ReplaceExecution.BEFORE)

        fun add(vararg fragments: TextSegment) {
            fragments.forEach { f ->
                resultList.add(
                    TextSegment(
                        text = replace(f.text, ReplaceExecution.AFTER),
                        tts = f.tts
                    )
                )
            }
        }

        fun splitAndAdd(text: String, config: TtsConfiguration) {
            splitText(text).forEach {
                add(TextSegment(text = it, tts = config))
            }
        }

        try {
            if (presetConfig != null) {
                splitAndAdd(text, presetConfig)
            } else if (isMultiVoice) {
                val fragments = engine.handleText(replacedText, speechRules)

                fragments.forEach { txtWithTag ->
                    if (txtWithTag.text.isNotBlank()) {
                        val sameTagList = configs.filter {
                            !it.speechInfo.isStandby && it.speechInfo.tag == txtWithTag.tag
                        }

                        val configFromId =
                            sameTagList.find { it.speechInfo.configId == txtWithTag.id }

                        val config = configFromId
                            ?: sameTagList.randomOrNull(random)
                            ?: configs.randomOrNull(random)
                            ?: return Err(
                                TextProcessorError.MissingConfig(
                                    ConfigType.TAG,
                                    "tag=${txtWithTag.tag}, id=${txtWithTag.id}"
                                )
                            )

                        splitAndAdd(txtWithTag.text, config)
                    }
                }
            } else {
                val singleVoice = configs.randomOrNull(random)
                    ?: return Err(
                        TextProcessorError.MissingConfig(
                            ConfigType.SINGLE_VOICE,
                            "single voice"
                        )
                    )

                splitAndAdd(replacedText, singleVoice)
            }
        } catch (e: UninitializedPropertyAccessException) {
            return Err(TextProcessorError.Initialization)
        } catch (e: Exception) {
            return Err(TextProcessorError.HandleText(e))
        }

        return Ok(resultList)
    }
}
