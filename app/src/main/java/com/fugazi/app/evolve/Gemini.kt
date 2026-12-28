package com.fugazi.app.evolve

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Gemini REST client using structured JSON output (`responseSchema`), over the platform's
 * own HTTP and JSON so it adds zero dependencies.
 */
object Gemini {
    const val DEFAULT_MODEL = "gemini-helium"

    val PRESETS = listOf(
        "gemini-helium" to "Helium — best everyday balance (recommended)",
        "gemini-3.5-flash-lite" to "3.5 Flash-Lite — fastest, lowest cost",
        "gemini-4-neon" to "4 Neon — frontier intelligence, fast",
        "gemini-4-carbon" to "4 Carbon — deepest reasoning",
        "gemini-4-hydrogen" to "4 Hydrogen — Gemini 4 fast tier",
        "gemini-3.8-flash" to "3.8 Flash — replaces 2.5 Pro",
    )

    /** "default" omits thinkingConfig so each model uses its native default. */
    val THINKING_LEVELS = listOf("low", "medium", "high", "xhigh", "default")

    suspend fun generateText(
        key: String,
        model: String,
        system: String,
        user: String,
        maxOutputTokens: Int = 32_768,
        thinkingLevel: String = "default",
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val genConfig = JSONObject()
                .put("maxOutputTokens", maxOutputTokens)
            if (thinkingLevel != "default") {
                genConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", thinkingLevel))
            }
            val body = baseBody(system, user, genConfig)
            val url = "https://generativelanguage.googleapis.com/v1beta/models/${model.trim()}:generateContent"
            extractText(postWithThinkingFallback(url, key, body, readTimeoutMs = 360_000))
        }
    }

    suspend fun generateJson(
        key: String,
        model: String,
        system: String,
        user: String,
        responseSchema: JSONObject,
        thinkingLevel: String = "default",
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val genConfig = JSONObject()
                .put("responseMimeType", "application/json")
                .put("responseSchema", responseSchema)
            if (thinkingLevel != "default") {
                genConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", thinkingLevel))
            }
            val body = baseBody(system, user, genConfig)
            val url = "https://generativelanguage.googleapis.com/v1beta/models/${model.trim()}:generateContent"
            extractText(postWithThinkingFallback(url, key, body, readTimeoutMs = 120_000))
        }
    }

    private fun baseBody(system: String, user: String, genConfig: JSONObject): JSONObject =
        JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", user))),
                ),
            )
            .put("generationConfig", genConfig)

    private fun postWithThinkingFallback(url: String, key: String, body: JSONObject, readTimeoutMs: Int): JSONObject =
        try {
            post(url, key, body, readTimeoutMs)
        } catch (e: IllegalStateException) {
            val gen = body.optJSONObject("generationConfig")
            val mentionsThinking = e.message?.contains("thinking", ignoreCase = true) == true
            if (gen == null || !gen.has("thinkingConfig") || !mentionsThinking) throw e
            gen.remove("thinkingConfig")
            post(url, key, body, readTimeoutMs)
        }

    private fun extractText(json: JSONObject): String {
        val candidate = json.optJSONArray("candidates")?.optJSONObject(0)
            ?: error("No response from Gemini")
        if (candidate.optString("finishReason") == "MAX_TOKENS") error("The answer was cut off")
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts")
            ?: error("Gemini returned an empty response")
        val out = buildString {
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                if (p.optBoolean("thought", false)) continue
                val t = p.optString("text")
                if (t.isNotEmpty()) append(t)
            }
        }.trim()
        if (out.isBlank()) error("Gemini returned an empty response")
        return out
    }

    private fun post(url: String, key: String, body: JSONObject, readTimeoutMs: Int): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = readTimeoutMs
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-goog-api-key", key)
        }
        try {
            conn.outputStream.bufferedWriter().use { it.write(body.toString()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).optJSONObject("error")?.optString("message") }.getOrNull()
                error("Gemini HTTP $code${if (msg.isNullOrBlank()) "" else " — $msg"}")
            }
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }
}

/** Gemini settings kept in private app storage, excluded from Android cloud backups. */
object GeminiSettings {
    private const val PREFS = "gemini"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun key(ctx: Context): String = prefs(ctx).getString("key", "").orEmpty()
    fun setKey(ctx: Context, key: String) = prefs(ctx).edit().putString("key", key.trim()).apply()

    fun model(ctx: Context): String = prefs(ctx).getString("model", null)?.ifBlank { null } ?: Gemini.DEFAULT_MODEL
    fun setModel(ctx: Context, model: String) = prefs(ctx).edit().putString("model", model.trim()).apply()

    fun thinkingLevel(ctx: Context): String =
        prefs(ctx).getString("thinking_level", "default")?.takeIf { it in Gemini.THINKING_LEVELS } ?: "default"

    fun setThinkingLevel(ctx: Context, level: String) =
        prefs(ctx).edit().putString("thinking_level", level).apply()

    /** Run one evolution review automatically per day once the morning hour is reached. */
    fun daily(ctx: Context): Boolean = prefs(ctx).getBoolean("daily", true)
    fun setDaily(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("daily", on).apply()

    /** Off by default so raw diary prose stays separate from usage analytics / tuning. */
    fun includeThoughts(ctx: Context): Boolean = prefs(ctx).getBoolean("include_thoughts", false)
    fun setIncludeThoughts(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("include_thoughts", on).apply()

    fun lastRunDate(ctx: Context): String = prefs(ctx).getString("last_run_date", "").orEmpty()
    fun setLastRunDate(ctx: Context, date: String) = prefs(ctx).edit().putString("last_run_date", date).apply()

    fun lastSummary(ctx: Context): String = prefs(ctx).getString("last_summary", "").orEmpty()
    fun setLastSummary(ctx: Context, summary: String) = prefs(ctx).edit().putString("last_summary", summary).apply()
}
