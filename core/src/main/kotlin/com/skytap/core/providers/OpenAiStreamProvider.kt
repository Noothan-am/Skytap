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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Thin HTTP SSE client for OpenAI, OpenRouter, Ollama, and OpenAI-compatible servers.
 * Zero vendor SDKs; scrubs API keys from all errors.
 */
class OpenAiStreamProvider(
    private val vendorId: String,
    private val model: String,
    private val baseUrl: String,
    private val apiKey: String?,
    private val client: OkHttpClient
) : PlannerProvider {

    override val name: String = "$vendorId:$model"

    private val json = Json { ignoreUnknownKeys = true }

    override fun streamCommands(request: PlannerRequest): Flow<String> = flow {
        val userContent = buildJsonArray {
            add(buildJsonObject {
                put("type", JsonPrimitive("text"))
                put("text", JsonPrimitive(PromptBuilder.buildUserMessage(request)))
            })
            val b64 = request.frame.jpegBase64
            if (!b64.isNullOrBlank()) {
                add(buildJsonObject {
                    put("type", JsonPrimitive("image_url"))
                    put("image_url", buildJsonObject {
                        put("url", JsonPrimitive("data:image/jpeg;base64,$b64"))
                    })
                })
            }
        }

        val payload = buildJsonObject {
            put("model", JsonPrimitive(model))
            put("stream", JsonPrimitive(true))
            put("temperature", JsonPrimitive(0.1))
            put("max_tokens", JsonPrimitive(512))
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", JsonPrimitive("system"))
                    put("content", JsonPrimitive(PromptBuilder.buildSystemPrompt(request.mode, request.languageHint)))
                })
                add(buildJsonObject {
                    put("role", JsonPrimitive("user"))
                    put("content", userContent)
                })
            })
        }

        val knownKeys = listOfNotNull(apiKey)
        var call: Call? = null
        try {
            val url = "${baseUrl.trim().trimEnd('/')}/chat/completions"
            val reqBuilder = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "text/event-stream")

            if (!apiKey.isNullOrBlank()) {
                reqBuilder.header("Authorization", "Bearer $apiKey")
            }
            if (vendorId == "openrouter") {
                reqBuilder.header("HTTP-Referer", "https://github.com/skytap-mobile/skytap")
                reqBuilder.header("X-Title", "SkyTap Mobile")
            }

            val activeCall = client.newCall(reqBuilder.build())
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
                            val safeMsg = Redactor.scrubError("HTTP ${response.code} from $vendorId: $scrubbedBody", knownKeys)
                            throw ProviderException(safeMsg)
                        }
                        val source = response.body?.source()
                            ?: throw ProviderException("Empty response stream from $vendorId")

                        while (currentCoroutineContext().isActive && !source.exhausted()) {
                            val line = source.readUtf8Line() ?: break
                            if (!line.startsWith("data:")) continue
                            val data = line.removePrefix("data:").trim()
                            if (data.isEmpty()) continue
                            if (data == "[DONE]") break
                            extractDeltaText(data)?.let { delta ->
                                if (delta.isNotEmpty()) emit(delta)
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
            val safeMsg = Redactor.scrubError("$vendorId stream error: $rawMessage", knownKeys)
            val safeCause = if (Redactor.scrubError(rawMessage, knownKeys) == rawMessage) e else null
            throw ProviderException(safeMsg, safeCause)
        }
    }.flowOn(Dispatchers.IO)

    private fun extractDeltaText(dataJson: String): String? {
        return try {
            val root = json.parseToJsonElement(dataJson).jsonObject
            val choices = root["choices"] as? JsonArray ?: return null
            val first = choices.firstOrNull()?.jsonObject ?: return null
            val delta = first["delta"] as? JsonObject ?: return null
            delta["content"]?.jsonPrimitive?.contentOrNull
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
