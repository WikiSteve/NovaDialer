package org.novadialer.phone.sms

import java.util.UUID

/**
 * In-call quick reply (SEND_RESPOND_VIA_MESSAGE) contracts.
 *
 * Android-free so intent parsing, trusted-action validation, SIP-vs-SIM
 * routing, explicit subscription validation and the persistence-before-send
 * order of the SIP path are unit-testable on the JVM.
 *
 * The real Telecom request is a recipient URI in the intent data plus optional
 * EXTRA_TEXT / EXTRA_SUBJECT. There is no app-defined subscription extra:
 * older AOSP passed PhoneConstants.SUBSCRIPTION_KEY ("subscription") and
 * Android 14 Telecom may bypass the default SMS app entirely and call
 * SmsManager for the PhoneAccount's subscription. We only ever use a
 * subscription that the caller supplied *and* that is currently active; a
 * missing or stale one goes to the explicit SIM picker, never to a default SIM.
 */
data class RespondViaMessageRequest(
    /** Raw intent data, e.g. sms:+15551234567 or sip:alice@pbx.local. */
    val recipientUri: String,
    /** Parsed recipient, without scheme/query/parameters. */
    val address: String,
    /** Lower-case scheme without the trailing colon. */
    val scheme: String,
    val body: String,
    val subject: String? = null,
    /** Only from the platform's "subscription" extra, validated against active SIMs. */
    val subscriptionHint: Int? = null
)

object RespondViaMessageParser {

    const val ACTION = "android.intent.action.RESPOND_VIA_MESSAGE"

    /** PhoneConstants.SUBSCRIPTION_KEY in older AOSP Telecom builds. */
    const val EXTRA_SUBSCRIPTION = "subscription"

    /**
     * Parses only the exact platform action. A different action is not a quick
     * reply, even if the data URI looks like one.
     */
    fun parse(
        action: String?,
        data: String?,
        text: String?,
        subject: String? = null,
        subscriptionHint: Int? = null
    ): RespondViaMessageRequest? {
        if (action != ACTION) return null
        val raw = data?.trim().orEmpty()
        val colon = raw.indexOf(':')
        if (colon <= 0) return null
        val scheme = raw.substring(0, colon).lowercase()
        var rest = raw.substring(colon + 1)
        if (rest.startsWith("//")) rest = rest.substring(2)
        rest = rest.substringBefore('?').substringBefore(';')
        val address = SmsComposeTargetParser.percentDecode(rest).trim()
        if (address.isEmpty()) return null

        val body = text.orEmpty()
        if (body.isBlank()) return null

        val hint = subscriptionHint?.takeIf { it != NO_SUBSCRIPTION_ID }
        return RespondViaMessageRequest(
            recipientUri = raw,
            address = address,
            scheme = scheme,
            body = body,
            subject = subject?.takeIf { it.isNotBlank() },
            subscriptionHint = hint
        )
    }
}

/** One configured SIP account that a quick reply may be delivered through. */
data class SipEndpoint(
    val accountId: String,
    val domain: String,
    val label: String = ""
)

enum class QuickReplyTransport { SIP_MESSAGE, SIM_SMS, MMS_TEXT, UNSUPPORTED }

/**
 * Transport is decided by the recipient URI alone. A SIP recipient never
 * consults SIM state, and a SIM recipient never consults SIP state. MMS
 * schemes are only routable when the MMS-lab surface is enabled; otherwise
 * they are explicitly unsupported and are never downgraded to SMS.
 */
object QuickReplyTransportResolver {
    fun resolve(
        scheme: String,
        address: String,
        mmsEnabled: Boolean = false
    ): QuickReplyTransport = when (scheme.lowercase()) {
        "sip", "sips" -> QuickReplyTransport.SIP_MESSAGE
        "sms", "smsto", "tel" -> QuickReplyTransport.SIM_SMS
        "mms", "mmsto" -> if (mmsEnabled) QuickReplyTransport.MMS_TEXT else QuickReplyTransport.UNSUPPORTED
        else -> QuickReplyTransport.UNSUPPORTED
    }

    /** SIP host of an address, without scheme, parameters or port. */
    fun hostOf(address: String): String =
        address.substringAfter('@', "")
            .substringBefore(';')
            .substringBefore(':')
            .trim()
            .lowercase()
}

sealed interface QuickReplyRoute {
    data class Sip(val address: String, val endpoint: SipEndpoint) : QuickReplyRoute
    data class SimSms(val address: String, val subscription: ActiveSubscription) : QuickReplyRoute

    /** Text-only MMS reply through the MMS-lab send path. */
    data class MmsText(val address: String, val subscription: ActiveSubscription) : QuickReplyRoute

    /** Active SIMs exist but none was explicitly named: open the SIM picker. */
    data class NeedsSimSelection(val address: String, val reason: String) : QuickReplyRoute
    data class Rejected(val reason: String) : QuickReplyRoute
}

object QuickReplyRouter {

    /**
     * @param activeSipAccountId account of the live SIP call, if any; used only
     *   to disambiguate SIP endpoints, never to pick a SIM.
     * @param mmsEnabled true only when the MMS-lab surface is compiled in.
     */
    fun route(
        request: RespondViaMessageRequest,
        activeSubscriptions: List<ActiveSubscription>,
        sipEndpoints: List<SipEndpoint>,
        activeSipAccountId: String? = null,
        mmsEnabled: Boolean = false
    ): QuickReplyRoute {
        if (request.body.isBlank()) return QuickReplyRoute.Rejected("empty quick reply body")
        return when (QuickReplyTransportResolver.resolve(request.scheme, request.address, mmsEnabled)) {
            QuickReplyTransport.SIP_MESSAGE -> routeSip(request, sipEndpoints, activeSipAccountId)
            QuickReplyTransport.SIM_SMS -> routeSim(request, activeSubscriptions)
            QuickReplyTransport.MMS_TEXT -> routeMms(request, activeSubscriptions)
            QuickReplyTransport.UNSUPPORTED ->
                QuickReplyRoute.Rejected("unsupported quick reply scheme: ${request.scheme}")
        }
    }

    private fun routeSip(
        request: RespondViaMessageRequest,
        endpoints: List<SipEndpoint>,
        activeSipAccountId: String?
    ): QuickReplyRoute {
        if (endpoints.isEmpty()) return QuickReplyRoute.Rejected("no SIP account available")
        activeSipAccountId?.let { id ->
            endpoints.firstOrNull { it.accountId == id }?.let {
                return QuickReplyRoute.Sip(request.address, it)
            }
        }
        val host = QuickReplyTransportResolver.hostOf(request.address)
        if (host.isEmpty()) return QuickReplyRoute.Rejected("SIP recipient has no host")
        val matches = endpoints.filter {
            it.domain.trim().substringBefore(':').equals(host, ignoreCase = true)
        }
        return when {
            matches.size == 1 -> QuickReplyRoute.Sip(request.address, matches.single())
            matches.isEmpty() -> QuickReplyRoute.Rejected("no SIP account matches $host")
            else -> QuickReplyRoute.Rejected("ambiguous SIP account for $host")
        }
    }

    private fun routeSim(
        request: RespondViaMessageRequest,
        activeSubscriptions: List<ActiveSubscription>
    ): QuickReplyRoute =
        when (val selection = SubscriptionSelector.select(activeSubscriptions, request.subscriptionHint)) {
            is SubscriptionSelection.Selected -> QuickReplyRoute.SimSms(request.address, selection.subscription)
            is SubscriptionSelection.Rejected ->
                if (activeSubscriptions.isEmpty()) {
                    QuickReplyRoute.Rejected(selection.reason)
                } else {
                    QuickReplyRoute.NeedsSimSelection(request.address, selection.reason)
                }
        }

    /** MMS replies use the same explicit-subscription rule as SIM SMS. */
    private fun routeMms(
        request: RespondViaMessageRequest,
        activeSubscriptions: List<ActiveSubscription>
    ): QuickReplyRoute =
        when (val selection = SubscriptionSelector.select(activeSubscriptions, request.subscriptionHint)) {
            is SubscriptionSelection.Selected -> QuickReplyRoute.MmsText(request.address, selection.subscription)
            is SubscriptionSelection.Rejected ->
                if (activeSubscriptions.isEmpty()) {
                    QuickReplyRoute.Rejected(selection.reason)
                } else {
                    QuickReplyRoute.NeedsSimSelection(request.address, selection.reason)
                }
        }
}

/** Status of a persisted SIP MESSAGE row; mirrors VoipMessageStatus. */
enum class SipMessageStatus { QUEUED, SENDING, SENT, DELIVERED, FAILED }

/** SIP chat persistence boundary (backed by VoipMessageRepository). */
interface SipMessageStore {
    /** Persists the QUEUED outgoing row first and returns its local id. */
    fun persistQueued(
        accountId: String,
        address: String,
        displayName: String,
        body: String,
        token: String
    ): String

    /** Re-keys the queued row to the SIP engine's message id. */
    fun adoptExternalId(localId: String, externalId: String): Boolean

    fun updateStatus(messageId: String, status: SipMessageStatus, errorDetail: String = "")
}

sealed interface SipDispatchResult {
    data class Dispatched(val externalId: String) : SipDispatchResult
    data class Failed(val reason: String) : SipDispatchResult
}

/** Existing SIP MESSAGE implementation boundary (UnifiedCallCoordinator). */
interface SipMessageDispatcher {
    fun dispatch(accountId: String, target: String, body: String): SipDispatchResult
}

fun SipDispatchResult.initialStatus(): SipMessageStatus = when (this) {
    is SipDispatchResult.Dispatched -> SipMessageStatus.SENDING
    is SipDispatchResult.Failed -> SipMessageStatus.FAILED
}

enum class SipQuickReplyOutcome { DISABLED, NOT_ROLE_OWNER, REJECTED, PERSIST_FAILED, DISPATCHED }

data class SipQuickReplyReport(
    val outcome: SipQuickReplyOutcome,
    val messageId: String? = null,
    val reason: String? = null
)

/**
 * SIP quick reply: persist QUEUED, re-check the role, then dispatch through the
 * existing SIP MESSAGE implementation. SmsManager is never involved.
 */
class SipQuickReplyCoordinator(
    private val roleGate: SmsRoleGate,
    private val store: SipMessageStore,
    private val dispatcher: SipMessageDispatcher,
    private val tokenFactory: () -> String = { UUID.randomUUID().toString() }
) {

    fun send(
        accountId: String,
        address: String,
        displayName: String,
        body: String
    ): SipQuickReplyReport {
        if (!roleGate.experimentEnabled()) return SipQuickReplyReport(SipQuickReplyOutcome.DISABLED)
        if (!roleGate.isRoleOwner()) return SipQuickReplyReport(SipQuickReplyOutcome.NOT_ROLE_OWNER)
        if (address.isBlank() || body.isBlank()) {
            return SipQuickReplyReport(SipQuickReplyOutcome.REJECTED, reason = "empty SIP quick reply")
        }

        val localId = try {
            store.persistQueued(accountId, address, displayName, body, tokenFactory())
        } catch (_: Exception) {
            return SipQuickReplyReport(SipQuickReplyOutcome.PERSIST_FAILED)
        }

        // Role loss suppresses the dispatch and fails the persisted row closed.
        if (!roleGate.isRoleOwner()) {
            runCatching { store.updateStatus(localId, SipMessageStatus.FAILED, "SMS role lost before SIP dispatch") }
            return SipQuickReplyReport(
                outcome = SipQuickReplyOutcome.NOT_ROLE_OWNER,
                messageId = localId,
                reason = "SMS role lost before SIP dispatch"
            )
        }

        return when (val result = dispatcher.dispatch(accountId, address, body)) {
            is SipDispatchResult.Dispatched -> {
                if (!store.adoptExternalId(localId, result.externalId)) {
                    store.updateStatus(localId, SipMessageStatus.FAILED, "SIP message id conflict")
                    SipQuickReplyReport(
                        outcome = SipQuickReplyOutcome.REJECTED,
                        messageId = localId,
                        reason = "SIP message id conflict"
                    )
                } else {
                    store.updateStatus(result.externalId, result.initialStatus())
                    SipQuickReplyReport(
                        outcome = SipQuickReplyOutcome.DISPATCHED,
                        messageId = result.externalId
                    )
                }
            }

            is SipDispatchResult.Failed -> {
                store.updateStatus(localId, SipMessageStatus.FAILED, result.reason)
                SipQuickReplyReport(
                    outcome = SipQuickReplyOutcome.REJECTED,
                    messageId = localId,
                    reason = result.reason
                )
            }
        }
    }
}
