package com.example.data.ai

import android.util.Log
import com.example.BuildConfig
import com.example.data.model.ChatMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

private const val TAG = "SmartReplyRepo"
private const val GEMINI_MODEL = "gemini-2.5-flash"

data class BanAppealAiEvaluation(
    val recommendation: String,
    val riskLevel: String,
    val summary: String,
    val adminPrompt: String
)

/**
 * Gemini REST API repository backed by OkHttp (zero Firebase dependencies).
 */
class SmartReplyRepository {
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    suspend fun generateContactReply(
        userName: String,
        contactName: String,
        isGroup: Boolean,
        recentMessages: List<ChatMessage>,
        latestUserMessage: String
    ): Result<String> {
        val historySnippet = recentMessages.takeLast(8).joinToString("\n") { msg ->
            val speaker = if (msg.sender == "me") userName else contactName
            "$speaker: ${msg.text}"
        }

        val prompt = buildString {
            appendLine("You are roleplaying as $contactName in a friendly mobile messaging app called Neon Chat.")
            if (isGroup) {
                appendLine("This is a lively group chat ($contactName). Reply naturally as one of the friends in the group.")
            } else {
                appendLine("Reply naturally, warmly, and concisely (1-2 short sentences max) in the same language or script the user used (English, Hindi, or Hinglish/Urdu).")
            }
            if (historySnippet.isNotBlank()) {
                appendLine("Recent conversation:")
                appendLine(historySnippet)
            }
            appendLine("User ($userName) just sent: $latestUserMessage")
            appendLine("Write only the reply message text without quotes or prefixes.")
        }

        return callGemini(prompt = prompt, jsonResponse = false).mapCatching { text ->
            text.trim().ifBlank {
                throw IllegalStateException("Gemini returned an empty reply.")
            }
        }
    }

    suspend fun generateQuickSuggestions(
        userName: String,
        contactName: String,
        recentMessages: List<ChatMessage>
    ): Result<List<String>> {
        val historySnippet = recentMessages.takeLast(6).joinToString("\n") { msg ->
            val speaker = if (msg.sender == "me") userName else contactName
            "$speaker: ${msg.text}"
        }

        val prompt = buildString {
            appendLine("Generate 3 short, natural quick-reply suggestions (under 10 words each) for $userName replying to $contactName.")
            appendLine("Match the language/tone of the recent messages (English, Hindi, or Hinglish).")
            appendLine("Respond ONLY as JSON: {\"suggestions\": [\"...\", \"...\", \"...\"]}")
            if (historySnippet.isNotBlank()) {
                appendLine("Conversation:")
                appendLine(historySnippet)
            } else {
                appendLine("Start a friendly conversation.")
            }
        }

        return callGemini(prompt = prompt, jsonResponse = true).mapCatching { jsonText ->
            val json = JSONObject(jsonText)
            val arr = json.getJSONArray("suggestions")
            val list = (0 until arr.length()).mapNotNull { idx ->
                arr.optString(idx).trim().takeIf { it.isNotEmpty() }
            }.take(3)
            if (list.isEmpty()) throw IllegalStateException("No suggestions parsed")
            list
        }
    }

    suspend fun evaluateBanAppeal(
        username: String,
        displayName: String,
        banReason: String,
        reportCount: Long,
        appealText: String
    ): Result<BanAppealAiEvaluation> {
        val cleanAppeal = appealText.trim().take(500)
        if (cleanAppeal.isBlank()) {
            return Result.failure(IllegalArgumentException("Please write your appeal reason before submitting."))
        }
        val cleanHandle = username.trim().removePrefix("@").ifBlank { "user" }.take(40)
        val cleanName = displayName.trim().ifBlank { cleanHandle }.take(60)
        val cleanReason = banReason.trim().ifBlank { "Account moderation ban" }.take(120)

        val prompt = buildString {
            appendLine("You are the real-time Trust & Safety AI Appeal Reader for Neon Chat.")
            appendLine("A banned user is submitting an account recovery appeal. Analyze their statement carefully for sincerity, accountability, abuse/spam indicators, or policy threats.")
            appendLine("Account: $cleanName (@$cleanHandle)")
            appendLine("Ban context: $cleanReason (prior reports: $reportCount)")
            appendLine("User appeal message: \"$cleanAppeal\"")
            appendLine("Respond ONLY as JSON with keys:")
            appendLine("- recommendation: \"RESTORE\" or \"KEEP_BANNED\"")
            appendLine("- riskLevel: \"LOW\", \"MEDIUM\", or \"HIGH\"")
            appendLine("- summary: concise 1-2 sentence assessment for the admin")
            appendLine("- adminPrompt: direct question asking the admin whether to restore/unban @$cleanHandle or keep the account banned.")
        }

        return callGemini(prompt = prompt, jsonResponse = true).mapCatching { jsonText ->
            val json = JSONObject(jsonText)
            val rawRecommendation = json.optString("recommendation", "KEEP_BANNED").trim().uppercase()
            val recommendation = if (rawRecommendation == "RESTORE") "RESTORE" else "KEEP_BANNED"
            val rawRisk = json.optString("riskLevel", "MEDIUM").trim().uppercase()
            val riskLevel = when (rawRisk) {
                "LOW", "MEDIUM", "HIGH" -> rawRisk
                else -> "MEDIUM"
            }
            val summary = json.optString("summary", "").trim()
                .ifBlank { "AI reviewed @$cleanHandle's appeal ($riskLevel risk)." }
                .take(350)
            val adminPrompt = json.optString("adminPrompt", "").trim()
                .ifBlank { "Would you like to restore/unban @$cleanHandle or keep this account banned?" }
                .take(250)

            BanAppealAiEvaluation(
                recommendation = recommendation,
                riskLevel = riskLevel,
                summary = summary,
                adminPrompt = adminPrompt
            )
        }
    }

    private suspend fun callGemini(prompt: String, jsonResponse: Boolean): Result<String> = withContext(Dispatchers.IO) {
        val apiKey = BuildConfig.GEMINI_API_KEY.trim()
        if (apiKey.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException("Smart AI key not configured. Add GEMINI_API_KEY in Secrets to enable AI replies.")
            )
        }
        try {
            val bodyJson = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject().apply {
                            put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", prompt))
                            )
                        }
                    )
                )
                if (jsonResponse) {
                    put(
                        "generationConfig",
                        JSONObject().put("responseMimeType", "application/json")
                    )
                }
            }
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$GEMINI_MODEL:generateContent?key=$apiKey"
            val request = Request.Builder()
                .url(url)
                .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    Log.w(TAG, "Gemini HTTP ${response.code}: $rawBody")
                    return@withContext Result.failure(
                        IllegalStateException("Gemini request failed (${response.code}).")
                    )
                }
                val parsed = JSONObject(rawBody)
                val candidates = parsed.optJSONArray("candidates")
                val first = candidates?.optJSONObject(0)
                val content = first?.optJSONObject("content")
                val parts = content?.optJSONArray("parts")
                val text = parts?.optJSONObject(0)?.optString("text", "").orEmpty().trim()
                if (text.isBlank()) {
                    Result.failure(IllegalStateException("Gemini returned an empty response."))
                } else {
                    Result.success(text)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Gemini REST call failed", e)
            Result.failure(e)
        }
    }
}
