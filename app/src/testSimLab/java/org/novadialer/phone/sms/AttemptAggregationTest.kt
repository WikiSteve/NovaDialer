package org.novadialer.phone.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AttemptAggregationTest {

    private fun attempt(parts: Int = 2) = SendAttempt(
        rowId = 7L,
        subscriptionId = 3,
        address = "15551234567",
        parts = parts,
        token = "token"
    )

    private fun state(parts: Int = 2) = AttemptState(attempt(parts))

    private fun callback(
        part: Int,
        kind: CallbackKind,
        resultCode: Int = OutgoingSmsOutcome.RESULT_OK
    ) = PartCallback("token", 7L, 3, part, kind, resultCode)

    private fun applyAll(vararg callbacks: PartCallback): AttemptState {
        var current = state()
        for (callback in callbacks) {
            current = (AttemptAggregator.apply(current, callback) as AttemptApply.Updated).state
        }
        return current
    }

    @Test
    fun `one successful part of two is only partial`() {
        val result = applyAll(callback(0, CallbackKind.SENT))
        assertEquals(AttemptStage.SENT_PARTIAL, result.stage)
    }

    @Test
    fun `all parts sent is SENT but not DELIVERED`() {
        val result = applyAll(
            callback(0, CallbackKind.SENT),
            callback(1, CallbackKind.SENT)
        )
        assertEquals(AttemptStage.SENT, result.stage)
    }

    @Test
    fun `all parts sent and delivered is DELIVERED`() {
        val result = applyAll(
            callback(0, CallbackKind.SENT),
            callback(1, CallbackKind.SENT),
            callback(0, CallbackKind.DELIVERED),
            callback(1, CallbackKind.DELIVERED)
        )
        assertEquals(AttemptStage.DELIVERED, result.stage)
    }

    @Test
    fun `delivery report without a send callback never looks delivered`() {
        val result = applyAll(callback(0, CallbackKind.DELIVERED))
        assertEquals(AttemptStage.DISPATCHED, result.stage)
        assertEquals(PartStage.DELIVERED, result.parts[0].delivered)
    }

    @Test
    fun `delivery report before send callback is retained and reordered safely`() {
        val intermediate = applyAll(
            callback(1, CallbackKind.SENT),
            callback(1, CallbackKind.DELIVERED),
            callback(0, CallbackKind.DELIVERED)
        )
        assertEquals(AttemptStage.SENT_PARTIAL, intermediate.stage)

        val final = AttemptAggregator.apply(intermediate, callback(0, CallbackKind.SENT))
        assertEquals(AttemptStage.DELIVERED, (final as AttemptApply.Updated).state.stage)
    }

    @Test
    fun `partial delivery is not delivered`() {
        val result = applyAll(
            callback(0, CallbackKind.SENT),
            callback(1, CallbackKind.SENT),
            callback(1, CallbackKind.DELIVERED)
        )
        assertEquals(AttemptStage.SENT, result.stage)
    }

    @Test
    fun `a failing part is terminal and sticky`() {
        val failed = applyAll(callback(0, CallbackKind.SENT, resultCode = 4))
        assertEquals(AttemptStage.FAILED, failed.stage)
        assertEquals(4, failed.errorCode)

        val lateOk = AttemptAggregator.apply(failed, callback(0, CallbackKind.SENT))
        assertTrue(lateOk is AttemptApply.Ignored)
        val lateDelivery = AttemptAggregator.apply(failed, callback(1, CallbackKind.DELIVERED))
        assertTrue(lateDelivery is AttemptApply.Ignored)
    }

    @Test
    fun `a failing delivery report is terminal`() {
        val result = applyAll(
            callback(0, CallbackKind.SENT),
            callback(0, CallbackKind.DELIVERED, resultCode = 9)
        )
        assertEquals(AttemptStage.FAILED, result.stage)
        assertEquals(9, result.errorCode)
    }

    @Test
    fun `duplicate sent callback is ignored`() {
        val first = applyAll(callback(0, CallbackKind.SENT))
        val duplicate = AttemptAggregator.apply(first, callback(0, CallbackKind.SENT))
        assertTrue(duplicate is AttemptApply.Ignored)
    }

    @Test
    fun `duplicate delivery report is ignored`() {
        val first = applyAll(
            callback(0, CallbackKind.SENT),
            callback(0, CallbackKind.DELIVERED)
        )
        val duplicate = AttemptAggregator.apply(first, callback(0, CallbackKind.DELIVERED))
        assertTrue(duplicate is AttemptApply.Ignored)
    }

    @Test
    fun `late callback after delivered is ignored`() {
        val delivered = applyAll(
            callback(0, CallbackKind.SENT),
            callback(1, CallbackKind.SENT),
            callback(0, CallbackKind.DELIVERED),
            callback(1, CallbackKind.DELIVERED)
        )
        val late = AttemptAggregator.apply(delivered, callback(0, CallbackKind.SENT, resultCode = 1))
        assertTrue(late is AttemptApply.Ignored)
        assertEquals(AttemptStage.DELIVERED, delivered.stage)
    }

    @Test
    fun `inconsistent part count is a failure`() {
        val broken = AttemptState(
            attempt = attempt(parts = 2),
            parts = listOf(PartRecord(sent = PartStage.SENT))
        )
        assertEquals(AttemptStage.FAILED, AttemptAggregator.deriveStage(broken.attempt, broken.parts))
    }

    private class DurableStore(var current: AttemptState) : OutgoingAttemptStore {
        val providerRows = mutableListOf<AttemptState>()
        var conflicts = 0
        var onConflict: ((AttemptState) -> AttemptState)? = null

        override fun persistQueued(outgoing: OutgoingSms, timestampMillis: Long): Long =
            current.attempt.rowId

        override fun load(rowId: Long): AttemptState? = current

        override fun compareAndSet(expected: AttemptState, next: AttemptState): Boolean {
            if (conflicts > 0) {
                conflicts--
                onConflict?.let { current = it(current) }
                return false
            }
            if (current.revision != expected.revision) return false
            current = next
            return true
        }

        override fun writeProviderRow(state: AttemptState) {
            providerRows.add(state)
        }
    }

    private class AlwaysRoleGate : SmsRoleGate {
        override fun experimentEnabled(): Boolean = true
        override fun isRoleOwner(): Boolean = true
    }

    @Test
    fun `process restart rebuilds from the durable attempt`() {
        val store = DurableStore(state(parts = 2))
        OutgoingAttemptReporter(AlwaysRoleGate(), store)
            .onCallback(callback(0, CallbackKind.SENT))

        // New reporter instance after a process restart: state comes from the store.
        val afterRestart = OutgoingAttemptReporter(AlwaysRoleGate(), store)
            .onCallback(callback(0, CallbackKind.DELIVERED))
        assertEquals(AttemptStage.SENT_PARTIAL, (afterRestart as AttemptApply.Updated).state.stage)

        val sent = OutgoingAttemptReporter(AlwaysRoleGate(), store)
            .onCallback(callback(1, CallbackKind.SENT))
        assertEquals(AttemptStage.SENT, (sent as AttemptApply.Updated).state.stage)

        val delivered = OutgoingAttemptReporter(AlwaysRoleGate(), store)
            .onCallback(callback(1, CallbackKind.DELIVERED))
        assertEquals(AttemptStage.DELIVERED, (delivered as AttemptApply.Updated).state.stage)
    }

    @Test
    fun `concurrent late callback loses the CAS then merges without losing evidence`() {
        val store = DurableStore(state(parts = 2))
        val reporter = OutgoingAttemptReporter(AlwaysRoleGate(), store)
        reporter.onCallback(callback(0, CallbackKind.SENT))

        // A concurrent callback commits part 1 between our load and CAS.
        store.conflicts = 1
        store.onConflict = { stale ->
            val concurrent = AttemptAggregator.apply(stale, callback(1, CallbackKind.SENT))
            (concurrent as AttemptApply.Updated).state.nextRevision()
        }

        val merged = reporter.onCallback(callback(0, CallbackKind.DELIVERED))
        val finalState = (merged as AttemptApply.Updated).state
        assertEquals(AttemptStage.SENT, finalState.stage)
        assertEquals(PartStage.SENT, finalState.parts[0].sent)
        assertEquals(PartStage.DELIVERED, finalState.parts[0].delivered)
        assertEquals(PartStage.SENT, finalState.parts[1].sent)
        assertEquals(PartStage.NONE, finalState.parts[1].delivered)
        assertTrue(finalState.revision > 2L)
    }
}
