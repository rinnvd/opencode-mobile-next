package io.github.eslamasabry.oc.feature.settings.presentation

import io.github.eslamasabry.oc.engine.integrations.catalog.DiscoveredModel
import io.github.eslamasabry.oc.engine.integrations.catalog.MAX_DISCOVERY_MODELS
import io.github.eslamasabry.oc.engine.integrations.catalog.MAX_MANAGED_MODELS
import io.github.eslamasabry.oc.engine.integrations.catalog.ModelFetchRefusal
import io.github.eslamasabry.oc.engine.integrations.catalog.ModelProviderRefusal
import io.github.eslamasabry.oc.engine.integrations.catalog.ProviderDiscovery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The model picker's answers: candidates check their chat defaults, refusals keep a named notice, unknown ids drop. */
class ModelPickerFlowTest {
    private val chat = DiscoveredModel("chat-1", true)
    private val other = DiscoveredModel("chat-2", true)
    private val embedding = DiscoveredModel("embed-1", false)

    @Test
    fun `candidates become the selectable list with only known selected ids`() {
        val ui =
            ModelPickerUi(phase = ModelPickerPhase.Loading).after(
                ProviderDiscovery.Candidates(
                    listOf(chat, embedding, other),
                    listOf("chat-1", "chat-2", "no-longer-listed"),
                )
            )
        assertEquals(ModelPickerPhase.Candidates, ui.phase)
        assertEquals(listOf(chat, embedding, other), ui.models)
        assertEquals(setOf("chat-1", "chat-2"), ui.selected)
        assertNull(ui.notice)
    }

    @Test
    fun `an unsupported provider is its own notice and never a candidate list`() {
        val ui =
            ModelPickerUi().after(
                ProviderDiscovery.Unsupported(ModelProviderRefusal.UnsupportedProvider)
            )
        assertEquals(ModelPickerPhase.Failed, ui.phase)
        assertEquals(ModelPickerNotice.Unsupported, ui.notice)
        assertEquals(emptyList(), ui.models)
        assertEquals(emptySet(), ui.selected)
    }

    @Test
    fun `a failed fetch keeps Retry, and a missing key copy says so`() {
        val failed = ModelPickerUi().after(ProviderDiscovery.Failed(ModelFetchRefusal.Network))
        assertEquals(ModelPickerPhase.Failed, failed.phase)
        assertEquals(ModelPickerNotice.Failed, failed.notice)

        val missing =
            ModelPickerUi().after(ProviderDiscovery.Failed(null, missingKey = true))
        assertEquals(ModelPickerPhase.Failed, missing.phase)
        assertEquals(ModelPickerNotice.MissingKey, missing.notice)
    }

    @Test
    fun `candidates carry their hand-typed ids and a typed id is added and checked`() {
        val fromDiscovery =
            ModelPickerUi(phase = ModelPickerPhase.Loading).after(
                ProviderDiscovery.Candidates(
                    listOf(chat, DiscoveredModel("typed-1", true)),
                    listOf("chat-1", "typed-1"),
                    manual = listOf("typed-1", "gone"),
                )
            )
        assertEquals(setOf("typed-1"), fromDiscovery.manual)
        val typed = fromDiscovery.addedManual("  provider/missing-model  ")
        assertEquals(
            listOf(chat, DiscoveredModel("typed-1", true), DiscoveredModel("provider/missing-model", true)),
            typed.models,
        )
        assertEquals(setOf("chat-1", "typed-1", "provider/missing-model"), typed.selected)
        assertEquals(setOf("typed-1", "provider/missing-model"), typed.manual)
        assertEquals(typed, typed.addedManual("provider/missing-model"))
    }

    @Test
    fun `manual add works when discovery already hit its cap and stops at the managed cap`() {
        assertEquals("subq/subq-savant-1.5", manualModelId("  subq/subq-savant-1.5  "))
        val fetched =
            List(MAX_DISCOVERY_MODELS) { DiscoveredModel("m-$it", chat = true) }
        val ui =
            ModelPickerUi(
                phase = ModelPickerPhase.Candidates,
                models = fetched,
                selected = fetched.map { it.id }.toSet(),
            )
        val added = ui.addedManual("subq/subq-savant-1.5")
        assertEquals(MAX_DISCOVERY_MODELS + 1, added.models.size)
        assertEquals("subq/subq-savant-1.5", added.models.last().id)
        assertTrue("subq/subq-savant-1.5" in added.selected)
        val full =
            ModelPickerUi(
                phase = ModelPickerPhase.Candidates,
                models = List(MAX_MANAGED_MODELS) { DiscoveredModel("m-$it", chat = true) },
            )
        assertEquals(full, full.addedManual("one-more"))
    }

    @Test
    fun `manual add ignores invalid ids and checks an existing row without duplicating it`() {
        val ui = ModelPickerUi(phase = ModelPickerPhase.Candidates, models = listOf(chat))
        assertEquals(ui, ui.addedManual("bad id"))
        assertEquals(ui, ui.addedManual("bad#id"))
        assertEquals(ui, ui.addedManual("   "))
        val checked = ui.addedManual("chat-1")
        assertEquals(listOf(chat), checked.models)
        assertEquals(setOf("chat-1"), checked.selected)
        assertEquals(setOf("chat-1"), checked.manual)
    }

    @Test
    fun `no answer at all reads as a failed fetch`() {
        val ui = ModelPickerUi(phase = ModelPickerPhase.Loading).after(null)
        assertEquals(ModelPickerPhase.Failed, ui.phase)
        assertEquals(ModelPickerNotice.Failed, ui.notice)
    }
}
