package com.skytap.core.providers

import com.skytap.core.model.CoordinateSpace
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
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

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
    override val coordinateSpace: CoordinateSpace = modelCoordinateSpace(model)

    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var openRouterReasoningMandatory: Boolean = false

    override fun streamCommands(request: PlannerRequest): Flow<String> = flow {
        val effectiveRequest = if (request.coordinateSpace == coordinateSpace) {
            request
        } else {
            request.copy(coordinateSpace = coordinateSpace)
        }
        val knownKeys = listOfNotNull(apiKey)
        var retriedReasoning = false

        while (true) {
            val payload = buildPayload(effectiveRequest)
            var call: Call? = null
            var emittedAny = false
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
                                val retryAfter = parseRetryAfterSeconds(response.header("Retry-After"))
                                throw ProviderException(
                                    message = safeMsg,
                                    httpStatus = response.code,
                                    retryAfterSeconds = retryAfter,
                                    transient = isTransientHttpStatus(response.code)
                                )
                            }
                            val source = response.body?.source()
                                ?: throw ProviderException("Empty response stream from $vendorId", transient = true)

                            while (currentCoroutineContext().isActive && !source.exhausted()) {
                                val line = source.readUtf8Line() ?: break
                                if (!line.startsWith("data:")) continue
                                val data = line.removePrefix("data:").trim()
                                if (data.isEmpty()) continue
                                if (data == "[DONE]") break
                                extractDeltaText(data, knownKeys, request.meta)?.let { delta ->
                                    if (delta.isNotEmpty()) {
                                        emittedAny = true
                                        emit(delta)
                                    }
                                }
                            }
                            currentCoroutineContext().ensureActive()
                        }
                        finishedNormally = true
                    } finally {
                        cancelWatcher.cancel()
                    }
                }
                return@flow
            } catch (e: CancellationException) {
                call?.cancel()
                throw e
            } catch (e: ProviderException) {
                if (!emittedAny &&
                    !retriedReasoning &&
                    vendorId == "openrouter" &&
                    !openRouterReasoningMandatory &&
                    isReasoningMandatoryError(e)
                ) {
                    openRouterReasoningMandatory = true
                    retriedReasoning = true
                    continue
                }
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val rawMessage = e.message ?: e::class.simpleName.orEmpty()
                val hint = if (vendorId == "ollama") ProviderFactory.ollamaConnectHint(baseUrl, e) else ""
                val safeMsg = Redactor.scrubError("$vendorId stream error: $rawMessage$hint", knownKeys)
                val safeCause = if (Redactor.scrubError(rawMessage, knownKeys) == rawMessage) e else null
                throw ProviderException(
                    message = safeMsg,
                    cause = safeCause,
                    transient = e is IOException
                )
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun buildPayload(request: PlannerRequest): JsonObject {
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

        val reasoningModel = vendorId == "openai" && isOpenAiReasoningModel(model)
        val baseMaxTokens = request.maxTokens.coerceAtLeast(1)

        return buildJsonObject {
            put("model", JsonPrimitive(model))
            put("stream", JsonPrimitive(true))

            if (reasoningModel) {
                put("max_completion_tokens", JsonPrimitive(baseMaxTokens))
            } else {
                put("temperature", JsonPrimitive(0.1))
                val tokens = if (vendorId == "openrouter" && openRouterReasoningMandatory) {
                    baseMaxTokens + REASONING_HEADROOM
                } else {
                    baseMaxTokens
                }
                put("max_tokens", JsonPrimitive(tokens))
            }

            if (vendorId == "openrouter") {
                if (openRouterReasoningMandatory) {
                    put("reasoning", buildJsonObject {
                        put("effort", JsonPrimitive("low"))
                        put("exclude", JsonPrimitive(true))
                    })
                } else {
                    put("reasoning", buildJsonObject {
                        put("enabled", JsonPrimitive(false))
                    })
                }
            } else if (vendorId == "ollama") {
                put("think", JsonPrimitive(false))
                put("reasoning_effort", JsonPrimitive("none"))
            }

            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", JsonPrimitive("system"))
                    put(
                        "content",
                        JsonPrimitive(
                            PromptBuilder.buildSystemPrompt(
                                request.mode,
                                request.languageHint,
                                coordinateSpace
                            )
                        )
                    )
                })
                add(buildJsonObject {
                    put("role", JsonPrimitive("user"))
                    put("content", userContent)
                })
            })
        }
    }

    private fun extractDeltaText(dataJson: String, knownKeys: List<String>, meta: StreamMeta?): String? {
        val root = try {
            json.parseToJsonElement(dataJson).jsonObject
        } catch (_: Exception) {
            return null
        }

        val errElem = root["error"]
        if (errElem != null) {
            val errObj = errElem as? JsonObject
            val errCode = errObj?.get("code")?.jsonPrimitive?.intOrNull
            val errMsg = errObj?.get("message")?.jsonPrimitive?.contentOrNull
                ?: (errElem as? JsonPrimitive)?.contentOrNull
                ?: dataJson
            val scrubbed = Redactor.scrubError(errMsg, knownKeys).take(300)
            throw ProviderException(
                message = Redactor.scrubError("$vendorId stream error: $scrubbed", knownKeys),
                httpStatus = errCode,
                transient = errCode != null && isTransientHttpStatus(errCode)
            )
        }

        val choices = root["choices"] as? JsonArray ?: return null
        val first = choices.firstOrNull() as? JsonObject ?: return null
        if (first["finish_reason"]?.jsonPrimitive?.contentOrNull == "length") {
            meta?.truncated = true
        }
        val delta = first["delta"] as? JsonObject ?: return null
        return delta["content"]?.jsonPrimitive?.contentOrNull
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val OPENAI_REASONING_MODEL = Regex("^(?:o1|o3|o4|gpt-5)(?:$|[-.:])")
        const val REASONING_HEADROOM = 2048

        fun isOpenAiReasoningModel(model: String): Boolean {
            val base = model.trim().lowercase().substringAfterLast('/')
            return OPENAI_REASONING_MODEL.containsMatchIn(base)
        }

        private fun isReasoningMandatoryError(exc: ProviderException): Boolean {
            if (exc.httpStatus != 400) return false
            return exc.message?.lowercase().orEmpty().contains("reasoning is mandatory")
        }
    }
}
