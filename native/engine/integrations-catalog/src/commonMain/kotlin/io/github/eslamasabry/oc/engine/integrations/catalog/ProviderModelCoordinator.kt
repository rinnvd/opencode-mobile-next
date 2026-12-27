package io.github.eslamasabry.oc.engine.integrations.catalog

import io.github.eslamasabry.oc.core.common.Outcome
import io.github.eslamasabry.oc.core.common.label
import io.github.eslamasabry.oc.core.common.ids.ProfileId
import io.github.eslamasabry.oc.core.model.CatalogProvider
import kotlin.time.Clock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What the discovery sheet shows after querying a provider's `/models` with the saved key. */
public sealed interface ProviderDiscovery {
    public data class Candidates(
        val models: List<DiscoveredModel>,
        val selected: List<String>,
        /** Model ids typed by hand and not returned by discovery, kept selected across a recheck. */
        val manual: List<String> = emptyList(),
    ) : ProviderDiscovery

    /** The provider is not an OpenAI-compatible HTTP endpoint this app can query (or its address is invalid). */
    public data class Unsupported(val reason: ModelProviderRefusal) : ProviderDiscovery

    /** The query or the saved key copy failed; nothing is written. */
    public data class Failed(
        val refusal: ModelFetchRefusal?,
        val missingKey: Boolean = false,
    ) : ProviderDiscovery
}

public enum class ProviderModelRefusal {
    Unavailable,
    NotLocal,
    UnsupportedProvider,
    AddressInvalid,
    InvalidSelection,
    NotSetUp,
    Unreadable,
    Unsafe,
    Busy,
    Changed,
    HandManaged,
    Failed,
    NoEntry,
}

/** Applied immediately after choosing models in the sheet. */
public sealed interface ProviderModelSave {
    public data object Saved : ProviderModelSave

    public data object SavedNotLoaded : ProviderModelSave

    public data class RestartFailed(val detail: String?) : ProviderModelSave

    public data class Refused(val reason: ProviderModelRefusal) : ProviderModelSave

    public data object EmptySelection : ProviderModelSave
}

/** Removing a key or provider restores the prior settings entry when it can. */
public sealed interface ProviderCleanup {
    public data object Restored : ProviderCleanup

    public data object NothingToRestore : ProviderCleanup

    public data class NotRestored(val reason: ProviderModelRefusal) : ProviderCleanup
}

/** What the delivery preflight asks for before the first prompt reaches the server. */
public enum class ProviderPromptRefresh {
    Proceed,
    RetryAfterReconnect,
}

public enum class ProviderModelNoticeKind {
    CheckingModels,
    CouldNotCheckModels,
    ServerDidNotRestart,
    ModelsNotUpdated,
}

public data class ProviderModelNotice(val providerId: String, val kind: ProviderModelNoticeKind)

/** The settings-flow view of one profile's provider-model discovery. */
public interface ProviderModelsPort {
    /**
     * Remembers a key copy and asks the provider's `/models` API for candidates. [fallback] is the declared settings
     * entry when the live catalog does not list the provider (for example a freshly added custom provider with no
     * models yet).
     */
    public suspend fun connect(
        providerId: String,
        key: String,
        fallback: CatalogProvider? = null,
    ): ProviderDiscovery

    /**
     * Asks the provider's `/models` API again. [fallback] is the declared settings entry when the live catalog does
     * not list the provider.
     */
    public suspend fun refresh(providerId: String, fallback: CatalogProvider? = null): ProviderDiscovery

    public suspend fun saveSelection(providerId: String, ids: List<String>): ProviderModelSave

    /** Saves [ids] and remembers which of them were typed by hand (not returned by `/models`). */
    public suspend fun saveSelection(
        providerId: String,
        ids: List<String>,
        manualIds: List<String>,
    ): ProviderModelSave = saveSelection(providerId, ids)

    public suspend fun keyRemoved(providerId: String): ProviderCleanup

    public suspend fun providerRemoved(providerId: String): ProviderCleanup

    public suspend fun providerEdited(providerId: String)

    public suspend fun keys(): Set<String>

    public suspend fun managed(providerId: String): List<String>?
}

/**
 * One profile's provider-model discovery and lifecycle: queries the provider API, writes only the chosen
 * `providers.<id>.models` member through [ProviderModelsHost], restarts and waits for the catalog, and rechecks the
 * provider once before the first prompt after a key save or selection. All mutating paths run on one lane; keys,
 * response bodies and prior options never enter results or logs.
 */
public class ProviderModelCoordinator(
    private val profile: ProfileId,
    private val store: ProviderModelStateStore,
    private val http: ModelDiscoveryHttp,
    private val clock: Clock,
    private val isLocalProfile: suspend () -> Boolean,
    private val host: suspend () -> ProviderModelsHost?,
    private val fetchProvider: suspend (String) -> CatalogProvider?,
    private val catalogReady: suspend (String, List<String>) -> Boolean,
    private val catalogTries: Int = 20,
    private val pollDelayMs: Long = 500L,
) : ProviderModelsPort {
    private val lane = Mutex()
    private val mutableNotice = MutableStateFlow<ProviderModelNotice?>(null)
    public val notice: StateFlow<ProviderModelNotice?> = mutableNotice.asStateFlow()

    private fun nowMs(): Long = clock.now().toEpochMilliseconds()

    /** The provider's address recorded with its managed list, usable even if `/provider` omits it. */
    private fun storedProvider(providerId: String, entry: ManagedModels?): CatalogProvider? {
        val baseUrl = entry?.baseUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return CatalogProvider(
            providerId,
            providerId,
            enabled = true,
            integrationId = null,
            packageName = entry.packageName ?: CUSTOM_PROVIDER_PACKAGE,
            baseUrl = baseUrl,
        )
    }

    private fun refuse(write: ProviderModelsWrite): ProviderModelRefusal =
        when (write) {
            ProviderModelsWrite.Saved -> ProviderModelRefusal.Failed
            ProviderModelsWrite.NotSetUp -> ProviderModelRefusal.NotSetUp
            ProviderModelsWrite.Unreadable -> ProviderModelRefusal.Unreadable
            ProviderModelsWrite.Unsafe -> ProviderModelRefusal.Unsafe
            ProviderModelsWrite.Busy -> ProviderModelRefusal.Busy
            ProviderModelsWrite.Changed -> ProviderModelRefusal.Changed
            ProviderModelsWrite.HandManaged -> ProviderModelRefusal.HandManaged
            ProviderModelsWrite.Failed -> ProviderModelRefusal.Failed
            ProviderModelsWrite.NoEntry -> ProviderModelRefusal.NoEntry
        }

    private fun endpointRefusal(reason: ModelProviderRefusal): ProviderModelRefusal =
        when (reason) {
            ModelProviderRefusal.UnsupportedProvider -> ProviderModelRefusal.UnsupportedProvider
            ModelProviderRefusal.AddressInvalid -> ProviderModelRefusal.AddressInvalid
        }

    override suspend fun connect(
        providerId: String,
        key: String,
        fallback: CatalogProvider?,
    ): ProviderDiscovery = lane.withLock {
        // A remote server's settings file is never written from this phone, so no key copy or pending write is kept.
        if (!isLocalProfile()) {
            return@withLock ProviderDiscovery.Unsupported(ModelProviderRefusal.UnsupportedProvider)
        }
        if (store.saveKey(profile, providerId, key) !is Outcome.Ok) {
            return@withLock ProviderDiscovery.Failed(null)
        }
        val state = store.read(profile)
        val provider = fetchProvider(providerId) ?: fallback
            ?: return@withLock finishUnsupported(providerId, state, ModelProviderRefusal.UnsupportedProvider)
        val endpoint = modelProviderEndpoint(provider)
        val refusal = endpoint.refusal
        if (refusal != null) return@withLock finishUnsupported(providerId, state, refusal)
        val baseUrl = requireNotNull(endpoint.baseUrl)
        val existing = state.managed[providerId]
        val entry =
            ManagedModels(
                models = existing?.models.orEmpty(),
                pendingFirstPrompt = true,
                retriesLeft = 1,
                packageName = provider.packageName,
                baseUrl = baseUrl,
                managedAtMs = existing?.managedAtMs ?: nowMs(),
                manualModels = existing?.manualModels.orEmpty(),
            )
        if (store.writeManaged(profile, state.managed + (providerId to entry)) !is Outcome.Ok) {
            return@withLock ProviderDiscovery.Failed(null)
        }
        mutableNotice.value = ProviderModelNotice(providerId, ProviderModelNoticeKind.CheckingModels)
        when (val fetched = http.models(baseUrl, key)) {
            is ModelFetch.Ok -> {
                mutableNotice.value = null
                candidatesFor(fetched.models, existing?.manualModels.orEmpty())
            }
            is ModelFetch.Refused -> {
                mutableNotice.value =
                    ProviderModelNotice(providerId, ProviderModelNoticeKind.CouldNotCheckModels)
                ProviderDiscovery.Failed(fetched.reason)
            }
        }
    }

    /** Discovery candidates plus saved hand-typed ids that the API does not return. */
    private fun candidatesFor(
        models: List<DiscoveredModel>,
        manual: List<String>,
    ): ProviderDiscovery.Candidates {
        val validManual = manual.filter { validDiscoveredModelId(it) }.distinct()
        val fetchedIds = models.map { it.id }.toSet()
        val extra =
            validManual
                .filter { it !in fetchedIds }
                .map { DiscoveredModel(it, chat = true) }
        val all = (extra + models).take(MAX_MANAGED_MODELS)
        val known = all.map { it.id }.toSet()
        // Keep an id marked manual even after discovery starts returning it, so a saved entry
        // survives the first-prompt recheck as chat-capable.
        val keptManual = validManual.filter { it in known }
        val selected =
            (keptManual + defaultChatSelection(models))
                .filter { it in known }
                .distinct()
                .take(MAX_MANAGED_MODELS)
        return ProviderDiscovery.Candidates(all, selected, keptManual)
    }

    private suspend fun finishUnsupported(
        providerId: String,
        state: ProviderModelState,
        reason: ModelProviderRefusal,
    ): ProviderDiscovery {
        // A provider that no longer qualifies must not keep a pending first-prompt write.
        val existing = state.managed[providerId]
        if (existing?.pendingFirstPrompt == true) {
            store.writeManaged(
                profile,
                state.managed + (providerId to existing.copy(pendingFirstPrompt = false)),
            )
        }
        return ProviderDiscovery.Unsupported(reason)
    }

    override suspend fun refresh(
        providerId: String,
        fallback: CatalogProvider?,
    ): ProviderDiscovery = lane.withLock {
        val state = store.read(profile)
        val key = state.keys[providerId]
            ?: return@withLock ProviderDiscovery.Failed(null, missingKey = true)
        val provider =
            fetchProvider(providerId)
                ?: fallback
                ?: storedProvider(providerId, state.managed[providerId])
                ?: return@withLock ProviderDiscovery.Unsupported(ModelProviderRefusal.UnsupportedProvider)
        val endpoint = modelProviderEndpoint(provider)
        endpoint.refusal?.let { return@withLock ProviderDiscovery.Unsupported(it) }
        val managed = state.managed[providerId]?.manualModels.orEmpty()
        when (val fetched = http.models(requireNotNull(endpoint.baseUrl), key)) {
            is ModelFetch.Ok -> candidatesFor(fetched.models, managed)
            is ModelFetch.Refused -> ProviderDiscovery.Failed(fetched.reason)
        }
    }

    override suspend fun saveSelection(
        providerId: String,
        ids: List<String>,
    ): ProviderModelSave = saveSelection(providerId, ids, emptyList())

    override suspend fun saveSelection(
        providerId: String,
        ids: List<String>,
        manualIds: List<String>,
    ): ProviderModelSave = lane.withLock {
        val wanted = ids.distinct()
        if (wanted.isEmpty()) return@withLock ProviderModelSave.EmptySelection
        if (wanted.size > MAX_MANAGED_MODELS || wanted.any { !validDiscoveredModelId(it) }) {
            return@withLock ProviderModelSave.Refused(ProviderModelRefusal.InvalidSelection)
        }
        if (!isLocalProfile()) return@withLock ProviderModelSave.Refused(ProviderModelRefusal.NotLocal)
        val host = host() ?: return@withLock ProviderModelSave.Refused(ProviderModelRefusal.Unavailable)
        val state = store.read(profile)
        val provider = fetchProvider(providerId)
        val stored = state.managed[providerId]
        val packageName = provider?.packageName ?: stored?.packageName
        val baseUrl =
            provider?.let { modelProviderEndpoint(it).baseUrl }
                ?: stored?.baseUrl
        if (provider != null && modelProviderEndpoint(provider).refusal != null) {
            return@withLock ProviderModelSave.Refused(
                endpointRefusal(modelProviderEndpoint(provider).refusal!!)
            )
        }
        val freshPrior = if (providerId in state.prior) null else run {
            val read = readPrior(host, providerId)
            if (read is PriorRead.Refused) return@withLock ProviderModelSave.Refused(read.reason)
            (read as PriorRead.Ok).value
        }
        val write = writeSet(host, providerId, wanted)
        if (write != ProviderModelsWrite.Saved) {
            return@withLock ProviderModelSave.Refused(refuse(write))
        }
        if (freshPrior != null) {
            val updatedPrior = store.read(profile).prior + (providerId to freshPrior)
            if (store.savePrior(profile, updatedPrior) !is Outcome.Ok) {
                return@withLock ProviderModelSave.Refused(ProviderModelRefusal.Unavailable)
            }
        }
        val entry =
            ManagedModels(
                models = wanted,
                pendingFirstPrompt = true,
                retriesLeft = 1,
                packageName = packageName,
                baseUrl = baseUrl,
                managedAtMs = nowMs(),
                manualModels = manualIds.map { it.trim() }.filter { it in wanted }.distinct(),
            )
        val managed = store.read(profile).managed + (providerId to entry)
        if (store.writeManaged(profile, managed) !is Outcome.Ok) {
            return@withLock ProviderModelSave.Refused(ProviderModelRefusal.Unavailable)
        }
        when (val restarted = host.restart()) {
            is Outcome.Failed -> ProviderModelSave.RestartFailed(restarted.failure.label())
            is Outcome.Ok -> {
                val ready = waitReady(providerId, wanted)
                if (ready) ProviderModelSave.Saved else ProviderModelSave.SavedNotLoaded
            }
        }
    }

    private sealed interface PriorRead {
        data class Ok(val value: PriorModels) : PriorRead

        data class Refused(val reason: ProviderModelRefusal) : PriorRead
    }

    private suspend fun readPrior(host: ProviderModelsHost, providerId: String): PriorRead {
        val result = host.readModels(providerId)
        if (result is Outcome.Failed) return PriorRead.Refused(ProviderModelRefusal.Unavailable)
        val (code, output) = (result as Outcome.Ok).value
        if (code != ProviderModelsWrite.Saved.code) {
            return PriorRead.Refused(refuse(ProviderModelsWrite.ofExitCode(code)))
        }
        val parsed = parsePriorModelsRead(output.trim())
            ?: return PriorRead.Refused(ProviderModelRefusal.Failed)
        if (parsed.hasModels && parsed.modelsJson == null) {
            return PriorRead.Refused(ProviderModelRefusal.Unreadable)
        }
        return PriorRead.Ok(PriorModels(parsed.exists, parsed.hasModels, parsed.modelsJson))
    }

    private suspend fun writeSet(
        host: ProviderModelsHost,
        providerId: String,
        ids: List<String>,
    ): ProviderModelsWrite {
        val result = host.setModels(ProviderModelsScript.setInput(providerId, ids))
        if (result is Outcome.Failed) return ProviderModelsWrite.Failed
        return ProviderModelsWrite.ofExitCode((result as Outcome.Ok).value)
    }

    private suspend fun waitReady(providerId: String, ids: List<String>): Boolean {
        if (catalogTries <= 0) return false
        repeat(catalogTries) { attempt ->
            if (catalogReady(providerId, ids)) return true
            if (attempt + 1 < catalogTries && pollDelayMs > 0) delay(pollDelayMs)
        }
        return false
    }

    override suspend fun keyRemoved(providerId: String): ProviderCleanup = lane.withLock {
        store.removeKey(profile, providerId)
        clearKeyed(providerId, removeKeyCopy = false)
    }

    override suspend fun providerRemoved(providerId: String): ProviderCleanup = lane.withLock {
        store.removeKey(profile, providerId)
        clearKeyed(providerId, removeKeyCopy = false)
    }

    private suspend fun clearKeyed(
        providerId: String,
        removeKeyCopy: Boolean,
    ): ProviderCleanup {
        if (removeKeyCopy) store.removeKey(profile, providerId)
        val state = store.read(profile)
        val managed = state.managed[providerId]
        val prior = state.prior[providerId]
        if (managed == null && prior == null) return ProviderCleanup.NothingToRestore
        val restore =
            if (prior != null) {
                val modelHost = if (isLocalProfile()) host() else null
                if (modelHost == null) ProviderCleanup.NotRestored(ProviderModelRefusal.Unavailable)
                else {
                    val input =
                        ProviderModelsScript.restoreInput(
                            providerId,
                            expect = managed?.models.orEmpty(),
                            existed = prior.existed,
                            hadModels = prior.hadModels,
                            modelsJson = prior.modelsJson,
                        )
                    when (val result = modelHost.restoreModels(input)) {
                        is Outcome.Failed -> ProviderCleanup.NotRestored(ProviderModelRefusal.Unavailable)
                        is Outcome.Ok -> {
                            val write = ProviderModelsWrite.ofExitCode(result.value)
                            if (
                                write == ProviderModelsWrite.Saved ||
                                    write == ProviderModelsWrite.NoEntry
                            )
                                ProviderCleanup.Restored
                            else ProviderCleanup.NotRestored(refuse(write))
                        }
                    }
                }
            } else ProviderCleanup.NothingToRestore
        if (restore is ProviderCleanup.NotRestored) return restore
        if (managed != null) store.writeManaged(profile, state.managed - providerId)
        if (prior != null) store.removePrior(profile, providerId)
        return restore
    }

    override suspend fun providerEdited(providerId: String): Unit = lane.withLock {
        val state = store.read(profile)
        if (providerId in state.managed) {
            store.writeManaged(profile, state.managed - providerId)
        }
        if (providerId in state.prior) store.removePrior(profile, providerId)
    }

    override suspend fun keys(): Set<String> = store.read(profile).keys.keys

    override suspend fun managed(providerId: String): List<String>? =
        store.read(profile).managed[providerId]?.models?.takeIf { it.isNotEmpty() }

    /** Persistent picker filter: only non-empty managed lists narrow the catalog. */
    public suspend fun managedMap(): Map<String, List<String>> =
        store.read(profile).managed.mapNotNull { (id, value) ->
            value.models.takeIf { it.isNotEmpty() }?.let { id to it }
        }.toMap()

    /**
     * The first prompt after a key save or selection rechecks the provider API once. A changed non-empty chat list
     * replaces that provider's `models`, restarts the phone server and asks the caller to queue the prompt until the
     * new connection is up. Empty answers and permanent refusals clear pending and leave the settings untouched.
     */
    public suspend fun beforePrompt(): ProviderPromptRefresh = lane.withLock {
        val state = store.read(profile)
        val pending = state.managed.filterValues { it.pendingFirstPrompt }
        if (pending.isEmpty()) return@withLock ProviderPromptRefresh.Proceed
        val updated = state.managed.toMutableMap()
        var wroteConfig = false
        val changed = mutableListOf<String>()
        val local = isLocalProfile()
        val modelHost = if (local) host() else null
        val priorMap = state.prior.toMutableMap()
        for ((providerId, entry) in pending) {
            fun clear() {
                updated[providerId] = entry.copy(pendingFirstPrompt = false)
            }
            val provider = fetchProvider(providerId) ?: storedProvider(providerId, entry)
            val endpoint = provider?.let(::modelProviderEndpoint)
            if (
                !local ||
                    modelHost == null ||
                    provider == null ||
                    endpoint == null ||
                    endpoint.refusal != null
            ) {
                clear()
                continue
            }
            val key = state.keys[providerId]
            if (key == null) {
                clear()
                continue
            }
            when (val fetched = http.models(requireNotNull(endpoint.baseUrl), key)) {
                is ModelFetch.Refused -> {
                    if (fetched.reason.isTransient() && entry.retriesLeft > 0) {
                        updated[providerId] = entry.copy(retriesLeft = entry.retriesLeft - 1)
                    } else {
                        clear()
                        mutableNotice.value =
                            ProviderModelNotice(providerId, ProviderModelNoticeKind.CouldNotCheckModels)
                    }
                    continue
                }
                is ModelFetch.Ok -> {
                    val auto = defaultChatSelection(fetched.models)
                    val manual =
                        entry.manualModels.filter { it in entry.models && validDiscoveredModelId(it) }
                    if (auto.isEmpty() && manual.isEmpty()) {
                        clear()
                        mutableNotice.value =
                            ProviderModelNotice(providerId, ProviderModelNoticeKind.ModelsNotUpdated)
                        continue
                    }
                    val keep = (manual + auto).toSet()
                    val merged =
                        buildList {
                            for (id in entry.models) if (id in keep) add(id)
                            for (id in auto) {
                                if (size >= MAX_MANAGED_MODELS) break
                                if (id !in this) add(id)
                            }
                        }
                    val keptManual = manual.filter { it in merged }
                    if (merged == entry.models) {
                        updated[providerId] =
                            entry.copy(
                                pendingFirstPrompt = false,
                                packageName = provider.packageName,
                                baseUrl = endpoint.baseUrl,
                                manualModels = keptManual,
                            )
                        continue
                    }
                    var freshPrior: PriorModels? = null
                    if (providerId !in priorMap) {
                        val read = readPrior(modelHost, providerId)
                        if (read !is PriorRead.Ok) {
                            clear()
                            mutableNotice.value =
                                ProviderModelNotice(providerId, ProviderModelNoticeKind.ModelsNotUpdated)
                            continue
                        }
                        freshPrior = read.value
                    }
                    val written = writeSet(modelHost, providerId, merged)
                    if (written != ProviderModelsWrite.Saved) {
                        clear()
                        mutableNotice.value =
                            ProviderModelNotice(providerId, ProviderModelNoticeKind.ModelsNotUpdated)
                        continue
                    }
                    if (freshPrior != null) {
                        if (store.savePrior(profile, priorMap + (providerId to freshPrior)) !is Outcome.Ok) {
                            clear()
                            continue
                        }
                        priorMap[providerId] = freshPrior
                    }
                    updated[providerId] =
                        entry.copy(
                            models = merged,
                            pendingFirstPrompt = false,
                            retriesLeft = 1,
                            packageName = provider.packageName,
                            baseUrl = endpoint.baseUrl,
                            managedAtMs = nowMs(),
                            manualModels = keptManual,
                        )
                    wroteConfig = true
                    changed += providerId
                }
            }
        }
        if (updated != state.managed) store.writeManaged(profile, updated)
        if (!wroteConfig) return@withLock ProviderPromptRefresh.Proceed
        val chooser = modelHost ?: return@withLock ProviderPromptRefresh.Proceed
        when (chooser.restart()) {
            is Outcome.Failed -> {
                mutableNotice.value =
                    ProviderModelNotice(changed.first(), ProviderModelNoticeKind.ServerDidNotRestart)
                ProviderPromptRefresh.Proceed
            }
            is Outcome.Ok -> {
                for (providerId in changed) {
                    val models = updated[providerId]?.models.orEmpty()
                    if (models.isNotEmpty()) waitReady(providerId, models)
                }
                ProviderPromptRefresh.RetryAfterReconnect
            }
        }
    }
}
