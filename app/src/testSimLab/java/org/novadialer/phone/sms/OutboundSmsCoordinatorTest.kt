package org.novadialer.phone.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class OutboundSmsCoordinatorTest {

    private class FakeGate(
        var experiment: Boolean = true,
        roleAnswers: List<Boolean> = listOf(true)
    ) : SmsRoleGate {
        private val answers = ArrayDeque(roleAnswers)
        private var last = roleAnswers.lastOrNull() ?: true

        override fun experimentEnabled(): Boolean = experiment

        override fun isRoleOwner(): Boolean {
            if (answers.isNotEmpty()) last = answers.removeFirst()
            return last
        }
    }

    private class FakeAttemptStore(private val order: MutableList<String>) : OutgoingAttemptStore {
        val states = mutableMapOf<Long, AttemptState>()
        val providerRows = mutableListOf<AttemptStage>()
        val initialStages = mutableListOf<AttemptStage>()
        var failPersist = false
        var nextRowId = 42L

        override fun persistQueued(outgoing: OutgoingSms, timestampMillis: Long): Long {
            order.add("persist:${outgoing.address}:${outgoing.parts}:${outgoing.token}")
            if (failPersist) throw IOException("provider write failed")
            val rowId = nextRowId++
            states[rowId] = AttemptState(
                SendAttempt(
                    rowId = rowId,
                    subscriptionId = outgoing.subscriptionId,
                    address = outgoing.address,
                    parts = outgoing.parts,
                    token = outgoing.token
                )
            )
            initialStages.add(states.getValue(rowId).stage)
            return rowId
        }

        override fun load(rowId: Long): AttemptState? = states[rowId]

        override fun compareAndSet(expected: AttemptState, next: AttemptState): Boolean {
            val current = states[expected.attempt.rowId] ?: return false
            if (current.revision != expected.revision) {
                order.add("cas-conflict:${expected.attempt.rowId}")
                return false
            }
            order.add("cas:${next.attempt.rowId}:${next.stage}")
            states[next.attempt.rowId] = next
            return true
        }

        override fun writeProviderRow(state: AttemptState) {
            order.add("row:${state.attempt.rowId}:${state.stage}")
            providerRows.add(state.stage)
        }
    }

    private class FakeSender(private val order: MutableList<String>) : SmsSender {
        val attempts = mutableListOf<SendAttempt>()
        val dispatchedParts = mutableListOf<List<String>>()
        var reject = false
        var throwOnSend = false
        var splitEvery = Int.MAX_VALUE
        var emptySplit = false

        override fun divideMessage(body: String): List<String> =
            if (emptySplit) emptyList() else body.chunked(splitEvery).filter { it.isNotEmpty() }

        override fun send(attempt: SendAttempt, parts: List<String>): Boolean {
            order.add("send:${attempt.token}:${attempt.subscriptionId}:${attempt.address}:${parts.size}")
            if (throwOnSend) throw IllegalStateException("radio unavailable")
            if (reject) return false
            attempts.add(attempt)
            dispatchedParts.add(parts)
            return true
        }
    }

    private val order = mutableListOf<String>()
    private val store = FakeAttemptStore(order)
    private val sender = FakeSender(order)
    private var gate = FakeGate()
    private val subscription = ActiveSubscription(3, 0, "Carrier", "SIM A")

    private fun coordinator() = OutboundSmsCoordinator(
        roleGate = gate,
        store = store,
        sender = sender,
        clock = { 1_000L },
        tokenFactory = { "attempt-token" }
    )

    private fun target(body: String = "hello", address: String = "15551234567") =
        ComposeTarget(address, body)

    @Test
    fun `experiment off persists nothing and sends nothing`() {
        gate = FakeGate(experiment = false)
        val report = coordinator().send(target(), subscription)
        assertEquals(SendOutcome.DISABLED, report.outcome)
        assertTrue(store.states.isEmpty())
        assertTrue(sender.attempts.isEmpty())
        assertTrue(order.isEmpty())
    }

    @Test
    fun `role loss at entry persists nothing and sends nothing`() {
        gate = FakeGate(roleAnswers = listOf(false))
        val report = coordinator().send(target(), subscription)
        assertEquals(SendOutcome.NOT_ROLE_OWNER, report.outcome)
        assertTrue(store.states.isEmpty())
        assertTrue(sender.attempts.isEmpty())
        assertTrue(order.isEmpty())
    }

    @Test
    fun `queued attempt is persisted before send`() {
        val report = coordinator().send(target(), subscription)
        assertEquals(SendOutcome.DISPATCHED, report.outcome)
        val persist = order.indexOfFirst { it.startsWith("persist:") }
        val send = order.indexOfFirst { it.startsWith("send:") }
        assertTrue("persist must come first: $order", persist >= 0 && send > persist)
        assertEquals(42L, report.rowId)
        assertEquals("attempt-token", report.token)
        assertEquals("attempt-token", sender.attempts.single().token)
    }

    @Test
    fun `attempt starts QUEUED and is never SENT before callbacks`() {
        coordinator().send(target(), subscription)
        assertEquals(AttemptStage.QUEUED, store.initialStages.single())
        val state = store.states.getValue(42L)
        assertEquals(AttemptStage.DISPATCHED, state.stage)
        assertTrue(state.parts.all { it.sent == PartStage.NONE && it.delivered == PartStage.NONE })
        assertTrue("no SENT row before callbacks: ${store.providerRows}", AttemptStage.SENT !in store.providerRows)
    }

    @Test
    fun `persist failure is explicit and suppresses send`() {
        store.failPersist = true
        val report = coordinator().send(target(), subscription)
        assertEquals(SendOutcome.PERSIST_FAILED, report.outcome)
        assertTrue(sender.attempts.isEmpty())
    }

    @Test
    fun `role loss after persist marks the attempt failed and cancels dispatch`() {
        gate = FakeGate(roleAnswers = listOf(true, false))
        val report = coordinator().send(target(), subscription)
        assertEquals(SendOutcome.NOT_ROLE_OWNER, report.outcome)
        assertEquals(42L, report.rowId)
        assertEquals(AttemptStage.FAILED, store.states.getValue(42L).stage)
        assertEquals(OutboundSmsCoordinator.ERROR_ROLE_LOST, store.states.getValue(42L).errorCode)
        assertTrue(sender.attempts.isEmpty())
    }

    @Test
    fun `dispatch rejection marks the persisted attempt failed`() {
        sender.reject = true
        val report = coordinator().send(target(), subscription)
        assertEquals(SendOutcome.REJECTED, report.outcome)
        assertEquals(AttemptStage.FAILED, store.states.getValue(42L).stage)
        assertEquals(OutboundSmsCoordinator.ERROR_DISPATCH, store.states.getValue(42L).errorCode)
    }

    @Test
    fun `sender exception marks the persisted attempt failed`() {
        sender.throwOnSend = true
        val report = coordinator().send(target(), subscription)
        assertEquals(SendOutcome.REJECTED, report.outcome)
        assertEquals(AttemptStage.FAILED, store.states.getValue(42L).stage)
    }

    @Test
    fun `multipart parts are persisted and dispatched`() {
        sender.splitEvery = 4
        val report = coordinator().send(target(body = "abcdefghij"), subscription)
        assertEquals(3, report.parts)
        assertEquals(3, store.states.getValue(42L).attempt.parts)
        assertEquals(3, sender.dispatchedParts.single().size)
        assertEquals("abcdefghij", sender.dispatchedParts.single().joinToString(""))
    }

    @Test
    fun `explicit subscription id is used for the send`() {
        coordinator().send(target(), subscription)
        assertEquals(3, sender.attempts.single().subscriptionId)
        assertEquals(3, store.states.getValue(42L).attempt.subscriptionId)
    }

    @Test
    fun `empty body is rejected before persistence`() {
        val report = coordinator().send(target(body = "  "), subscription)
        assertEquals(SendOutcome.REJECTED, report.outcome)
        assertTrue(store.states.isEmpty())
        assertTrue(sender.attempts.isEmpty())
    }

    @Test
    fun `empty address is rejected before persistence`() {
        val report = coordinator().send(target(address = ""), subscription)
        assertEquals(SendOutcome.REJECTED, report.outcome)
        assertTrue(store.states.isEmpty())
    }

    @Test
    fun `empty multipart split is rejected before persistence`() {
        sender.emptySplit = true
        val report = coordinator().send(target(body = "hello"), subscription)
        assertEquals(SendOutcome.REJECTED, report.outcome)
        assertTrue(store.states.isEmpty())
    }

    @Test
    fun `successful send leaves the attempt for pending intents`() {
        val report = coordinator().send(target(), subscription)
        assertNotNull(report.rowId)
        assertEquals(AttemptStage.DISPATCHED, store.states.getValue(42L).stage)
    }
}
