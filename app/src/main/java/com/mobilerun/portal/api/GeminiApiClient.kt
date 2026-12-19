package com.mobilerun.portal.api

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Minimal Gemini REST client. Uses the user's own API key and never logs or persists it.
 * This connection currently validates access and text generation; task execution is wired separately.
 */
class GeminiApiClient(context: Context) {
    private val appContext = context.applicationContext

    sealed class TestResult {
        data object Success : TestResult()
        data object InvalidKey : TestResult()
        data object QuotaExceeded : TestResult()
        data object NetworkError : TestResult()
        data class HttpError(val code: Int) : TestResult()
    }

    fun testKey(apiKey: String): TestResult {
        if (apiKey.isBlank()) return TestResult.InvalidKey
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent"
            ).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 20_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("x-goog-api-key", apiKey.trim())
            }

            val body = JSONObject()
                .put("contents", org.json.JSONArray().put(
                    JSONObject().put("parts", org.json.JSONArray().put(
                        JSONObject().put("text", "Reply with exactly OK.")
                    ))
                ))
                .put("generationConfig", JSONObject().put("maxOutputTokens", 8))
                .toString()

            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val responseText = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
                .orEmpty()

            when {
                code in 200..299 -> {
                    val root = JSONObject(responseText)
                    val candidates = root.optJSONArray("candidates")
                    val parts = candidates?.optJSONObject(0)
                        ?.optJSONObject("content")?.optJSONArray("parts")
                    val generatedText = parts?.optJSONObject(0)?.optString("text").orEmpty()
                    if (generatedText.isNotBlank()) TestResult.Success else TestResult.HttpError(code)
                }
                code == 400 || code == 401 || code == 403 -> TestResult.InvalidKey
                code == 429 -> TestResult.QuotaExceeded
                else -> TestResult.HttpError(code)
            }
        } catch (_: Exception) {
            TestResult.NetworkError
        } finally {
            connection?.disconnect()
        }
    }
}