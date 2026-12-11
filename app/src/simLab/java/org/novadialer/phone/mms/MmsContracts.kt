package org.novadialer.phone.mms

import org.novadialer.phone.sms.ActiveSubscription

/**
 * Contracts for the experimental MMS-lab feature.
 *
 * Android-free so the WAP push pipeline, identity, persistence ordering and
 * notification decisions are unit-testable on the JVM. Android
 * implementations live in AndroidMmsAdapters.kt.
 *
 * Everything here is fail-closed: an unknown or malformed input produces an
 * explicit outcome, never a silent success and never a notification.
 */

/** SubscriptionManager.INVALID_SUBSCRIPTION_ID, repeated so this file stays Android-free. */
const val INVALID_MMS_SUBSCRIPTION_ID = -1

/** Telephony.Mms.Addr type values (from OMA MMS encapsulation). */
const val MMS_ADDR_TYPE_FROM = 137
const val MMS_ADDR_TYPE_TO = 151

/** Telephony msg_box / m_type values used by this packet. */
const val MMS_MESSAGE_BOX_INBOX = 1
const val MMS_MESSAGE_BOX_OUTBOX = 4
const val MMS_MESSAGE_TYPE_RETRIEVE_CONF = 132
const val MMS_MESSAGE_TYPE_SEND_REQ = 128

/** Bounds shared by the parser and the downloader. */
const val MMS_MAX_PUSH_BYTES = 64 * 1024L
const val MMS_MAX_RETRIEVE_BYTES = 128 * 1024L
const val MMS_MAX_PARTS = 16
const val MMS_MAX_HEADERS = 32

/** Explicit outcome of one WAP push. Success and every failure are distinct. */
enum class MmsPushOutcome {
    DISABLED,
    NOT_ROLE_OWNER,
    MALFORMED_PUSH,
    PENDING_NO_SUB,
    PENDING_NO_MMSC,
    PENDING_NO_NET,
    IN_PROGRESS,
    DUPLICATE,
    DOWNLOAD_FAILED,
    RETRYABLE,
    MALFORMED_RETRIEVE,
    MISMATCH,
    PROVIDER_ERROR,
    PERMISSION_DENIED,
    STORED,
    NOTIFIED
}

data class MmsInboundReport(
    val outcome: MmsPushOutcome,
    val identity: String? = null,
    val mmsRowId: Long? = null,
    val threadId: Long? = null,
    val stored: Int = 0,
    val alerted: Int = 0,
    val duplicates: Int = 0,
    val reason: String? = null
)

/** SHA-256 helpers used for identity and attachment verification. */
object MmsDigest {
    fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString(separator = "") { "%02x".format(it) }

    fun sha256(text: String): String = sha256(text.toByteArray(Charsets.UTF_8))
}

/**
 * One decoded MMS part. [data] is compared by content, not by array identity,
 * so persisted fixtures can be asserted in tests.
 */
class MmsPart(
    val seq: Int,
    val contentType: String,
    val name: String? = null,
    val charset: Int? = null,
    val text: String? = null,
    val data: ByteArray? = null,
    val contentId: String? = null,
    val contentLocation: String? = null
) {
    val dataSha256: String?
        get() = data?.let { MmsDigest.sha256(it) }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MmsPart) return false
        return seq == other.seq &&
            contentType == other.contentType &&
            name == other.name &&
            charset == other.charset &&
            text == other.text &&
            contentId == other.contentId &&
            contentLocation == other.contentLocation &&
            (data?.contentEquals(other.data) ?: (other.data == null))
    }

    override fun hashCode(): Int {
        var result = seq
        result = 31 * result + contentType.hashCode()
        result = 31 * result + (name?.hashCode() ?: 0)
        result = 31 * result + (charset ?: 0)
        result = 31 * result + (text?.hashCode() ?: 0)
        result = 31 * result + (data?.contentHashCode() ?: 0)
        result = 31 * result + (contentId?.hashCode() ?: 0)
        result = 31 * result + (contentLocation?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "MmsPart(seq=$seq, contentType=$contentType, name=$name, charset=$charset, " +
            "text=${text?.length}, data=${data?.size}, contentId=$contentId)"
}

/** Decoded WAP push notification (m-notification-ind). */
data class WapPushNotification(
    val transactionId: String,
    val messageId: String? = null,
    val contentLocation: String? = null,
    val from: String? = null,
    val subject: String? = null,
    val messageSize: Long = -1L,
    val expiry: Long? = null,
    val subscriptionId: Int = INVALID_MMS_SUBSCRIPTION_ID,
    val rawPushSha256: String
)

/** Decoded retrieve response (m-retrieve-conf). */
data class RetrievedMms(
    val transactionId: String? = null,
    val messageId: String? = null,
    val subject: String? = null,
    val from: String? = null,
    val to: List<String> = emptyList(),
    val dateMillis: Long? = null,
    val contentType: String? = null,
    val parts: List<MmsPart> = emptyList(),
    val rawSha256: String
) {
    /** Text preview built from the text parts in seq order. */
    val textPreview: String
        get() = parts.sortedBy { it.seq }
            .mapNotNull { it.text }
            .joinToString(separator = "")
}

sealed interface PushParseResult {
    data class Parsed(val notification: WapPushNotification) : PushParseResult
    data class Malformed(val reason: String) : PushParseResult
}

sealed interface RetrieveParseResult {
    data class Parsed(val message: RetrievedMms) : RetrieveParseResult
    data class Malformed(val reason: String) : RetrieveParseResult
}

/** Values for the single Telephony.Mms row of one retrieved message. */
data class MmsRow(
    val threadId: Long,
    val dateMillis: Long,
    val dateSentMillis: Long,
    val messageBox: Int,
    val subscriptionId: Int,
    val messageType: Int,
    val contentType: String?,
    val messageId: String?,
    val transactionId: String?,
    val subject: String?,
    val messageSize: Long,
    val read: Int = 0,
    val seen: Int = 0
)

/** Address row of one MMS message. */
data class MmsAddress(val address: String, val type: Int)

/** Alert payload; contains no attachment bytes. */
data class StoredMms(
    val mmsRowId: Long,
    val threadId: Long,
    val address: String,
    val subject: String?,
    val textPreview: String,
    val timestampMillis: Long
)

enum class MmsLedgerState { RESERVED, COMMITTED, FAILED }

data class MmsLedgerRow(
    val identity: String,
    val state: MmsLedgerState,
    val mmsRowId: Long = -1L,
    val messageId: String? = null,
    val threadId: Long? = null
)

sealed interface MmsReservation {
    data class Reserved(val row: MmsLedgerRow) : MmsReservation
    data class Duplicate(val row: MmsLedgerRow) : MmsReservation
    data class InProgress(val row: MmsLedgerRow) : MmsReservation
}

/**
 * App-private delivery ledger. [reserve] is atomic (INSERT ... ON CONFLICT):
 * only one worker can own an identity. A FAILED row may be retried.
 */
interface MmsLedger {
    fun reserve(identity: String): MmsReservation
    fun commit(identity: String, mmsRowId: Long, messageId: String?, threadId: Long?)
    fun markFailed(identity: String, cause: String)
    fun findByMessage(messageId: String, threadId: Long): MmsLedgerRow?
}

/** System Telephony MMS provider (content://mms, /part, /addr). */
interface MmsProviderStore {
    fun threadIdFor(address: String): Long
    fun findOrphan(messageId: String?, dateMillis: Long, threadId: Long, subscriptionId: Int): Long?
    fun insertMessage(row: MmsRow): Long
    fun insertPart(mmsRowId: Long, part: MmsPart): Long
    fun insertAddress(mmsRowId: Long, address: MmsAddress): Long
    /** Re-reads the persisted rows and checks part count, order and payload digests. */
    fun verify(mmsRowId: Long, expected: List<MmsPart>): Boolean
    fun deleteMessage(mmsRowId: Long)
}

sealed interface MmsFetchResult {
    data class Fetched(val bytes: ByteArray) : MmsFetchResult
    data class Failed(val reason: String, val retryable: Boolean = false) : MmsFetchResult
}

/**
 * Subscription-bound HTTP GET. The subscription id is mandatory and is
 * re-validated against the active list by the implementation; there is no
 * default SIM or default network fallback.
 */
interface MmsDownloader {
    fun download(location: String, subscriptionId: Int, maxBytes: Long): MmsFetchResult
}

interface MmsPushParser {
    fun parsePush(data: ByteArray, subscriptionId: Int): PushParseResult
}

interface MmsRetrieveParser {
    fun parseRetrieve(data: ByteArray): RetrieveParseResult
}

/** Role/flag gate for the MMS-lab surface. */
interface MmsRoleGate {
    /** Existing SMS role experiment flag; off by default. */
    fun experimentEnabled(): Boolean

    /** Separate MMS-lab flag; off by default. */
    fun mmsLabEnabled(): Boolean

    /** Whether this app currently holds RoleManager.ROLE_SMS. */
    fun isRoleOwner(): Boolean
}

/** Carrier/APN/network facts for the explicit subscription. */
interface MmsConfigSource {
    /** MMSC URL for this subscription, or null when unconfigured. */
    fun mmscFor(subscriptionId: Int): String?

    /** Whether the device currently has an MMS-capable network. */
    fun hasMmsNetwork(subscriptionId: Int): Boolean

    /** Carrier max message size, or a conservative default. */
    fun maxMessageSize(subscriptionId: Int): Long
}

interface MmsNotifier {
    fun canAlert(): Boolean

    /**
     * Posts the MMS notification; returns true when it was accepted.
     *
     * [StoredMms.mmsRowId] must be the row id from this delivery's
     * successful provider insert (verified and ledger-committed before
     * alerting) — never a reservation, transaction, or guessed id. The
     * Android implementation attaches the exact-row mark-read action
     * for that id and refuses to notify when it is not positive.
     */
    fun post(message: StoredMms): Boolean
}

sealed interface MmsSubscriptionDecision {
    data class Valid(val subscription: ActiveSubscription) : MmsSubscriptionDecision
    data class Invalid(val reason: String) : MmsSubscriptionDecision
}

/**
 * The delivered WAP push subscription must be explicit, non-negative and
 * currently active. A missing or stale value is a hard stop - never a reason
 * to pick the default SIM/data subscription.
 */
object MmsSubscriptionGate {
    fun validate(
        activeSubscriptions: List<ActiveSubscription>,
        deliveredSubscriptionId: Int
    ): MmsSubscriptionDecision {
        if (deliveredSubscriptionId < 0) {
            return MmsSubscriptionDecision.Invalid("no subscription on the WAP push")
        }
        if (activeSubscriptions.isEmpty()) {
            return MmsSubscriptionDecision.Invalid("no active SIM subscription")
        }
        val active = activeSubscriptions.firstOrNull {
            it.subscriptionId == deliveredSubscriptionId
        } ?: return MmsSubscriptionDecision.Invalid(
            "WAP push subscription $deliveredSubscriptionId is not active"
        )
        return MmsSubscriptionDecision.Valid(active)
    }
}

/**
 * Redelivery identity for inbound MMS.
 *
 * A redelivery repeats the same push bytes and fields, so the identity is
 * equal. Two independent messages with equal body text differ in transaction
 * id, message id, content location and/or raw push bytes, so they stay
 * distinct. The decoded body text is never part of the identity.
 */
object MmsIdentity {
    fun inbound(
        subscriptionId: Int,
        address: String?,
        messageId: String?,
        transactionId: String?,
        contentLocation: String?,
        rawPushSha256: String
    ): String {
        val material = buildString {
            append("mms-in").append('\u0000')
            append(subscriptionId).append('\u0000')
            append(normalizeAddress(address)).append('\u0000')
            append(messageId.orDash()).append('\u0000')
            append(transactionId.orDash()).append('\u0000')
            append(contentLocation.orDash()).append('\u0000')
            append(rawPushSha256)
        }
        return MmsDigest.sha256(material)
    }

    /** Phone-like addresses keep their digits and a leading '+'; others are lower-cased. */
    fun normalizeAddress(address: String?): String {
        val raw = address?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        val phoneLike = raw.all { it.isDigit() || it in "+*#-() ." }
        if (!phoneLike) return raw.lowercase()
        val digits = raw.filter { it.isDigit() }
        if (digits.isEmpty()) return raw.lowercase()
        return if (raw.trimStart().startsWith("+")) "+$digits" else digits
    }

    private fun String?.orDash(): String = this?.takeIf { it.isNotBlank() } ?: "-"
}
