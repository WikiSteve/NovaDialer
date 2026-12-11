package org.novadialer.phone.mms

import org.novadialer.phone.sms.ActiveSubscription
import java.util.UUID

/**
 * Text-only MMS quick reply / compose contracts.
 *
 * Android-free so persistence-before-send, explicit-subscription validation and
 * role-loss handling are unit-testable on the JVM. An MMS reply is never
 * silently downgraded to SMS.
 */
data class OutgoingMms(
    val address: String,
    val body: String,
    val subscriptionId: Int,
    val token: String,
    val subject: String? = null
)

/** Durable outbox row plus its parts/addr, written before the radio is asked. */
interface MmsOutgoingStore {
    fun persistOutbox(message: OutgoingMms, timestampMillis: Long): Long
    fun markDispatched(rowId: Long)
    fun markSent(rowId: Long, messageId: String?)
    fun markFailed(rowId: Long, errorCode: Int)
}

sealed interface MmsSendResult {
    data class Dispatched(val token: String) : MmsSendResult
    data class Failed(val reason: String, val errorCode: Int = 0) : MmsSendResult
}

/** SmsManager.sendMultimediaMessage boundary. */
interface MmsTextSender {
    fun send(message: OutgoingMms, rowId: Long): MmsSendResult
}

enum class MmsQuickReplyOutcome {
    DISABLED,
    NOT_ROLE_OWNER,
    REJECTED,
    PERSIST_FAILED,
    DISPATCHED
}

data class MmsQuickReplyReport(
    val outcome: MmsQuickReplyOutcome,
    val rowId: Long? = null,
    val reason: String? = null
)

/**
 * Persist the OUTBOX row first, re-check the role, then hand the persisted
 * content URI to SmsManager. A failed persist sends nothing; role loss after
 * persist fails the row closed and sends nothing.
 */
class MmsQuickReplyCoordinator(
    private val roleGate: MmsRoleGate,
    private val activeSubscriptions: () -> List<ActiveSubscription>,
    private val store: MmsOutgoingStore,
    private val sender: MmsTextSender,
    private val clock: () -> Long = System::currentTimeMillis,
    private val tokenFactory: () -> String = { UUID.randomUUID().toString() }
) {

    fun send(
        address: String,
        body: String,
        subscriptionId: Int,
        subject: String? = null
    ): MmsQuickReplyReport {
        if (!roleGate.experimentEnabled() || !roleGate.mmsLabEnabled()) {
            return MmsQuickReplyReport(MmsQuickReplyOutcome.DISABLED)
        }
        if (!roleGate.isRoleOwner()) {
            return MmsQuickReplyReport(MmsQuickReplyOutcome.NOT_ROLE_OWNER)
        }
        if (address.isBlank()) {
            return MmsQuickReplyReport(MmsQuickReplyOutcome.REJECTED, reason = "missing address")
        }
        if (body.isBlank()) {
            return MmsQuickReplyReport(MmsQuickReplyOutcome.REJECTED, reason = "empty body")
        }
        // No default SIM: the chosen subscription must still be active.
        if (subscriptionId < 0) {
            return MmsQuickReplyReport(MmsQuickReplyOutcome.REJECTED, reason = "no SIM subscription chosen")
        }
        if (activeSubscriptions().none { it.subscriptionId == subscriptionId }) {
            return MmsQuickReplyReport(
                MmsQuickReplyOutcome.REJECTED,
                reason = "chosen SIM subscription is not active"
            )
        }

        val message = OutgoingMms(
            address = address,
            body = body,
            subscriptionId = subscriptionId,
            token = tokenFactory(),
            subject = subject
        )
        val rowId = try {
            store.persistOutbox(message, clock())
        } catch (_: Exception) {
            return MmsQuickReplyReport(MmsQuickReplyOutcome.PERSIST_FAILED)
        }

        if (!roleGate.isRoleOwner()) {
            runCatching { store.markFailed(rowId, ERROR_ROLE_LOST) }
            return MmsQuickReplyReport(
                MmsQuickReplyOutcome.NOT_ROLE_OWNER,
                rowId = rowId,
                reason = "SMS role lost before MMS dispatch"
            )
        }

        return when (val result = sender.send(message, rowId)) {
            is MmsSendResult.Dispatched -> {
                runCatching { store.markDispatched(rowId) }
                MmsQuickReplyReport(MmsQuickReplyOutcome.DISPATCHED, rowId = rowId)
            }
            is MmsSendResult.Failed -> {
                runCatching { store.markFailed(rowId, result.errorCode) }
                MmsQuickReplyReport(
                    MmsQuickReplyOutcome.REJECTED,
                    rowId = rowId,
                    reason = result.reason
                )
            }
        }
    }

    companion object {
        const val ERROR_ROLE_LOST = 1
    }
}

/** Parses mms:/mmsto: SENDTO/SEND data URIs without touching Android APIs. */
object MmsComposeTargetParser {

    private val SCHEMES = listOf("mmsto:", "mms:")

    fun looksLikeMms(data: String?): Boolean {
        val raw = data?.trim().orEmpty()
        return SCHEMES.any { raw.startsWith(it, ignoreCase = true) }
    }

    fun parse(data: String?, bodyExtra: String? = null): org.novadialer.phone.sms.ComposeTarget? {
        val raw = data?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val scheme = SCHEMES.firstOrNull { raw.startsWith(it, ignoreCase = true) } ?: return null
        var rest = raw.substring(scheme.length)
        if (rest.startsWith("//")) rest = rest.substring(2)
        val queryIndex = rest.indexOf('?')
        val addressPart = if (queryIndex >= 0) rest.substring(0, queryIndex) else rest
        val query = if (queryIndex >= 0) rest.substring(queryIndex + 1) else ""
        val address = org.novadialer.phone.sms.SmsComposeTargetParser
            .percentDecode(addressPart.substringBefore(';'))
            .trim()
        if (address.isEmpty()) return null
        val bodyFromQuery = query.split('&')
            .map { it.split('=', limit = 2) }
            .firstOrNull { it.size == 2 && it[0].equals("body", ignoreCase = true) }
            ?.let { org.novadialer.phone.sms.SmsComposeTargetParser.percentDecode(it[1]) }
            .orEmpty()
        val body = bodyExtra?.takeIf { it.isNotBlank() } ?: bodyFromQuery
        return org.novadialer.phone.sms.ComposeTarget(address = address, body = body)
    }
}
