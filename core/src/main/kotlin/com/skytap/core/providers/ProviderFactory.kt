package com.skytap.core.providers

import com.skytap.core.model.ProviderVendor
import com.skytap.core.model.SkyTapConfig
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

fun interface ApiKeyLookup {
    fun getApiKey(vendor: ProviderVendor): String?
}

class ProviderFactory(
    private val keyLookup: ApiKeyLookup,
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    fun create(config: SkyTapConfig): PlannerProvider {
        val vendor = config.providerVendor
        val model = config.model.ifBlank { vendor.defaultModel }
        val baseUrl = config.baseUrlFor(vendor).trim()
        val key = keyLookup.getApiKey(vendor)?.trim()?.takeIf { it.isNotEmpty() }

        if (vendor.requiresKey && key == null) {
            throw ProviderException(
                "No API key saved for ${vendor.displayName}. Open Settings -> Model & Keys to add one, or switch to Offline Demo."
            )
        }

        return when (vendor) {
            ProviderVendor.DEMO -> DemoProvider()
            ProviderVendor.GEMINI -> GeminiStreamProvider(model, baseUrl, key!!, httpClient)
            ProviderVendor.ANTHROPIC -> AnthropicStreamProvider(model, baseUrl, key!!, httpClient)
            ProviderVendor.OPENAI,
            ProviderVendor.OPENROUTER,
            ProviderVendor.OLLAMA,
            ProviderVendor.OPENAI_COMPATIBLE -> OpenAiStreamProvider(vendor.id, model, baseUrl, key, httpClient)
        }
    }

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
