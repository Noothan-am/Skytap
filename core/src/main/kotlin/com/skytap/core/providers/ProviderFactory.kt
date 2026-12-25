package com.skytap.core.providers

import com.skytap.core.model.ProviderVendor
import com.skytap.core.model.SkyTapConfig
import com.skytap.core.safety.Redactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit

fun interface ApiKeyLookup {
    fun getApiKey(vendor: ProviderVendor): String?
}

class ProviderFactory(
    private val keyLookup: ApiKeyLookup,
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    private val localHttpClient: OkHttpClient by lazy {
        if (httpClient.readTimeoutMillis == CLOUD_READ_TIMEOUT_MS) {
            httpClient.newBuilder()
                .readTimeout(LOCAL_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                .build()
        } else {
            httpClient
        }
    }

    fun create(config: SkyTapConfig): PlannerProvider {
        val vendor = config.providerVendor
        val model = config.model.ifBlank { vendor.defaultModel }
        val baseUrl = config.baseUrlFor(vendor).trim()
        val key = keyLookup.getApiKey(vendor)?.trim()?.takeIf { it.isNotEmpty() }

        if (vendor != ProviderVendor.DEMO) {
            validateBaseUrl(baseUrl)
        }

        if (vendor.requiresKey && key == null) {
            throw ProviderException(
                "No API key saved for ${vendor.displayName}. Open Settings -> Model & Keys to add one, or switch to Offline Demo."
            )
        }

        val clientForVendor = clientFor(vendor)
        return when (vendor) {
            ProviderVendor.DEMO -> DemoProvider()
            ProviderVendor.GEMINI -> GeminiStreamProvider(model, baseUrl, key!!, clientForVendor)
            ProviderVendor.ANTHROPIC -> AnthropicStreamProvider(model, baseUrl, key!!, clientForVendor)
            ProviderVendor.OPENAI,
            ProviderVendor.OPENROUTER,
            ProviderVendor.OLLAMA,
            ProviderVendor.OPENAI_COMPATIBLE -> OpenAiStreamProvider(vendor.id, model, baseUrl, key, clientForVendor)
        }
    }

    /**
     * Lightweight 1-tap live key and endpoint verification (`GET /models`).
     * Never sends screenshots or user text; scrubs all keys from any error.
     */
    suspend fun ping(config: SkyTapConfig, apiKey: String = ""): Result<String> {
        val vendor = config.providerVendor
        val model = config.model.ifBlank { vendor.defaultModel }
        if (vendor == ProviderVendor.DEMO) {
            return Result.success("Offline Demo ready (no network or API key required).")
        }

        val baseUrl = config.baseUrlFor(vendor).trim()
        try {
            validateBaseUrl(baseUrl)
        } catch (e: ProviderException) {
            return Result.failure(e)
        }

        val resolvedKey = apiKey.trim().ifEmpty { keyLookup.getApiKey(vendor)?.trim().orEmpty() }
        if (vendor.requiresKey && resolvedKey.isEmpty()) {
            return Result.failure(
                ProviderException(
                    "No API key saved for ${vendor.displayName}. Enter an API key or switch to Offline Demo."
                )
            )
        }

        val knownKeys = listOf(resolvedKey).filter { it.isNotEmpty() }
        return withContext(Dispatchers.IO) {
            var call: Call? = null
            try {
                val url = "${baseUrl.trimEnd('/')}/models"
                val reqBuilder = Request.Builder()
                    .url(url)
                    .get()
                    .header("Accept", "application/json")

                when (vendor) {
                    ProviderVendor.GEMINI -> reqBuilder.header("x-goog-api-key", resolvedKey)
                    ProviderVendor.ANTHROPIC -> {
                        reqBuilder.header("x-api-key", resolvedKey)
                        reqBuilder.header("anthropic-version", "2023-06-01")
                    }
                    ProviderVendor.OPENROUTER -> {
                        if (resolvedKey.isNotEmpty()) reqBuilder.header("Authorization", "Bearer $resolvedKey")
                        reqBuilder.header("HTTP-Referer", "https://github.com/skytap-mobile/skytap")
                        reqBuilder.header("X-Title", "SkyTap Mobile")
                    }
                    else -> {
                        if (resolvedKey.isNotEmpty()) reqBuilder.header("Authorization", "Bearer $resolvedKey")
                    }
                }

                val pingClient = clientFor(vendor).newBuilder()
                    .readTimeout(minOf(clientFor(vendor).readTimeoutMillis.toLong(), PING_TIMEOUT_MS), TimeUnit.MILLISECONDS)
                    .build()
                val activeCall = pingClient.newCall(reqBuilder.build())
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
                        val outcome = activeCall.execute().use { response ->
                            if (response.isSuccessful) {
                                Result.success("Connected to ${vendor.displayName} ($model).")
                            } else {
                                val rawBody = response.body?.string().orEmpty()
                                val scrubbedBody = Redactor.scrubError(rawBody, knownKeys).take(240)
                                val safeMsg = Redactor.scrubError("HTTP ${response.code} from ${vendor.id}: $scrubbedBody", knownKeys)
                                Result.failure(
                                    ProviderException(
                                        message = safeMsg,
                                        httpStatus = response.code,
                                        retryAfterSeconds = parseRetryAfterSeconds(response.header("Retry-After")),
                                        transient = isTransientHttpStatus(response.code)
                                    )
                                )
                            }
                        }
                        finishedNormally = true
                        outcome
                    } finally {
                        cancelWatcher.cancel()
                    }
                }
            } catch (ce: CancellationException) {
                call?.cancel()
                throw ce
            } catch (e: ProviderException) {
                Result.failure(e)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val rawMessage = e.message ?: e::class.simpleName.orEmpty()
                val safeMsg = Redactor.scrubError("${vendor.id} ping error: $rawMessage", knownKeys)
                val safeCause = if (Redactor.scrubError(rawMessage, knownKeys) == rawMessage) e else null
                Result.failure(
                    ProviderException(
                        message = safeMsg,
                        cause = safeCause,
                        transient = e is IOException
                    )
                )
            }
        }
    }

    internal fun clientFor(vendor: ProviderVendor): OkHttpClient = when (vendor) {
        ProviderVendor.OLLAMA,
        ProviderVendor.OPENAI_COMPATIBLE -> localHttpClient
        else -> httpClient
    }

    companion object {
        const val CLOUD_READ_TIMEOUT_SEC = 60L
        const val LOCAL_READ_TIMEOUT_SEC = 180L
        private const val CLOUD_READ_TIMEOUT_MS = 60_000
        private const val PING_TIMEOUT_MS = 15_000L
        private val EMBEDDED_CREDS_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://[^/\\s]*@")

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(CLOUD_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        fun localHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(LOCAL_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        fun validateBaseUrl(baseUrl: String) {
            val trimmed = baseUrl.trim()
            if (trimmed.isEmpty()) return
            val httpUrl = trimmed.toHttpUrlOrNull()
            val hasHttpUrlCreds = httpUrl != null && (httpUrl.username.isNotEmpty() || httpUrl.password.isNotEmpty())
            val hasUriCreds = try {
                !URI(trimmed).rawUserInfo.isNullOrEmpty()
            } catch (_: Exception) {
                false
            }
            if (hasHttpUrlCreds || hasUriCreds || EMBEDDED_CREDS_REGEX.containsMatchIn(trimmed)) {
                throw ProviderException(
                    "Base URL must not embed credentials (user:pass@host). Store API keys in Settings -> Model & Keys instead."
                )
            }
        }
    }
}
