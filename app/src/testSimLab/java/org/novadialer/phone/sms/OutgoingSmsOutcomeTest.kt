package org.novadialer.phone.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OutgoingSmsOutcomeTest {

    private class FakeGate(var experiment: Boolean = true, var role: Boolean = true) : SmsRoleGate {
        override fun experimentEnabled(): Boolean = experiment
        override fun isRoleOwner(): Boolean = role
    }

    private class RecordingStore(private val state: AttemptState) : OutgoingAttemptStore {
        val updates = mutableListOf<AttemptState>()
        val providerRows = mutableListOf<AttemptStage>()

        override fun persistQueued(outgoing: OutgoingSms, timestampMillis: Long): Long =
            state.attempt.rowId

        override fun load(rowId: Long): AttemptState? = updates.lastOrNull() ?: state

        override fun compareAndSet(expected: AttemptState, next: AttemptState): Boolean {
            if ((updates.lastOrNull() ?: state).revision != expected.revision) return false
            updates.add(next)
            return true
        }

        override fun writeProviderRow(state: AttemptState) {
            providerRows.add(state.stage)
        }
    }

    private fun attempt(parts: Int = 1, rowId: Long = 7L, subId: Int = 3) = SendAttempt(
        rowId = rowId,
        subscriptionId = subId,
        address = "15551234567",
        parts = parts,
        token = "token"
    )

    private fun callback(
        part: Int = 0,
        kind: CallbackKind = CallbackKind.SENT,
        resultCode: Int = OutgoingSmsOutcome.RESULT_OK
    ) = PartCallback("token", 7L, 3, part, kind, resultCode)

    @Test
    fun `sent ok maps to SENT`() {
        assertEquals(PartStage.SENT, OutgoingSmsOutcome.fromSentResult(OutgoingSmsOutcome.RESULT_OK))
    }

    @Test
    fun `sent error maps to FAILED`() {
        assertEquals(PartStage.FAILED, OutgoingSmsOutcome.fromSentResult(1))
        assertEquals(PartStage.FAILED, OutgoingSmsOutcome.fromSentResult(0))
    }

    @Test
    fun `delivered ok maps to DELIVERED`() {
        assertEquals(
            PartStage.DELIVERED,
            OutgoingSmsOutcome.fromDeliveredResult(OutgoingSmsOutcome.RESULT_OK)
        )
    }

    @Test
    fun `delivered error maps to FAILED`() {
        assertEquals(PartStage.FAILED, OutgoingSmsOutcome.fromDeliveredResult(4))
    }

    @Test
    fun `attempt stage maps onto provider row states`() {
        assertEquals(OutgoingSmsStatus.QUEUED, OutgoingSmsOutcome.rowStateFor(AttemptStage.QUEUED))
        assertEquals(OutgoingSmsStatus.OUTBOX, OutgoingSmsOutcome.rowStateFor(AttemptStage.DISPATCHED))
        assertEquals(OutgoingSmsStatus.OUTBOX, OutgoingSmsOutcome.rowStateFor(AttemptStage.SENT_PARTIAL))
        assertEquals(OutgoingSmsStatus.SENT, OutgoingSmsOutcome.rowStateFor(AttemptStage.SENT))
        assertEquals(OutgoingSmsStatus.DELIVERED, OutgoingSmsOutcome.rowStateFor(AttemptStage.DELIVERED))
        assertEquals(OutgoingSmsStatus.FAILED, OutgoingSmsOutcome.rowStateFor(AttemptStage.FAILED))
    }

    @Test
    fun `reporter writes SENT only after the single part sent ok`() {
        val store = RecordingStore(AttemptState(attempt()))
        val applied = OutgoingAttemptReporter(FakeGate(), store).onCallback(callback())
        assertTrue(applied is AttemptApply.Updated)
        assertEquals(AttemptStage.SENT, (applied as AttemptApply.Updated).state.stage)
        assertEquals(listOf(AttemptStage.SENT), store.providerRows)
    }

    @Test
    fun `reporter keeps the platform error code on failure`() {
        val store = RecordingStore(AttemptState(attempt()))
        val applied = OutgoingAttemptReporter(FakeGate(), store)
            .onCallback(callback(resultCode = 5))
        val state = (applied as AttemptApply.Updated).state
        assertEquals(AttemptStage.FAILED, state.stage)
        assertEquals(5, state.errorCode)
        assertEquals(listOf(AttemptStage.FAILED), store.providerRows)
    }

    @Test
    fun `reporter fails closed when the role was lost`() {
        val store = RecordingStore(AttemptState(attempt()))
        val applied = OutgoingAttemptReporter(FakeGate(role = false), store)
            .onCallback(callback(kind = CallbackKind.DELIVERED))
        val state = (applied as AttemptApply.Updated).state
        assertEquals(AttemptStage.FAILED, state.stage)
        assertEquals(OutboundSmsCoordinator.ERROR_ROLE_LOST, state.errorCode)
        assertEquals(listOf(AttemptStage.FAILED), store.providerRows)
    }

    @Test
    fun `reporter rejects a callback that does not belong to the attempt`() {
        val store = RecordingStore(AttemptState(attempt()))
        val reporter = OutgoingAttemptReporter(FakeGate(), store)

        assertTrue(reporter.onCallback(callback().copy(token = "other")) is AttemptApply.Rejected)
        assertTrue(reporter.onCallback(callback().copy(rowId = 8L)) is AttemptApply.Rejected)
        assertTrue(reporter.onCallback(callback().copy(subscriptionId = 4)) is AttemptApply.Rejected)
        assertTrue(reporter.onCallback(callback(part = 1)) is AttemptApply.Rejected)
        assertTrue(reporter.onCallback(callback().copy(token = "")) is AttemptApply.Rejected)
        assertTrue(store.updates.isEmpty())
        assertTrue(store.providerRows.isEmpty())
    }

    @Test
    fun `reporter ignores a duplicate callback`() {
        val store = RecordingStore(AttemptState(attempt()))
        val reporter = OutgoingAttemptReporter(FakeGate(), store)
        reporter.onCallback(callback())
        val duplicate = reporter.onCallback(callback())
        assertTrue(duplicate is AttemptApply.Ignored)
        assertEquals(1, store.updates.size)
    }
}
