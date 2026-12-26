# Provider model discovery on API-key save and first prompt

Date: 2026-12-26
Status: Approved and implemented on `feat/root-bridge` (implementation notes in the plan)

## Intent

When a person adds an API key under Providers → provider → Add an API key for an
OpenAI-compatible provider on this phone's own OpenCode server, the provider's
models are often absent from the server catalog. Creating a custom provider no
longer asks for model ids by hand.

The app should instead ask the provider's own OpenAI-compatible `GET /models`
endpoint with the entered key, let the person choose models, write that list for
the provider into this phone's OpenCode settings, reload the local server, and
show the chosen models in the picker. The first prompt sent after saving a key
must re-check the endpoint before sending, replace the provider's list with the
latest result, reload when needed, and then send the prompt unchanged.

## Goals

- Save a second copy of each provider API key in the app's existing encrypted
  `SecretStore` (`ProfileScope`-owned per-profile key), kept until the key is
  updated or removed.
- Immediately after a successful API-key connect, query the provider's
  `/models` endpoint directly.
- Show a searchable multi-select model sheet. Chat/text models are checked by
  default when the response carries usable metadata; when it does not, all valid
  models are checked. Saving replaces the provider's model list.
- On Save, replace `providers.<providerId>.models` in the local phone OpenCode
  config with the chosen ids, restart the local phone server, wait for the
  provider/catalog, and refresh the model picker.
- The first prompt after a key save re-checks `/models` before it is sent,
  automatically replaces the provider list with the latest chat/text result
  (`all valid models` when type metadata is absent), reloads the local server if
  needed, and then sends the original prompt exactly once.
- Updating a key replaces the stored copy and starts a fresh discovery/selection
  cycle. Disconnecting the provider or removing the credential removes the app
  copy and the app-managed model state.
- Provide a manual "Refresh models" action on the provider sheet for the same
  discovery flow.

## Non-goals and anti-goals

- No writes to remote servers' config. Remote profiles keep their current
  behavior.
- No provider-specific non-OpenAI-compatible adapters (Anthropic, Google,
  Bedrock, Azure, etc.).
- No auto-selection of a default model, no change to session selection rules.
- No plaintext API key in preferences, `opencode.json`, logs, diagnostics,
  command lines, process arguments, or test output.
- No deletion or rewriting of a hand-managed `opencode.jsonc`; refuse and
  explain instead.
- No background polling. Discovery runs on key connect/update, before the first
  prompt, and on explicit refresh.
- Do not touch the earlier lazy tool-output (A+B) work or the cancelled
  per-conversation cleanup feature.

## Current state and constraints

- Two API-key connect paths exist: `LibrarySession.connectKey` (Providers
  settings) and `AndroidPlanSignInPort.connectKey` (provider sign-in). Both
  eventually call `connectIntegrationKey`; the feature must hook every
  successful key connect for a local owner profile.
- OpenCode's public `GET /provider` inventory carries `package` and
  `settings.baseURL`, but raw `/config/providers` may carry credentials and is
  never requested. Only the sanitized package and `baseURL` string may be read;
  never log or persist the raw provider object.
- Local settings writes already exist in
  `native/engine/integrations-catalog`: `CustomProviderScript` and
  `OpenRouterRegistrationScript` run under the built-in Linux host path with
  strict guards (symlink/owner checks, `O_NOFOLLOW`, 1 MiB ceiling, both
  writers' locks, atomic replace, refusal beside `opencode.jsonc`). The new
  provider-model writer must keep those guards and preserve unrelated file bytes
  and fields.
- Local server restart uses the existing phone-server restart path; the
  catalog is then refreshed through the normal OpenCode event/catalog refresh.
- Secrets use the existing `SecretStore`/`SecretSweep` lifecycle; profile keys
  are named `oc.<what>.<profileId>` and swept with the profile.
- The model picker builds choices from the server `CatalogSnapshot` in
  `GraphChatWorld.loadModels`; app-managed model replacement therefore needs a
  picker-side override/filter in addition to the settings write.

## Approaches considered

### A. App-side discovery + local provider-config writer (chosen)

The app calls `{baseURL}/models` with the stored key, shows the selection sheet,
and writes the chosen list through a dedicated local script operation that
replaces only `providers.<id>.models`. The picker filters that provider's
catalog choices to the managed list so the visible list is exactly the chosen
list. First-prompt discovery runs before prompt submission and restarts/reloads
before sending.

Tradeoff: the most faithful to the requested behavior for all local
OpenAI-compatible providers, including built-ins. Requires a new config writer,
picker override, and prompt-send gate. Only available for the local
app-managed OpenCode profile.

### B. Automate the existing custom-provider form

Reuse `CustomProviderScript`/`CustomProviders.kt` to create or edit a custom
provider with queried models.

Tradeoff: cannot patch an existing built-in provider id (the form refuses
taken ids), duplicates provider/key records, and cannot fulfill replacing a
provider's list. Smallest change, but wrong shape.

### C. Rely only on catalog reload

After key save or first prompt, refresh `/provider` and restart the local
server.

Tradeoff: never queries the provider API, cannot discover models unknown to
the server catalog, and cannot offer model choice or replacement. Does not
satisfy the request.

## Chosen design

### 1. Supported providers and base URL resolution

The feature applies only when:

- the selected profile is the phone's own built-in OpenCode owner (the same
  locality rule as custom-provider writes), and
- the provider can be identified as OpenAI-compatible:
  - package `aisdk:@ai-sdk/openai-compatible` (built-in provider) or
    `@opencode/ai/providers/openai-compatible` (app-declared custom provider)
    with a safe explicit `http(s)` `settings.baseURL`, or
  - package `aisdk:@ai-sdk/openai` for the official OpenAI provider using the
    official OpenAI API base URL (`https://api.openai.com/v1`) rather than a
    ChatGPT/Codex backend URL.

Unsupported providers, remote profiles, and providers with no safe base URL
keep current behavior and show a clear "cannot fetch models automatically for
this provider" notice. Base URLs are validated as plain HTTP(S) URLs without
embedded credentials or fragments. The API key is sent only to that exact
origin; redirects to another origin are refused. Request timeouts, response
size and candidate count are bounded.

### 2. Stored state

Per local profile and provider:

- **API key copy**: in `SecretStore`, encrypted with the existing Android
  Keystore-backed store. Registered with the `Redactor` immediately. Never
  placed in preferences or config writes. Removed on key update, credential
  removal, disconnect, provider removal, or profile deletion.
- **Managed model list**: non-secret preference state containing the model ids
  currently displayed for that provider, a flag that the provider is managed
  by discovery, and a **prior-list snapshot** captured before the first
  replacement: whether `providers.<id>` existed, whether it had a `models`
  member, and the exact prior `models` value. Used by the picker override and
  cleanup restoration.
- **Pending first-prompt check**: persisted flag set on successful key save and
  cleared when the first prompt re-check completes or is permanently refused.

### 3. Discovery request and parsing

Call `GET {baseURL}/models` with `Authorization: Bearer <key>` through the
app's existing trusted HTTP stack. Accept the standard OpenAI
`{ "data": [{ "id": ... }] }` shape (and safe equivalents such as a top-level
array or `models` array if present). Extract model ids only. Validate ids with
the same constraints as custom-provider model ids (printable, no whitespace,
`#`, or control chars, max 128 chars), dedupe, and preserve a stable order.
Read modality/type metadata when present to identify embedding, image, audio,
moderation, or other non-chat models. When metadata is absent, treat all valid
ids as chat candidates.

### 4. Selection sheet

After a successful key save and query, show a model-selection sheet (global or
provider-scoped as fits the existing sheet host):

- searchable list with checkboxes and select-all/clear controls,
- chat/text models checked initially when metadata allows; otherwise all valid
  ids checked,
- a clear note that saving replaces the provider's entire model list,
- Save / Cancel, loading state with the real fetch stage, and retry on
  transient errors.

Selections are not written until Save. Cancel leaves the current model list
and config unchanged. Save is disabled when no model is selected; an empty
selection never writes an empty list. An empty automatic API result also means
"no change" (do not drop the provider's models). The provider sheet exposes a
"Refresh models" action only when the provider is supported and a stored app
key copy exists; otherwise the action is hidden or explains that the key must
be entered under Add an API key again to enable refresh.

### 5. Replacing the list and applying it

Create a new fixed local writer operation (same pattern and guards as
`OpenRouterRegistrationScript`) that replaces only
`providers.<providerId>.models` with the chosen ids, inserting the provider
object or models member when absent and preserving every other file byte,
comment, trailing comma, provider field, and permission. Model entries are
empty JSON objects so the existing custom-provider shape stays compatible. It
also supports restoring the captured prior `models` member (or removing a
provider object the app created) on cleanup. It refuses hand-managed
`opencode.jsonc`, unsafe paths, unreadable/oversized files, lock contention, or
a file that cannot be proven to change only as intended. Atomic replace keeps
the old file on any failure. An existing provider entry is patched in place
regardless of fields the app did not write; ownership is tracked by the stored
prior-list snapshot, not by requiring `CustomProviderScript.app_written` shape.

After the write:

1. Save the managed model ids in per-profile preferences.
2. Restart the local phone server through the existing restart path.
3. Wait for the provider and refreshed catalog to list the new models (with
   bounded retries and a visible restarting/checking stage).
4. Refresh model choices. For a managed provider the picker shows exactly the
   managed ids; an already selected conversation model outside the list stays
   visible as the current display-only selection so an open chat is not broken.

### 6. First prompt after key save

The pending gate sits at the single moment a prompt is actually delivered to
the local server, before the outbound request. That covers direct sends,
retries, repeated sends, and prompts that were submitted while offline or
mid-turn and queued for later delivery. If the first prompt is queued offline,
the gate runs when delivery becomes possible, not at the earlier tap.

The pending flag makes that delivery attempt on the local profile:

1. Show a waiting stage while checking the provider(s) with pending discovery.
2. Query `/models` for each pending provider and compute the latest auto list
   (chat/text models when metadata identifies types, otherwise all valid ids;
   capped by the same limits as manual discovery).
3. If the list differs from the managed list and is non-empty, write the
   replacement config, restart the local server, and wait until the refreshed
   catalog is ready.
4. Send the original prompt exactly once after the server is ready. Prompt
   text, attachments, and selected agent/model stay as submitted; the app never
   drops or duplicates the prompt.
5. Clear the pending flag once the check completes. If querying or reloading
   fails, the prompt still proceeds once with the existing config; transient
   failures may keep the flag for one later retry, while permanent refusals
   (unsupported provider, hand-managed config, remote server) clear it and show
   the reason. An empty automatic result clears the pending flag and changes
   nothing.

If no model list changed, no restart occurs and the prompt is sent directly.

### 7. Key update, disconnect, and cleanup

- **Update key**: overwrite the `SecretStore` entry, mark discovery pending,
  immediately query, show the selection sheet, and replace the managed list
  when saved.
- **Disconnect / remove credential / remove provider**: delete the app key copy
  and managed state; restore the captured prior `models` member (or remove the
  provider object only if the app created it) through the writer; clear pending
  state; let the catalog show the restored list after the next read/restart.
  Never delete unrelated or hand-written provider fields. For an app-declared
  custom provider, restoring the original models keeps the entry in the shape
  the custom-provider edit/remove flow expects.
- **Custom-provider add and edit forms**: neither form asks for model ids by
  hand. An add draft with an empty model list is valid and declares
  `models: {}`; the discovery flow fills it from the provider's `/models`
  endpoint after the key is saved. Editing a custom provider changes only its
  name, address or ID-fixed declaration and keeps the model list already in the
  settings file, clearing the managed override/pending discovery state so the
  picker and config never silently disagree. A later key refresh can discover
  and replace again.
- Every stored key is registered with the redactor and swept with its profile.

## Acceptance criteria

- AC-001: Saving a key for a supported local OpenAI-compatible provider
  triggers `GET {baseURL}/models` with the entered key and opens the model
  selection sheet; the key never appears in logs, diagnostics, preferences,
  config, or command arguments.
- AC-002: Saving a selection replaces only
  `providers.<providerId>.models` in the local OpenCode config, preserves all
  other file content, restarts the local server, and the picker shows exactly
  the selected ids for that provider.
- AC-003: On the first prompt after a key save, the app re-queries `/models`
  before sending, replaces the provider list with the latest chat/text result,
  reloads when changed, and sends the original prompt exactly once.
- AC-004: If the discovery query or restart fails, the prompt is still sent
  once with the previous config; no partial or corrupted config write remains.
- AC-005: Updating a key refreshes the stored copy and re-runs selection; a
  disconnect/removal deletes the stored copy, managed list, and pending state.
- AC-006: Remote profiles, unsupported providers, and hand-managed configs get
  a clear refusal/notice and no config write.
- AC-007: An empty selection or empty automatic result never writes an empty
  model list; Save is disabled with nothing selected, and an existing provider
  list stays intact.
- AC-008: Removing a key/credential restores the provider's captured prior
  model list (or removes only a provider object the app created), and editing a
  discovery-managed custom provider clears the managed override so config and
  picker stay in sync.
- AC-009: All new tests cover request/response parsing, model filtering,
  writer guards and atomicity, picker override, first-prompt delivery gating
  (including queued/offline paths), cleanup restoration, and secret lifecycle;
  the branch passes the relevant desktop/unit tests and quality checks in CI.

## What remains for the builder

- Choose module boundaries that fit the existing architecture (catalog engine
  vs a small platform service in `androidApp`), and keep feature/UI layers
  free of direct HTTP or filesystem access.
- Add the minimal safe provider metadata (`package`, sanitized `baseURL`) to the
  catalog reading path without exposing raw provider settings or keys.
- Define exact preference/secret key names following `oc.<what>.<profileId>`
  and register them with `ProfileScope`.
- Implement the new writer script/test fixtures alongside the existing
  custom-provider and OpenRouter writer tests.
- Integrate the prompt-send gate at the single prompt submission point and
  reuse the existing phone-server restart and catalog refresh paths.
