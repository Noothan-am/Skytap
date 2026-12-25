package com.skytap.core.providers

import com.skytap.core.safety.Redactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Thin HTTP SSE client for Google Gemini `streamGenerateContent?alt=sse`.
 * Sends the API key in the `x-goog-api-key` header (never in URL query params)
 * and scrubs all errors.
 */
class GeminiStreamProvider(
    private val model: String,
    private val baseUrl: String,
    private val apiKey: String,
    private val client: OkHttpClient
) : PlannerProvider {

    override val name: String = "gemini:$model"
    private val json = Json { ignoreUnknownKeys = true }

    override fun streamCommands(request: PlannerRequest): Flow<String> = flow {
        val cleanModel = model.removePrefix("models/")

        val parts = buildJsonArray {
            add(buildJsonObject {
                put("text", JsonPrimitive(PromptBuilder.buildUserMessage(request)))
            })
            val b64 = request.frame.jpegBase64
            if (!b64.isNullOrBlank()) {
                add(buildJsonObject {
                    put("inlineData", buildJsonObject {
                        put("mimeType", JsonPrimitive("image/jpeg"))
                        put("data", JsonPrimitive(b64))
                    })
                })
            }
        }

        val payload = buildJsonObject {
            put("systemInstruction", buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject {
                        put("text", JsonPrimitive(PromptBuilder.buildSystemPrompt(request.mode, request.languageHint)))
                    })
                })
            })
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("role", JsonPrimitive("user"))
                    put("parts", parts)
                })
            })
            put("generationConfig", buildJsonObject {
                put("temperature", JsonPrimitive(0.1))
                put("maxOutputTokens", JsonPrimitive(512))
            })
        }

        val knownKeys = listOf(apiKey)
        var call: Call? = null
        try {
            val url = "${baseUrl.trim().trimEnd('/')}/models/$cleanModel:streamGenerateContent?alt=sse"
            val httpReq = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .header("x-goog-api-key", apiKey)
                .header("Accept", "text/event-stream")
                .build()

            val activeCall = client.newCall(httpReq)
            call = activeCall
            coroutineScope {
                var finishedNormally = false
                val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!finishedNormally) {
                            activeCall.cancel()
                        }
                    }
                }
                try {
                    currentCoroutineContext().ensureActive()
                    activeCall.execute().use { response ->
                        if (!response.isSuccessful) {
                            val rawBody = response.body?.string().orEmpty()
                            val scrubbedBody = Redactor.scrubError(rawBody, knownKeys).take(300)
                            val safeMsg = Redactor.scrubError("HTTP ${response.code} from gemini: $scrubbedBody", knownKeys)
                            throw ProviderException(safeMsg)
                        }
                        val source = response.body?.source()
                            ?: throw ProviderException("Empty response stream from gemini")

                        while (currentCoroutineContext().isActive && !source.exhausted()) {
                            val line = source.readUtf8Line() ?: break
                            if (!line.startsWith("data:")) continue
                            val data = line.removePrefix("data:").trim()
                            if (data.isEmpty()) continue
                            extractText(data)?.let { chunk ->
                                if (chunk.isNotEmpty()) emit(chunk)
                            }
                        }
                        currentCoroutineContext().ensureActive()
                    }
                    finishedNormally = true
                } finally {
                    cancelWatcher.cancel()
                }
            }
        } catch (e: CancellationException) {
            call?.cancel()
            throw e
        } catch (e: ProviderException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val rawMessage = e.message ?: e::class.simpleName.orEmpty()
            val safeMsg = Redactor.scrubError("gemini stream error: $rawMessage", knownKeys)
            val safeCause = if (Redactor.scrubError(rawMessage, knownKeys) == rawMessage) e else null
            throw ProviderException(safeMsg, safeCause)
        }
    }.flowOn(Dispatchers.IO)

    private fun extractText(dataJson: String): String? {
        return try {
            val root = json.parseToJsonElement(dataJson).jsonObject
            val candidates = root["candidates"] as? JsonArray ?: return null
            val content = candidates.firstOrNull()?.jsonObject?.get("content")?.jsonObject ?: return null
            val parts = content["parts"] as? JsonArray ?: return null
            buildString {
                for (p in parts) {
                    p.jsonObject["text"]?.jsonPrimitive?.contentOrNull?.let(::append)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
