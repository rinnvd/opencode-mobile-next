package io.github.eslamasabry.oc.feature.settings.presentation

import io.github.eslamasabry.oc.engine.integrations.catalog.DiscoveredModel
import io.github.eslamasabry.oc.engine.integrations.catalog.ModelFetchRefusal
import io.github.eslamasabry.oc.engine.integrations.catalog.ModelProviderRefusal
import io.github.eslamasabry.oc.engine.integrations.catalog.ProviderDiscovery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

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
    fun `no answer at all reads as a failed fetch`() {
        val ui = ModelPickerUi(phase = ModelPickerPhase.Loading).after(null)
        assertEquals(ModelPickerPhase.Failed, ui.phase)
        assertEquals(ModelPickerNotice.Failed, ui.notice)
    }
}
