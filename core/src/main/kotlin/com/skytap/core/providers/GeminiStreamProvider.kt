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
import kotlinx.serialization.json.booleanOrNull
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
    override val coordinateSpace: CoordinateSpace = CoordinateSpace.NORM1000
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var thinkingUnsupported: Boolean = false

    override fun streamCommands(request: PlannerRequest): Flow<String> = flow {
        val cleanModel = model.removePrefix("models/")
        val effectiveRequest = if (request.coordinateSpace == coordinateSpace) {
            request
        } else {
            request.copy(coordinateSpace = coordinateSpace)
        }
        val knownKeys = listOf(apiKey)

        var thinkingConfig = if (thinkingUnsupported) null else defaultThinkingConfig(cleanModel)
        var retriedWithoutThinking = false

        while (true) {
            val payload = buildPayload(effectiveRequest, thinkingConfig)
            var call: Call? = null
            var emittedAny = false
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
                                val retryAfter = parseRetryAfterSeconds(response.header("Retry-After"))
                                throw ProviderException(
                                    message = safeMsg,
                                    httpStatus = response.code,
                                    retryAfterSeconds = retryAfter,
                                    transient = isTransientHttpStatus(response.code)
                                )
                            }
                            val source = response.body?.source()
                                ?: throw ProviderException("Empty response stream from gemini", transient = true)

                            while (currentCoroutineContext().isActive && !source.exhausted()) {
                                val line = source.readUtf8Line() ?: break
                                if (!line.startsWith("data:")) continue
                                val data = line.removePrefix("data:").trim()
                                if (data.isEmpty()) continue
                                extractText(data, knownKeys, request.meta)?.let { chunk ->
                                    if (chunk.isNotEmpty()) {
                                        emittedAny = true
                                        emit(chunk)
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
                if (retriedWithoutThinking && emittedAny) {
                    thinkingUnsupported = true
                }
                return@flow
            } catch (e: CancellationException) {
                call?.cancel()
                throw e
            } catch (e: ProviderException) {
                if (!emittedAny && !retriedWithoutThinking && thinkingConfig != null && isThinkingConfigRejected(e)) {
                    retriedWithoutThinking = true
                    thinkingConfig = null
                    continue
                }
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val rawMessage = e.message ?: e::class.simpleName.orEmpty()
                val safeMsg = Redactor.scrubError("gemini stream error: $rawMessage", knownKeys)
                val safeCause = if (Redactor.scrubError(rawMessage, knownKeys) == rawMessage) e else null
                throw ProviderException(
                    message = safeMsg,
                    cause = safeCause,
                    transient = e is IOException
                )
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun buildPayload(request: PlannerRequest, thinkingConfig: Map<String, Any>?): JsonObject {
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

        val maxOut = outputBudget(request.maxTokens, thinkingConfig)
        return buildJsonObject {
            put("systemInstruction", buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject {
                        put(
                            "text",
                            JsonPrimitive(
                                PromptBuilder.buildSystemPrompt(
                                    request.mode,
                                    request.languageHint,
                                    coordinateSpace
                                )
                            )
                        )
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
                put("maxOutputTokens", JsonPrimitive(maxOut))
                if (thinkingConfig != null) {
                    put("thinkingConfig", buildJsonObject {
                        for ((k, v) in thinkingConfig) {
                            when (v) {
                                is Int -> put(k, JsonPrimitive(v))
                                is String -> put(k, JsonPrimitive(v))
                                is Boolean -> put(k, JsonPrimitive(v))
                            }
                        }
                    })
                }
            })
        }
    }

    private fun extractText(dataJson: String, knownKeys: List<String>, meta: StreamMeta?): String? {
        val root = try {
            json.parseToJsonElement(dataJson).jsonObject
        } catch (_: Exception) {
            return null
        }

        val errElem = root["error"]
        if (errElem != null) {
            val errObj = errElem as? JsonObject
            val errCode = errObj?.get("code")?.jsonPrimitive?.intOrNull
            val errStatus = errObj?.get("status")?.jsonPrimitive?.contentOrNull
            val errMsg = errObj?.get("message")?.jsonPrimitive?.contentOrNull
            val detail = listOfNotNull(errStatus, errMsg).joinToString(": ").ifBlank { dataJson }
            val scrubbed = Redactor.scrubError(detail, knownKeys).take(300)
            throw ProviderException(
                message = Redactor.scrubError("gemini stream error: $scrubbed", knownKeys),
                httpStatus = errCode,
                transient = errCode != null && isTransientHttpStatus(errCode)
            )
        }

        val candidates = root["candidates"] as? JsonArray ?: return null
        return buildString {
            for (cand in candidates) {
                val candObj = cand as? JsonObject ?: continue
                if (candObj["finishReason"]?.jsonPrimitive?.contentOrNull == "MAX_TOKENS") {
                    meta?.truncated = true
                }
                val content = candObj["content"] as? JsonObject ?: continue
                val parts = content["parts"] as? JsonArray ?: continue
                for (p in parts) {
                    val partObj = p as? JsonObject ?: continue
                    if (partObj["thought"]?.jsonPrimitive?.booleanOrNull == true) {
                        continue
                    }
                    partObj["text"]?.jsonPrimitive?.contentOrNull?.let(::append)
                }
            }
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val GEMINI_VERSION_REGEX = Regex("gemini-(\\d+)(?:\\.(\\d+))?")
        private val NON_THINKING_TAGS = listOf("live", "image", "tts", "embedding", "decision")
        const val THINKING_HEADROOM = 2048
        const val MAX_OUTPUT_CAP = 32768

        /**
         * Lowest-latency thinking config for a mobile control loop (matching Freefall):
         * - Gemini 2.x flash -> thinkingBudget = 0
         * - Gemini 3.x flash (<3.8) -> thinkingLevel = "minimal"
         * - Gemini 3.8+ flash and Gemini 4.x -> thinkingLevel = "low"
         * - Gemini 2/3 Pro or special non-thinking tags -> null (model default)
         */
        fun defaultThinkingConfig(model: String): Map<String, Any>? {
            val lower = model.trim().lowercase().removePrefix("models/")
            val match = GEMINI_VERSION_REGEX.find(lower)
            val major = match?.groupValues?.get(1)?.toIntOrNull() ?: 2
            val minor = match?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            if (major >= 4) {
                if (NON_THINKING_TAGS.any { lower.contains(it) }) return null
                return mapOf("thinkingLevel" to "low")
            }
            if (!lower.contains("flash")) return null
            if (major < 3) return mapOf("thinkingBudget" to 0)
            if (major == 3 && minor >= 8) return mapOf("thinkingLevel" to "low")
            return mapOf("thinkingLevel" to "minimal")
        }

        /**
         * Adds THINKING_HEADROOM (+2048) to maxOutputTokens whenever thinking can run
         * (because Gemini counts thinking tokens against maxOutputTokens).
         */
        fun outputBudget(maxTokens: Int, thinkingConfig: Map<String, Any>?): Int {
            val base = maxTokens.coerceAtLeast(1)
            if (thinkingConfig != null &&
                (thinkingConfig["thinkingBudget"] == 0 || thinkingConfig["thinkingLevel"] == "minimal")
            ) {
                return base
            }
            return maxOf(base, minOf(base + THINKING_HEADROOM, MAX_OUTPUT_CAP))
        }

        private fun isThinkingConfigRejected(exc: ProviderException): Boolean {
            if (exc.httpStatus != 400) return false
            val msg = exc.message?.lowercase().orEmpty()
            return msg.contains("thinking")
        }
    }
}
