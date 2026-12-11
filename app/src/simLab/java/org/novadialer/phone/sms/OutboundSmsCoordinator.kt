package org.novadialer.phone.sms

import java.util.UUID

/**
 * Outbound SIM SMS pipeline.
 *
 * Order is deliberate and security-relevant:
 *  1. experimental build flag must be on (off by default -> no work),
 *  2. this app must currently hold ROLE_SMS (re-checked at entry),
 *  3. the body is split for multipart and the attempt is persisted as a true
 *     QUEUED row (no DATE_SENT, no SENT type) BEFORE anything is handed to the
 *     radio,
 *  4. ROLE_SMS is re-checked: role loss marks the persisted attempt failed and
 *     cancels the dispatch,
 *  5. only then is the message dispatched, with the per-part sent/delivered
 *     PendingIntents bound to the exact attempt token + row + subscription.
 *
 * A failed dispatch or persistence failure is never reported as success.
 */
class OutboundSmsCoordinator(
    private val roleGate: SmsRoleGate,
    private val store: OutgoingAttemptStore,
    private val sender: SmsSender,
    private val clock: () -> Long = System::currentTimeMillis,
    private val tokenFactory: () -> String = { UUID.randomUUID().toString() }
) {

    fun send(target: ComposeTarget, subscription: ActiveSubscription): SendReport {
        if (!roleGate.experimentEnabled()) return SendReport(SendOutcome.DISABLED)
        if (!roleGate.isRoleOwner()) return SendReport(SendOutcome.NOT_ROLE_OWNER)
        if (target.address.isBlank()) {
            return SendReport(SendOutcome.REJECTED, reason = "missing address")
        }
        if (target.body.isBlank()) {
            return SendReport(SendOutcome.REJECTED, reason = "empty body")
        }

        val parts = try {
            sender.divideMessage(target.body)
        } catch (_: Exception) {
            emptyList()
        }
        if (parts.isEmpty()) {
            return SendReport(SendOutcome.REJECTED, reason = "nothing to send")
        }

        val outgoing = OutgoingSms(
            address = target.address,
            body = target.body,
            subscriptionId = subscription.subscriptionId,
            parts = parts.size,
            token = tokenFactory()
        )
        val rowId = try {
            store.persistQueued(outgoing, clock())
        } catch (_: Exception) {
            return SendReport(SendOutcome.PERSIST_FAILED, parts = parts.size)
        }
        val queued = store.load(rowId)
            ?: return SendReport(SendOutcome.PERSIST_FAILED, rowId = rowId, parts = parts.size)

        // Role may have been lost between entry and dispatch. Cancel and fail
        // the already-persisted attempt instead of sending as a non-owner.
        if (!roleGate.isRoleOwner()) {
            fail(rowId, ERROR_ROLE_LOST)
            return SendReport(
                outcome = SendOutcome.NOT_ROLE_OWNER,
                rowId = rowId,
                parts = parts.size,
                reason = "SMS role lost before dispatch"
            )
        }

        val dispatched = try {
            sender.send(queued.attempt, parts)
        } catch (_: Exception) {
            false
        }
        if (!dispatched) {
            fail(rowId, ERROR_DISPATCH)
            return SendReport(
                outcome = SendOutcome.REJECTED,
                rowId = rowId,
                parts = parts.size,
                reason = "SMS dispatch rejected"
            )
        }

        markDispatched(rowId)
        return SendReport(
            outcome = SendOutcome.DISPATCHED,
            rowId = rowId,
            parts = parts.size,
            token = queued.attempt.token
        )
    }

    /** Terminal failure with a conditional write; a callback may have advanced first. */
    private fun fail(rowId: Long, errorCode: Int) {
        repeat(MAX_RETRIES) {
            val current = store.load(rowId) ?: return
            if (current.stage == AttemptStage.FAILED) return
            val next = current.markFailed(errorCode).nextRevision()
            if (store.compareAndSet(current, next)) {
                store.writeProviderRow(next)
                return
            }
        }
    }

    /** Move QUEUED to OUTBOX once the radio accepted the handoff. */
    private fun markDispatched(rowId: Long) {
        repeat(MAX_RETRIES) {
            val current = store.load(rowId) ?: return
            if (current.stage != AttemptStage.QUEUED) return
            val next = current.copy(stage = AttemptStage.DISPATCHED).nextRevision()
            if (store.compareAndSet(current, next)) {
                store.writeProviderRow(next)
                return
            }
        }
    }

    companion object {
        const val ERROR_ROLE_LOST = 1
        const val ERROR_DISPATCH = 2
        private const val MAX_RETRIES = 3
    }
}

enum class SendOutcome {
    DISABLED,

    /** ROLE_SMS not held: nothing persisted and nothing sent. */
    NOT_ROLE_OWNER,

    /** Request or dispatch rejected; see the persisted row status. */
    REJECTED,

    /** Provider persistence failed: nothing was sent. */
    PERSIST_FAILED,

    /** Handed to SmsManager; per-part PendingIntents update the attempt afterwards. */
    DISPATCHED
}

data class SendReport(
    val outcome: SendOutcome,
    val rowId: Long? = null,
    val parts: Int = 0,
    val reason: String? = null,
    val token: String? = null
)
