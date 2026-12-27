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
    const val DEFAULT_MODEL = "gemini-2.5-flash"

    val PRESETS = listOf(
        "gemini-2.5-flash" to "2.5 Flash — fast, cheap (recommended)",
        "gemini-2.5-pro" to "2.5 Pro — deeper reasoning",
    )

    suspend fun generateJson(
        key: String,
        model: String,
        system: String,
        user: String,
        responseSchema: JSONObject,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
                .put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", user))),
                    ),
                )
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("responseMimeType", "application/json")
                        .put("responseSchema", responseSchema)
                        .put("temperature", 0.3),
                )

            val url = "https://generativelanguage.googleapis.com/v1beta/models/${model.trim()}:generateContent"
            val json = post(url, key, body)
            val candidate = json.optJSONArray("candidates")?.optJSONObject(0)
                ?: error("No response from Gemini")
            val text = candidate.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
                ?.takeIf { it.isNotBlank() }
                ?: error("Gemini returned an empty response")
            text
        }
    }

    private fun post(url: String, key: String, body: JSONObject): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 120_000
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
