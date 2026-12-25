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
import kotlinx.serialization.json.JsonObject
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
import java.io.IOException

/**
 * Thin HTTP SSE client for Anthropic Messages API (`POST /v1/messages`).
 */
class AnthropicStreamProvider(
    private val model: String,
    private val baseUrl: String,
    private val apiKey: String,
    private val client: OkHttpClient
) : PlannerProvider {

    override val name: String = "anthropic:$model"
    private val json = Json { ignoreUnknownKeys = true }

    override fun streamCommands(request: PlannerRequest): Flow<String> = flow {
        val effectiveRequest = if (request.coordinateSpace == coordinateSpace) {
            request
        } else {
            request.copy(coordinateSpace = coordinateSpace)
        }
        val userContent = buildJsonArray {
            val b64 = effectiveRequest.frame.jpegBase64
            if (!b64.isNullOrBlank()) {
                add(buildJsonObject {
                    put("type", JsonPrimitive("image"))
                    put("source", buildJsonObject {
                        put("type", JsonPrimitive("base64"))
                        put("media_type", JsonPrimitive("image/jpeg"))
                        put("data", JsonPrimitive(b64))
                    })
                })
            }
            add(buildJsonObject {
                put("type", JsonPrimitive("text"))
                put("text", JsonPrimitive(PromptBuilder.buildUserMessage(effectiveRequest)))
            })
        }

        val payload = buildJsonObject {
            put("model", JsonPrimitive(model))
            put("max_tokens", JsonPrimitive(effectiveRequest.maxTokens.coerceAtLeast(1)))
            put("stream", JsonPrimitive(true))
            put("temperature", JsonPrimitive(0.1))
            put(
                "system",
                JsonPrimitive(
                    PromptBuilder.buildSystemPrompt(
                        effectiveRequest.mode,
                        effectiveRequest.languageHint,
                        coordinateSpace
                    )
                )
            )
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", JsonPrimitive("user"))
                    put("content", userContent)
                })
            })
        }

        val knownKeys = listOf(apiKey)
        var call: Call? = null
        try {
            val url = "${baseUrl.trim().trimEnd('/')}/messages"
            val httpReq = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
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
                            val safeMsg = Redactor.scrubError("HTTP ${response.code} from anthropic: $scrubbedBody", knownKeys)
                            val retryAfter = parseRetryAfterSeconds(response.header("Retry-After"))
                            throw ProviderException(
                                message = safeMsg,
                                httpStatus = response.code,
                                retryAfterSeconds = retryAfter,
                                transient = isTransientHttpStatus(response.code)
                            )
                        }
                        val source = response.body?.source()
                            ?: throw ProviderException("Empty response stream from anthropic", transient = true)

                        while (currentCoroutineContext().isActive && !source.exhausted()) {
                            val line = source.readUtf8Line() ?: break
                            if (!line.startsWith("data:")) continue
                            val data = line.removePrefix("data:").trim()
                            if (data.isEmpty()) continue
                            extractDelta(data, knownKeys, request.meta)?.let { chunk ->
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
            val safeMsg = Redactor.scrubError("anthropic stream error: $rawMessage", knownKeys)
            val safeCause = if (Redactor.scrubError(rawMessage, knownKeys) == rawMessage) e else null
            throw ProviderException(
                message = safeMsg,
                cause = safeCause,
                transient = e is IOException
            )
        }
    }.flowOn(Dispatchers.IO)

    private fun extractDelta(dataJson: String, knownKeys: List<String>, meta: StreamMeta?): String? {
        val root = try {
            json.parseToJsonElement(dataJson).jsonObject
        } catch (_: Exception) {
            return null
        }
        val type = root["type"]?.jsonPrimitive?.contentOrNull
        if (type == "error") {
            val errObj = root["error"] as? JsonObject
            val errType = errObj?.get("type")?.jsonPrimitive?.contentOrNull
            val errMsg = errObj?.get("message")?.jsonPrimitive?.contentOrNull
            val detail = listOfNotNull(errType, errMsg).joinToString(": ").ifBlank { dataJson }
            val scrubbed = Redactor.scrubError(detail, knownKeys).take(300)
            val transientErr = errType == "overloaded_error" || errType == "rate_limit_error" || errType == "api_error"
            throw ProviderException(
                message = Redactor.scrubError("anthropic stream error: $scrubbed", knownKeys),
                transient = transientErr
            )
        }
        if (type == "message_delta") {
            val delta = root["delta"] as? JsonObject
            if (delta?.get("stop_reason")?.jsonPrimitive?.contentOrNull == "max_tokens") {
                meta?.truncated = true
            }
            return null
        }
        if (type != "content_block_delta") return null
        val delta = root["delta"] as? JsonObject ?: return null
        if (delta["type"]?.jsonPrimitive?.contentOrNull != "text_delta") return null
        return delta["text"]?.jsonPrimitive?.contentOrNull
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
