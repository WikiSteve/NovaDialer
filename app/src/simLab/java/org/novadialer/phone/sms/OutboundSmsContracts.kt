package org.novadialer.phone.sms

/**
 * Contracts and pure decisions for the experimental outbound SMS path.
 *
 * Android-free so subscription selection, SIM-vs-SIP routing, the
 * persistence-before-send order and PendingIntent outcome mapping are all
 * unit-testable on the JVM. Android implementations live in
 * AndroidSmsOutbound.kt.
 */

/** Sentinel used by SubscriptionManager for "no subscription". */
const val NO_SUBSCRIPTION_ID = -1

/** One active cellular subscription the user may explicitly send from. */
data class ActiveSubscription(
    val subscriptionId: Int,
    val slotIndex: Int,
    val carrierName: String,
    val displayName: String
) {
    /** User-visible label, never used to pick a subscription automatically. */
    val label: String
        get() = displayName.trim()
            .ifBlank { carrierName.trim() }
            .ifBlank { "SIM ${slotIndex + 1}" }
}

sealed interface SubscriptionSelection {
    data class Selected(val subscription: ActiveSubscription) : SubscriptionSelection
    data class Rejected(val reason: String) : SubscriptionSelection
}

/**
 * Resolves an explicit user choice against the currently active subscriptions.
 *
 * There is deliberately no default: a missing or stale choice is rejected
 * instead of silently falling back to the system default SIM.
 */
object SubscriptionSelector {

    fun select(
        activeSubscriptions: List<ActiveSubscription>,
        chosenSubscriptionId: Int?
    ): SubscriptionSelection {
        if (activeSubscriptions.isEmpty()) {
            return SubscriptionSelection.Rejected("no active SIM subscription")
        }
        if (chosenSubscriptionId == null || chosenSubscriptionId == NO_SUBSCRIPTION_ID) {
            return SubscriptionSelection.Rejected("no SIM subscription chosen")
        }
        val chosen = activeSubscriptions.firstOrNull { it.subscriptionId == chosenSubscriptionId }
            ?: return SubscriptionSelection.Rejected("chosen SIM subscription is not active")
        return SubscriptionSelection.Selected(chosen)
    }
}

/** Parsed sms:/smsto: compose request. */
data class ComposeTarget(val address: String, val body: String)

/** Parses the data URI of SENDTO/SEND intents without touching Android APIs. */
object SmsComposeTargetParser {

    private val SCHEMES = listOf("smsto:", "sms:")

    fun parse(data: String?, bodyExtra: String? = null): ComposeTarget? {
        val raw = data?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val scheme = SCHEMES.firstOrNull { raw.startsWith(it, ignoreCase = true) } ?: return null

        var rest = raw.substring(scheme.length)
        if (rest.startsWith("//")) rest = rest.substring(2)

        val queryIndex = rest.indexOf('?')
        val addressPart = if (queryIndex >= 0) rest.substring(0, queryIndex) else rest
        val query = if (queryIndex >= 0) rest.substring(queryIndex + 1) else ""

        // Drop URI parameters such as ;subject=... before the address.
        val address = percentDecode(addressPart.substringBefore(';')).trim()
        if (address.isEmpty()) return null

        val bodyFromQuery = query.split('&')
            .map { it.split('=', limit = 2) }
            .firstOrNull { it.size == 2 && it[0].equals("body", ignoreCase = true) }
            ?.let { percentDecode(it[1]) }
            .orEmpty()

        val body = bodyExtra?.takeIf { it.isNotBlank() } ?: bodyFromQuery
        return ComposeTarget(address = address, body = body)
    }

    /** Percent-decoding that keeps '+' literal (phone numbers must survive). */
    internal fun percentDecode(value: String): String {
        if ('%' !in value) return value
        val out = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val current = value[index]
            if (current == '%' && index + 2 < value.length) {
                val decoded = value.substring(index + 1, index + 3).toIntOrNull(16)
                if (decoded != null) {
                    out.append(decoded.toChar())
                    index += 3
                    continue
                }
            }
            out.append(current)
            index++
        }
        return out.toString()
    }
}

/** Which messaging transport the caller asked for. */
enum class OutboundTransport { SIM_SMS, SIP_MESSAGE }

sealed interface OutboundRoute {
    data class SimSms(val subscription: ActiveSubscription) : OutboundRoute

    /** Delegate to the existing SIP MESSAGE path; the SIM state is never consulted. */
    data object SipMessage : OutboundRoute

    data class Rejected(val reason: String) : OutboundRoute
}

/**
 * Keeps the two transports separate: a SIP request never reads or falls back
 * to a SIM subscription, and a SIM request needs an explicit subscription.
 */
object OutboundSmsRouter {

    fun route(
        requested: OutboundTransport,
        activeSubscriptions: List<ActiveSubscription>,
        chosenSubscriptionId: Int?
    ): OutboundRoute = when (requested) {
        OutboundTransport.SIP_MESSAGE -> OutboundRoute.SipMessage
        OutboundTransport.SIM_SMS -> when (
            val selection = SubscriptionSelector.select(activeSubscriptions, chosenSubscriptionId)
        ) {
            is SubscriptionSelection.Selected -> OutboundRoute.SimSms(selection.subscription)
            is SubscriptionSelection.Rejected -> OutboundRoute.Rejected(selection.reason)
        }
    }
}

/**
 * Projection of one durable send attempt onto the Telephony.Sms provider row.
 *
 * QUEUED is written before the radio is touched; SENT only after every part
 * reported a successful send callback; DELIVERED only after every part also
 * reported a successful delivery report.
 */
enum class OutgoingSmsStatus { QUEUED, OUTBOX, SENT, DELIVERED, FAILED }

/** Row written to Telephony.Sms before the radio is asked to send. */
data class OutgoingSms(
    val address: String,
    val body: String,
    val subscriptionId: Int,
    val parts: Int,
    /** Unique attempt identity carried by every sent/delivered PendingIntent. */
    val token: String
)

/** Sending boundary around SmsManager. */
interface SmsSender {
    /** Multipart split; the Android implementation uses SmsManager.divideMessage. */
    fun divideMessage(body: String): List<String>

    /**
     * Dispatches the parts and wires the per-part sent/delivered PendingIntents
     * to the exact durable attempt. Returns false when the platform rejected
     * the dispatch.
     */
    fun send(attempt: SendAttempt, parts: List<String>): Boolean
}

/** Maps PendingIntent result codes to per-part evidence and provider states. */
object OutgoingSmsOutcome {

    /** android.app.Activity.RESULT_OK, repeated so the mapping stays JVM-pure. */
    const val RESULT_OK = -1

    fun fromSentResult(resultCode: Int): PartStage =
        if (resultCode == RESULT_OK) PartStage.SENT else PartStage.FAILED

    fun fromDeliveredResult(resultCode: Int): PartStage =
        if (resultCode == RESULT_OK) PartStage.DELIVERED else PartStage.FAILED

    /** Provider-row projection of an aggregated attempt stage. */
    fun rowStateFor(stage: AttemptStage): OutgoingSmsStatus = when (stage) {
        AttemptStage.QUEUED -> OutgoingSmsStatus.QUEUED
        AttemptStage.DISPATCHED, AttemptStage.SENT_PARTIAL -> OutgoingSmsStatus.OUTBOX
        AttemptStage.SENT -> OutgoingSmsStatus.SENT
        AttemptStage.DELIVERED -> OutgoingSmsStatus.DELIVERED
        AttemptStage.FAILED -> OutgoingSmsStatus.FAILED
    }
}
