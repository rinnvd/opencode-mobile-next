package io.github.eslamasabry.oc.engine.integrations.catalog

import io.github.eslamasabry.oc.core.common.Failure
import io.github.eslamasabry.oc.core.common.NetworkWhy
import io.github.eslamasabry.oc.core.common.Outcome
import io.github.eslamasabry.oc.core.common.ids.ProfileId
import io.github.eslamasabry.oc.core.domain.IntegrationCredentialGateway
import io.github.eslamasabry.oc.core.domain.ServerGateway
import io.github.eslamasabry.oc.core.domain.ServerOperationsGateway
import io.github.eslamasabry.oc.core.domain.capabilities.ServerCapabilities
import io.github.eslamasabry.oc.core.model.CatalogProvider
import io.github.eslamasabry.oc.core.model.IntegrationConnectionInfo
import io.github.eslamasabry.oc.core.model.IntegrationInfo
import io.github.eslamasabry.oc.core.model.IntegrationMethodInfo
import io.github.eslamasabry.oc.core.model.ServerLocation
import io.github.eslamasabry.oc.core.testing.FakeOperationsGateway
import io.github.eslamasabry.oc.core.testing.FakeServerGateway
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Provider model discovery lifecycle through [LibrarySession]: remembered key ids, discovery after a key save,
 * saving/refreshing through the port, and cleanup on disconnect, credential removal, provider edit and provider
 * removal, including a restore the settings file refused.
 */
class LibraryProviderModelsTest {
    private val profile = ProfileId("p1")
    private val candidates =
        ProviderDiscovery.Candidates(
            listOf(DiscoveredModel("chat-1", true), DiscoveredModel("embed-1", false)),
            listOf("chat-1"),
        )

    private class Port : ProviderModelsPort {
        val connected = mutableListOf<Pair<String, String>>()
        val fallbacks = mutableListOf<CatalogProvider?>()
        val saved = mutableListOf<Pair<String, List<String>>>()
        val savedManual = mutableListOf<List<String>>()
        val refreshed = mutableListOf<String>()
        val refreshFallbacks = mutableListOf<CatalogProvider?>()
        val keyRemovals = mutableListOf<String>()
        val providerRemovals = mutableListOf<String>()
        val edited = mutableListOf<String>()
        var keys: Set<String> = emptySet()
        var connectAnswer: ProviderDiscovery = ProviderDiscovery.Candidates(emptyList(), emptyList())
        var saveAnswer: ProviderModelSave = ProviderModelSave.Saved
        var cleanup: ProviderCleanup = ProviderCleanup.Restored
        var throwCleanup = false
        var managedAnswer: List<String>? = null

        override suspend fun connect(
            providerId: String,
            key: String,
            fallback: CatalogProvider?,
        ): ProviderDiscovery {
            connected += providerId to key
            fallbacks += fallback
            keys = keys + providerId
            return connectAnswer
        }

        override suspend fun refresh(providerId: String, fallback: CatalogProvider?): ProviderDiscovery {
            refreshed += providerId
            refreshFallbacks += fallback
            return connectAnswer
        }

        override suspend fun saveSelection(providerId: String, ids: List<String>): ProviderModelSave =
            saveSelection(providerId, ids, emptyList())

        override suspend fun saveSelection(
            providerId: String,
            ids: List<String>,
            manualIds: List<String>,
        ): ProviderModelSave {
            saved += providerId to ids
            savedManual += manualIds
            return saveAnswer
        }

        override suspend fun keyRemoved(providerId: String): ProviderCleanup = cleanupStep(keyRemovals, providerId)

        override suspend fun providerRemoved(providerId: String): ProviderCleanup =
            cleanupStep(providerRemovals, providerId)

        override suspend fun providerEdited(providerId: String) {
            edited += providerId
        }

        private fun cleanupStep(log: MutableList<String>, providerId: String): ProviderCleanup {
            log += providerId
            if (throwCleanup) throw IllegalStateException("secret store unavailable")
            keys = keys - providerId
            return cleanup
        }

        override suspend fun keys(): Set<String> = keys

        override suspend fun managed(providerId: String): List<String>? = managedAnswer
    }

    private class Ops(
        var rows: Outcome<ImmutableList<IntegrationInfo>>,
    ) : FakeOperationsGateway() {
        var disconnectAnswer: Outcome<Unit> = Outcome.Ok(Unit)
        var disconnects = 0

        override suspend fun integrations(): Outcome<ImmutableList<IntegrationInfo>> = rows

        override suspend fun disconnectIntegration(integration: IntegrationInfo): Outcome<Unit> {
            disconnects++
            return disconnectAnswer
        }
    }

    private class FacetGateway(private val base: FakeServerGateway = FakeServerGateway()) :
        ServerGateway by base, IntegrationCredentialGateway {
        var removals = 0
        var renames = 0

        override suspend fun renameCredential(id: String, label: String): Outcome<Unit> {
            renames++
            return Outcome.Ok(Unit)
        }

        override suspend fun activateCredential(id: String): Outcome<Unit> = Outcome.Ok(Unit)

        override suspend fun removeCredential(id: String): Outcome<Unit> {
            removals++
            return Outcome.Ok(Unit)
        }
    }

    private class Host(
        var readAnswer: Outcome<Pair<Int, String>> = Outcome.Ok(0 to ""),
        var writeAnswer: Outcome<Int> = Outcome.Ok(0),
        var removeAnswer: Outcome<Int> = Outcome.Ok(0),
    ) : CustomProviderHost {
        override suspend fun write(declaration: CustomProviderDeclaration): Outcome<Int> = writeAnswer

        override suspend fun read(): Outcome<Pair<Int, String>> = readAnswer

        override suspend fun remove(id: String): Outcome<Int> = removeAnswer

        override suspend fun restart(): Outcome<Unit> = Outcome.Ok(Unit)
    }

    private fun row(id: String) =
        IntegrationInfo(
            id,
            id,
            persistentListOf(
                IntegrationMethodInfo(
                    "key",
                    null,
                    "Manually enter API Key",
                    persistentListOf(),
                    persistentListOf(),
                    persistentMapOf(),
                )
            ),
            persistentListOf(),
            0,
        )

    private fun declaredLine(id: String = "my-box"): String =
        """{"id":"$id","appShaped":true,"name":"My box","baseURL":"https://llm.example.com/v1","models":["old-model"]}"""

    private fun listing(vararg ids: String): Outcome<ImmutableList<IntegrationInfo>> =
        Outcome.Ok(ids.map(::row).toImmutableList())

    private fun TestScope.session(
        port: ProviderModelsPort?,
        ops: Ops,
        host: CustomProviderHost? = null,
        server: ServerGateway = FakeServerGateway(),
        credentials: Boolean = false,
    ): LibrarySession {
        val source =
            object : LibrarySource {
                override val profile = ProfileId("p1")
                override val origin = "http://127.0.0.1:4096"
                override val location = ServerLocation.Default
                override val capabilities =
                    ServerCapabilities(
                        serverCatalog = true,
                        customProviders = host != null,
                        integrationCredentials = credentials,
                    )
                override val server: ServerGateway = server
                override val operations: ServerOperationsGateway = ops
                override val customProviders = host
                override fun current() = true
            }
        val recovery =
            object : LibraryRecoveryStore {
                override suspend fun read(): Outcome<String?> = Outcome.Ok(null)

                override suspend fun write(json: String): Outcome<Unit> = Outcome.Ok(Unit)
            }
        return LibrarySession(
            { source },
            recovery,
            backgroundScope,
            Clock.System,
            providerModels = { id -> port?.takeIf { id == profile } },
        )
    }

    @Test
    fun `key save discovery remembers the key id and a refresh lists stored keys`() = runTest {
        val port = Port().apply { connectAnswer = candidates }
        val library = session(port, Ops(listing("box")))
        val answer = library.discoverAfterKeySave("box", "sk-test")
        assertEquals(candidates, answer)
        assertEquals(listOf("box" to "sk-test"), port.connected)
        assertTrue("box" in library.state.value.modelKeys)

        port.keys = setOf("box", "other")
        library.refresh()
        assertEquals(setOf("box", "other"), library.state.value.modelKeys)
    }

    @Test
    fun `key save discovery passes the declared entry when the catalog has no provider row`() = runTest {
        val port = Port()
        val line =
            """{"id":"my-box","appShaped":true,"name":"My box","baseURL":"https://llm.example.com/v1","models":[]}"""
        val host = Host(readAnswer = Outcome.Ok(0 to line))
        val library = session(port, Ops(listing()), host)
        library.refresh()

        library.discoverAfterKeySave("my-box", "sk-test")
        assertEquals(listOf("my-box" to "sk-test"), port.connected)
        val fallback = port.fallbacks.single()
        assertEquals("my-box", fallback?.id)
        assertEquals("My box", fallback?.name)
        assertEquals(CUSTOM_PROVIDER_PACKAGE, fallback?.packageName)
        assertEquals("https://llm.example.com/v1", fallback?.baseUrl)

        library.refreshModels("my-box")
        assertEquals(listOf("my-box"), port.refreshed)
        assertEquals(fallback, port.refreshFallbacks.single())
    }

    @Test
    fun `save and refresh delegate to the port, and no port refuses without touching config`() = runTest {
        val port = Port().apply {
            connectAnswer = candidates
            managedAnswer = listOf("m1", "m2")
        }
        val library = session(port, Ops(listing("box")))
        assertEquals(ProviderModelSave.Saved, library.saveModels("box", listOf("m1", "m2")))
        assertEquals(listOf("box" to listOf("m1", "m2")), port.saved)
        assertEquals(candidates, library.refreshModels("box"))
        assertEquals(listOf("box"), port.refreshed)
        assertEquals(listOf("m1", "m2"), library.providerManagedModels("box"))

        val absent = session(null, Ops(listing("box")))
        assertEquals(
            ProviderModelSave.Refused(ProviderModelRefusal.Unavailable),
            absent.saveModels("box", listOf("m1")),
        )
        assertNull(absent.refreshModels("box"))
        assertNull(absent.discoverAfterKeySave("box", "sk-test"))
        assertNull(absent.providerManagedModels("box"))
    }

    @Test
    fun `save passes hand-typed ids separately so the first-prompt recheck can keep them`() = runTest {
        val port = Port().apply { connectAnswer = candidates }
        val library = session(port, Ops(listing("box")))
        assertEquals(
            ProviderModelSave.Saved,
            library.saveModels("box", listOf("chat-1", "typed-model"), listOf("typed-model")),
        )
        assertEquals(listOf("box" to listOf("chat-1", "typed-model")), port.saved)
        assertEquals(listOf(listOf("typed-model")), port.savedManual)
    }

    @Test
    fun `disconnect cleans up the stored key only when the server accepted it`() = runTest {
        val port = Port().apply { keys = setOf("box") }
        val ops = Ops(listing("box"))
        val library = session(port, ops)
        library.refresh()
        assertTrue("box" in library.state.value.modelKeys)

        assertEquals(Outcome.Ok(Unit), library.disconnect(row("box")))
        assertEquals(listOf("box"), port.keyRemovals)
        assertTrue("box" !in library.state.value.modelKeys)

        port.keys = setOf("box")
        port.keyRemovals.clear()
        ops.disconnectAnswer = Outcome.Failed(Failure.Network(NetworkWhy.Refused))
        assertTrue(library.disconnect(row("box")) is Outcome.Failed)
        assertTrue(port.keyRemovals.isEmpty())
    }

    @Test
    fun `credential removal cleans up the key, rename does not`() = runTest {
        val port = Port().apply { keys = setOf("box") }
        val ops = Ops(listing("box"))
        val connected =
            row("box")
                .copy(
                    connections = persistentListOf(IntegrationConnectionInfo("credential", "c-1", "", null)),
                    connectionCount = 1,
                )
        ops.rows = Outcome.Ok(persistentListOf(connected))
        val gateway = FacetGateway()
        val library = session(port, ops, server = gateway, credentials = true)
        library.refresh()

        assertEquals(Outcome.Ok(Unit), library.credential("c-1", "rename", "Label"))
        assertEquals(1, gateway.renames)
        assertTrue(port.keyRemovals.isEmpty())

        assertEquals(Outcome.Ok(Unit), library.credential("c-1", "remove"))
        assertEquals(1, gateway.removals)
        assertEquals(listOf("box"), port.keyRemovals)
    }

    @Test
    fun `editing a custom provider clears the override and removing it restores the prior entry`() = runTest {
        val port = Port().apply { keys = setOf("my-box") }
        val host = Host(readAnswer = Outcome.Ok(0 to declaredLine()))
        val ops = Ops(listing("openai"))
        val library = session(port, ops, host)

        val draft = CustomProviderDraft("My box", "my-box", "https://llm.example.com/v1", "m1")
        assertEquals(CustomProviderOutcome.SavedNotLoaded, library.editCustomProvider("my-box", draft))
        assertEquals(listOf("my-box"), port.edited)

        assertEquals(CustomProviderOutcome.RemovedNotRestarted, library.removeCustomProvider("my-box"))
        assertEquals(listOf("my-box"), port.providerRemovals)
        assertTrue("my-box" !in library.state.value.modelKeys)
        assertEquals(0, ops.disconnects, "a row with no connection has no key to disconnect")
    }

    @Test
    fun `a cleanup the file refused and a thrown cleanup both surface the failed notice`() = runTest {
        val port = Port().apply { keys = setOf("box") }
        val ops = Ops(listing("box"))
        val library = session(port, ops)
        library.refresh()

        port.cleanup = ProviderCleanup.NotRestored(ProviderModelRefusal.Failed)
        library.disconnect(row("box"))
        assertEquals(LibraryNotice.Failed, library.state.value.notice)

        library.clearNotice()
        port.cleanup = ProviderCleanup.Restored
        port.throwCleanup = true
        library.disconnect(row("box"))
        assertEquals(LibraryNotice.Failed, library.state.value.notice)
    }
}
