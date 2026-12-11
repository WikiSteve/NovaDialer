package org.novadialer.phone.sms

/**
 * Durable, per-part state of one outbound SMS attempt.
 *
 * The sent/delivered PendingIntents of a multipart message fire independently,
 * can be duplicated, reordered, delivered late or lost across a process
 * restart. The attempt is therefore persisted before the send and every
 * callback is folded into this state machine:
 *
 *  - every callback is keyed to the exact attempt token + provider row +
 *    subscription + part index, so a stale or foreign PendingIntent is rejected;
 *  - a callback is idempotent: a duplicate never advances the state twice;
 *  - send callbacks and delivery-report evidence are tracked separately;
 *  - the committed stage only advances when *all* expected parts account
 *    successfully, so a partial, failing, reordered or late callback can never
 *    make the row look sent or delivered;
 *  - failures are sticky: a later success never downgrades a failed attempt.
 */

/** Aggregated stage of the whole multipart attempt. */
enum class AttemptStage { QUEUED, DISPATCHED, SENT_PARTIAL, SENT, DELIVERED, FAILED }

/** Per-part evidence. SENT comes from the send callback, DELIVERED from the carrier report. */
enum class PartStage { NONE, SENT, DELIVERED, FAILED }

/** Durable identity of one send attempt; embedded in every PendingIntent. */
data class SendAttempt(
    val rowId: Long,
    val subscriptionId: Int,
    val address: String,
    val parts: Int,
    val token: String
)

/** Evidence for one part: send callback and delivery report are independent. */
data class PartRecord(
    val sent: PartStage = PartStage.NONE,
    val delivered: PartStage = PartStage.NONE,
    val errorCode: Int = 0
)

/** Full durable attempt, including the optimistic-concurrency revision. */
data class AttemptState(
    val attempt: SendAttempt,
    val stage: AttemptStage = AttemptStage.QUEUED,
    val parts: List<PartRecord> = List(attempt.parts) { PartRecord() },
    val errorCode: Int = 0,
    val revision: Long = 1L
) {
    /** Revision used by the store's conditional update. */
    fun nextRevision(): AttemptState = copy(revision = revision + 1)

    fun markFailed(errorCode: Int): AttemptState =
        copy(stage = AttemptStage.FAILED, errorCode = errorCode)
}

enum class CallbackKind { SENT, DELIVERED }

/** One sent/delivered PendingIntent callback. */
data class PartCallback(
    val token: String,
    val rowId: Long,
    val subscriptionId: Int,
    val partIndex: Int,
    val kind: CallbackKind,
    val resultCode: Int
)

sealed interface AttemptApply {
    data class Updated(val state: AttemptState) : AttemptApply

    /** Duplicate, late or otherwise non-advancing callback; nothing is written. */
    data class Ignored(val reason: String) : AttemptApply

    /** Callback does not belong to this attempt; nothing is written. */
    data class Rejected(val reason: String) : AttemptApply
}

object AttemptAggregator {

    const val RESULT_OK = OutgoingSmsOutcome.RESULT_OK

    fun apply(state: AttemptState, callback: PartCallback): AttemptApply {
        val attempt = state.attempt
        if (callback.token.isEmpty() || callback.token != attempt.token) {
            return AttemptApply.Rejected("attempt token mismatch")
        }
        if (callback.rowId != attempt.rowId) {
            return AttemptApply.Rejected("provider row mismatch")
        }
        if (callback.subscriptionId != attempt.subscriptionId) {
            return AttemptApply.Rejected("subscription mismatch")
        }
        if (callback.partIndex !in 0 until attempt.parts) {
            return AttemptApply.Rejected("part index out of range")
        }
        if (state.stage == AttemptStage.FAILED || state.stage == AttemptStage.DELIVERED) {
            return AttemptApply.Ignored("attempt already terminal")
        }

        val current = state.parts[callback.partIndex]
        val ok = callback.resultCode == RESULT_OK
        val updatedPart = when (callback.kind) {
            CallbackKind.SENT -> when {
                current.sent == PartStage.SENT -> return AttemptApply.Ignored("duplicate sent callback")
                current.sent == PartStage.FAILED -> return AttemptApply.Ignored("sent failure is sticky")
                ok -> current.copy(sent = PartStage.SENT)
                else -> current.copy(sent = PartStage.FAILED, errorCode = callback.resultCode)
            }

            CallbackKind.DELIVERED -> when {
                current.delivered == PartStage.DELIVERED ->
                    return AttemptApply.Ignored("duplicate delivery report")
                current.delivered == PartStage.FAILED ->
                    return AttemptApply.Ignored("delivery failure is sticky")
                ok -> current.copy(delivered = PartStage.DELIVERED)
                else -> current.copy(delivered = PartStage.FAILED, errorCode = callback.resultCode)
            }
        }

        val parts = state.parts.toMutableList().also { it[callback.partIndex] = updatedPart }
        return AttemptApply.Updated(
            state.copy(
                parts = parts,
                stage = deriveStage(attempt, parts),
                errorCode = firstError(parts)
            )
        )
    }

    /**
     * The committed stage is a pure function of the evidence, never of callback
     * order. A delivery report without a send callback is retained as evidence
     * but cannot make the attempt look delivered.
     */
    fun deriveStage(attempt: SendAttempt, parts: List<PartRecord>): AttemptStage {
        if (parts.size != attempt.parts) return AttemptStage.FAILED
        if (parts.any { it.sent == PartStage.FAILED || it.delivered == PartStage.FAILED }) {
            return AttemptStage.FAILED
        }
        val allSent = parts.all { it.sent == PartStage.SENT }
        val allDelivered = parts.all { it.delivered == PartStage.DELIVERED }
        return when {
            allSent && allDelivered -> AttemptStage.DELIVERED
            allSent -> AttemptStage.SENT
            parts.any { it.sent == PartStage.SENT } -> AttemptStage.SENT_PARTIAL
            else -> AttemptStage.DISPATCHED
        }
    }

    private fun firstError(parts: List<PartRecord>): Int =
        parts.firstOrNull { it.errorCode != 0 }?.errorCode ?: 0
}

/**
 * Persistence boundary for the durable attempt.
 *
 * [compareAndSet] must be a single conditional write (revision check) so two
 * racing callbacks cannot lose an update. [writeProviderRow] projects the
 * committed state onto Telephony.Sms.
 */
interface OutgoingAttemptStore {
    /** Inserts the QUEUED provider row plus the per-part ledger; returns the row id. */
    fun persistQueued(outgoing: OutgoingSms, timestampMillis: Long): Long

    /** Rebuilds the attempt after a process restart. */
    fun load(rowId: Long): AttemptState?

    /**
     * Atomically replaces [expected] with [next] only when the stored revision
     * still equals [expected]'s revision. False means another writer won.
     */
    fun compareAndSet(expected: AttemptState, next: AttemptState): Boolean

    /** Mirrors the committed attempt stage onto the provider row. */
    fun writeProviderRow(state: AttemptState)
}

/**
 * Folds PendingIntent callbacks into the durable attempt with a bounded
 * compare-and-set retry. A concurrent late callback either wins the CAS or
 * reloads and re-applies, so no evidence is lost.
 */
class OutgoingAttemptReporter(
    private val roleGate: SmsRoleGate,
    private val store: OutgoingAttemptStore,
    private val maxRetries: Int = 3
) {

    fun onCallback(callback: PartCallback): AttemptApply {
        repeat(maxRetries) {
            val current = store.load(callback.rowId)
                ?: return AttemptApply.Ignored("no durable attempt for row ${callback.rowId}")
            val applied = AttemptAggregator.apply(current, callback)
            if (applied !is AttemptApply.Updated) {
                // Heal a provider projection that may have been lost to a crash
                // between the durable CAS and the Telephony.Sms write. This
                // rewrites the same committed state; it never advances it.
                if (applied is AttemptApply.Ignored) runCatching { store.writeProviderRow(current) }
                return applied
            }

            // Role loss suppresses the SENT/DELIVERED write and fails closed.
            val committed = if (!roleGate.isRoleOwner() &&
                applied.state.stage != AttemptStage.FAILED
            ) {
                applied.state.markFailed(OutboundSmsCoordinator.ERROR_ROLE_LOST)
            } else {
                applied.state
            }.nextRevision()

            if (store.compareAndSet(current, committed)) {
                store.writeProviderRow(committed)
                return AttemptApply.Updated(committed)
            }
            // Another callback committed first: reload and merge into it.
        }
        return AttemptApply.Ignored("concurrent update retries exhausted")
    }
}
