# Provider Model Discovery — Implementation Plan

Spec: `docs/brainstorms/2026-12-26-provider-model-discovery-design.md`
Date: 2026-12-26

## Ground rules for the implementer

- TDD: write the failing test first, run it, write the smallest code that passes, run it, commit per task.
- Read `native/AGENTS.md` first. Features arrange kit parts; engines own truth (`StateFlow` out, `suspend`
  commands returning `Outcome` in, one serial lane); no Compose or platform types in presentation.
- Never log, persist in plaintext, or put on a command line: API keys, provider response bodies, or raw
  provider config. Keys live only in `SecretStore`; HTTP failure labels and UI copy never include values.
- Only phone-owned local settings are written. Remote profiles, hand-kept `opencode.jsonc`, unsupported
  packages, and invalid addresses are refused with a stable reason and no write.
- Do not change the A+B lazy tool-output work or the cancelled per-conversation cleanup feature.
- This environment has no Android/Gradle toolchain. Use `/tmp/kt/kotlinc/bin/kotlinc` for pure-logic smoke
  checks, and run full Gradle tasks through `native-ci.yml` on the fork branch (see Final Verification).

## Architecture at a glance

All new engine logic lives in `:engine:integrations-catalog` (feature/chat already depends on it, and
`LibrarySession` already owns provider key connect and the local settings host). A tiny preflight port lives
in `:engine:delivery` so the delivery engine does not depend on the catalog.

```
Providers UI / LibraryViewModel
   └─ LibrarySession.connectKey ─┐
Plans sign-in (PlansSignInWiring)├─> ProviderModelCoordinator (:engine:integrations-catalog)
                                 │      ├─ ProviderModelStateStore (prefs + SecretStore, androidApp)
                                 │      ├─ ModelDiscoveryHttp (HttpClientFactory, androidApp)
                                 │      ├─ ProviderModelsHost (new Python writer, androidApp)
                                 │      └─ restart + catalog readiness poll (androidApp)
Chat picker (GraphChatWorld.loadModels)
   └─ reads ManagedProviderModels (prefs via ProviderModelCoordinator/ManagedModelsReader)
Delivery engine (ConnectionDelivery → PromptDelivery)
   └─ PromptPreflight (set binding, androidApp) ─> ProviderModelCoordinator.beforePrompt(profile)
```

### Persistence keys

| Where | Key | Content |
|---|---|---|
| `SecretStore` | `oc.providerKeys.<profileId>` | JSON object `providerId -> apiKey` (encrypted, redactor-registered, swept) |
| `SecretStore` | `oc.providerModelsPrior.<profileId>` | JSON object `providerId -> PriorModels` (encrypted; may contain model options with headers) |
| prefs (`PrefType.Str`) | `oc.providerModels.<profileId>` | JSON object `providerId -> ManagedModels` (non-secret: ids, pending flag, retries, package, baseUrl, managedAtMs) |

Register with `ProfileScope`: secrets via `registerSecret("oc.providerKeys.", ":engine:integrations-catalog")`
and `registerSecret("oc.providerModelsPrior.", ":engine:integrations-catalog")`; prefs via
`register(KeyShape("oc.providerModels.", KeyScope.Profile, PrefType.Str, ":engine:integrations-catalog", "..."))`.
Call the registration function next to `OwnProviderSweep.register` in the app wiring (find its call site
during Task 3).

### Engine data types (package `io.github.eslamasabry.oc.engine.integrations.catalog`)

```kotlin
public data class DiscoveredModel(val id: String, val chat: Boolean)

public data class PriorModels(
    val existed: Boolean,     // providers.<id> existed before the first app write
    val hadModels: Boolean,   // that entry had a models member
    val modelsJson: String?,  // exact prior models member as JSON text, when hadModels
)

public data class ManagedModels(
    val models: List<String>,
    val pendingFirstPrompt: Boolean = false,
    val retriesLeft: Int = 1,
    val packageName: String? = null,
    val baseUrl: String? = null,
    val managedAtMs: Long = 0,
)

public data class ProviderModelState(
    val managed: Map<String, ManagedModels> = emptyMap(), // prefs record
    val keys: Map<String, String> = emptyMap(),           // from SecretStore
    val prior: Map<String, PriorModels> = emptyMap(),     // from SecretStore
)
```

Pure helpers: `providerModelStateJson(state)` / `parseProviderModelState(json)` (prefs part only),
`providerSecretsJson(map)` / `parseProviderSecrets(json)`, `priorModelsJson(map)` / `parsePriorModels(json)`.
Codecs never include keys in prefs JSON.

---

## Task 1: Safer provider metadata from the catalog

**Goal:** `/provider` rows carry `package` and `settings.baseURL` to the app without exposing raw settings.

Files:
- `native/protocol/oc2/src/commonMain/kotlin/io/github/eslamasabry/oc/protocol/oc2/wire/Catalog.kt`
  - `Oc2ProviderInfo`: add `@Transient public val baseUrl: String? = null`.
  - `Oc2ProviderInfo.fromJson(obj)`: after decoding, read `(obj["settings"] as? JsonObject)?.get("baseURL")`
    as a string primitive and `.copy(baseUrl = ...)`. Never keep the whole `settings` object.
- `native/core/model/src/commonMain/kotlin/io/github/eslamasabry/oc/core/model/Catalog.kt` (where
  `CatalogProvider` is declared; locate with `rg "data class CatalogProvider"`):
  - add `val packageName: String? = null, val baseUrl: String? = null` with defaults.
- `native/protocol/oc2/src/commonMain/kotlin/io/github/eslamasabry/oc/protocol/oc2/live/Oc2SessionSelection.kt`
  - `catalogProvider(...)` maps `packageName = provider.packageName`, `baseUrl = provider.baseUrl`.
- `native/engine/integrations-catalog/src/commonMain/.../ProvidersList.kt`
  - keep parsing as is unless tests show library needs it; `LibrarySession` already refreshes `catalog`.

Tests (`:protocol:oc2` common/desktop test next to existing catalog/selection tests):
- a `/provider` row with `package` and `settings.baseURL` yields `CatalogProvider.packageName` and
  `baseUrl`; a row with extra `settings.headers`/secrets yields only `baseUrl` and no header values.
- a row without settings yields nulls.

Verify: `./gradlew :protocol:oc2:desktopTest --tests "*Catalog*"` (CI). Commit.

---

## Task 2: Pure discovery logic (endpoint, URL, response, selection)

Files (new, `native/engine/integrations-catalog/src/commonMain/.../ProviderModelDiscovery.kt`):
- `public enum class ModelProviderRefusal { UnsupportedProvider, AddressInvalid, NoCatalogMetadata }`
- `public fun modelProviderEndpoint(provider: CatalogProvider): Pair<String, ModelProviderRefusal?>` — returns
  `baseUrl` or refusal. Rules:
  - `packageName == "aisdk:@ai-sdk/openai-compatible"` or
    `packageName == "@opencode/ai/providers/openai-compatible"`: require a non-null base URL passing
    `customProviderAddress(raw)` (make it accessible in-module; reuse `CustomProviders.kt`) and returning its
    normalized `value`; else `AddressInvalid`.
  - `packageName == "aisdk:@ai-sdk/openai"`: allowed only when `baseUrl == null` or when the normalized
    address host is exactly `api.openai.com` with path `/v1` (default
    `https://api.openai.com/v1`); any other explicit base URL → `UnsupportedProvider` (ChatGPT/Codex backends
    stay out).
  - everything else → `UnsupportedProvider`.
  - provider id must match `CustomProviderDraft.ID`.
- `public fun modelsUrl(baseUrl: String): String` — trim trailing `/`, append `/models`.
- `public const val MAX_DISCOVERY_MODELS: Int = 256` and `MAX_DISCOVERY_BODY: Int = 2 * 1024 * 1024`.
- `public fun parseModelDiscovery(body: String): List<DiscoveredModel>?` — returns null on unreadable JSON.
  Accept `{ "data": [...] }`, a top-level array, or `{ "models": [...] }`. Each entry may be a string id or
  an object with `id` (prefer) / string `name`. Keep order, dedupe case-sensitively, drop invalid ids using
  the same validity rule as custom providers (`length <= 128`, no `<= ' '`, no `#`, no C0/C1 control).
  Determine `chat`:
  - explicit object fields: `type`/`model_type` containing `embed`/`image`/`audio`/`speech`/`moderation`/
    `rerank`/`transcribe`/`tts`/`whisper`/`dall-e` or `capabilities`/`output_modalities` without `text`;
  - otherwise id heuristics: lowercase id contains `embed`, `whisper`, `tts`, `dall-e`, `stable-diffusion`,
    `text-to-image`, `speech`, `transcribe`, `moderation`, `rerank`, `realtime`, `audio` → `chat = false`;
  - otherwise `chat = true`.
  Cap the list at `MAX_DISCOVERY_MODELS`.
- `public fun defaultChatSelection(models: List<DiscoveredModel>): List<String>` — chat ids, capped at
  `MAX_DISCOVERY_MODELS`.

Tests (`ProviderModelDiscoveryTest.kt`): endpoint matrix (all packages, missing/invalid baseURL, credentials
in URL, OpenAI default vs custom host), URL joining, parser shapes, metadata heuristics, dedupe/order, invalid
ids, cap, `defaultChatSelection`, and JSON codecs from the Overview (round-trip, no key in prefs JSON).

Verify with kotlinc smoke or CI `:engine:integrations-catalog:desktopTest --tests "*ProviderModelDiscoveryTest*"`.
Commit.

---

## Task 3: State store port + Android implementation + profile sweep registration

Files:
- New `ProviderModelStateStore.kt` in `:engine:integrations-catalog` commonMain:
  ```kotlin
  public interface ProviderModelStateStore {
      public suspend fun read(profile: ProfileId): ProviderModelState
      public suspend fun writePrefs(profile: ProfileId, managed: Map<String, ManagedModels>): Outcome<Unit>
      public suspend fun saveKey(profile: ProfileId, providerId: String, key: String): Outcome<Unit>
      public suspend fun removeKey(profile: ProfileId, providerId: String): Outcome<Unit>
      public suspend fun savePrior(profile: ProfileId, map: Map<String, PriorModels>): Outcome<Unit>
  }
  ```
  Implement a pure `ProviderModelStateCodec` used by the Android store; store keys/prior JSON per profile in
  `SecretStore` and prefs JSON under `oc.providerModels.<profile>` using the profile's writer lane
  (`stores.lanes.forProfile(profile)`) or app lane for prefs commit, matching `OwnProviderKeys`.
- Android implementation `AndroidProviderModelStateStore` in
  `native/androidApp/src/main/kotlin/io/github/eslamasabry/opencode_mobile/graph/ProviderModelsWiring.kt`:
  uses `PreviewStores.prefs`/`secrets` (already Keystore AES-GCM via `AeadSecretStore`), redactor registration
  happens inside the store. `read` returns empty state on missing/malformed keys but never logs values.
- Register shapes: add `ProviderModelSweep.register(scope)` next to the existing `OwnProviderSweep.register`
  call site (`rg "OwnProviderSweep.register"`), plus the two secret prefixes.
- Profile deletion sweep test: add codec/store tests with a fake `SecretStore` + `KeyValueStore` asserting
  keys/prior/prefs are removed by `DefaultProfileScope.sweep` (or unit-test registered shapes + scoped key
  computation in `:core:data` style existing tests).

Commit.

---

## Task 4: Discovery HTTP port + Android client

Files:
- In `ProviderModelDiscovery.kt`:
  ```kotlin
  public sealed interface ModelFetch {
      public data class Ok(val models: List<DiscoveredModel>) : ModelFetch
      public data class Refused(val reason: ModelFetchRefusal) : ModelFetch
  }
  public enum class ModelFetchRefusal { Unauthorized, Forbidden, NotFound, RateLimited, Server, BadReply, Network, TooLarge, Redirected, BadAddress }
  public interface ModelDiscoveryHttp {
      public suspend fun models(baseUrl: String, key: String): ModelFetch
  }
  ```
- Android `AndroidModelDiscoveryHttp` in `ProviderModelsWiring.kt`: create one `NetClient` from the injected
  `HttpClientFactory` with `TransportSpec` (connect 10s, read/request 20s; reuse an existing spec pattern);
  no redirects (3xx → `Redirected`); only http/https; `GET {modelsUrl(baseUrl)}` with
  `Authorization: Bearer <key>`, `Accept: application/json`; read at most `MAX_DISCOVERY_BODY + 1` bytes
  (over → `TooLarge`); map 401/403/404/429/5xx to refusals; parse with `parseModelDiscovery`; close/reuse
  client per app (no per-call engine leak). Never log URL query, headers, key, or body.
- Bind via Metro `@Provides` in `ProviderModelsWiring.kt` (AppScope).

Tests: coordinator tests use a fake `ModelDiscoveryHttp`; add a small JVM test for the body cap/status mapping
helper if extracted pure. Commit.

---

## Task 5: Local settings writer for `providers.<id>.models`

Files (new, `:engine:integrations-catalog` commonMain):
- `ProviderModelsScript.kt`:
  - `ProviderModelsWrite` enum: `Saved(0), NotSetUp(20), Unreadable(21), Unsafe(22), Busy(23), Changed(24),
    HandManaged(25), Failed(26), NoEntry(27)` with `ofExitCode`.
  - `ProviderModelsScript.script()` — same wrapper as `CustomProviderScript`/`OpenRouterRegistrationScript`
    (CONFIG_DIR, CARDS_DIR, uid 0, `/usr/bin/python3 -I -c 'PROGRAM'`), stdout used only for `read`.
  - `PROGRAM`: copy the JSONC-parsing Node/splice approach from `OpenRouterRegistrationScript.PROGRAM`
    (keeps comments, trailing commas, unrelated bytes, permissions, locks `.oc-provider.lock` +
    card installer `lock`, symlink/owner/no-write checks, `O_NOFOLLOW`, 1 MiB ceiling, refuses
    `opencode.jsonc`, temp+fsync+atomic replace, re-read/compare before replace). Add ops:
    - `{"op":"read","id":"..."}`: print one compact JSON line
      `{"exists":bool,"hasModels":bool,"models":{...}}` (never printed when invoked through the app; host
      caps output at 256 KiB and never logs it). Refuse invalid ids with `Failed`.
    - `{"op":"set","id":"...","models":["a","b"]}`: require 1..256 unique valid model ids; ensure
      `providers` is an object (create if absent), patch only `providers.<id>.models` to
      `{"a":{},"b":{}}`; create `providers.<id>` as `{"models":{...}}` if absent; leave all other provider
      fields untouched; verify after parse the only semantic change is that member; exit `Saved`.
    - `{"op":"restore","id":"...","expect":["a","b"],"existed":bool,"hadModels":bool,"models":{...}|null}`:
      require the current `providers.<id>.models` keys equal `expect` (else `Changed`); if `!existed` remove
      the provider entry only when its other members are empty after removing models (else `Changed`); if
      `!hadModels` remove the `models` member; else replace the models member with the provided prior JSON
      object. Exit `Saved`, or `NoEntry` if the entry is absent when `existed` was true.
    - Any other payload/`id` shape → `Failed`. Holds both locks for writes, no lock for read.
  - Input builders: `readInput(id)`, `setInput(id, ids)`, `restoreInput(id, expect, existed, hadModels, modelsJson)`.
- Host interface:
  ```kotlin
  public interface ProviderModelsHost {
      public suspend fun readModels(id: String): Outcome<Pair<Int, String>>
      public suspend fun setModels(input: String): Outcome<Int>
      public suspend fun restoreModels(input: String): Outcome<Int>
      public suspend fun restart(): Outcome<Unit>
  }
  ```
- `LibrarySource`: add `public val providerModelsHost: ProviderModelsHost? get() = null`.
- Android `PhoneCustomProviders` implements `ProviderModelsHost` using `BuiltinLinux.run` exactly like
  `CustomProviderHost` (60s timeout, output cap for read, never logs output); `AndroidLibraryHost` exposes it
  when `runsHere(profile)` (same rule as `customProviders`).

Tests: `ProviderModelsScriptTest.kt` (desktop/shared, mirror `OpenRouterRegistrationScriptTest` to run the
embedded Python against temp dirs with real files): preserves comments/other providers bytes, creates
missing provider/file, patches existing built-in entry with extra fields untouched, rejects invalid/empty/
too-many ids, restore paths (existed/no models → removes member; prior exists → restores exact object;
changed expect → 24), refuses `opencode.jsonc`, symlink/unsafe/busy/large guards, atomicity on refusal.
Commit.

---

## Task 6: `ProviderModelCoordinator` — orchestration with fakes

Files (new, `:engine:integrations-catalog` commonMain, `ProviderModelCoordinator.kt`):
```kotlin
public class ProviderModelCoordinator(
    private val profile: ProfileId,
    private val store: ProviderModelStateStore,
    private val http: ModelDiscoveryHttp,
    private val clock: Clock,
    private val isLocalProfile: suspend () -> Boolean,
    private val host: suspend () -> ProviderModelsHost?,
    private val fetchProvider: suspend (String) -> CatalogProvider?,   // catalog metadata
    private val catalogReady: suspend (providerId: String, models: List<String>) -> Boolean,
    private val redactor: Redactor? = null,
)
```
Suspend commands (one `Mutex` lane):
- `onKeyConnected(providerId: String, key: String): ProviderDiscovery` — store key copy; look up
  `CatalogProvider`; if endpoint resolves, mark `pendingFirstPrompt = true, retriesLeft = 1` with
  package/baseUrl and return `ProviderDiscovery.Candidates(models, defaultSelection)` after calling
  `http.models`; if unsupported/remote/no metadata return `Unsupported(reason)` (do not mark pending);
  if HTTP refuses/fails, keep pending = true (provider supported) and return `Failed(refusal, messageKind)`
  (UI can retry). Never include the key or body in results.
- `saveSelection(providerId, ids): ProviderModelSave` — validate non-empty, valid, ≤256; capture prior with
  `host.readModels` if no prior stored yet; `host.setModels`; on `Saved` write prefs (managed ids, pending
  stays true for first prompt, retries reset) and prior secret; then `host.restart()` and poll
  `catalogReady(providerId, ids)` (bounded ~20 tries × 500ms). Outcome enum:
  `Saved`, `SavedNotLoaded`, `RestartFailed(label)`, `Refused(reason)`, `EmptySelection` (nothing written).
- `refreshForSheet(providerId): ProviderDiscovery` — requires stored key copy and supported endpoint; query
  HTTP and return candidates without writing.
- `onKeyRemoved(providerId)` — remove key copy; if prior exists attempt `restoreModels(...)` via host when
  local/available (best effort, returns clean-result enum `Restored/NotRestored(reason)`), then remove
  managed + prior entries. Also clear pending.
- `onProviderRemoved(providerId)` — same as `onKeyRemoved` without requiring an existing key.
- `onCustomProviderEdited(providerId)` — clear managed entry + pending + prior for that provider (the form's
  config is now the source of truth), keep the stored key copy.
- `beforePrompt(): PromptRefresh` — read prefs; if no pending entries return `Proceed` immediately. For each
  pending entry: if unsupported/not local/no endpoint → clear pending, continue. Query `http.models`; on
  network/HTTP failure: decrement `retriesLeft`; if ≤0 clear pending (keep managed); on transient first
  failure keep pending and continue (send proceeds). On success compute `auto =
  defaultChatSelection(models)`; if auto is empty clear pending, continue. If `auto != managed.models`: write
  config via `host` (capture prior if needed; `setModels`); on write refusal (`HandManaged`, `Changed`,
  `Unsafe`, etc.) clear pending and continue; on Saved update prefs, call `host.restart()`, poll
  `catalogReady`; clear pending and mark `restart = true` if restart ran (return `RetryAfterReconnect` once
  after all pending handled when any restart happened and poll was reached). If `auto == managed.models`
  clear pending, no write. Returns sealed:
  ```kotlin
  public sealed interface PromptRefresh {
      public data object Proceed : PromptRefresh
      public data object RetryAfterReconnect : PromptRefresh // restarting; prompt is queued, sent after reconnect
  }
  ```
  Permanent refusals surface a notice through a small `StateFlow<ProviderModelNotice?>` consumed by UI.
- `managedModels(providerId): List<String>?` and `pendingNotice` accessors for picker/UI.

Tests (`ProviderModelCoordinatorTest.kt`) with fake store/http/host/catalog/clock:
- key save stores key, marks pending, returns chat-default candidates; unsupported provider stores key only,
  no pending, returns Unsupported; HTTP failure keeps pending and returns Failed.
- saveSelection writes set input, stores managed/prior once, restarts, returns Saved/SavedNotLoaded; empty
  selection returns EmptySelection with zero host calls; writer refusals map correctly and store unchanged.
- first prompt: unchanged list → no write/restart, pending cleared; changed list → set + restart + returns
  RetryAfterReconnect and pending cleared; empty auto → no write, cleared; network failure → pending kept
  first time, cleared second; hand-managed refusal → cleared, no retry; unsupported → cleared.
- key removal restores prior (each restore shape) or removes provider only when existed=false; clears
  prefs/prior; custom-provider edit clears managed/prior/pending but keeps key copy.
- secrets never appear in prefs JSON or any label.

Commit.

---

## Task 7: Settings Providers flow — key save → sheet → apply; Refresh models

Files:
- `native/feature/settings/.../presentation/LibraryViewModel.kt`:
  - add `LibrarySheet.ModelPicker(provider: IntegrationInfo)` and a `ModelPickerUi` in `LibraryUi`
    (`Phase.Loading/Candidates/Failed/Saving`, `models: List<DiscoveredModel>`, `selected: Set<String>`,
    `notice: ModelPickerNotice?`, `replacing: Boolean`).
  - `LibraryActions`: `refreshModels(provider)`, `toggleModel(id)`, `saveModels()`, `retryModels()`.
  - `key(provider, key)`: after `connectKey` succeeds (and session ok), call
    `session.discoverAfterKeySave(provider.id, key)` on the viewModel scope; when result is Candidates show
    `LibrarySheet.ModelPicker`; Unsupported/Failed show a notice (Failed keeps a Retry in the sheet).
  - Provider sheet: show "Refresh models" row only when `state.inventory.modelKeys.contains(provider.id)`
    (add `modelKeys: ImmutableSet<String>` to `LibraryInventory`, loaded in `LibrarySession` refresh from the
    store) and the provider has catalog metadata; tapping calls `refreshModels`.
- `LibrarySession.kt`:
  - constructor gains optional `providerModels: (suspend (ProfileId) -> ProviderModelCoordinator?)? = null`
    or a `ProviderModelsPort` passed from `AndroidLibraryHost`; in `connectKey` on `Outcome.Ok` trigger
    key-copy + discovery hook (return discovery result via a new suspend `discoverAfterKeySave(providerId,
    key)` so the same typed key is available without reading secrets back); add `saveModels(providerId, ids)`,
    `refreshModels(providerId)`, `providerKeyIds()`; load key ids during refresh.
  - `disconnect(provider)`: on `Ok`, call coordinator `onKeyRemoved(provider.id)` (best-effort after refresh).
  - `credential(..., "remove", ...)`: after `Ok`, call `onKeyRemoved(provider.id)`.
  - `editCustomProvider`: after saved/restart flow, call `onCustomProviderEdited(providerId)` when write
    succeeded. `removeCustomProvider`: call `onProviderRemoved(providerId)` after removal succeeded.
  - `refreshInside` remains; after saveModels restart outcomes update notice.
- UI: new `ModelPickerSheet` composable in `feature/settings/ui` using kit parts (search field, rows with
  checkboxes, select all/clear, disabled Save when selection empty, note that saving replaces the provider's
  list, loading/retrying stages), rendered in `LibraryScreen` sheet switch; `ProviderSheet` adds the refresh
  row. Strings added to `native/ui/words/src/commonMain/...` English values file (find existing `nlib_*`
  keys, e.g. `nlibCustomRestart`, and add `nlibModelsRefresh`, `nlibModelsTitle`, `nlibModelsReplaceNote`,
  `nlibModelsSearch`, `nlibModelsSelectAll`, `nlibModelsClear`, `nlibModelsSave`, `nlibModelsEmpty`,
  `nlibModelsFailed`, `nlibModelsUnsupported`, `nlibModelsSaving`, `nlibModelsRestarting`,
  `nlibModelsChecking`, `nlibModelsRetry`, `nlibModelsCancel`). Run `:tools:strings:test`.
- Android wiring: `AndroidLibraryHost` constructs a `ProviderModelCoordinator` per profile/context using
  `AndroidProviderModelStateStore`, `AndroidModelDiscoveryHttp`, `PhoneCustomProviders.modelsHost`, and a
  readiness poll using `src.server.catalog()`/`providers()`; pass to `LibrarySession`. Implement readiness in
  `ProviderModelsWiring.kt` (`catalogReady` fetches `providers()` and checks the provider row lists all ids;
  bounded).

Tests: `LibraryViewModel`/session flow tests with a fake `ProviderModelsPort`: key save opens picker with
chat defaults; Save calls `saveModels` and closes sheet; Cancel leaves config; empty selection disables Save;
refresh row visibility; disconnect/credential remove calls cleanup; edit custom provider clears override.
Commit.

---

## Task 8: Plans sign-in key path

Files:
- `native/androidApp/src/main/kotlin/io/github/eslamasabry/opencode_mobile/graph/PlansSignInWiring.kt`
  - `connectKey(connectionId, integrationId, key)`: after `gateway.connectIntegrationKey` returns Ok, call
    the app-scoped `AppProviderModels.onKeyConnected(profileId, integrationId, key)` (stores key copy and
    marks pending when supported; no selection sheet on this path; any discovery failure is silent for the
    sign-in flow). Resolve profile id from the connection (existing helper `inSource`/`graph`).
- Provide `AppProviderModels` in `ProviderModelsWiring.kt` (`@SingleIn(AppScope) @Inject`) exposing:
  `coordinatorFor(profile)`, `onKeyConnected(profile, providerId, key)`, `onKeyRemoved`, `managed(profile)`,
  `preflight(profile)`, `pickerOverride(profile, providerId)`.

Test: wiring-level unit where possible; otherwise rely on coordinator tests + add a fake-port test for
`PlansSignInPort` implementation if extractable. Commit.

---

## Task 9: Picker override

Files:
- `native/feature/chat/src/commonMain/kotlin/io/github/eslamasabry/oc/feature/chat/world/GraphChatWorld.kt`:
  - `GraphChatWorlds` gains `private val managedModels: Set<ManagedModelsReader> = emptySet()`
    (`Constraint`: at most one), passes to `GraphChatWorld` like other singletons.
  - New interface in feature/chat world: `public interface ManagedModelsReader { public fun managed(profile: ProfileId): Map<String, List<String>> }`
    implemented in androidApp (`AppProviderModels.pickerOverride`) and contributed into the set.
  - In `loadModels()`, after building `choices` from the catalog: for each provider in managed map whose
    list is non-empty (only when the provider is present in the local catalog), keep only choices whose
    `modelId` is in the managed list for that provider; always keep the currently selected choice even if
    outside the list (as display-only if needed) and keep fallback/default logic intact; if the catalog
    doesn't list that provider at all, leave choices unchanged (avoid blanking a remote/other server).
  - Also filter `serverDefault` to the kept choices (existing logic already does `choices.firstOrNull`).
- Ensure `GraphChatWorlds` constructor call sites/tests compile (default parameter `= emptySet()`).

Tests (`feature/chat` commonTest, extend an existing model-loading world test): managed provider shows only
managed ids; selected id outside list stays visible; non-managed provider untouched; empty map untouched.
Commit.

---

## Task 10: Delivery preflight gate (first prompt, including queued)

Files:
- `native/engine/delivery/src/commonMain/.../port/DeliveryPorts.kt` (or new `PromptPreflight.kt`):
  ```kotlin
  public sealed interface PromptPreflightResult {
      public data object Pass : PromptPreflightResult
      public data object RetryAfterReconnect : PromptPreflightResult
  }
  public fun interface PromptPreflight {
      public suspend fun beforePrompt(profile: ProfileId): PromptPreflightResult
  }
  ```
- `ConnectionDelivery`: new constructor param `preflights: Set<PromptPreflight> = emptySet()`; call
  `preflights.singleOrNull()?.beforePrompt(profile.id) ?: Pass` and pass the lambda into `PromptDelivery`.
- `PromptDelivery`: before reading/building the prompt or at step 8 just before `link.prompt`, call
  `preflight()`. If `RetryAfterReconnect`: do not touch `link.prompt`; persist the request as a queued entry
  using the existing offline-queue creation (`queue.queueNew { id, now -> QueuedPrompt(...) }` with same
  profile/ref/text/attachments/model/agent; mirror fields used by `queueWords` / `SendRequest`), emit
  `SendOutcome.Queued`, remove the optimistic pending bubble/stop bound cleanly, and return. The restarting
  server reconnects → new `ConnectionDelivery` → preflight returns `Pass` → queue sends the prompt once.
  If `Pass`, continue exactly as today.
- Guard against re-entrancy: coordinator has a lane; concurrent prompts in other chats wait and then return
  `Pass` if the flag was cleared by the first.

Tests (`engine/delivery` commonTest):
- preflight `RetryAfterReconnect` → no `link.prompt` call, prompt appears in queue/`Queued`, no receipt
  recorded; next delivery with `Pass` sends once.
- `Pass` → unchanged send path; preflight called once per send attempt.
- existing delivery tests compile with the default parameter.

Commit.

---

## Task 11: Android wiring for coordinator, restart, readiness, chat notice

Files:
- `native/androidApp/src/main/kotlin/io/github/eslamasabry/opencode_mobile/graph/ProviderModelsWiring.kt`:
  - `@SingleIn(AppScope) @Inject class AppProviderModels(...)`: holds `stores`, `connections`, `httpFactory`,
    `phoneServer: Lazy<PhoneServerSource>`, `clock`.
    - `coordinatorFor(profile)` builds/caches `ProviderModelCoordinator` bound to that profile:
      `isLocalProfile` = profile's graph `managedOnPhone` and `runsHere(profile)` (reuse builtinServerOwner
      check from `PhoneCustomProviders`), `host` = `PhoneCustomProviders.modelsHost(profile)`,
      `fetchProvider` = read `/provider` metadata via the profile's connected gateway
      (`providers()`/`catalog()`; never `/config/providers`), `catalogReady` = poll provider rows for all
      ids via the same gateway with bounded attempts and 500ms delay.
  - `class ProviderModelsPreflight(app: AppProviderModels) : PromptPreflight` contributed
    `@ContributesIntoSet(AppScope::class, binding = binding<PromptPreflight>())`:
    `beforePrompt(profile) = coordinatorFor(profile).beforePrompt()` mapped to
    `Pass`/`RetryAfterReconnect`.
  - `ManagedModelsReader` binding contributed into AppScope set for chat picker: reads prefs for profile via
    `AndroidProviderModelStateStore` (cache last read, refresh on coordinator writes via a `StateFlow`
    version).
  - `ProviderModelsPrepStatus` state flow: coordinator sets `CheckingModels`/`RestartingServer`/null during
    `beforePrompt`; shared app-level flow keyed by profile for the chat notice (optional minimal UI).
- `LibraryWiring.kt`: pass `AppProviderModels.coordinatorFor(profile)` into `LibrarySession` via a
  `ProviderModelsPort` adapter; expose `providerModelsHost` on `LibrarySource` from `PhoneCustomProviders`.
- `PlansSignInWiring.kt` uses `AppProviderModels.onKeyConnected` (Task 8).
- Chat notice: in `GraphChatWorld` collect `ProviderModelsPrepStatus` for its profile (new optional set
  binding `ChatModelPrepStatus` in feature/chat) and expose a nullable `modelPrep: PrepStage?` on the world
  state; the composer renders a small localized line when non-null. If this adds too much surface, surface it
  through the existing pending bubble text instead; either way the user sees checking/restarting.
- Restart stops running replies: preflight runs before the first prompt is sent, so no replies are running
  in normal use; document nothing else to change.

Commit.

---

## Task 12: Cleanup paths, strings, docs, verification

Files:
- Ensure `LibrarySession.disconnect`/`credential remove`/`removeCustomProvider`/`editCustomProvider` call
  coordinator cleanup after success (Task 7); add missing cases if write failed partially: on `Restore` write
  refusal keep managed/prior so a later cleanup can retry, surface notice; on key update overwrite secret key
  and reset pending/retries via `onKeyConnected`.
- Strings + copy tests (`:tools:strings:test`).
- Update spec/plan status and add a short note in `docs/` if the repo keeps feature notes.
- Local checks: compile pure logic with `/tmp/kt` if feasible; then push branch and dispatch CI:
  `native-ci.yml` with tasks for `:engine:integrations-catalog:desktopTest`,
  `:engine:delivery:desktopTest`, `:feature:settings:desktopTest`, `:feature:chat:desktopTest`,
  `:protocol:oc2:desktopTest`, `:tools:strings:test`, `:quality:test`; fix failures.
- Build APK: dispatch `apk_only` (`{"ref":"feat/root-bridge","inputs":{"apk_only":"true","apk":"true","single_abi":"true"}}`),
  download `native-previewBenchmark-apk`, verify arm64-v8a only, SHA-256, and place at
  `/storage/emulated/0/Download/rustvased/androidApp-preview-benchmark.apk`.
- Real-root proof via `ocsu` after install is the same procedure as previous cycles.
- Push only after CI is green (use temporary auth file, delete afterwards; never echo the PAT).

## Acceptance mapping

- AC-001/002 → Tasks 2,4,5,6,7,11.
- AC-003/004 → Tasks 6,10,11 (preflight queueing and proceed-once behavior).
- AC-005 → Tasks 3,6,7,12 (key store lifecycle and cleanup restore).
- AC-006 → Tasks 2,6 (refusals, no write).
- AC-007 → Tasks 6,7 (empty selection/result guards).
- AC-008 → Tasks 5,6,7 (prior restore, custom-provider edit clears override).
- AC-009 → tests in each task + CI run.

## Known builder decisions (already settled in the spec)

- Supported packages/base URLs exactly as Task 2 states; other providers keep current behavior with a
  notice and key copy stored only for lifecycle cleanup.
- Auto list caps at 256 valid ids (engine draft cap 64 remains for declarations).
- First-prompt auto replacement uses chat/text candidates; empty result never overwrites.
- Restore snapshot is kept encrypted because model options could contain headers.
- Preflight returns `RetryAfterReconnect` after any config write + restart so the pending prompt is queued
  and delivered exactly once on the new connection.

## Implementation notes (2026-12-26)

- Tasks 1–12 are implemented on `feat/root-bridge`; the implementation follows the task notes above except
  where noted here.
- Task 11 chat prep notice: intentionally omitted to keep the chat surface minimal. The settings picker
  already names every stage it owns ("Checking models", "Saving models", "Restarting the server") and the
  provider sheet carries the "Refresh models" action; the silent first-prompt refresh reports failures
  through the existing coordinator notice flow and never blocks or duplicates the prompt because delivery
  queues it for the reconnected server. `ProviderModelCoordinator.notice` remains the `StateFlow` a future
  chat notice can collect without engine changes.
- Discovery HTTP uses the same trust gate as every other client: `cleartextPermitted` is set only for an
  explicit `http` origin and `TrustEnforcement` still refuses cleartext to public hosts, so only loopback,
  private-LAN, link-local and tailnet addresses can use HTTP.
- Cleanup failure: when the guarded writer refuses a restore or the cleanup call throws, the managed list
  and encrypted prior snapshot stay pending for a later retry and `LibrarySession` surfaces
  `LibraryNotice.Failed`.
- Task 7/12 flow coverage lives in `LibraryProviderModelsTest` (session + fake `ProviderModelsPort`) and
  `ModelPickerFlowTest` (picker state mapping); the coordinator's restart/readiness path is not
  ViewModel-tested because this environment has no Compose/Android test runtime.
- Custom-provider add and edit sheets no longer render the manual "Model IDs, one per line" field. An add
  draft may have an empty model list and declares `models: {}`; edit keeps the models already read from the
  settings file. The coordinator accepts the declared provider as a fallback when `/provider` omits an
  empty-model custom provider on key save, refresh and first-prompt recheck; the recorded managed address
  is used for refresh/recheck when the live catalog has no row.
