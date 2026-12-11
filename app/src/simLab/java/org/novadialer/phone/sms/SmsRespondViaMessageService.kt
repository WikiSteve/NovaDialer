package org.novadialer.phone.sms

import android.Manifest
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.IBinder
import android.telephony.TelephonyManager
import android.util.Log
import org.novadialer.phone.NovaDialerApp

/**
 * SEND_RESPOND_VIA_MESSAGE implementation for in-call quick replies.
 *
 * Security and routing:
 *  - the manifest protects the service with SEND_RESPOND_VIA_MESSAGE and the
 *    runtime caller is re-verified against that signature permission;
 *  - only the exact TelephonyManager.ACTION_RESPOND_VIA_MESSAGE action is
 *    accepted, and the experiment flag plus ROLE_SMS are re-checked at entry;
 *  - the recipient URI decides the transport: sip:/sips: goes through the
 *    existing SIP MESSAGE implementation (VoipMessageRepository +
 *    UnifiedCallCoordinator) and never SmsManager; sms:/smsto:/tel: goes through
 *    SmsManager for an explicitly selected active subscription;
 *  - a subscription is only used when the platform supplied it in the
 *    "subscription" extra AND it is currently active. Missing/stale choices
 *    open the explicit SIM picker; no default SIM is ever used;
 *  - nothing is sent twice: exactly one route is executed per request.
 */
class SmsRespondViaMessageService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            handle(intent)
        } catch (t: Throwable) {
            Log.e(TAG, "RESPOND_VIA_MESSAGE failed", t)
        } finally {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun handle(intent: Intent?) {
        if (intent == null) return

        // Exact platform action only: anything else is not a quick reply.
        if (intent.action != TelephonyManager.ACTION_RESPOND_VIA_MESSAGE) return

        // Trusted provenance: manifest protection plus a runtime caller check.
        if (checkCallingPermission(Manifest.permission.SEND_RESPOND_VIA_MESSAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "ignored: caller lacks SEND_RESPOND_VIA_MESSAGE")
            return
        }

        val gate = AndroidSmsRoleGate(this)
        if (!gate.experimentEnabled() || !gate.isRoleOwner()) return

        val subscriptionHint = intent
            .getIntExtra(RespondViaMessageParser.EXTRA_SUBSCRIPTION, NO_SUBSCRIPTION_ID)
            .takeIf { it != NO_SUBSCRIPTION_ID }
        val request = RespondViaMessageParser.parse(
            action = intent.action,
            data = intent.dataString,
            text = intent.getStringExtra(Intent.EXTRA_TEXT),
            subject = intent.getStringExtra(Intent.EXTRA_SUBJECT),
            subscriptionHint = subscriptionHint
        ) ?: run {
            Log.i(TAG, "ignored: not a valid quick reply")
            return
        }

        val app = applicationContext as? NovaDialerApp ?: return
        val route = QuickReplyRouter.route(
            request = request,
            activeSubscriptions = AndroidSubscriptionSelector(this).activeSubscriptions(),
            sipEndpoints = app.sipAccountRepository.getAccounts()
                .filter { it.enabled }
                .map { SipEndpoint(it.id, it.domain, it.effectiveLabel) },
            activeSipAccountId = app.callCoordinator.activeSipAccountId()
        )

        when (route) {
            is QuickReplyRoute.MmsText -> {
                // Fail closed: MMS quick replies belong to MmsRespondViaMessageService.
                // This service never sends MMS and never falls back to SMS/SIP.
                Log.i(TAG, "ignored: MMS route is not handled by the SMS/SIP service")
                return
            }
            is QuickReplyRoute.Sip -> {
                val report = SipQuickReplyCoordinator(
                    roleGate = gate,
                    store = AndroidSipMessageStore(app.voipMessageRepository),
                    dispatcher = AndroidSipMessageDispatcher(app.callCoordinator)
                ).send(
                    accountId = route.endpoint.accountId,
                    address = route.address,
                    displayName = route.endpoint.label,
                    body = request.body
                )
                Log.i(TAG, "SIP quick reply ${report.outcome} id=${report.messageId}")
            }

            is QuickReplyRoute.SimSms -> {
                val report = OutboundSmsCoordinator(
                    roleGate = gate,
                    store = TelephonyOutgoingSmsStore(this),
                    sender = AndroidSmsSender(this)
                ).send(ComposeTarget(route.address, request.body), route.subscription)
                Log.i(TAG, "SIM quick reply ${report.outcome} row=${report.rowId} parts=${report.parts}")
            }

            is QuickReplyRoute.NeedsSimSelection -> {
                QuickReplySimChooser(this).prompt(route.address, request.body)
                Log.i(TAG, "quick reply needs an explicit SIM: ${route.reason}")
            }

            is QuickReplyRoute.Rejected -> Log.i(TAG, "quick reply rejected: ${route.reason}")
        }
    }

    private companion object {
        const val TAG = "SmsRespondViaMessage"
    }
}
