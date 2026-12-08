package com.example.data.ai

import android.util.Log
import com.example.data.model.ChatMessage
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private const val TAG = "SmartReplyRepo"
private const val PRIMARY_MODEL = "gemini-4-hydrogen"
private const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

data class BanAppealAiEvaluation(
    val recommendation: String,
    val riskLevel: String,
    val summary: String,
    val adminPrompt: String
)

/**
 * Gemini AI repository powered by Firebase AI Logic SDK + App Check.
 * Uses primary model gemini-4-hydrogen with automatic fallback to gemini-3.5-flash-lite.
 */
class SmartReplyRepository {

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

        return runWithFallback(
            streamCall = { modelName ->
                val model = Firebase.ai.generativeModel(
                    modelName = modelName,
                    generationConfig = generationConfig {
                        maxOutputTokens = 512
                        thinkingConfig = thinkingConfig {
                            thinkingLevel = if (modelName == PRIMARY_MODEL) ThinkingLevel.LOW else ThinkingLevel.MINIMAL
                        }
                    }
                )
                val sb = StringBuilder()
                model.generateContentStream(prompt).collect { chunk ->
                    chunk.text?.let { sb.append(it) }
                }
                sb.toString().trim().ifBlank {
                    throw IllegalStateException("AI returned an empty reply.")
                }
            }
        )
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
            if (historySnippet.isNotBlank()) {
                appendLine("Conversation:")
                appendLine(historySnippet)
            } else {
                appendLine("Start a friendly conversation.")
            }
        }

        val schema = Schema.obj(
            properties = mapOf(
                "suggestions" to Schema.array(Schema.string())
            ),
            optionalProperties = emptyList()
        )

        return runWithFallback(
            streamCall = { modelName ->
                val model = Firebase.ai.generativeModel(
                    modelName = modelName,
                    generationConfig = generationConfig {
                        responseMimeType = "application/json"
                        responseSchema = schema
                        maxOutputTokens = 4096
                        thinkingConfig = thinkingConfig {
                            thinkingLevel = if (modelName == PRIMARY_MODEL) ThinkingLevel.LOW else ThinkingLevel.MINIMAL
                        }
                    }
                )
                val response = model.generateContent(prompt)
                val jsonText = response.text?.trim().orEmpty()
                val json = JSONObject(jsonText)
                val arr = json.getJSONArray("suggestions")
                val list = (0 until arr.length()).mapNotNull { idx ->
                    arr.optString(idx).trim().takeIf { it.isNotEmpty() }
                }.take(3)
                if (list.isEmpty()) throw IllegalStateException("No suggestions generated.")
                list
            }
        )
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
            appendLine("Set recommendation to RESTORE or KEEP_BANNED, riskLevel to LOW, MEDIUM, or HIGH, provide a concise 1-2 sentence summary, and provide a direct adminPrompt asking whether to restore @$cleanHandle or keep them banned.")
        }

        val schema = Schema.obj(
            properties = mapOf(
                "recommendation" to Schema.string(),
                "riskLevel" to Schema.string(),
                "summary" to Schema.string(),
                "adminPrompt" to Schema.string()
            ),
            optionalProperties = emptyList()
        )

        return runWithFallback(
            streamCall = { modelName ->
                val model = Firebase.ai.generativeModel(
                    modelName = modelName,
                    generationConfig = generationConfig {
                        responseMimeType = "application/json"
                        responseSchema = schema
                        maxOutputTokens = 4096
                        thinkingConfig = thinkingConfig {
                            thinkingLevel = if (modelName == PRIMARY_MODEL) ThinkingLevel.LOW else ThinkingLevel.MINIMAL
                        }
                    }
                )
                val response = model.generateContent(prompt)
                val jsonText = response.text?.trim().orEmpty()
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
        )
    }

    private suspend fun <T> runWithFallback(
        streamCall: suspend (modelName: String) -> T
    ): Result<T> = withContext(Dispatchers.IO) {
        try {
            val result = withTimeout(PRIMARY_TIMEOUT_MS) {
                streamCall(PRIMARY_MODEL)
            }
            Result.success(result)
        } catch (e: CancellationException) {
            throw e
        } catch (primaryErr: Exception) {
            Log.w(TAG, "Primary model $PRIMARY_MODEL failed, falling back to $FALLBACK_MODEL: ${primaryErr.message}")
            try {
                val fallbackResult = withTimeout(FALLBACK_TIMEOUT_MS) {
                    streamCall(FALLBACK_MODEL)
                }
                Result.success(fallbackResult)
            } catch (e: CancellationException) {
                throw e
            } catch (fallbackErr: Exception) {
                Log.e(TAG, "Fallback model $FALLBACK_MODEL failed", fallbackErr)
                Result.failure(fallbackErr)
            }
        }
    }
}
