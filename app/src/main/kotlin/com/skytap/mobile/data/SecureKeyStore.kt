package com.skytap.mobile.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.skytap.core.agent.RunLogSink
import com.skytap.core.model.ProviderVendor
import com.skytap.core.model.RunStepLog
import com.skytap.core.model.SkyTapConfig
import com.skytap.core.providers.ApiKeyLookup
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts BYOK API keys using a hardware-backed AES-256-GCM key inside AndroidKeyStore.
 * Plaintext keys never touch disk or logs.
 */
class SecureKeyStore(context: Context) : ApiKeyLookup {
    private val prefs = context.getSharedPreferences("skytap_vault", Context.MODE_PRIVATE)

    override fun getApiKey(vendor: ProviderVendor): String? {
        if (!vendor.requiresKey && vendor != ProviderVendor.OLLAMA && vendor != ProviderVendor.OPENAI_COMPATIBLE) {
            return null
        }
        val encoded = prefs.getString("key_${vendor.id}", null) ?: return null
        return try {
            decrypt(encoded)
        } catch (_: Exception) {
            null
        }
    }

    fun saveApiKey(vendor: ProviderVendor, rawKey: String): Result<Unit> {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove("key_${vendor.id}").apply()
            return Result.success(Unit)
        }
        return runCatching {
            val cipherText = encrypt(trimmed)
            prefs.edit().putString("key_${vendor.id}", cipherText).apply()
        }
    }

    fun clearApiKey(vendor: ProviderVendor) {
        prefs.edit().remove("key_${vendor.id}").apply()
    }

    /**
     * Fast presence check without triggering AndroidKeyStore AES-GCM decryption.
     */
    fun hasApiKey(vendor: ProviderVendor): Boolean =
        prefs.contains("key_${vendor.id}") && !prefs.getString("key_${vendor.id}", null).isNullOrBlank()

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + encrypted.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(encrypted, 0, combined, 1 + iv.size, encrypted.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        val ivLen = combined[0].toInt() and 0xFF
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val body = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(body), Charsets.UTF_8)
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "skytap_api_vault_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

class ConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("skytap_config", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun load(): SkyTapConfig {
        val raw = prefs.getString("config_json", null) ?: return SkyTapConfig()
        return try {
            json.decodeFromString<SkyTapConfig>(raw)
        } catch (_: Exception) {
            SkyTapConfig()
        }
    }

    fun save(config: SkyTapConfig) {
        prefs.edit().putString("config_json", json.encodeToString(config)).apply()
    }
}

/**
 * Local-only redacted JSONL run history stored under app private files/runs/.
 * Zero remote telemetry; typed text is already redacted before reaching this sink.
 */
class LocalRunHistoryStore internal constructor(
    private val runsDir: File,
    private val maxFileBytes: Long = 512_000L,
    private val keepTailLines: Int = 300
) : RunLogSink {

    constructor(context: Context) : this(File(context.filesDir, "runs"))

    private val logFile = File(runsDir, "skytap-runs.jsonl")
    private val json = Json { ignoreUnknownKeys = true }

    init {
        runCatching { runsDir.mkdirs() }
    }

    @Synchronized
    override fun append(step: RunStepLog) {
        try {
            runsDir.mkdirs()
            logFile.appendText(json.encodeToString(step) + "\n")
            // Keep file bounded so storage stays tiny; rewrite atomically via temp file + rename
            if (logFile.length() > maxFileBytes) {
                val tail = logFile.readLines().takeLast(keepTailLines)
                val tmpFile = File(runsDir, "${logFile.name}.tmp")
                try {
                    tmpFile.writeText(tail.joinToString("\n", postfix = "\n"))
                    try {
                        Files.move(
                            tmpFile.toPath(),
                            logFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE
                        )
                    } catch (_: AtomicMoveNotSupportedException) {
                        Files.move(
                            tmpFile.toPath(),
                            logFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING
                        )
                    }
                } catch (e: Exception) {
                    runCatching { tmpFile.delete() }
                    throw e
                }
            }
        } catch (_: Exception) {
            // Non-fatal local history failure
        }
    }

    @Synchronized
    fun recent(limit: Int = 80): List<RunStepLog> = runCatching {
        if (!logFile.exists() || !logFile.isFile) return emptyList()
        logFile.readLines()
            .takeLast(limit.coerceAtLeast(0))
            .mapNotNull { line ->
                runCatching { json.decodeFromString<RunStepLog>(line) }.getOrNull()
            }
            .reversed()
    }.getOrElse { emptyList() }

    @Synchronized
    fun clear() {
        runCatching {
            if (logFile.exists()) logFile.delete()
        }
    }
}

