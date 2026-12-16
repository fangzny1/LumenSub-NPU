package com.lumensub.npu_live_subtitle

import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.EventChannel

data class EngineConfig(
    val modelType: String = "local",      // "local" | "cloud"
    val llmModelPath: String = "/sdcard/Download/Nanbeige-Ledger/Nanbeige4.3-3B-Uncensored-Q4_K_M.gguf",
    val cloudApiBase: String = "",
    val cloudApiKey: String = "",
    val cloudModel: String = "",
    val cloudReasoningEnabled: Boolean = false,
    val cloudReasoningEffort: String = "none", // "none" | "low" | "medium" | "high"
    val temperature: Float = 0.20f,
    val asrDirPath: String = "/sdcard/Download/Nanbeige-Ledger/asr",
    val backend: String = "npu",          // "npu" | "cpu"
    val contextSize: Int = 4096,          // 1024..8192
    val ledgerMode: String = "auto",      // "auto" | "on" | "off"
    val thinkingLevel: String = "off",    // "off" | "low" | "medium" | "auto"
    val sourceLang: String = "auto",      // "auto" | "ja" | "en" | "zh" | "ko" | "yue"
    val targetLang: String = "zh",        // "zh" | "en" | "ja" | "ko" | "es" | "fr" | "de"
    val audioSource: String = "playback", // "playback" | "mic"
    val activeGlossaryId: String = "",
    val antiRepeat: Boolean = true,
    val speculativeInterim: Boolean = true,
    val interimIntervalMs: Int = 850,
    val vadMinSilenceSec: Float = 0.18f,
    val vadMaxSpeechSec: Float = 2.6f,
    val vadThreshold: Float = 0.38f,
    val historyLines: Int = 1,
    val minChars: Int = 3,
    val displayMode: String = "bilingual", // "bilingual" | "original" | "translated"
    val showHistory: Boolean = false,
    val bgOpacity: Float = 0.88f,
    val textOpacity: Float = 1.0f,
    val controlsOpacity: Float = 0.95f,
    val port: Int = 18098
) {
    val shouldEnableLedger: Boolean
        get() = when (ledgerMode) {
            "on" -> true
            "off" -> false
            else -> backend == "npu" && contextSize > 4096
        }

    companion object {
        fun fromMap(map: Map<String, Any?>): EngineConfig {
            return EngineConfig(
                modelType = (map["modelType"] as? String) ?: "local",
                llmModelPath = (map["llmModelPath"] as? String)?.takeIf { it.isNotBlank() }
                    ?: "/sdcard/Download/Nanbeige-Ledger/Nanbeige4.3-3B-Uncensored-Q4_K_M.gguf",
                cloudApiBase = (map["cloudApiBase"] as? String) ?: "",
                cloudApiKey = (map["cloudApiKey"] as? String) ?: "",
                cloudModel = (map["cloudModel"] as? String) ?: "",
                cloudReasoningEnabled = (map["cloudReasoningEnabled"] as? Boolean) ?: false,
                cloudReasoningEffort = (map["cloudReasoningEffort"] as? String) ?: "none",
                temperature = ((map["temperature"] as? Number)?.toFloat() ?: 0.20f).coerceIn(0.0f, 1.5f),
                asrDirPath = (map["asrDirPath"] as? String)?.takeIf { it.isNotBlank() }
                    ?: "/sdcard/Download/Nanbeige-Ledger/asr",
                backend = (map["backend"] as? String) ?: "npu",
                contextSize = ((map["contextSize"] as? Number)?.toInt() ?: 4096).coerceIn(1024, 8192),
                ledgerMode = (map["ledgerMode"] as? String) ?: "auto",
                thinkingLevel = (map["thinkingLevel"] as? String) ?: "off",
                sourceLang = (map["sourceLang"] as? String) ?: "auto",
                targetLang = (map["targetLang"] as? String) ?: "zh",
                audioSource = (map["audioSource"] as? String) ?: "playback",
                activeGlossaryId = (map["activeGlossaryId"] as? String) ?: "",
                antiRepeat = (map["antiRepeat"] as? Boolean) ?: true,
                speculativeInterim = (map["speculativeInterim"] as? Boolean) ?: true,
                interimIntervalMs = ((map["interimIntervalMs"] as? Number)?.toInt() ?: 850).coerceIn(400, 2500),
                vadMinSilenceSec = ((map["vadMinSilenceSec"] as? Number)?.toFloat() ?: 0.18f).coerceIn(0.10f, 1.0f),
                vadMaxSpeechSec = ((map["vadMaxSpeechSec"] as? Number)?.toFloat() ?: 2.6f).coerceIn(1.5f, 8.0f),
                vadThreshold = ((map["vadThreshold"] as? Number)?.toFloat() ?: 0.38f).coerceIn(0.20f, 0.75f),
                historyLines = ((map["historyLines"] as? Number)?.toInt() ?: 1).coerceIn(0, 3),
                minChars = ((map["minChars"] as? Number)?.toInt() ?: 3).coerceIn(1, 8),
                displayMode = (map["displayMode"] as? String) ?: "bilingual",
                showHistory = (map["showHistory"] as? Boolean) ?: false,
                bgOpacity = ((map["bgOpacity"] as? Number)?.toFloat() ?: 0.88f).coerceIn(0.0f, 1.0f),
                textOpacity = ((map["textOpacity"] as? Number)?.toFloat() ?: 1.0f).coerceIn(0.2f, 1.0f),
                controlsOpacity = ((map["controlsOpacity"] as? Number)?.toFloat() ?: 0.95f).coerceIn(0.15f, 1.0f),
                port = (map["port"] as? Number)?.toInt() ?: 18098
            )
        }
    }
}

object EngineEventBus {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    var eventSink: EventChannel.EventSink? = null

    fun emit(type: String, payload: Map<String, Any?>) {
        val data = HashMap<String, Any?>(payload.size + 1)
        data["type"] = type
        data.putAll(payload)
        mainHandler.post {
            try {
                eventSink?.success(data)
            } catch (_: Exception) {
            }
        }
    }

    fun log(msg: String) {
        emit("log", mapOf("message" to msg))
    }

    fun state(
        running: Boolean,
        llmReady: Boolean,
        asrReady: Boolean,
        statusText: String
    ) {
        emit(
            "state",
            mapOf(
                "running" to running,
                "llmReady" to llmReady,
                "asrReady" to asrReady,
                "statusText" to statusText
            )
        )
    }

    fun subtitle(
        original: String,
        translated: String,
        isFinal: Boolean,
        latencyMs: Long,
        tokPerSec: Double
    ) {
        emit(
            "subtitle",
            mapOf(
                "original" to original,
                "translated" to translated,
                "isFinal" to isFinal,
                "latencyMs" to latencyMs,
                "tokPerSec" to tokPerSec
            )
        )
    }
}
