package org.novadialer.phone.sms

/**
 * Contracts for the experimental SMS role feature.
 *
 * Android-free so the inbound pipeline is unit-testable on the JVM.
 * Android implementations live in AndroidSmsAdapters.kt.
 */

/**
 * One decoded SMS-DELIVER part, kept in the order the platform delivered it.
 *
 * Android's InboundSmsHandler already assembles a complete multipart message
 * and dispatches all of its PDUs together in one SMS_DELIVER intent, in
 * sequence order. We therefore never re-order or re-group parts ourselves.
 */
data class InboundSmsPart(
    val originatingAddress: String?,
    val displayOriginatingAddress: String?,
    val body: String,
    val timestampMillis: Long,
    val subscriptionId: Int,
    /** SHA-256 of the raw PDU bytes, used for redelivery identity. */
    val pduSha256: String
)

/** One aggregate inbox entry built from all parts of a single delivery. */
data class AssembledSms(
    val address: String,
    val body: String,
    val timestampMillis: Long,
    val subscriptionId: Int,
    val partCount: Int,
    /** Stable identity of this delivery; equal only for a redelivery of the same PDUs. */
    val deliveryId: String
)

sealed interface AssemblyResult {
    data class Complete(val message: AssembledSms) : AssemblyResult
    data class Invalid(val reason: String) : AssemblyResult
}

enum class ContactLookup { KNOWN, UNKNOWN, WITHHELD, PERMISSION_DENIED, PROVIDER_ERROR }

/**
 * Outcome of an inbox insert attempt.
 *
 * [Inserted] carries the provider row id created by *this* delivery's
 * successful insert, so alerting can attach exact-row actions (mark-read)
 * instead of guessing a row from the thread/address. [Duplicate] means the
 * delivery identity was already stored; no new row exists for this attempt.
 */
sealed interface StoreResult {
    data class Inserted(val rowId: Long) : StoreResult {
        init {
            require(rowId > 0) { "rowId must be > 0" }
        }
    }

    data object Duplicate : StoreResult
}

enum class DeliverOutcome {
    DISABLED,

    /** ROLE_SMS not held: no provider write and no notice. */
    NOT_ROLE_OWNER,

    /** Delivery accepted; see the counters for what happened. */
    PROCESSED,

    /** Provider persistence failed: nothing was stored and nothing was notified. */
    PERSIST_FAILED,

    /** Delivery rejected (unparseable, inconsistent or empty parts); nothing persisted. */
    MALFORMED
}

data class InboundReport(
    val outcome: DeliverOutcome,
    val stored: Int = 0,
    val alerted: Int = 0,
    val duplicates: Int = 0,
    val storeFailures: Int = 0,
    val malformed: Int = 0,
    val reason: String? = null
)

/** Platform SMS provider (Telephony.Sms) persistence. */
interface SmsInboxStore {
    /**
     * Atomically reserves the delivery identity and inserts the inbox row.
     * Returns [StoreResult.Inserted] with the new provider row id, or
     * [StoreResult.Duplicate] when this identity was already stored (a
     * redelivery), so the check and the insert cannot race. Throws on
     * provider failure.
     */
    fun insertIfNew(message: AssembledSms): StoreResult
}

interface ContactResolver {
    fun lookup(address: String): ContactLookup
}

interface SmsNotifier {
    /** False when notification permission is denied or the SMS channel is disabled. */
    fun canAlert(): Boolean

    /**
     * Posts the SMS notification; returns true when it was accepted.
     *
     * [rowId] is the provider-inserted inbox row id from *this* delivery's
     * successful insert (see [StoreResult.Inserted.rowId]); callers must not
     * pass a guessed, reused, or stale row id.
     */
    fun post(message: AssembledSms, rowId: Long): Boolean
}

interface SmsRoleGate {
    /** Experimental build flag; off by default. */
    fun experimentEnabled(): Boolean

    /** Whether this app currently holds RoleManager.ROLE_SMS. */
    fun isRoleOwner(): Boolean
}
