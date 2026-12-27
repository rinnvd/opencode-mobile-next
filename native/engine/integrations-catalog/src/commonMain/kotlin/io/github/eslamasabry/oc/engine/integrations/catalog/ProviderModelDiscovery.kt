package io.github.eslamasabry.oc.engine.integrations.catalog

import io.github.eslamasabry.oc.core.model.CatalogProvider
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Provider model discovery: asking an OpenAI-compatible provider's own `GET /models` for the models its key can
 * use, selecting them, and remembering which list the app manages for a provider.
 *
 * Keys and prior model snapshots never live here in plaintext preferences: this file only holds the non-secret
 * managed list and the pure rules. The Android store keeps keys and prior snapshots in the encrypted SecretStore.
 */

@Serializable
public data class DiscoveredModel(val id: String, val chat: Boolean)

/** The provider entry's `models` member before the app first replaced it (kept encrypted; may carry options). */
@Serializable
public data class PriorModels(
    val existed: Boolean,
    val hadModels: Boolean,
    val modelsJson: String? = null,
)

/** One provider's app-managed model list and first-prompt recheck state (never a secret). */
@Serializable
public data class ManagedModels(
    val models: List<String>,
    val pendingFirstPrompt: Boolean = false,
    val retriesLeft: Int = 1,
    val packageName: String? = null,
    val baseUrl: String? = null,
    val managedAtMs: Long = 0,
    /** Ids typed by hand in the picker; kept when the first-prompt recheck replaces discovered models. */
    val manualModels: List<String> = emptyList(),
)

public data class ProviderModelState(
    val managed: Map<String, ManagedModels> = emptyMap(),
    val keys: Map<String, String> = emptyMap(),
    val prior: Map<String, PriorModels> = emptyMap(),
)

@Serializable
private data class ManagedEnvelope(val providers: Map<String, ManagedModels> = emptyMap())

@Serializable
private data class PriorEnvelope(val providers: Map<String, PriorModels> = emptyMap())

private val modelJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

public fun encodeManagedModels(managed: Map<String, ManagedModels>): String =
    modelJson.encodeToString(ManagedEnvelope(managed))

public fun parseManagedModels(raw: String?): Map<String, ManagedModels> {
    if (raw.isNullOrBlank()) return emptyMap()
    return try {
        modelJson.decodeFromString<ManagedEnvelope>(raw).providers
    } catch (_: Exception) {
        emptyMap()
    }
}

public fun encodeKeyMap(keys: Map<String, String>): String =
    modelJson.encodeToString(keys)

public fun parseKeyMap(raw: String?): Map<String, String> {
    if (raw.isNullOrBlank()) return emptyMap()
    return try {
        modelJson.decodeFromString<Map<String, String>>(raw)
    } catch (_: Exception) {
        emptyMap()
    }
}

public fun encodePriorModels(prior: Map<String, PriorModels>): String =
    modelJson.encodeToString(PriorEnvelope(prior))

public fun parsePriorModels(raw: String?): Map<String, PriorModels> {
    if (raw.isNullOrBlank()) return emptyMap()
    return try {
        modelJson.decodeFromString<PriorEnvelope>(raw).providers
    } catch (_: Exception) {
        emptyMap()
    }
}

// ---- endpoint resolution

public enum class ModelProviderRefusal {
    UnsupportedProvider,
    AddressInvalid,
}

public data class ProviderEndpoint(val baseUrl: String?, val refusal: ModelProviderRefusal?)

private const val OPENAI_COMPATIBLE_PACKAGE = "aisdk:@ai-sdk/openai-compatible"
private const val OPENAI_PACKAGE = "aisdk:@ai-sdk/openai"
private const val OPENAI_DEFAULT_BASE = "https://api.openai.com/v1"

/**
 * The base URL this provider's models may be queried at, or the reason discovery stays off. Only
 * OpenAI-compatible packages with a safe explicit `http(s)` address qualify; the official OpenAI package qualifies
 * only at the official API origin (never a ChatGPT/Codex backend or an arbitrary proxy).
 */
public fun modelProviderEndpoint(provider: CatalogProvider): ProviderEndpoint {
    if (!CustomProviderDraft.ID.matches(provider.id)) {
        return ProviderEndpoint(null, ModelProviderRefusal.UnsupportedProvider)
    }
    return when (provider.packageName) {
        OPENAI_COMPATIBLE_PACKAGE, CUSTOM_PROVIDER_PACKAGE -> {
            val raw = provider.baseUrl?.trim().orEmpty()
            if (raw.isEmpty()) return ProviderEndpoint(null, ModelProviderRefusal.AddressInvalid)
            val checked = customProviderAddress(raw)
            if (checked.value == null) ProviderEndpoint(null, ModelProviderRefusal.AddressInvalid)
            else ProviderEndpoint(checked.value, null)
        }
        OPENAI_PACKAGE -> {
            val raw = provider.baseUrl?.trim()
            if (raw.isNullOrEmpty()) return ProviderEndpoint(OPENAI_DEFAULT_BASE, null)
            val checked = customProviderAddress(raw)
            val value = checked.value ?: return ProviderEndpoint(null, ModelProviderRefusal.AddressInvalid)
            val normal = value.trimEnd('/')
            if (normal == OPENAI_DEFAULT_BASE) ProviderEndpoint(normal, null)
            else ProviderEndpoint(null, ModelProviderRefusal.UnsupportedProvider)
        }
        else -> ProviderEndpoint(null, ModelProviderRefusal.UnsupportedProvider)
    }
}

/**
 * A custom provider this app declared with `models: {}` (or before discovery fills its list) may be absent from the
 * live `/provider` catalog. Its declaration already carries the fixed OpenAI-compatible package and the address, so
 * discovery can still identify it from the settings-file read step.
 */
public fun declaredCatalogProvider(entry: DeclaredProvider): CatalogProvider? {
    if (!entry.appShaped) return null
    val baseUrl = entry.baseUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return CatalogProvider(
        id = entry.id,
        name = entry.name?.takeIf { it.isNotBlank() } ?: entry.id,
        enabled = true,
        integrationId = null,
        packageName = CUSTOM_PROVIDER_PACKAGE,
        baseUrl = baseUrl,
    )
}

public fun modelsUrl(baseUrl: String): String = baseUrl.trimEnd('/') + "/models"

// ---- response parsing

public const val MAX_DISCOVERY_MODELS: Int = 256

/** Most model ids one provider's saved list can hold: the discovery cap plus room for hand-typed ids. */
public const val MAX_MANAGED_MODELS: Int = 1024
public const val MAX_DISCOVERY_BODY: Int = 2 * 1024 * 1024

/** Same rule as a custom-provider model id: printable, no spaces, no `#`, at most 128 characters. */
public fun validDiscoveredModelId(id: String): Boolean =
    id.isNotEmpty() &&
        id.length <= CustomProviderDraft.MAX_MODEL &&
        id.none { it <= ' ' || it == '#' || modelControl(it) }

private fun modelControl(c: Char): Boolean = c.code < 0x20 || c.code in 0x7f..0x9f

private val NON_CHAT_TOKENS =
    listOf(
        "embed",
        "embedding",
        "whisper",
        "tts",
        "dall-e",
        "stable-diffusion",
        "text-to-image",
        "speech",
        "transcribe",
        "moderation",
        "rerank",
        "realtime",
    )

private fun nonChatName(name: String): Boolean {
    val lower = name.lowercase()
    return NON_CHAT_TOKENS.any { lower.contains(it) } ||
        (lower.contains("image") && !lower.contains("vision")) ||
        (lower.contains("audio") && !lower.contains("chat"))
}

private fun explicitNonChat(obj: JsonObject): Boolean {
    val types =
        listOf("type", "model_type", "modelType", "subtype").mapNotNull {
            (obj[it] as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull
        }
    if (types.any { t ->
            val lower = t.lowercase()
            NON_CHAT_TOKENS.any { lower.contains(it) } ||
                lower == "image" ||
                lower == "audio" ||
                lower == "moderation" ||
                lower == "embedding" ||
                lower == "embeddings"
        }
    )
        return true
    val caps = obj["capabilities"] as? JsonObject
    if (caps != null) {
        val outputs =
            (caps["output_modalities"] ?: caps["outputModalities"] ?: caps["output"]) as? JsonArray
        if (outputs != null) {
            val names = outputs.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }
            if (names.isNotEmpty() && names.none { it.equals("text", ignoreCase = true) }) return true
        }
        val chat = (caps["chat"] as? JsonPrimitive)?.booleanOrNull
        if (chat == false) return true
    }
    return false
}

/**
 * Parses an OpenAI-compatible `/models` answer. Accepts `{data:[...]}`, `{models:[...]}` or a top-level array;
 * rows may be id strings or objects with `id`. Returns null when the body is not readable JSON of that shape.
 */
public fun parseModelDiscovery(body: String): List<DiscoveredModel>? {
    if (body.length > MAX_DISCOVERY_BODY) return null
    val root =
        try {
            Json.parseToJsonElement(body)
        } catch (_: Exception) {
            return null
        }
    val rows: JsonArray =
        when (root) {
            is JsonArray -> root
            is JsonObject -> (root["data"] as? JsonArray) ?: (root["models"] as? JsonArray) ?: return null
            else -> return null
        }
    val seen = LinkedHashMap<String, DiscoveredModel>()
    for (row in rows) {
        if (seen.size >= MAX_DISCOVERY_MODELS) break
        val (id, chat) =
            when (row) {
                is JsonPrimitive -> {
                    if (!row.isString) continue
                    val value = row.contentOrNull ?: continue
                    value to !nonChatName(value)
                }
                is JsonObject -> {
                    val value =
                        (row["id"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                            ?: (row["name"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                            ?: continue
                    value to (!explicitNonChat(row) && !nonChatName(value))
                }
                else -> continue
            }
        if (!validDiscoveredModelId(id) || id in seen) continue
        seen[id] = DiscoveredModel(id, chat)
    }
    return seen.values.toList()
}

/** Models checked by default on the sheet, and the first-prompt automatic list: chat/text candidates only. */
public fun defaultChatSelection(models: List<DiscoveredModel>): List<String> =
    models.filter { it.chat }.map { it.id }.take(MAX_DISCOVERY_MODELS)

// ---- HTTP port

public enum class ModelFetchRefusal {
    Unauthorized,
    Forbidden,
    NotFound,
    RateLimited,
    Server,
    BadReply,
    Network,
    TooLarge,
    Redirected,
    BadAddress,
}

public sealed interface ModelFetch {
    public data class Ok(val models: List<DiscoveredModel>) : ModelFetch

    public data class Refused(val reason: ModelFetchRefusal) : ModelFetch
}

public interface ModelDiscoveryHttp {
    /** `GET {baseUrl}/models` with the key; the key travels only in the Authorization header. */
    public suspend fun models(baseUrl: String, key: String): ModelFetch
}

/** The refusal for an HTTP status of `GET /models`, or null when the body may be read. Redirects are never followed. */
public fun modelFetchStatus(status: Int): ModelFetchRefusal? =
    when {
        status in 200..299 -> null
        status in 300..399 -> ModelFetchRefusal.Redirected
        status == 401 -> ModelFetchRefusal.Unauthorized
        status == 403 -> ModelFetchRefusal.Forbidden
        status == 404 -> ModelFetchRefusal.NotFound
        status == 429 -> ModelFetchRefusal.RateLimited
        status in 500..599 -> ModelFetchRefusal.Server
        else -> ModelFetchRefusal.BadReply
    }

/**
 * True for the failures worth one later retry at the first prompt (network, server, rate limit). Auth, bad reply,
 * size, redirect and address refusals are permanent and clear the pending flag at once.
 */
public fun ModelFetchRefusal.isTransient(): Boolean =
    this == ModelFetchRefusal.Network ||
        this == ModelFetchRefusal.Server ||
        this == ModelFetchRefusal.RateLimited
