package com.lumensub.npu_live_subtitle

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

class LocalTranslator {

    private val recentPairs = ArrayDeque<Pair<String, String>>(3)

    fun resetHistory() {
        synchronized(recentPairs) {
            recentPairs.clear()
        }
    }

    fun translateStreaming(
        sourceText: String,
        glossary: String,
        config: EngineConfig,
        onPartial: (String) -> Unit
    ): Triple<String, Long, Double> {
        val t0 = System.currentTimeMillis()
        if (config.modelType == "cloud") {
            return translateStreamingCloud(sourceText, glossary, config, onPartial, t0)
        }
        val isZh = config.targetLang == "zh"
        val isNoThink = config.thinkingLevel == "off"
        val lowerPath = config.llmModelPath.lowercase()
        val isGalTransl = isZh && (lowerPath.contains("galtransl") || lowerPath.contains("sakura"))

        val sysPrompt = when {
            isGalTransl -> {
                "你是一个视觉小说翻译模型，可以通顺地使用给定的术语表以指定的风格将日文翻译成简体中文，并联系上下文正确使用人称代词，注意不要混淆使役态和被动态的主语和宾语，不要擅自添加原文中没有的特殊符号，也不要擅自增加或减少换行。"
            }
            isZh -> buildString {
                append("你是实时同声传译字幕机。把「输入」直接译为自然口语简体中文。\n")
                append("铁律：只输出一行译文；遇到半句话/残句直接按字面残句译出；严禁任何解释、括号注释、分析或提示；纯杂音输出 -。\n\n")
                append("输入：えっと、それって…\n译文：那个，这个是……\n")
                append("输入：刻々帝の力を使えば\n译文：只要用刻刻帝的力量\n")
                append("输入：あの、ちょっと\n译文：那个，稍微\n")
                append("输入：uhh... so when you\n译文：呃……所以当你\n")
                append("输入：わかった\n译文：明白了")
                if (glossary.isNotBlank()) {
                    append("\n\n[专有名词对照]\n")
                    append(glossary.trim())
                }
            }
            else -> {
                val langName = targetLangName(config.targetLang)
                buildString {
                    append("You are a strict live subtitle translator into $langName.\n")
                    append("Output ONLY one single line of natural $langName translation. Translate fragments literally as fragments. NEVER explain, comment, or add parentheses. Output '-' for noise.\n\n")
                    append(fewShotExamples(config.targetLang))
                    if (glossary.isNotBlank()) {
                        append("\n\n[Glossary]\n")
                        append(glossary.trim())
                    }
                }
            }
        }

        val historyText = synchronized(recentPairs) {
            if (config.historyLines <= 0 || recentPairs.isEmpty()) ""
            else buildString {
                val slice = recentPairs.takeLast(config.historyLines)
                if (isGalTransl) {
                    append("历史翻译：")
                    append(slice.joinToString("\n") { it.second })
                    append('\n')
                } else {
                    append(if (isZh) "上文：" else "Prev: ")
                    append(slice.joinToString(" | ") { it.second })
                    append('\n')
                }
            }
        }

        val userPrompt = when {
            isGalTransl -> buildString {
                append(historyText)
                append("参考以下术语表（可为空，格式为src->dst #备注）：\n")
                if (glossary.isNotBlank()) {
                    append(glossary.trim())
                    append('\n')
                }
                append("根据以上术语表的对应关系和备注，结合历史剧情和上下文，将下面的文本从日文翻译成简体中文：\n")
                append(sourceText)
            }
            isZh -> "${historyText}输入：$sourceText"
            else -> "${historyText}Input: $sourceText"
        }
        val outPrefix = if (isGalTransl) "" else if (isZh) "译文：" else "Output: "

        val fullPrompt = buildString {
            append("<|im_start|>system\n")
            append(sysPrompt)
            append("<|im_end|>\n")
            append("<|im_start|>user\n")
            append(userPrompt)
            append("<|im_end|>\n")
            append("<|im_start|>assistant\n")
            if (isNoThink && !isGalTransl) {
                append("<think>\n</think>\n")
                append(outPrefix)
            }
        }

        val maxTokens = when (config.thinkingLevel) {
            "off" -> 48
            "low" -> 180
            "medium" -> 384
            else -> 256
        }

        // Hard engine-level stop sequences kill parenthetical notes & explanations on the very first token!
        val stops = if (isNoThink) {
            listOf(
                "\n", "<|im_end|>", "<|endoftext|>",
                "（", "(", "【", "[", "**",
                "注：", "注:", "说明", "解释", "Note:", "翻译：", "译注"
            )
        } else {
            listOf("<|im_end|>", "<|endoftext|>", "\n---", "\nNote:", "\n注：", "\n说明")
        }

        val reqBody = JSONObject().apply {
            put("prompt", fullPrompt)
            put("n_predict", maxTokens)
            put("temperature", config.temperature.toDouble())
            if (config.antiRepeat) {
                put("repeat_penalty", 1.15)
                put("repeat_last_n", 64)
                put("frequency_penalty", 0.25)
                put("dry_multiplier", 0.85)
                put("dry_base", 1.75)
                put("dry_allowed_length", 2)
                put("dry_penalty_last_n", 128)
            } else {
                put("repeat_penalty", 1.0)
            }
            put("cache_prompt", true)
            put("id_slot", 0)
            put("stream", true)
            put("stop", JSONArray(stops))
        }

        var conn: HttpURLConnection? = null
        val rawAcc = StringBuilder()
        var tokenCount = 0
        var lastShown = ""

        try {
            conn = (URL("http://127.0.0.1:${config.port}/completion").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 30000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(reqBody.toString())
            }
            if (conn.responseCode !in 200..299) {
                return Triple("[HTTP ${conn.responseCode}]", System.currentTimeMillis() - t0, 0.0)
            }

            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    if (!l.startsWith("data:")) continue
                    val payload = l.removePrefix("data:").trim()
                    if (payload.isEmpty() || payload == "[DONE]") continue
                    val obj = try {
                        JSONObject(payload)
                    } catch (_: Exception) {
                        continue
                    }
                    val piece = obj.optString("content", "")
                    if (piece.isNotEmpty()) {
                        rawAcc.append(piece)
                        tokenCount++
                        val visible = extractCleanTranslation(rawAcc.toString())
                        if (isMetaExplanation(visible)) {
                            break
                        }
                        if (config.antiRepeat && visible.length >= 6) {
                            val trimmed = trimTrailingLoop(visible)
                            if (trimmed != null) {
                                lastShown = trimmed
                                onPartial(trimmed)
                                break
                            }
                        }
                        if (visible.isNotBlank() && visible != "-" && visible != lastShown) {
                            lastShown = visible
                            onPartial(visible)
                        }
                    }
                    if (obj.optBoolean("stop", false)) break
                }
            }
        } catch (e: Exception) {
            return Triple("[ERR: ${e.message}]", System.currentTimeMillis() - t0, 0.0)
        } finally {
            conn?.disconnect()
        }

        val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        val tps = tokenCount * 1000.0 / elapsed
        val extracted = extractCleanTranslation(rawAcc.toString())
        val noLoop = if (config.antiRepeat) {
            trimTrailingLoop(extracted) ?: extracted
        } else {
            extracted
        }
        val finalClean = if (isMetaExplanation(noLoop) || noLoop == "-") "" else noLoop

        if (finalClean.isNotBlank() && !finalClean.startsWith("[")) {
            synchronized(recentPairs) {
                while (recentPairs.size >= 3) recentPairs.removeFirst()
                recentPairs.addLast(sourceText to finalClean)
            }
        }
        return Triple(finalClean, elapsed, tps)
    }

    private fun translateStreamingCloud(
        sourceText: String,
        glossary: String,
        config: EngineConfig,
        onPartial: (String) -> Unit,
        t0: Long
    ): Triple<String, Long, Double> {
        val isZh = config.targetLang == "zh"
        val langName = targetLangName(config.targetLang)
        val sysPrompt = buildString {
            if (isZh) {
                append("你是实时同声传译字幕机。把输入直接译为自然口语简体中文。只输出一行译文，严禁任何解释、括号注释或多余内容，纯杂音输出 -。")
            } else {
                append("You are a strict live subtitle translator into $langName. Output ONLY one single line of natural $langName translation. Never explain or add notes. Output '-' for noise.")
            }
            if (glossary.isNotBlank()) {
                append("\n\n[Glossary]\n")
                append(glossary.trim())
            }
        }
        val historyText = synchronized(recentPairs) {
            if (config.historyLines <= 0 || recentPairs.isEmpty()) ""
            else "Prev: ${recentPairs.takeLast(config.historyLines).joinToString(" | ") { it.second }}\n"
        }

        val cleanBase = config.cloudApiBase.trim().trimEnd('/')
        val endpoint = when {
            cleanBase.endsWith("/chat/completions") -> cleanBase
            cleanBase.equals("https://openrouter.ai", ignoreCase = true) -> "https://openrouter.ai/api/v1/chat/completions"
            cleanBase.endsWith("/v1") || cleanBase.contains("/v1/") -> "$cleanBase/chat/completions"
            else -> "$cleanBase/v1/chat/completions"
        }

        val cloudMaxTokens = if (config.cloudReasoningEnabled && config.cloudReasoningEffort != "none") 800 else 160
        val reqBody = JSONObject().apply {
            put("model", config.cloudModel.trim())
            put("temperature", config.temperature.toDouble())
            put("max_tokens", cloudMaxTokens)
            if (config.cloudReasoningEnabled) {
                put("reasoning", JSONObject().apply {
                    put("effort", config.cloudReasoningEffort)
                })
            }
            put("stream", true)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system")
                    put("content", sysPrompt)
                })
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", "${historyText}$sourceText")
                })
            })
        }

        var conn: HttpURLConnection? = null
        val rawAcc = StringBuilder()
        var tokenCount = 0
        var lastShown = ""

        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 25000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                if (config.cloudApiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${config.cloudApiKey.trim()}")
                }
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(reqBody.toString()) }
            if (conn.responseCode !in 200..299) {
                return Triple("[Cloud HTTP ${conn.responseCode}]", System.currentTimeMillis() - t0, 0.0)
            }
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    if (!l.startsWith("data:")) continue
                    val payload = l.removePrefix("data:").trim()
                    if (payload.isEmpty() || payload == "[DONE]") break
                    val delta = try {
                        JSONObject(payload)
                            .optJSONArray("choices")
                            ?.optJSONObject(0)
                            ?.optJSONObject("delta")
                    } catch (_: Exception) {
                        null
                    }
                    val piece = if (delta == null || delta.isNull("content")) "" else delta.optString("content", "")
                    if (piece.isNotEmpty()) {
                        rawAcc.append(piece)
                        tokenCount++
                        val visible = extractCleanTranslation(rawAcc.toString())
                        if (isMetaExplanation(visible)) break
                        if (visible.isNotBlank() && visible != "-" && visible != lastShown) {
                            lastShown = visible
                            onPartial(visible)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            return Triple("[Cloud ERR: ${e.message}]", System.currentTimeMillis() - t0, 0.0)
        } finally {
            conn?.disconnect()
        }

        val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        val tps = tokenCount * 1000.0 / elapsed
        val extracted = extractCleanTranslation(rawAcc.toString())
        val finalClean = if (isMetaExplanation(extracted) || extracted == "-") "" else extracted
        if (finalClean.isNotBlank() && !finalClean.startsWith("[")) {
            synchronized(recentPairs) {
                while (recentPairs.size >= 3) recentPairs.removeFirst()
                recentPairs.addLast(sourceText to finalClean)
            }
        }
        return Triple(finalClean, elapsed, tps)
    }

    fun extractTopicFromSubtitles(lines: List<String>, config: EngineConfig): String {
        val prompt = buildString {
            append("<|im_start|>system\nIdentify the likely anime, game, video, or topic title from these spoken lines. Output ONLY a short 2-8 word search query (no explanation).<|im_end|>\n")
            append("<|im_start|>user\n")
            append(lines.joinToString("\n"))
            append("<|im_end|>\n<|im_start|>assistant\n<think>\n</think>\n")
        }
        return simpleComplete(prompt, 32, config).lineSequence().firstOrNull()?.trim().orEmpty()
    }

    fun summarizeGlossary(topic: String, snippets: String, config: EngineConfig): String {
        val langName = targetLangName(config.targetLang)
        val prompt = buildString {
            append("<|im_start|>system\nCreate a compact subtitle translation glossary for '$topic' into $langName. Output at most 10 concise 'Original -> Translation' bullet lines for character names, skills, and terms. Keep under 200 words.<|im_end|>\n")
            append("<|im_start|>user\nTopic: $topic\nReference:\n${snippets.take(1500)}<|im_end|>\n<|im_start|>assistant\n<think>\n</think>\n")
        }
        return simpleComplete(prompt, 320, config).trim()
    }

    private fun simpleComplete(prompt: String, maxTokens: Int, config: EngineConfig): String {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://127.0.0.1:${config.port}/completion").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 20000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            val body = JSONObject().apply {
                put("prompt", prompt)
                put("n_predict", maxTokens)
                put("temperature", 0.1)
                put("stream", false)
                put("stop", JSONArray(listOf("<|im_end|>", "<|endoftext|>")))
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(body.toString())
            }
            if (conn.responseCode !in 200..299) return ""
            val resp = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }
            val raw = JSONObject(resp).optString("content", "")
            val closeIdx = raw.indexOf("</think>")
            val cleaned = if (closeIdx >= 0) raw.substring(closeIdx + "</think>".length) else raw
            cleaned.trim()
        } catch (_: Exception) {
            ""
        } finally {
            conn?.disconnect()
        }
    }

    private fun isMetaExplanation(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty()) return false
        val badPrefixes = listOf(
            "这句话", "该句", "这段", "输入", "无法翻译", "由于句子", "句子不完整",
            "这是一个", "这是不完整", "看起来", "请提供", "抱歉",
            "This sentence", "The input", "Incomplete", "I cannot", "Sorry"
        )
        return badPrefixes.any { t.startsWith(it, ignoreCase = true) }
    }

    private fun trimTrailingLoop(s: String): String? {
        val len = s.length
        val maxPat = (len / 3).coerceAtMost(14)
        for (p in 2..maxPat) {
            val a = s.substring(len - p, len)
            val b = s.substring(len - 2 * p, len - p)
            val c = s.substring(len - 3 * p, len - 2 * p)
            if (a == b && b == c) {
                return s.substring(0, len - 2 * p).trimEnd()
            }
        }
        return null
    }

    private fun extractCleanTranslation(raw: String): String {
        val afterThink = run {
            val closeIdx = raw.indexOf("</think>")
            when {
                closeIdx >= 0 -> raw.substring(closeIdx + "</think>".length)
                raw.contains("<think>") -> return ""
                else -> raw
            }
        }
        val cleaned = afterThink
            .trimStart()
            .removePrefix("译文：")
            .removePrefix("译文:")
            .removePrefix("Output:")
            .removePrefix("output:")
            .trim()
        return cleaned.lineSequence().firstOrNull()?.trim().orEmpty()
    }

    private fun fewShotExamples(targetLang: String): String = when (targetLang) {
        "ja" -> """
            Input: Wait, so you mean...
            Output: 待って、つまり……
            Input: I got it.
            Output: わかった。
        """.trimIndent()
        else -> """
            Input: えっと、それって…
            Output: Um, is that...
            Input: わかった
            Output: Got it.
            Input: 如果用那个力量的话
            Output: If you use that power
        """.trimIndent()
    }

    private fun targetLangName(code: String): String = when (code) {
        "zh" -> "Simplified Chinese"
        "en" -> "English"
        "ja" -> "Japanese"
        "ko" -> "Korean"
        "es" -> "Spanish"
        "fr" -> "French"
        "de" -> "German"
        else -> "Simplified Chinese"
    }
}
