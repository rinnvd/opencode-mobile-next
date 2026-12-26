package io.github.eslamasabry.opencode_mobile.graph

import android.app.Application
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.binding
import io.github.eslamasabry.oc.core.common.AppDispatchers
import io.github.eslamasabry.oc.core.common.Outcome
import io.github.eslamasabry.oc.core.common.RuntimeProblem
import io.github.eslamasabry.oc.core.common.attempt
import io.github.eslamasabry.oc.core.common.ids.ProfileId
import io.github.eslamasabry.oc.core.data.kv.PrefType
import io.github.eslamasabry.oc.core.data.kv.PrefValue
import io.github.eslamasabry.oc.core.data.scope.KeyScope
import io.github.eslamasabry.oc.core.data.scope.KeyShape
import io.github.eslamasabry.oc.core.data.scope.ProfileScope
import io.github.eslamasabry.oc.core.domain.ServerOperationsGateway
import io.github.eslamasabry.oc.core.domain.facet
import io.github.eslamasabry.oc.core.model.CatalogProvider
import io.github.eslamasabry.oc.core.model.ServerOrigin
import io.github.eslamasabry.oc.core.net.HttpClientFactory
import io.github.eslamasabry.oc.core.net.NetClient
import io.github.eslamasabry.oc.core.net.TransportSpec
import io.github.eslamasabry.oc.core.security.AddressRules
import io.github.eslamasabry.oc.engine.delivery.port.PromptPreflight
import io.github.eslamasabry.oc.engine.delivery.port.PromptPreflightResult
import io.github.eslamasabry.oc.engine.integrations.catalog.*
import io.github.eslamasabry.oc.feature.chat.world.ManagedModelsReader
import io.github.eslamasabry.oc.feature.phone.presentation.PhoneServerSource
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readRemaining
import java.net.URI
import kotlinx.io.readByteArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Profile deletion removes the provider key copies, prior snapshots and managed lists with the profile. */
object ProviderModelSweep {
    fun register(scope: ProfileScope) {
        scope.registerSecret(PROVIDER_MODEL_KEYS_SECRET_PREFIX, ":engine:integrations-catalog")
        scope.registerSecret(PROVIDER_MODEL_PRIOR_SECRET_PREFIX, ":engine:integrations-catalog")
        scope.register(
            KeyShape(
                PROVIDER_MODEL_PREFS_PREFIX,
                KeyScope.Profile,
                PrefType.Str,
                ":engine:integrations-catalog",
                "app-managed provider model lists and first-prompt recheck state (never a key)",
            )
        )
    }
}

/**
 * The app's provider-model state: managed lists in preferences, API key copies and prior model snapshots in the
 * encrypted secret store. Keys are registered with the redactor whenever read; no value is ever logged.
 */
internal class AndroidProviderModelStateStore(
    private val stores: PreviewStores,
    private val redactor: io.github.eslamasabry.oc.core.security.Redactor,
) : ProviderModelStateStore {
    override suspend fun read(profile: ProfileId): ProviderModelState {
        val managed =
            try {
                (stores.prefs.get(providerModelPrefsKey(profile)) as? PrefValue.Str)?.value
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }.let(::parseManagedModels)
        val keys =
            when (val raw = stores.secrets.read(providerModelKeysSecret(profile))) {
                is Outcome.Failed -> emptyMap()
                is Outcome.Ok ->
                    parseKeyMap(raw.value).onEach { (_, key) -> redactor.registerSecret(key) }
            }
        val prior =
            when (val raw = stores.secrets.read(providerModelPriorSecret(profile))) {
                is Outcome.Failed -> emptyMap()
                is Outcome.Ok -> parsePriorModels(raw.value)
            }
        return ProviderModelState(managed, keys, prior)
    }

    override suspend fun writeManaged(
        profile: ProfileId,
        managed: Map<String, ManagedModels>,
    ): Outcome<Unit> {
        val lane = stores.lanes.forProfile(profile)
        return stores.prefs.commit(lane) {
            if (managed.isEmpty()) remove(providerModelPrefsKey(profile))
            else putString(providerModelPrefsKey(profile), encodeManagedModels(managed))
        }
    }

    override suspend fun saveKey(profile: ProfileId, providerId: String, key: String): Outcome<Unit> {
        redactor.registerSecret(key)
        val current =
            when (val raw = stores.secrets.read(providerModelKeysSecret(profile))) {
                is Outcome.Failed -> return raw
                is Outcome.Ok -> parseKeyMap(raw.value)
            }
        val next = current + (providerId to key)
        return stores.secrets.write(providerModelKeysSecret(profile), encodeKeyMap(next))
    }

    override suspend fun removeKey(profile: ProfileId, providerId: String): Outcome<Unit> {
        val current =
            when (val raw = stores.secrets.read(providerModelKeysSecret(profile))) {
                is Outcome.Failed -> return raw
                is Outcome.Ok -> parseKeyMap(raw.value)
            }
        if (providerId !in current) return Outcome.Ok(Unit)
        val next = current - providerId
        return if (next.isEmpty()) stores.secrets.delete(providerModelKeysSecret(profile))
        else stores.secrets.write(providerModelKeysSecret(profile), encodeKeyMap(next))
    }

    override suspend fun savePrior(profile: ProfileId, prior: Map<String, PriorModels>): Outcome<Unit> {
        if (prior.isEmpty()) return stores.secrets.delete(providerModelPriorSecret(profile))
        return stores.secrets.write(providerModelPriorSecret(profile), encodePriorModels(prior))
    }

    override suspend fun removePrior(profile: ProfileId, providerId: String): Outcome<Unit> {
        val current =
            when (val raw = stores.secrets.read(providerModelPriorSecret(profile))) {
                is Outcome.Failed -> return raw
                is Outcome.Ok -> parsePriorModels(raw.value)
            }
        if (providerId !in current) return Outcome.Ok(Unit)
        val next = current - providerId
        return if (next.isEmpty()) stores.secrets.delete(providerModelPriorSecret(profile))
        else stores.secrets.write(providerModelPriorSecret(profile), encodePriorModels(next))
    }
}

/**
 * `GET {baseUrl}/models` with the saved key in the Authorization header only. No redirects, one bounded body and a
 * small per-origin client cache (closed on eviction) so no engine leaks per call. Nothing here logs.
 */
internal class AndroidModelDiscoveryHttp(
    private val clients: HttpClientFactory,
) : ModelDiscoveryHttp {
    private val cached = LinkedHashMap<String, NetClient>()
    private val lock = Any()

    private fun client(uri: URI): NetClient? {
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host ?: return null
        if (scheme != "http" && scheme != "https") return null
        val port =
            if (uri.port > 0) uri.port
            else if (scheme == "https") 443 else 80
        val origin = ServerOrigin(scheme, host, port)
        val key = origin.toString()
        synchronized(lock) {
            cached[key]?.let { return it }
            val net =
                clients.create(
                    TransportSpec(
                        origin,
                        AddressRules.classify(host),
                        cleartextPermitted = scheme == "http",
                        connectTimeoutMs = 10_000,
                        readTimeoutMs = 20_000,
                    )
                )
            if (cached.size >= MAX_CLIENTS) {
                val oldest = cached.keys.firstOrNull()
                if (oldest != null) {
                    cached.remove(oldest)?.close()
                }
            }
            cached[key] = net
            return net
        }
    }

    override suspend fun models(baseUrl: String, key: String): ModelFetch {
        val url = modelsUrl(baseUrl)
        val uri =
            try {
                URI(url)
            } catch (_: Exception) {
                return ModelFetch.Refused(ModelFetchRefusal.BadAddress)
            }
        if (uri.rawUserInfo != null || uri.rawFragment != null) {
            return ModelFetch.Refused(ModelFetchRefusal.BadAddress)
        }
        val net = client(uri) ?: return ModelFetch.Refused(ModelFetchRefusal.BadAddress)
        return try {
            net.http
                .prepareGet(url) {
                    header("Authorization", "Bearer $key")
                    header("Accept", "application/json")
                    timeout {
                        connectTimeoutMillis = 10_000
                        socketTimeoutMillis = 20_000
                        requestTimeoutMillis = 20_000
                    }
                }
                .execute { response ->
                    modelFetchStatus(response.status.value)?.let {
                        return@execute ModelFetch.Refused(it)
                    }
                    val channel = response.bodyAsChannel()
                    val bytes = channel.readRemaining((MAX_DISCOVERY_BODY + 1).toLong()).readByteArray()
                    if (bytes.size > MAX_DISCOVERY_BODY) {
                        return@execute ModelFetch.Refused(ModelFetchRefusal.TooLarge)
                    }
                    val models = parseModelDiscovery(bytes.decodeToString())
                    if (models == null) ModelFetch.Refused(ModelFetchRefusal.BadReply)
                    else ModelFetch.Ok(models)
                }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ModelFetch.Refused(ModelFetchRefusal.Network)
        }
    }

    private companion object {
        const val MAX_CLIENTS = 8
    }
}

/**
 * One app-level owner of provider-model discovery: builds one coordinator per profile and exposes the ports used by
 * the settings session, Plans sign-in, chat picker and delivery preflight.
 */
@SingleIn(AppScope::class)
@Inject
class AppProviderModels(
    private val application: Application,
    private val stores: PreviewStores,
    private val registry: io.github.eslamasabry.oc.engine.connection.ConnectionRegistry,
    private val httpFactory: HttpClientFactory,
    private val phoneServer: Lazy<PhoneServerSource>,
    private val clock: kotlin.time.Clock,
    private val dispatchers: AppDispatchers,
    private val appScope: io.github.eslamasabry.oc.core.common.AppCoroutineScope,
    private val redactor: io.github.eslamasabry.oc.core.security.Redactor,
) {
    private val lock = Any()
    private val coordinators = HashMap<ProfileId, ProviderModelCoordinator>()
    private val http = AndroidModelDiscoveryHttp(httpFactory)
    private val store = AndroidProviderModelStateStore(stores, redactor)

    private fun runsHere(profile: ProfileId): Boolean =
        (stores.prefs.get("oc.builtinServerOwner") as? PrefValue.Str)?.value == profile.raw

    private fun chatProvider(profile: ProfileId): (suspend (String) -> CatalogProvider?) = { providerId ->
        val operations =
            registry.live.value[profile]?.session?.server?.facet<ServerOperationsGateway>()
        val catalog = operations?.catalog()?.let { if (it is Outcome.Ok) it.value else null }
        catalog?.providers?.firstOrNull { it.id == providerId }
    }

    fun coordinatorFor(profile: ProfileId): ProviderModelCoordinator =
        synchronized(lock) {
            coordinators.getOrPut(profile) {
                ProviderModelCoordinator(
                    profile = profile,
                    store = store,
                    http = http,
                    clock = clock,
                    isLocalProfile = {
                        registry.live.value[profile]?.profile?.managedOnPhone == true &&
                            runsHere(profile)
                    },
                    host = { PhoneCustomProviders(application, stores, dispatchers, phoneServer).modelsHost(profile) },
                    fetchProvider = chatProvider(profile),
                    catalogReady = { providerId, ids ->
                        val operations =
                            registry.live.value[profile]?.session?.server?.facet<ServerOperationsGateway>()
                        val catalog = operations?.catalog()?.let { if (it is Outcome.Ok) it.value else null }
                        catalog != null &&
                            catalog.providers.any { it.id == providerId } &&
                            ids.all { id -> catalog.models.any { it.providerId == providerId && it.id == id } }
                    },
                    catalogTries = 60,
                    pollDelayMs = 1_000L,
                )
            }
        }

    fun portFor(profile: ProfileId): ProviderModelsPort = coordinatorFor(profile)

    /** Plans sign-in path: remember the key copy and mark the first-prompt recheck; discovery is silent. */
    suspend fun onKeyConnected(profile: ProfileId, providerId: String, key: String) {
        try {
            coordinatorFor(profile).connect(providerId, key)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Unit
        }
    }

    fun onKeyConnectedLater(profile: ProfileId, providerId: String, key: String) {
        appScope.launch(dispatchers.io) { onKeyConnected(profile, providerId, key) }
    }

    suspend fun keyRemoved(profile: ProfileId, providerId: String): ProviderCleanup =
        coordinatorFor(profile).keyRemoved(providerId)

    suspend fun managed(profile: ProfileId): Map<String, List<String>> =
        coordinatorFor(profile).managedMap()

    suspend fun preflight(profile: ProfileId): ProviderPromptRefresh =
        coordinatorFor(profile).beforePrompt()

    /** Non-secret managed model ids straight from the profile's prefs: fresh after every coordinator write. */
    fun pickerOverride(profile: ProfileId): Map<String, List<String>> {
        val raw =
            try {
                (stores.prefs.get(providerModelPrefsKey(profile)) as? PrefValue.Str)?.value
            } catch (_: Exception) {
                null
            }
        return parseManagedModels(raw)
            .mapNotNull { (id, value) ->
                value.models.takeIf { it.isNotEmpty() }?.let { id to it }
            }
            .toMap()
    }
}

/** Chat picker's view of the app-managed lists; reads prefs on demand so a write is visible next load. */
@SingleIn(AppScope::class)
@Inject
@ContributesIntoSet(AppScope::class, binding = binding<ManagedModelsReader>())
class AndroidManagedModelsReader(private val app: AppProviderModels) : ManagedModelsReader {
    override fun managed(profile: ProfileId): Map<String, List<String>> = app.pickerOverride(profile)
}

/** Delivery's first-prompt gate: rechecks newly saved keys before a prompt leaves the phone. */
@SingleIn(AppScope::class)
@Inject
@ContributesIntoSet(AppScope::class, binding = binding<PromptPreflight>())
class ProviderModelsPreflight(private val app: AppProviderModels) : PromptPreflight {
    override suspend fun beforePrompt(profile: ProfileId): PromptPreflightResult =
        when (app.preflight(profile)) {
            ProviderPromptRefresh.Proceed -> PromptPreflightResult.Pass
            ProviderPromptRefresh.RetryAfterReconnect -> PromptPreflightResult.RetryAfterReconnect
        }
}
