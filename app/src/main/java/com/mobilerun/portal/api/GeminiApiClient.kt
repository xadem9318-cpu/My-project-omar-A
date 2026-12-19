package com.mobilerun.portal.api

import org.json.JSONObject
import org.json.JSONArray
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Minimal Gemini REST client. Uses the user's own API key and never logs or persists it.
 * This connection currently validates access and text generation; task execution is wired separately.
 */
class GeminiApiClient {

    sealed class TestResult {
        data object Success : TestResult()
        data object InvalidKey : TestResult()
        data object QuotaExceeded : TestResult()
        data object NetworkError : TestResult()
        data class HttpError(val code: Int) : TestResult()
    }

    /**
     * Turns a user task into an execution brief. The API key is sent only to Google.
     */
    fun createExecutionPlan(apiKey: String, task: String): String {
        require(apiKey.isNotBlank()) { "Gemini API key is missing" }
        require(task.isNotBlank()) { "Task description is empty" }
        try {
            val instruction = """
                You prepare tasks for an Android UI automation agent.
                Convert the user's request into a concise, actionable execution brief.
                Preserve the goal, do not claim actions are completed, and do not invent device state.
                Ask the agent to inspect the screen first and verify important actions.
                Require confirmation before purchases, payments, sending messages, deleting data,
                or other irreversible actions. Return only the execution brief.

                User task:
                $task
            """.trimIndent()
            val body = JSONObject()
                .put("contents", JSONArray().put(
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", instruction)))
                ))
                .put("generationConfig", JSONObject().put("temperature", 0.2).put("maxOutputTokens", 700))
                .toString()
            val (code, responseText) = postGenerateContent(apiKey, body, 45_000)
            if (code !in 200..299) {
                val detail = errorMessage(responseText)
                throw IOException("Gemini request failed (HTTP " + code + ")" + (detail?.let { ": " + it } ?: ""))
            }
            val root = JSONObject(responseText)
            val candidates = root.optJSONArray("candidates")
            val parts = candidates?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            val plan = (0 until (parts?.length() ?: 0))
                .mapNotNull { parts?.optJSONObject(it)?.optString("text") }
                .joinToString("\n").trim()
            if (plan.isBlank()) throw IOException("Gemini returned an empty execution plan")
            return plan
        }
    }

    fun testKey(apiKey: String): TestResult {
        if (apiKey.isBlank()) return TestResult.InvalidKey
        return try {
            val body = JSONObject()
                .put("contents", org.json.JSONArray().put(
                    JSONObject().put("parts", org.json.JSONArray().put(
                        JSONObject().put("text", "Reply with exactly OK.")
                    ))
                ))
                .put("generationConfig", JSONObject().put("maxOutputTokens", 8))
                .toString()

            val (code, responseText) = postGenerateContent(apiKey, body, 20_000)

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
        }
    }

    private fun postGenerateContent(apiKey: String, body: String, readTimeoutMs: Int): Pair<Int, String> {
        var attempt = 0
        while (true) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(
                    "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent"
                ).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15_000
                    readTimeout = readTimeoutMs
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("x-goog-api-key", apiKey.trim())
                }
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                val responseText = (if (code in 200..299) connection.inputStream else connection.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

                if (code in RETRYABLE_HTTP_CODES && attempt < MAX_RETRIES) {
                    attempt++
                    connection.disconnect()
                    connection = null
                    Thread.sleep(RETRY_BASE_DELAY_MS * attempt)
                    continue
                }
                return code to responseText
            } catch (e: IOException) {
                if (attempt >= MAX_RETRIES) throw e
                attempt++
                Thread.sleep(RETRY_BASE_DELAY_MS * attempt)
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun errorMessage(responseText: String): String? = try {
        JSONObject(responseText).optJSONObject("error")?.optString("message")
            ?.takeIf { it.isNotBlank() && it != "null" }
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val MAX_RETRIES = 2
        private const val RETRY_BASE_DELAY_MS = 700L
        private val RETRYABLE_HTTP_CODES = setOf(500, 502, 503, 504)
    }
}