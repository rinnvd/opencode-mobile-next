package io.github.eslamasabry.oc.engine.integrations.catalog

import io.github.eslamasabry.oc.core.common.Failure
import io.github.eslamasabry.oc.core.common.Outcome
import io.github.eslamasabry.oc.core.common.ids.ProfileId
import io.github.eslamasabry.oc.core.model.CatalogProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

class ProviderModelCoordinatorTest {
    private val profile = ProfileId("p1")
    private val compatible = "aisdk:@ai-sdk/openai-compatible"
    private val provider =
        CatalogProvider(
            "box",
            "Box",
            true,
            null,
            packageName = compatible,
            baseUrl = "https://llm.example.com/v1",
        )

    private class FakeStore : ProviderModelStateStore {
        val managed = mutableMapOf<String, ManagedModels>()
        val keys = mutableMapOf<String, String>()
        val prior = mutableMapOf<String, PriorModels>()
        var writes = 0

        override suspend fun read(profile: ProfileId): ProviderModelState =
            ProviderModelState(managed.toMap(), keys.toMap(), prior.toMap())

        override suspend fun writeManaged(profile: ProfileId, managed: Map<String, ManagedModels>): Outcome<Unit> {
            writes++
            this.managed.clear()
            this.managed.putAll(managed)
            return Outcome.Ok(Unit)
        }

        override suspend fun saveKey(profile: ProfileId, providerId: String, key: String): Outcome<Unit> {
            keys[providerId] = key
            return Outcome.Ok(Unit)
        }

        override suspend fun removeKey(profile: ProfileId, providerId: String): Outcome<Unit> {
            keys.remove(providerId)
            return Outcome.Ok(Unit)
        }

        override suspend fun savePrior(profile: ProfileId, prior: Map<String, PriorModels>): Outcome<Unit> {
            this.prior.clear()
            this.prior.putAll(prior)
            return Outcome.Ok(Unit)
        }

        override suspend fun removePrior(profile: ProfileId, providerId: String): Outcome<Unit> {
            prior.remove(providerId)
            return Outcome.Ok(Unit)
        }
    }

    private class FakeHttp : ModelDiscoveryHttp {
        var answer: ModelFetch = ModelFetch.Ok(listOf(DiscoveredModel("m1", true)))
        val calls = mutableListOf<Pair<String, String>>()

        override suspend fun models(baseUrl: String, key: String): ModelFetch {
            calls += baseUrl to key
            return answer
        }
    }

    private class FakeHost : ProviderModelsHost {
        var read: Pair<Int, String> = 0 to """{"exists":true,"hasModels":true,"models":{"old":{}}}"""
        var setCode: Int = 0
        var restoreCode: Int = 0
        var restart: Outcome<Unit> = Outcome.Ok(Unit)
        val sets = mutableListOf<String>()
        val restores = mutableListOf<String>()
        var reads = 0
        var restarts = 0

        override suspend fun readModels(id: String): Outcome<Pair<Int, String>> {
            reads++
            return Outcome.Ok(read)
        }

        override suspend fun setModels(input: String): Outcome<Int> {
            sets += input
            return Outcome.Ok(setCode)
        }

        override suspend fun restoreModels(input: String): Outcome<Int> {
            restores += input
            return Outcome.Ok(restoreCode)
        }

        override suspend fun restart(): Outcome<Unit> {
            restarts++
            return restart
        }
    }

    private class Fixture(
        val store: FakeStore = FakeStore(),
        val http: FakeHttp = FakeHttp(),
        val host: FakeHost = FakeHost(),
        val providers: MutableMap<String, CatalogProvider> = mutableMapOf(),
    ) {
        var local = true
        var ready = true
        var readyCalls = 0
        lateinit var coordinator: ProviderModelCoordinator

        fun build() {
            coordinator =
                ProviderModelCoordinator(
                    profile = ProfileId("p1"),
                    store = store,
                    http = http,
                    clock = object : Clock {
                        override fun now(): Instant = Instant.fromEpochMilliseconds(1000L)
                    },
                    isLocalProfile = { local },
                    host = { host },
                    fetchProvider = { providers[it] },
                    catalogReady = { _, _ ->
                        readyCalls++
                        ready
                    },
                    catalogTries = 2,
                    pollDelayMs = 0L,
                )
        }
    }

    private fun fixture(): Fixture {
        val f = Fixture()
        f.providers["box"] = provider
        f.build()
        f.http.answer = ModelFetch.Ok(listOf(DiscoveredModel("gpt-chat", true), DiscoveredModel("embed-x", false)))
        return f
    }

    @Test
    fun `key save stores the key copy, marks pending and returns chat defaults`() = runTest {
        val f = fixture()
        val result = f.coordinator.connect("box", "sk-secret")
        assertTrue(result is ProviderDiscovery.Candidates)
        result as ProviderDiscovery.Candidates
        assertEquals(listOf("gpt-chat"), result.selected)
        assertEquals("sk-secret", f.store.keys["box"])
        val entry = f.store.managed.getValue("box")
        assertTrue(entry.pendingFirstPrompt)
        assertEquals(compatible, entry.packageName)
        assertEquals("https://llm.example.com/v1", entry.baseUrl)
        assertEquals("sk-secret", f.http.calls.single().second)
        assertNull(f.coordinator.notice.value)
    }

    @Test
    fun `a declared custom provider absent from the catalog is discovered and rechecked from its saved address`() =
        runTest {
            val f = Fixture()
            f.providers.clear()
            f.build()
            val fallback =
                CatalogProvider(
                    "my-box",
                    "My box",
                    true,
                    null,
                    packageName = CUSTOM_PROVIDER_PACKAGE,
                    baseUrl = "https://llm.example.com/v1",
                )
            f.http.answer = ModelFetch.Ok(listOf(DiscoveredModel("first", true)))
            assertTrue(f.coordinator.connect("my-box", "sk-secret", fallback) is ProviderDiscovery.Candidates)
            assertEquals("https://llm.example.com/v1", f.http.calls.single().first)

            f.http.answer = ModelFetch.Ok(listOf(DiscoveredModel("second", true)))
            assertTrue(f.coordinator.refresh("my-box") is ProviderDiscovery.Candidates)
            assertEquals("https://llm.example.com/v1", f.http.calls.last().first)

            assertEquals(ProviderPromptRefresh.RetryAfterReconnect, f.coordinator.beforePrompt())
            assertEquals("https://llm.example.com/v1", f.http.calls.last().first)
            assertEquals(listOf("second"), f.store.managed.getValue("my-box").models)
        }

    @Test
    fun `refresh uses the declared provider when the catalog has no row and no managed entry is stored yet`() =
        runTest {
            val f = Fixture()
            f.providers.clear()
            f.build()
            f.store.keys["my-box"] = "sk-secret"
            val fallback =
                CatalogProvider(
                    "my-box",
                    "My box",
                    true,
                    null,
                    packageName = CUSTOM_PROVIDER_PACKAGE,
                    baseUrl = "https://llm.example.com/v1",
                )
            f.http.answer = ModelFetch.Ok(listOf(DiscoveredModel("first", true)))
            assertTrue(f.coordinator.refresh("my-box", fallback) is ProviderDiscovery.Candidates)
            assertEquals("https://llm.example.com/v1", f.http.calls.single().first)
        }

    @Test
    fun `unsupported provider keeps only the key copy and marks nothing pending`() = runTest {
        val f = fixture()
        f.providers["box"] = provider.copy(packageName = "aisdk:some-other")
        val result = f.coordinator.connect("box", "sk-secret")
        assertEquals(ProviderDiscovery.Unsupported(ModelProviderRefusal.UnsupportedProvider), result)
        assertEquals("sk-secret", f.store.keys["box"])
        assertTrue(f.store.managed.isEmpty())
        assertTrue(f.http.calls.isEmpty())
    }

    @Test
    fun `a failed query keeps pending for the first prompt and reports a refusal`() = runTest {
        val f = fixture()
        f.http.answer = ModelFetch.Refused(ModelFetchRefusal.Unauthorized)
        val result = f.coordinator.connect("box", "sk-secret")
        assertEquals(ProviderDiscovery.Failed(ModelFetchRefusal.Unauthorized), result)
        assertTrue(f.store.managed.getValue("box").pendingFirstPrompt)
        assertEquals(ProviderModelNoticeKind.CouldNotCheckModels, f.coordinator.notice.value?.kind)
        assertFalse("sk-secret" in f.coordinator.notice.value.toString())
    }

    @Test
    fun `saving a selection writes the models, remembers prior once, restarts and waits for catalog`() =
        runTest {
            val f = fixture()
            f.coordinator.connect("box", "sk-secret")
            val saved = f.coordinator.saveSelection("box", listOf("m1", "m2"))
            assertEquals(ProviderModelSave.Saved, saved)
            assertEquals(1, f.host.sets.size)
            assertEquals(ProviderModelsScript.setInput("box", listOf("m1", "m2")), f.host.sets.single())
            assertEquals(listOf("m1", "m2"), f.store.managed.getValue("box").models)
            assertTrue(f.store.managed.getValue("box").pendingFirstPrompt)
            assertTrue(f.store.prior.containsKey("box"))
            assertEquals(1, f.host.restarts)
            assertEquals(1, f.readyCalls)

            f.ready = false
            assertEquals(ProviderModelSave.SavedNotLoaded, f.coordinator.saveSelection("box", listOf("m3")))
            assertEquals(2, f.host.restarts)
        }

    @Test
    fun `an empty selection or invalid ids never calls the writer`() = runTest {
        val f = fixture()
        assertEquals(ProviderModelSave.EmptySelection, f.coordinator.saveSelection("box", emptyList()))
        assertEquals(
            ProviderModelSave.Refused(ProviderModelRefusal.InvalidSelection),
            f.coordinator.saveSelection("box", listOf("bad id")),
        )
        assertTrue(f.host.sets.isEmpty())
        assertTrue(f.host.restores.isEmpty())
        assertTrue(f.host.reads == 0)
        assertTrue(f.store.managed.isEmpty())
        assertTrue(f.store.prior.isEmpty())
    }

    @Test
    fun `writer refusals map to stable reasons and leave the store unchanged`() = runTest {
        val f = fixture()
        for ((code, reason) in listOf(
            25 to ProviderModelRefusal.HandManaged,
            22 to ProviderModelRefusal.Unsafe,
            23 to ProviderModelRefusal.Busy,
            24 to ProviderModelRefusal.Changed,
            20 to ProviderModelRefusal.NotSetUp,
            21 to ProviderModelRefusal.Unreadable,
            26 to ProviderModelRefusal.Failed,
        )) {
            f.host.setCode = code
            assertEquals(
                ProviderModelSave.Refused(reason),
                f.coordinator.saveSelection("box", listOf("m1")),
            )
            assertTrue(f.store.managed.isEmpty(), "managed is not written on refusal $code")
            assertTrue(f.store.prior.isEmpty(), "prior is not written on refusal $code")
            assertEquals(0, f.host.restarts)
        }
        f.host.setCode = 0
        f.host.read = 25 to ""
        assertEquals(
            ProviderModelSave.Refused(ProviderModelRefusal.HandManaged),
            f.coordinator.saveSelection("box", listOf("m1")),
        )
    }

    @Test
    fun `a not local profile refuses saving before any writer call`() = runTest {
        val f = fixture()
        f.local = false
        assertEquals(
            ProviderModelSave.Refused(ProviderModelRefusal.NotLocal),
            f.coordinator.saveSelection("box", listOf("m1")),
        )
        assertTrue(f.host.sets.isEmpty())
    }

    @Test
    fun `refresh uses the stored key copy and never writes`() = runTest {
        val f = fixture()
        assertEquals(
            ProviderDiscovery.Failed(null, missingKey = true),
            f.coordinator.refresh("box"),
        )
        f.coordinator.connect("box", "sk-secret")
        val fetched = f.coordinator.refresh("box")
        assertTrue(fetched is ProviderDiscovery.Candidates)
        assertEquals(2, f.http.calls.size)
        assertTrue(f.host.sets.isEmpty())
        assertEquals(setOf("box"), f.coordinator.keys())
    }

    @Test
    fun `save remembers hand-typed ids and the first prompt keeps them without rewriting`() = runTest {
        val f = fixture()
        f.coordinator.connect("box", "sk-secret")
        f.coordinator.saveSelection("box", listOf("gpt-chat", "manual-chat"), listOf("manual-chat"))
        assertEquals(listOf("manual-chat"), f.store.managed.getValue("box").manualModels)
        f.host.sets.clear()
        f.host.restarts = 0
        assertEquals(ProviderPromptRefresh.Proceed, f.coordinator.beforePrompt())
        assertFalse(f.store.managed.getValue("box").pendingFirstPrompt)
        assertTrue(f.host.sets.isEmpty())
        assertEquals(0, f.host.restarts)
        assertEquals(listOf("gpt-chat", "manual-chat"), f.store.managed.getValue("box").models)
        assertEquals(listOf("manual-chat"), f.store.managed.getValue("box").manualModels)
    }

    @Test
    fun `first prompt keeps hand-typed ids while replacing changed discovered models`() = runTest {
        val f = fixture()
        f.coordinator.connect("box", "sk-secret")
        f.coordinator.saveSelection("box", listOf("old-model", "my-manual"), listOf("my-manual"))
        f.host.sets.clear()
        f.host.restarts = 0
        f.http.answer =
            ModelFetch.Ok(listOf(DiscoveredModel("new-a", true), DiscoveredModel("new-b", true)))
        assertEquals(ProviderPromptRefresh.RetryAfterReconnect, f.coordinator.beforePrompt())
        assertEquals(
            ProviderModelsScript.setInput("box", listOf("my-manual", "new-a", "new-b")),
            f.host.sets.single(),
        )
        assertEquals(listOf("my-manual", "new-a", "new-b"), f.store.managed.getValue("box").models)
        assertEquals(listOf("my-manual"), f.store.managed.getValue("box").manualModels)
    }

    @Test
    fun `refresh lists saved hand-typed ids beside fetched models and keeps them selected`() = runTest {
        val f = fixture()
        f.coordinator.connect("box", "sk-secret")
        f.coordinator.saveSelection("box", listOf("gpt-chat", "my-manual"), listOf("my-manual"))
        val refreshed = f.coordinator.refresh("box") as ProviderDiscovery.Candidates
        assertEquals(
            listOf(
                DiscoveredModel("my-manual", true),
                DiscoveredModel("gpt-chat", true),
                DiscoveredModel("embed-x", false),
            ),
            refreshed.models,
        )
        assertEquals(listOf("my-manual", "gpt-chat"), refreshed.selected)
        assertEquals(listOf("my-manual"), refreshed.manual)
    }

    @Test
    fun `refresh keeps a hand-typed id beside a discovery list at its cap`() = runTest {
        val f = fixture()
        f.coordinator.connect("box", "sk-secret")
        f.coordinator.saveSelection("box", listOf("gpt-chat", "typed-manual"), listOf("typed-manual"))
        val many = (0 until MAX_DISCOVERY_MODELS).map { DiscoveredModel("m-$it", it == 0) }
        f.http.answer = ModelFetch.Ok(many)
        val refreshed = f.coordinator.refresh("box") as ProviderDiscovery.Candidates
        assertEquals(MAX_DISCOVERY_MODELS + 1, refreshed.models.size)
        assertEquals("typed-manual", refreshed.models.first().id)
        assertTrue("typed-manual" in refreshed.selected)
        assertEquals(listOf("typed-manual"), refreshed.manual)
    }

    @Test
    fun `first prompt keeps a hand-typed id even when discovery returns no chat models`() = runTest {
        val f = fixture()
        f.coordinator.connect("box", "sk-secret")
        f.coordinator.saveSelection("box", listOf("gpt-chat", "my-manual"), listOf("my-manual"))
        f.host.sets.clear()
        f.host.restarts = 0
        f.http.answer = ModelFetch.Ok(listOf(DiscoveredModel("embed-x", false)))
        assertEquals(ProviderPromptRefresh.RetryAfterReconnect, f.coordinator.beforePrompt())
        assertEquals(ProviderModelsScript.setInput("box", listOf("my-manual")), f.host.sets.single())
        assertEquals(listOf("my-manual"), f.store.managed.getValue("box").models)
        assertEquals(listOf("my-manual"), f.store.managed.getValue("box").manualModels)
        assertFalse(f.store.managed.getValue("box").pendingFirstPrompt)
    }

    @Test
    fun `saving accepts more than the discovery fetch cap but not the managed cap`() = runTest {
        val f = fixture()
        val overFetch = (0 until MAX_DISCOVERY_MODELS + 1).map { "m-$it" }
        assertEquals(ProviderModelSave.Saved, f.coordinator.saveSelection("box", overFetch))
        assertEquals(overFetch, f.store.managed.getValue("box").models)
        val tooMany = (0..MAX_MANAGED_MODELS).map { "m-$it" }
        assertEquals(
            ProviderModelSave.Refused(ProviderModelRefusal.InvalidSelection),
            f.coordinator.saveSelection("box", tooMany),
        )
    }

    @Test
    fun `first prompt with an unchanged list clears pending and never writes or restarts`() = runTest {
        val f = fixture()
        f.coordinator.connect("box", "sk-secret")
        f.coordinator.saveSelection("box", listOf("gpt-chat"))
        f.host.sets.clear()
        f.host.restarts = 0
        f.readyCalls = 0
        assertEquals(ProviderPromptRefresh.Proceed, f.coordinator.beforePrompt())
        assertFalse(f.store.managed.getValue("box").pendingFirstPrompt)
        assertTrue(f.host.sets.isEmpty())
        assertEquals(0, f.host.restarts)
        assertEquals(ProviderPromptRefresh.Proceed, f.coordinator.beforePrompt())
    }

    @Test
    fun `first prompt with a changed list replaces models, restarts and asks to retry after reconnect`() =
        runTest {
            val f = fixture()
            f.coordinator.connect("box", "sk-secret")
            f.coordinator.saveSelection("box", listOf("old-model"))
            f.host.sets.clear()
            f.host.restarts = 0
            f.http.answer =
                ModelFetch.Ok(listOf(DiscoveredModel("new-a", true), DiscoveredModel("new-b", true)))
            assertEquals(ProviderPromptRefresh.RetryAfterReconnect, f.coordinator.beforePrompt())
            assertEquals(ProviderModelsScript.setInput("box", listOf("new-a", "new-b")), f.host.sets.single())
            assertEquals(listOf("new-a", "new-b"), f.store.managed.getValue("box").models)
            assertFalse(f.store.managed.getValue("box").pendingFirstPrompt)
            assertEquals(1, f.host.restarts)
            assertEquals(ProviderPromptRefresh.Proceed, f.coordinator.beforePrompt())
        }

    @Test
    fun `first prompt with an empty chat list never overwrites and clears pending`() = runTest {
        val f = fixture()
        f.coordinator.connect("box", "sk-secret")
        f.coordinator.saveSelection("box", listOf("m1"))
        f.host.sets.clear()
        f.http.answer = ModelFetch.Ok(listOf(DiscoveredModel("embed-only", false)))
        assertEquals(ProviderPromptRefresh.Proceed, f.coordinator.beforePrompt())
        assertTrue(f.host.sets.isEmpty())
        assertEquals(listOf("m1"), f.store.managed.getValue("box").models)
        assertFalse(f.store.managed.getValue("box").pendingFirstPrompt)
        assertEquals(ProviderModelNoticeKind.ModelsNotUpdated, f.coordinator.notice.value?.kind)
    }

    @Test
    fun `first prompt network failure keeps pending once and clears it on the second failure`() = runTest {
        val f = fixture()
        f.coordinator.connect("box", "sk-secret")
        f.coordinator.saveSelection("box", listOf("m1"))
        f.http.answer = ModelFetch.Refused(ModelFetchRefusal.Network)
        assertEquals(ProviderPromptRefresh.Proceed, f.coordinator.beforePrompt())
        assertTrue(f.store.managed.getValue("box").pendingFirstPrompt)
        assertEquals(0, f.store.managed.getValue("box").retriesLeft)
        assertEquals(ProviderPromptRefresh.Proceed, f.coordinator.beforePrompt())
        assertFalse(f.store.managed.getValue("box").pendingFirstPrompt)
        assertEquals(ProviderModelNoticeKind.CouldNotCheckModels, f.coordinator.notice.value?.kind)
        assertEquals(listOf("m1"), f.store.managed.getValue("box").models)
    }

    @Test
    fun `first prompt permanent refusal clears pending at once and keeps the list`() = runTest {
        val f = fixture()
        f.coordinator.connect("box", "sk-secret")
        f.coordinator.saveSelection("box", listOf("m1"))
        f.host.sets.clear()
        val restarts = f.host.restarts
        f.http.answer = ModelFetch.Refused(ModelFetchRefusal.Unauthorized)
        assertEquals(ProviderPromptRefresh.Proceed, f.coordinator.beforePrompt())
        assertFalse(f.store.managed.getValue("box").pendingFirstPrompt)
        assertEquals(listOf("m1"), f.store.managed.getValue("box").models)
        assertEquals(ProviderModelNoticeKind.CouldNotCheckModels, f.coordinator.notice.value?.kind)
        assertTrue(f.host.sets.isEmpty())
        assertEquals(restarts, f.host.restarts)
    }

    @Test
    fun `first prompt stops on a hand-managed settings file and on an unsupported provider`() = runTest {
        val f = fixture()
        f.coordinator.connect("box", "sk-secret")
        f.coordinator.saveSelection("box", listOf("old"))
        f.host.setCode = 25
        f.http.answer = ModelFetch.Ok(listOf(DiscoveredModel("new", true)))
        assertEquals(ProviderPromptRefresh.Proceed, f.coordinator.beforePrompt())
        assertFalse(f.store.managed.getValue("box").pendingFirstPrompt)
        assertEquals(listOf("old"), f.store.pendingModelsForTest())
        assertEquals(ProviderModelNoticeKind.ModelsNotUpdated, f.coordinator.notice.value?.kind)

        f.host.setCode = 0
        f.coordinator.saveSelection("box", listOf("old"))
        f.providers["box"] = provider.copy(packageName = "aisdk:unknown")
        assertEquals(ProviderPromptRefresh.Proceed, f.coordinator.beforePrompt())
        assertFalse(f.store.managed.getValue("box").pendingFirstPrompt)
    }

    private fun FakeStore.pendingModelsForTest(): List<String> = managed.getValue("box").models

    @Test
    fun `removing a key restores the prior entry and clears key, managed and prior`() = runTest {
        val f = fixture()
        f.coordinator.connect("box", "sk-secret")
        f.coordinator.saveSelection("box", listOf("m1"))
        val cleanup = f.coordinator.keyRemoved("box")
        assertEquals(ProviderCleanup.Restored, cleanup)
        assertTrue(f.store.keys.isEmpty())
        assertTrue(f.store.managed.isEmpty())
        assertTrue(f.store.prior.isEmpty())
        val input = f.host.restores.single()
        assertTrue(""""expect":["m1"]""" in input)
        assertTrue(""""existed":true""" in input)
        assertTrue(""""hadModels":true""" in input)
        assertTrue(""""old":{}""" in input)
    }

    @Test
    fun `removing a key removes an app-created provider entry and a failed restore keeps state`() = runTest {
        val f = fixture()
        f.host.read = 0 to """{"exists":false,"hasModels":false}"""
        f.coordinator.connect("box", "sk-secret")
        f.coordinator.saveSelection("box", listOf("m1"))
        assertEquals(ProviderCleanup.Restored, f.coordinator.keyRemoved("box"))
        assertTrue(""""existed":false""" in f.host.restores.single())

        val g = fixture()
        g.host.read = 0 to """{"exists":false,"hasModels":false}"""
        g.coordinator.connect("box", "sk-secret")
        g.coordinator.saveSelection("box", listOf("m1"))
        g.host.restoreCode = 24
        assertEquals(
            ProviderCleanup.NotRestored(ProviderModelRefusal.Changed),
            g.coordinator.keyRemoved("box"),
        )
        assertTrue(g.store.managed.containsKey("box"))
        assertTrue(g.store.prior.containsKey("box"))
        assertTrue(g.store.keys.isEmpty())
    }

    @Test
    fun `removing a provider without a key still cleans managed state`() = runTest {
        val f = fixture()
        f.coordinator.connect("box", "sk-secret")
        f.coordinator.saveSelection("box", listOf("m1"))
        assertEquals(ProviderCleanup.Restored, f.coordinator.providerRemoved("box"))
        assertTrue(f.store.managed.isEmpty())
        assertTrue(f.store.prior.isEmpty())
    }

    @Test
    fun `editing a custom provider clears its managed list and prior but keeps the key copy`() = runTest {
        val f = fixture()
        f.coordinator.connect("box", "sk-secret")
        f.coordinator.saveSelection("box", listOf("m1"))
        f.coordinator.providerEdited("box")
        assertEquals("sk-secret", f.store.keys["box"])
        assertTrue(f.store.managed.isEmpty())
        assertTrue(f.store.prior.isEmpty())
        assertTrue(f.host.restores.isEmpty())
    }

    @Test
    fun `keys never enter the encoded preferences or any coordinator label`() = runTest {
        val f = fixture()
        val secret = "sk-very-secret-value"
        f.coordinator.connect("box", secret)
        f.coordinator.saveSelection("box", listOf("m1"))
        val prefs = encodeManagedModels(f.store.managed)
        assertFalse(secret in prefs)
        assertFalse(secret in f.coordinator.notice.value.toString())
        assertFalse(secret in f.coordinator.keys().toString())
        val resumed = parseManagedModels(prefs)
        assertEquals(listOf("m1"), resumed.getValue("box").models)
    }

    @Test
    fun `managed map exposes only non-empty managed lists`() = runTest {
        val f = fixture()
        f.coordinator.connect("box", "sk")
        assertTrue(f.coordinator.managedMap().isEmpty())
        f.coordinator.saveSelection("box", listOf("m1"))
        assertEquals(mapOf("box" to listOf("m1")), f.coordinator.managedMap())
        assertEquals(listOf("m1"), f.coordinator.managed("box"))
    }
}
