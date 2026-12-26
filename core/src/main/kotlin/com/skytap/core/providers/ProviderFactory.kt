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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.ConnectException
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
        val baseUrl = normalizeBaseUrl(config.baseUrlFor(vendor), vendor)
        val key = keyLookup.getApiKey(vendor)?.trim()?.takeIf { it.isNotEmpty() }

        if (vendor != ProviderVendor.DEMO) {
            validateBaseUrl(baseUrl, vendor)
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

        val baseUrl = normalizeBaseUrl(config.baseUrlFor(vendor), vendor)
        try {
            validateBaseUrl(baseUrl, vendor)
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
                                val body = response.body?.string().orEmpty()
                                val installed = if (vendor == ProviderVendor.OLLAMA || vendor == ProviderVendor.OPENAI_COMPATIBLE) {
                                    parseModelIds(body)
                                } else {
                                    emptyList()
                                }
                                val detail = if (vendor == ProviderVendor.OLLAMA && installed.isNotEmpty()) {
                                    val found = installed.any { it.equals(model, ignoreCase = true) }
                                    if (found) {
                                        "Connected to Ollama — $model ready (${installed.size} models installed)."
                                    } else {
                                        "Connected to Ollama (${installed.size} models found), but '$model' is not pulled yet. Installed: ${installed.take(4).joinToString(", ")}"
                                    }
                                } else {
                                    "Connected to ${vendor.displayName} ($model)."
                                }
                                Result.success(detail)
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
                val hint = if (vendor == ProviderVendor.OLLAMA) ollamaConnectHint(baseUrl, e) else ""
                val combined = "${vendor.id} ping error: $rawMessage$hint"
                val safeMsg = Redactor.scrubError(combined, knownKeys)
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

    /**
     * Lists installed model IDs from an Ollama or OpenAI-compatible `/models` endpoint.
     */
    suspend fun listModels(config: SkyTapConfig, apiKey: String = ""): Result<List<String>> {
        val vendor = config.providerVendor
        if (vendor == ProviderVendor.DEMO) return Result.success(listOf(vendor.defaultModel))

        val baseUrl = normalizeBaseUrl(config.baseUrlFor(vendor), vendor)
        try {
            validateBaseUrl(baseUrl, vendor)
        } catch (e: ProviderException) {
            return Result.failure(e)
        }

        val resolvedKey = apiKey.trim().ifEmpty { keyLookup.getApiKey(vendor)?.trim().orEmpty() }
        val knownKeys = listOf(resolvedKey).filter { it.isNotEmpty() }
        return withContext(Dispatchers.IO) {
            var call: Call? = null
            try {
                val url = "${baseUrl.trimEnd('/')}/models"
                val reqBuilder = Request.Builder()
                    .url(url)
                    .get()
                    .header("Accept", "application/json")
                if (resolvedKey.isNotEmpty()) {
                    reqBuilder.header("Authorization", "Bearer $resolvedKey")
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
                            if (!finishedNormally) activeCall.cancel()
                        }
                    }
                    try {
                        currentCoroutineContext().ensureActive()
                        val outcome = activeCall.execute().use { response ->
                            if (response.isSuccessful) {
                                Result.success(parseModelIds(response.body?.string().orEmpty()))
                            } else {
                                Result.failure(ProviderException("HTTP ${response.code} listing models from ${vendor.id}"))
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
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val rawMessage = e.message ?: e::class.simpleName.orEmpty()
                val safeMsg = Redactor.scrubError("${vendor.id} models error: $rawMessage", knownKeys)
                Result.failure(ProviderException(safeMsg))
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
        private val HOST_PORT_NO_SCHEME = Regex("^[a-zA-Z0-9._-]+:\\d+(/.*)?$")
        private val MODELS_JSON = Json { ignoreUnknownKeys = true }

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

        /**
         * Normalizes user-entered Ollama / local server base URLs:
         * - Prepends `http://` if the user typed `host:port` (e.g. `192.168.1.5:11434`)
         * - Appends `/v1` for Ollama when the URL has no path (e.g. `http://192.168.1.5:11434` -> `.../v1`)
         */
        fun normalizeBaseUrl(raw: String, vendor: ProviderVendor): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return vendor.defaultBaseUrl
            if (vendor != ProviderVendor.OLLAMA && vendor != ProviderVendor.OPENAI_COMPATIBLE) {
                return trimmed
            }
            val withScheme = if (!trimmed.contains("://") && HOST_PORT_NO_SCHEME.matches(trimmed)) {
                "http://$trimmed"
            } else {
                trimmed
            }
            if (vendor == ProviderVendor.OLLAMA) {
                val parsed = withScheme.toHttpUrlOrNull()
                if (parsed != null && (parsed.encodedPath.isEmpty() || parsed.encodedPath == "/")) {
                    return "${withScheme.trimEnd('/')}/v1"
                }
            }
            return withScheme
        }

        fun validateBaseUrl(baseUrl: String, vendor: ProviderVendor? = null) {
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
            if (httpUrl != null && httpUrl.scheme.equals("http", ignoreCase = true)) {
                val host = httpUrl.host.lowercase()
                val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "10.0.2.2"
                val isPrivateLan = isLoopback || isPrivateLanHost(host)
                val localVendor = vendor == null || vendor == ProviderVendor.OLLAMA || vendor == ProviderVendor.OPENAI_COMPATIBLE
                if (!isLoopback && (!localVendor || !isPrivateLan)) {
                    throw ProviderException(
                        "Plain HTTP is only allowed for local/LAN servers (127.0.0.1, 192.168.x.x, 10.x.x.x, *.local). Use HTTPS for public hosts."
                    )
                }
            }
        }

        internal fun isPrivateLanHost(host: String): Boolean {
            if (host.endsWith(".local") || host.endsWith(".lan")) return true
            val parts = host.split('.')
            if (parts.size != 4) return false
            val a = parts[0].toIntOrNull() ?: return false
            val b = parts[1].toIntOrNull() ?: return false
            val c = parts[2].toIntOrNull() ?: return false
            val d = parts[3].toIntOrNull() ?: return false
            if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
            return a == 10 ||
                (a == 192 && b == 168) ||
                (a == 172 && b in 16..31) ||
                (a == 100 && b in 64..127) // Tailscale / CGNAT
        }

        internal fun ollamaConnectHint(baseUrl: String, error: Throwable): String {
            val isConnect = error is ConnectException ||
                error.message?.contains("failed to connect", ignoreCase = true) == true ||
                error.message?.contains("ECONNREFUSED", ignoreCase = true) == true
            if (!isConnect) return ""
            val host = baseUrl.toHttpUrlOrNull()?.host?.lowercase().orEmpty()
            return if (host == "127.0.0.1" || host == "localhost") {
                " — Nothing is listening on phone port 11434. Start Ollama in Termux on this phone, run 'adb reverse tcp:11434 tcp:11434' over USB, or set Base URL to your PC's Wi-Fi IP (e.g. http://192.168.x.x:11434/v1 with OLLAMA_HOST=0.0.0.0)."
            } else {
                " — Make sure Ollama is running on that host with OLLAMA_HOST=0.0.0.0 and both devices are on the same Wi-Fi."
            }
        }

        internal fun parseModelIds(body: String): List<String> {
            if (body.isBlank()) return emptyList()
            return try {
                val root = MODELS_JSON.parseToJsonElement(body) as? JsonObject ?: return emptyList()
                val data = root["data"] as? JsonArray ?: root["models"] as? JsonArray ?: return emptyList()
                data.mapNotNull { elem ->
                    val obj = elem as? JsonObject ?: return@mapNotNull null
                    obj["id"]?.jsonPrimitive?.contentOrNull
                        ?: obj["name"]?.jsonPrimitive?.contentOrNull
                }.distinct()
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
