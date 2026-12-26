package io.github.eslamasabry.oc.engine.delivery

import io.github.eslamasabry.oc.core.common.Outcome
import io.github.eslamasabry.oc.core.common.ids.ProfileId
import io.github.eslamasabry.oc.engine.delivery.port.PromptPreflightResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The delivery-time gate that keeps the first prompt after a key save queued until the restarted server is up. */
class PromptPreflightTest {
    private fun delivery(
        w: World,
        preflight: suspend (ProfileId) -> PromptPreflightResult,
    ): PromptDelivery =
        PromptDelivery(
            w.connection,
            w.queue,
            w.journals,
            Facts(),
            Stops(),
            w.clock,
            w.test.backgroundScope,
            preflight = { preflight(P1) },
        )

    @Test
    fun `RetryAfterReconnect queues the prompt without a request, a receipt or a bubble`() = runTest {
        val w = World(Disk(), this)
        var calls = 0
        val d = delivery(w) {
            calls++
            PromptPreflightResult.RetryAfterReconnect
        }
        assertIs<Outcome.Ok<LocalSendId>>(d.send(req("hello")))
        testScheduler.runCurrent()

        assertEquals(1, calls)
        assertTrue(w.link.attempts.isEmpty(), "the link never saw the prompt")
        assertTrue(w.link.lookups.isEmpty(), "no receipt lookup was made")
        assertEquals(listOf("hello"), w.queue.entries().map { it.text })
        assertEquals(0, w.queue.reviewCount(P1), "the online marker is gone")
        assertTrue(d.pending.value.isEmpty(), "the optimistic bubble left")
        assertNull(d.localTurns.value[REF])
        assertTrue(d.unconfirmedTexts(REF).isEmpty())
        val queued = assertIs<SendOutcome.Queued>(d.outcomes.value.single())
        assertEquals(w.queue.entries().single().id, queued.entryId)
        assertNull(w.queue.entries().single().dispatchedAt, "the queued entry is unsent")

        // The restarted server's connection calls the same gate again; it now passes and the queue sends once.
        w.link.capabilities = w.link.capabilities.copy(offlinePromptQueue = true)
        val detach = w.queue.attachPreflight(P1) { PromptPreflightResult.Pass }
        w.queue.flush()
        testScheduler.runCurrent()
        detach()
        assertEquals(listOf("hello"), w.link.deliveredTexts())
        assertTrue(w.queue.entries().isEmpty(), "the sent entry left the queue")
        w.queue.flush()
        testScheduler.runCurrent()
        assertEquals(1, w.link.attempts.size, "a later flush never sends it twice")
    }

    @Test
    fun `Pass keeps the normal send path and calls the gate once per attempt`() = runTest {
        val w = World(Disk(), this)
        var calls = 0
        val d = delivery(w) {
            calls++
            PromptPreflightResult.Pass
        }
        val localId = (d.send(req("hello")) as Outcome.Ok).value
        testScheduler.runCurrent()

        assertEquals(1, calls)
        assertEquals(listOf("hello"), w.link.deliveredTexts())
        val accepted = assertIs<SendOutcome.Accepted>(d.outcomes.value.single())
        assertEquals(localId, accepted.localId)
        assertTrue(w.queue.entries().isEmpty())
        assertNotNull(d.localTurns.value[REF], "the ordinary accepted line is kept, as without a gate")
    }

    @Test
    fun `a gate that throws falls back to the normal send path`() = runTest {
        val w = World(Disk(), this)
        val d = delivery(w) { error("gate unavailable") }
        d.send(req("hello"))
        testScheduler.runCurrent()

        assertEquals(listOf("hello"), w.link.deliveredTexts())
        assertIs<SendOutcome.Accepted>(d.outcomes.value.single())
    }

    @Test
    fun `flush interrupts before sending when the gate asks for a reconnect and keeps the entries`() = runTest {
        val w = World(Disk(), this, link = FakeLink(capabilities = io.github.eslamasabry.oc.core.domain.capabilities.ServerCapabilities(offlinePromptQueue = true)))
        w.queue.queuePrompt(prompt("q1", "first"))
        w.queue.queuePrompt(prompt("q2", "second"))
        var calls = 0
        val detachRetry =
            w.queue.attachPreflight(P1) {
                calls++
                PromptPreflightResult.RetryAfterReconnect
            }
        w.queue.flush()
        testScheduler.runCurrent()
        detachRetry()

        assertEquals(1, calls, "a gated pass stops before touching the entries")
        assertTrue(w.link.attempts.isEmpty(), "nothing left while the server restarts")
        assertEquals(listOf("q1", "q2"), w.queue.entries().map { it.id })
        assertTrue(w.queue.entries().none { it.dispatched })

        var passCalls = 0
        val detachPass =
            w.queue.attachPreflight(P1) {
                passCalls++
                PromptPreflightResult.Pass
            }
        w.queue.flush()
        testScheduler.runCurrent()
        detachPass()

        assertEquals(1, passCalls, "one gate check covers the whole flush pass")
        assertEquals(listOf("first", "second"), w.link.deliveredTexts())
        assertTrue(w.queue.entries().isEmpty())
    }

    @Test
    fun `a replacement gate wins and a detach only removes its own registration`() = runTest {
        val w = World(
            Disk(),
            this,
            link = FakeLink(
                capabilities = io.github.eslamasabry.oc.core.domain.capabilities.ServerCapabilities(offlinePromptQueue = true)
            ),
        )
        w.queue.queuePrompt(prompt("q1", "first"))
        val detachOld = w.queue.attachPreflight(P1) { PromptPreflightResult.RetryAfterReconnect }
        val detachNew = w.queue.attachPreflight(P1) { PromptPreflightResult.Pass }
        detachOld()
        w.queue.flush()
        testScheduler.runCurrent()
        detachNew()

        assertEquals(listOf("first"), w.link.deliveredTexts(), "the newer gate replaced the old one")
        assertTrue(w.queue.entries().isEmpty())
    }
}
