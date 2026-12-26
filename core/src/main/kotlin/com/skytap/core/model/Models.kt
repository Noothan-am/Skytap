package com.skytap.core.model

import com.skytap.core.safety.Redactor
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Coordinate space used by a vision model when emitting screen coordinates.
 */
@Serializable
enum class CoordinateSpace {
    PIXELS,
    NORM1000
}

/**
 * Operating mode controlling what SkyTap is permitted to do on the phone.
 *
 * DRY_RUN is always the safe default: plans commands and animates the
 * floating companion without injecting any touch or accessibility action.
 */
@Serializable
enum class AgentMode(val label: String, val shortDescription: String) {
    DRY_RUN("Dry-run", "Plans and previews taps without touching the screen"),
    ASSIST("Assist", "Uses Accessibility actions first, asks before risky steps"),
    TOUCH("Touch", "Full gesture and touch control (opt-in in Settings)"),
    GUIDE("Guide", "Explains, circles, and points on screen — never taps or types")
}

/**
 * Visual state of the floating SkyTap companion overlay.
 */
enum class CompanionState {
    IDLE,
    LISTENING,
    THINKING,
    ACTING,
    CONFIRMING,
    GUIDING,
    PAUSED,
    ERROR,
    DONE
}

@Serializable
data class RectPx(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2

    fun contains(x: Int, y: Int): Boolean = x in left..right && y in top..bottom
}

/**
 * One interactive or labelled node from Android's Accessibility tree.
 * Password nodes always have their text stripped before leaving the service.
 */
@Serializable
data class UiElement(
    val id: Int,
    val role: String,
    val text: String = "",
    val contentDescription: String = "",
    val hint: String = "",
    val viewId: String = "",
    val bounds: RectPx,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val focused: Boolean = false,
    val isPassword: Boolean = false,
    val inDialog: Boolean = false,
    val packageName: String = "",
    val enabled: Boolean = true,
    val checked: Boolean = false
) {
    private fun isSensitiveCredentialField(): Boolean {
        if (isPassword) return true
        val looksLikeInput = editable ||
            role.equals("textfield", ignoreCase = true) ||
            role.contains("edit", ignoreCase = true) ||
            role.contains("input", ignoreCase = true) ||
            hint.isNotBlank()
        if (!looksLikeInput) return false
        return Redactor.hasPasswordHint(listOf(hint, contentDescription, viewId.substringAfterLast('/')))
    }

    /** Best human-readable label for prompts and safety checks. */
    fun bestName(): String {
        if (isSensitiveCredentialField()) {
            return listOf(hint, contentDescription, viewId.substringAfterLast('/'))
                .firstOrNull { it.isNotBlank() }
                ?.trim()
                ?: "password field"
        }
        return listOf(text, contentDescription, hint, viewId.substringAfterLast('/'))
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            ?: ""
    }

    /** Every non-empty string identifying this node (for safety floor matching). */
    fun allNames(): List<String> {
        val raw = if (isSensitiveCredentialField()) {
            listOf(contentDescription, hint, viewId.substringAfterLast('/'))
        } else {
            listOf(text, contentDescription, hint, viewId.substringAfterLast('/'))
        }
        return raw.map { it.trim() }.filter { it.isNotBlank() }
    }

    fun shortDescribe(): String {
        val name = bestName().take(60)
        return if (name.isNotBlank()) "$role \"$name\"" else role
    }
}

/**
 * Snapshot of the phone's current screen state.
 */
data class ScreenFrame(
    val width: Int,
    val height: Int,
    val jpegBase64: String? = null,
    val timestampMs: Long = System.currentTimeMillis(),
    val packageName: String = "",
    val appLabel: String = "",
    val elements: List<UiElement> = emptyList(),
    val passwordBounds: List<RectPx> = emptyList(),
    val isPasswordManagerForeground: Boolean = false,
    val simulated: Boolean = false,
    val imageWidth: Int = width,
    val imageHeight: Int = height
) {
    fun elementById(id: Int): UiElement? = elements.firstOrNull { it.id == id }

    /** All elements whose bounds contain (x, y), ordered smallest (most specific) first. */
    fun elementsAt(x: Int, y: Int): List<UiElement> {
        return elements
            .filter { it.bounds.contains(x, y) }
            .sortedBy { it.bounds.width.toLong() * it.bounds.height.toLong() }
    }

    fun elementAt(x: Int, y: Int): UiElement? {
        // Prefer smallest containing interactive element (most specific leaf node)
        return elementsAt(x, y).firstOrNull()
    }

    fun focusedElement(): UiElement? = elements.firstOrNull { it.focused }
}

/**
 * In-memory summary of a completed user request for cross-request conversational follow-ups.
 */
@Serializable
data class SessionHistoryEntry(
    val goal: String,
    val outcome: String,
    val mode: AgentMode,
    val timestampMs: Long
)

@Serializable
enum class ProviderVendor(
    val id: String,
    val displayName: String,
    val defaultModel: String,
    val defaultBaseUrl: String,
    val requiresKey: Boolean
) {
    DEMO(
        id = "demo",
        displayName = "Offline Demo (No Key)",
        defaultModel = "scripted",
        defaultBaseUrl = "",
        requiresKey = false
    ),
    GEMINI(
        id = "gemini",
        displayName = "Google Gemini",
        defaultModel = "gemini-2.5-flash",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        requiresKey = true
    ),
    OPENAI(
        id = "openai",
        displayName = "OpenAI",
        defaultModel = "gpt-4.1-mini",
        defaultBaseUrl = "https://api.openai.com/v1",
        requiresKey = true
    ),
    ANTHROPIC(
        id = "anthropic",
        displayName = "Anthropic Claude",
        defaultModel = "claude-sonnet-4-20250514",
        defaultBaseUrl = "https://api.anthropic.com/v1",
        requiresKey = true
    ),
    OPENROUTER(
        id = "openrouter",
        displayName = "OpenRouter",
        defaultModel = "google/gemini-2.5-flash",
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        requiresKey = true
    ),
    OLLAMA(
        id = "ollama",
        displayName = "Local / LAN Ollama",
        defaultModel = "qwen3.5:4b",
        defaultBaseUrl = "http://127.0.0.1:11434/v1",
        requiresKey = false
    ),
    OPENAI_COMPATIBLE(
        id = "openai-compatible",
        displayName = "OpenAI-Compatible Server",
        defaultModel = "local-vision",
        defaultBaseUrl = "http://127.0.0.1:8000/v1",
        requiresKey = false
    );

    companion object {
        fun fromId(id: String): ProviderVendor? =
            entries.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }
    }
}

@Serializable
data class ProviderSpec(
    val vendor: ProviderVendor,
    val model: String
) {
    override fun toString(): String = "${vendor.id}:$model"

    companion object {
        fun parse(raw: String): ProviderSpec {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                return ProviderSpec(ProviderVendor.DEMO, ProviderVendor.DEMO.defaultModel)
            }
            val sep = trimmed.indexOf(':')
            if (sep == 0) {
                throw IllegalArgumentException("Missing provider vendor in: $trimmed")
            }
            if (sep < 0) {
                val vendor = ProviderVendor.fromId(trimmed)
                    ?: throw IllegalArgumentException("Unknown provider vendor: $trimmed")
                return ProviderSpec(vendor, vendor.defaultModel)
            }
            val vendorStr = trimmed.substring(0, sep)
            val modelStr = trimmed.substring(sep + 1).trim()
            val vendor = ProviderVendor.fromId(vendorStr)
                ?: throw IllegalArgumentException("Unknown provider vendor: $vendorStr")
            val resolvedModel = modelStr.ifBlank { vendor.defaultModel }
            return ProviderSpec(vendor, resolvedModel)
        }
    }
}

@Serializable
data class SkyTapConfig(
    val providerVendor: ProviderVendor = ProviderVendor.DEMO,
    val model: String = ProviderVendor.DEMO.defaultModel,
    val mode: AgentMode = AgentMode.DRY_RUN,
    val confirmationsEnabled: Boolean = true,
    val touchModeAllowed: Boolean = false,
    val hidePasswordManagers: Boolean = true,
    val speakReplies: Boolean = false,
    val sttLanguage: String = "",
    val maxTurns: Int = 12,
    val privateAppPackage: String = "",
    val ollamaBaseUrl: String = ProviderVendor.OLLAMA.defaultBaseUrl,
    val customBaseUrl: String = ProviderVendor.OPENAI_COMPATIBLE.defaultBaseUrl,
    val onboardingComplete: Boolean = false,
    val privacyConsentAccepted: Boolean = false,
    val appNotes: Map<String, List<String>> = emptyMap(),
    val confirmTimeoutSec: Int = 10,
    val maxRunSeconds: Int = 120,
    val ttsSpeechRate: Float = 1.0f,
    val ttsVoiceName: String = "",
    val autoListenOnAsk: Boolean = false,
    val animationSpeed: String = "normal",
    val actionPace: String = "normal",
    val orbSize: String = "normal",
    val showGuideDrawings: Boolean = true,
    val themeMode: String = "system",
    val orbEdge: String = "left",
    val orbYFraction: Float = 0.28f,
    val confirmFinalStep: Boolean = false,
    val runUntilDone: Boolean = true
) {
    val providerSpec: ProviderSpec get() = ProviderSpec(providerVendor, model.ifBlank { providerVendor.defaultModel })

    fun baseUrlFor(vendor: ProviderVendor): String = when (vendor) {
        ProviderVendor.OLLAMA -> ollamaBaseUrl.trim().ifBlank { vendor.defaultBaseUrl }
        ProviderVendor.OPENAI_COMPATIBLE -> customBaseUrl.trim().ifBlank { vendor.defaultBaseUrl }
        else -> vendor.defaultBaseUrl
    }

    fun notesForPackage(pkg: String): List<String> {
        if (pkg.isBlank()) return emptyList()
        return appNotes[pkg].orEmpty().take(5)
    }

    fun toJson(): String = CONFIG_JSON.encodeToString(serializer(), this)

    companion object {
        private val CONFIG_JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            coerceInputValues = true
        }

        fun fromJson(raw: String): SkyTapConfig {
            if (raw.isBlank()) return SkyTapConfig()
            return try {
                CONFIG_JSON.decodeFromString(serializer(), raw)
            } catch (_: Exception) {
                SkyTapConfig()
            }
        }
    }
}

/**
 * Six-clock timing record per executed step (inspired by Freefall's local telemetry).
 */
@Serializable
data class ActionTiming(
    val observationMs: Long = 0,
    val networkMs: Long = 0,
    val inferenceMs: Long = 0,
    val gateMs: Long = 0,
    val dispatchMs: Long = 0,
    val totalMs: Long = 0
)

@Serializable
data class RunStepLog(
    val timestampMs: Long,
    val turn: Int,
    val source: String, // "instant" or provider spec
    val redactedCommand: String,
    val verdict: String,
    val executed: Boolean,
    val message: String,
    val timing: ActionTiming = ActionTiming()
)
