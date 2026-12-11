package org.novadialer.phone.messaging

/**
 * Exact-row mark-read action for Telephony SMS/MMS provider rows.
 *
 * Android-free so target validation, the role gate, the update-count check and
 * the independent readback are unit-testable on the JVM.
 *
 * This action is deliberately independent of SIP local state: it never touches
 * [org.novadialer.phone.messaging.VoipMessageRepository] or a SIP thread key.
 * SIP chat read state stays in the SIP store and is marked by the Messages tab
 * (`MainActivity.markThreadRead`). Here only Telephony provider row ids are
 * accepted, and only exact item rows - there is no thread-wide or
 * provider-wide selector.
 */

/** One exact Telephony provider row. */
sealed interface MarkReadTarget {
    val rowId: Long

    data class Sms(override val rowId: Long) : MarkReadTarget

    data class Mms(override val rowId: Long) : MarkReadTarget

    fun describe(): String = when (this) {
        is Sms -> "sms:$rowId"
        is Mms -> "mms:$rowId"
    }
}

/** Readback of one provider row. */
enum class MarkReadRowState {
    READ_AND_SEEN,
    READ_NOT_SEEN,
    SEEN_NOT_READ,
    UNREAD,
    MISSING,

    /** Row exists but is not an inbound row (SMS type != INBOX, MMS box != INBOX). */
    NOT_INBOUND
}

data class MarkReadRowResult(
    val target: MarkReadTarget,
    val updated: Int = 0,
    val state: MarkReadRowState? = null,
    val error: String? = null
)

enum class MarkReadOutcome {
    /** SMS role experiment flag is off. */
    DISABLED,

    /** ROLE_SMS is not held (or was lost during the action). */
    NOT_ROLE_OWNER,

    /** No exact row was supplied. */
    NO_TARGETS,

    /** A row id is not a positive provider id. */
    INVALID_TARGET,

    /** The provider updated a different number of rows (0 = missing/not ours, >1 = never acceptable). */
    UPDATE_FAILED,

    /** The update ran but the independent readback is not READ+SEEN (or could not be verified). */
    INCONSISTENT,

    /** Every exact row verified READ and SEEN. */
    MARKED
}

data class MarkReadReport(
    val outcome: MarkReadOutcome,
    val rows: List<MarkReadRowResult> = emptyList(),
    val reason: String? = null
)

interface MarkReadRoleGate {
    /** Existing SMS role experiment flag; off by default. */
    fun experimentEnabled(): Boolean

    /** Whether this app currently holds RoleManager.ROLE_SMS. */
    fun isRoleOwner(): Boolean
}

/**
 * Provider boundary for the exact-row action.
 *
 * [markReadAndSeen] must update exactly one item URI and return the affected
 * row count. [readState] must be an independent query of the same row.
 */
interface MarkReadStore {
    fun markReadAndSeen(target: MarkReadTarget): Int

    fun readState(target: MarkReadTarget): MarkReadRowState
}

/**
 * Marks exact SMS/MMS rows read and verifies it.
 *
 * Order is deliberate:
 *  1. experiment flag, then ROLE_SMS at entry;
 *  2. reject an empty or non-positive target set before any provider access;
 *  3. ROLE_SMS is re-checked before every single-row write;
 *  4. the provider must report exactly one updated row;
 *  5. an independent readback must report READ+SEEN - a successful update call
 *     alone is never success;
 *  6. role loss at any point stops further writes and is reported as
 *     NOT_ROLE_OWNER, never as MARKED.
 */
class MarkReadCoordinator(
    private val roleGate: MarkReadRoleGate,
    private val store: MarkReadStore
) {

    fun markRead(targets: List<MarkReadTarget>): MarkReadReport {
        if (!roleGate.experimentEnabled()) {
            return MarkReadReport(MarkReadOutcome.DISABLED)
        }
        if (!roleGate.isRoleOwner()) {
            return MarkReadReport(MarkReadOutcome.NOT_ROLE_OWNER)
        }
        if (targets.isEmpty()) {
            return MarkReadReport(MarkReadOutcome.NO_TARGETS)
        }
        // Exact identities only; a repeated id is one write, not two.
        val unique = targets.distinct()
        if (unique.any { it.rowId <= 0 }) {
            return MarkReadReport(
                MarkReadOutcome.INVALID_TARGET,
                reason = "provider row id must be positive"
            )
        }

        val rows = mutableListOf<MarkReadRowResult>()
        for (target in unique) {
            if (!roleGate.isRoleOwner()) {
                return MarkReadReport(
                    MarkReadOutcome.NOT_ROLE_OWNER,
                    rows = rows,
                    reason = "SMS role lost before ${target.describe()}"
                )
            }

            val updated = try {
                store.markReadAndSeen(target)
            } catch (e: Exception) {
                rows.add(
                    MarkReadRowResult(
                        target = target,
                        error = e.javaClass.simpleName
                    )
                )
                return MarkReadReport(
                    MarkReadOutcome.UPDATE_FAILED,
                    rows = rows,
                    reason = "update failed for ${target.describe()}: ${e.javaClass.simpleName}"
                )
            }
            if (updated != 1) {
                rows.add(MarkReadRowResult(target = target, updated = updated))
                return MarkReadReport(
                    MarkReadOutcome.UPDATE_FAILED,
                    rows = rows,
                    reason = "expected exactly 1 updated row for ${target.describe()}, got $updated"
                )
            }

            val state = try {
                store.readState(target)
            } catch (e: Exception) {
                rows.add(
                    MarkReadRowResult(
                        target = target,
                        updated = updated,
                        error = e.javaClass.simpleName
                    )
                )
                return MarkReadReport(
                    MarkReadOutcome.INCONSISTENT,
                    rows = rows,
                    reason = "readback failed for ${target.describe()}: ${e.javaClass.simpleName}"
                )
            }
            rows.add(MarkReadRowResult(target = target, updated = updated, state = state))
            if (state != MarkReadRowState.READ_AND_SEEN) {
                return MarkReadReport(
                    MarkReadOutcome.INCONSISTENT,
                    rows = rows,
                    reason = "${target.describe()} readback=$state, expected READ_AND_SEEN"
                )
            }
        }

        if (!roleGate.isRoleOwner()) {
            return MarkReadReport(
                MarkReadOutcome.NOT_ROLE_OWNER,
                rows = rows,
                reason = "SMS role lost before completion"
            )
        }
        return MarkReadReport(MarkReadOutcome.MARKED, rows = rows)
    }
}
