package com.lumensub.npu_live_subtitle

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

data class GlossaryPreset(
    val id: String,
    val name: String,
    val content: String,
    val updatedAt: Long
) {
    fun toMap(): Map<String, Any> = mapOf(
        "id" to id,
        "name" to name,
        "content" to content,
        "updatedAt" to updatedAt
    )
}

class GlossaryPresetDb(context: Context) :
    SQLiteOpenHelper(context, "lumensub_presets.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS glossary_presets (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                content TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS glossary_presets")
        onCreate(db)
    }

    fun listAll(): List<GlossaryPreset> {
        val list = ArrayList<GlossaryPreset>()
        readableDatabase.rawQuery(
            "SELECT id, name, content, updated_at FROM glossary_presets ORDER BY updated_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    GlossaryPreset(
                        id = c.getString(0),
                        name = c.getString(1),
                        content = c.getString(2),
                        updatedAt = c.getLong(3)
                    )
                )
            }
        }
        return list
    }

    fun getById(id: String): GlossaryPreset? {
        if (id.isBlank()) return null
        readableDatabase.rawQuery(
            "SELECT id, name, content, updated_at FROM glossary_presets WHERE id = ?",
            arrayOf(id)
        ).use { c ->
            if (c.moveToFirst()) {
                return GlossaryPreset(c.getString(0), c.getString(1), c.getString(2), c.getLong(3))
            }
        }
        return null
    }

    fun save(id: String?, name: String, content: String): GlossaryPreset {
        val finalId = id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("id", finalId)
            put("name", name.trim())
            put("content", content.trim())
            put("updated_at", now)
        }
        writableDatabase.insertWithOnConflict("glossary_presets", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        return GlossaryPreset(finalId, name.trim(), content.trim(), now)
    }

    fun delete(id: String) {
        writableDatabase.delete("glossary_presets", "id = ?", arrayOf(id))
    }
}

class GlossaryManager(
    context: Context,
    private val localTranslator: LocalTranslator
) {
    val db = GlossaryPresetDb(context)

    @Volatile
    var activePreset: GlossaryPreset? = null
        private set

    val currentGlossary: String
        get() = activePreset?.content.orEmpty()

    val currentName: String
        get() = activePreset?.name.orEmpty()

    fun selectById(id: String): GlossaryPreset? {
        activePreset = if (id.isBlank()) null else db.getById(id)
        return activePreset
    }

    fun cycleNext(): GlossaryPreset? {
        val all = db.listAll()
        if (all.isEmpty()) {
            activePreset = null
            return null
        }
        val curId = activePreset?.id
        if (curId.isNullOrBlank()) {
            activePreset = all.first()
        } else {
            val idx = all.indexOfFirst { it.id == curId }
            activePreset = if (idx < 0 || idx == all.lastIndex) null else all[idx + 1]
        }
        return activePreset
    }

    /**
     * Build a concise glossary using Exa Search (optional) + Cloud OpenAI-compatible LLM (preferred)
     * with automatic fallback to local NPU LLM if cloud credentials are omitted.
     */
    fun generatePresetWithCloudOrLocal(
        topic: String,
        targetLang: String,
        cloudApiBase: String,
        cloudApiKey: String,
        cloudModel: String,
        exaApiKey: String,
        localConfig: EngineConfig
    ): Pair<GlossaryPreset?, String> {
        val cleanTopic = topic.trim()
        if (cleanTopic.isEmpty()) return null to "Topic is empty"

        val exaSnippets = if (exaApiKey.isNotBlank()) {
            EngineEventBus.log("GlossaryGen: querying Exa for '$cleanTopic'...")
            searchExa(cleanTopic, targetLang, exaApiKey.trim())
        } else ""

        val generated: String
        val sourceLabel: String
        var errDetail = ""
        if (cloudApiBase.isNotBlank() && cloudApiKey.isNotBlank() && cloudModel.isNotBlank()) {
            EngineEventBus.log("GlossaryGen: calling cloud LLM ($cloudModel)...")
            val (txt, err) = callCloudLlm(cleanTopic, targetLang, exaSnippets, cloudApiBase.trim(), cloudApiKey.trim(), cloudModel.trim())
            generated = txt
            errDetail = err
            sourceLabel = if (exaSnippets.isNotBlank()) "Exa + Cloud LLM" else "Cloud LLM"
        } else if (SubtitleForegroundService.isServiceRunning) {
            EngineEventBus.log("GlossaryGen: no cloud API set, using local NPU LLM...")
            generated = localTranslator.summarizeGlossary(cleanTopic, exaSnippets, localConfig)
            sourceLabel = if (exaSnippets.isNotBlank()) "Exa + Local NPU" else "Local NPU"
        } else {
            return null to "请填写云端 Base URL / API Key / 模型名（或先启动本地 NPU 服务）"
        }

        if (generated.isBlank()) {
            val detail = if (errDetail.isNotBlank()) ": $errDetail" else ""
            return null to "生成失败 ($sourceLabel)$detail"
        }

        val saved = db.save(null, cleanTopic, generated)
        activePreset = saved
        EngineEventBus.log("GlossaryGen: saved '${saved.name}' via $sourceLabel")
        return saved to "OK ($sourceLabel)"
    }

    private fun callCloudLlm(
        topic: String,
        targetLang: String,
        snippets: String,
        apiBase: String,
        apiKey: String,
        model: String
    ): Pair<String, String> {
        val langName = when (targetLang) {
            "zh" -> "Simplified Chinese"
            "ja" -> "Japanese"
            "ko" -> "Korean"
            else -> "English"
        }
        val cleanBase = apiBase.trim().trimEnd('/')
        val endpoint = when {
            cleanBase.endsWith("/chat/completions") -> cleanBase
            cleanBase.equals("https://openrouter.ai", ignoreCase = true) -> "https://openrouter.ai/api/v1/chat/completions"
            cleanBase.endsWith("/v1") || cleanBase.contains("/v1/") -> "$cleanBase/chat/completions"
            else -> "$cleanBase/v1/chat/completions"
        }

        val userMsg = buildString {
            append("Topic / Anime / Game / Series: $topic\n")
            if (snippets.isNotBlank()) {
                append("Web Reference:\n$snippets\n\n")
            }
            append("Produce a compact subtitle translation glossary into $langName:\n")
            append("- List 10 to 20 most important character names, skills, places, and recurring terms.\n")
            append("- Format strictly as one per line: Original -> Translation\n")
            append("- Keep total length under 250 words. No intro or outro.")
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 12000
                readTimeout = 45000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
            val body = JSONObject().apply {
                put("model", model)
                put("temperature", 0.2)
                put("max_tokens", 2500)
                put("messages", JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "system")
                        put("content", "You create ultra-compact, accurate subtitle translation glossaries. Answer directly without lengthy reasoning.")
                    })
                    put(JSONObject().apply {
                        put("role", "user")
                        put("content", userMsg)
                    })
                })
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = try {
                    BufferedReader(InputStreamReader(conn.errorStream, Charsets.UTF_8)).use { it.readText() }
                        .replace(Regex("\\s+"), " ").take(160)
                } catch (_: Exception) {
                    ""
                }
                val msg = "HTTP $code ($endpoint) $errBody"
                EngineEventBus.log("Cloud LLM $msg")
                return "" to msg
            }
            val resp = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val choice0 = JSONObject(resp).optJSONArray("choices")?.optJSONObject(0)
            val finishReason = choice0?.optString("finish_reason", "").orEmpty()
            val msgObj = choice0?.optJSONObject("message")
            val rawContent = if (msgObj == null || msgObj.isNull("content")) "" else msgObj.optString("content", "")
            val closeThink = rawContent.indexOf("</think>")
            val cleaned = if (closeThink >= 0) rawContent.substring(closeThink + 8).trim() else rawContent.trim()
            if (cleaned.isNotBlank() && cleaned != "null") {
                cleaned to ""
            } else {
                "" to "模型返回空 content (finish_reason=$finishReason，可能是思考过程用完额度或该模型不支持)"
            }
        } catch (e: Exception) {
            val msg = "${e.javaClass.simpleName}: ${e.message}"
            EngineEventBus.log("Cloud LLM error: $msg")
            "" to msg
        } finally {
            conn?.disconnect()
        }
    }

    private fun searchExa(topic: String, targetLang: String, apiKey: String): String {
        val langWord = when (targetLang) {
            "zh" -> "中文 译名 角色 术语"
            "ja" -> "日本語 用語 キャラクター"
            else -> "characters glossary names terms"
        }
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://api.exa.ai/search").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 15000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("x-api-key", apiKey)
            }
            val body = JSONObject().apply {
                put("query", "$topic $langWord")
                put("numResults", 5)
                put("type", "auto")
                put("contents", JSONObject().apply {
                    put("text", JSONObject().apply { put("maxCharacters", 700) })
                })
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            if (conn.responseCode !in 200..299) {
                EngineEventBus.log("Exa HTTP ${conn.responseCode}")
                return ""
            }
            val resp = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val results = JSONObject(resp).optJSONArray("results") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                val t = item.optString("title")
                val txt = item.optString("text").replace(Regex("\\s+"), " ").take(450)
                if (txt.isNotBlank()) sb.append("- ").append(t).append(": ").append(txt).append('\n')
            }
            sb.toString().take(2200)
        } catch (e: Exception) {
            EngineEventBus.log("Exa error: ${e.message}")
            ""
        } finally {
            conn?.disconnect()
        }
    }
}
