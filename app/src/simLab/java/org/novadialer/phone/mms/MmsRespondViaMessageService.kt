package org.novadialer.phone.mms

import android.Manifest
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.IBinder
import android.telephony.TelephonyManager
import android.util.Log
import org.novadialer.phone.sms.AndroidSubscriptionSelector
import org.novadialer.phone.sms.NO_SUBSCRIPTION_ID
import org.novadialer.phone.sms.QuickReplyRoute
import org.novadialer.phone.sms.QuickReplyRouter
import org.novadialer.phone.sms.RespondViaMessageParser

/**
 * SEND_RESPOND_VIA_MESSAGE implementation for mms:/mmsto: quick replies.
 *
 * The manifest protects the service with SEND_RESPOND_VIA_MESSAGE and the
 * runtime caller is re-verified. Only the exact platform action is accepted,
 * both flags and ROLE_SMS are re-checked, and the reply is persisted as an
 * MMS OUTBOX row before SmsManager is asked to send it. An MMS reply is never
 * downgraded to SMS, and a missing/stale subscription opens the explicit SIM
 * picker instead of a default SIM.
 */
class MmsRespondViaMessageService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            handle(intent)
        } catch (t: Throwable) {
            Log.e(TAG, "RESPOND_VIA_MESSAGE (MMS) failed", t)
        } finally {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun handle(intent: Intent?) {
        if (intent == null) return
        if (intent.action != TelephonyManager.ACTION_RESPOND_VIA_MESSAGE) return
        if (checkCallingPermission(Manifest.permission.SEND_RESPOND_VIA_MESSAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "ignored: caller lacks SEND_RESPOND_VIA_MESSAGE")
            return
        }

        val gate = AndroidMmsRoleGate(this)
        if (!gate.experimentEnabled() || !gate.mmsLabEnabled() || !gate.isRoleOwner()) return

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
            Log.i(TAG, "ignored: not a valid MMS quick reply")
            return
        }

        val subscriptions = AndroidSubscriptionSelector(this).activeSubscriptions()
        val route = QuickReplyRouter.route(
            request = request,
            activeSubscriptions = subscriptions,
            sipEndpoints = emptyList(),
            mmsEnabled = true
        )
        when (route) {
            is QuickReplyRoute.MmsText -> {
                val report = MmsQuickReplyCoordinator(
                    roleGate = gate,
                    activeSubscriptions = { subscriptions },
                    store = TelephonyOutgoingMmsStore(this),
                    sender = AndroidMmsTextSender(this)
                ).send(
                    address = route.address,
                    body = request.body,
                    subscriptionId = route.subscription.subscriptionId,
                    subject = request.subject
                )
                Log.i(TAG, "MMS quick reply ${report.outcome} row=${report.rowId} reason=${report.reason}")
            }

            is QuickReplyRoute.NeedsSimSelection -> {
                // Explicit picker: the existing compose surface, never a default SIM.
                val intent = Intent(this, org.novadialer.phone.sms.SmsComposeActivity::class.java).apply {
                    data = android.net.Uri.parse("mmsto:${android.net.Uri.encode(route.address)}")
                    putExtra(Intent.EXTRA_TEXT, request.body)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                startActivity(intent)
                Log.i(TAG, "MMS quick reply needs an explicit SIM: ${route.reason}")
            }

            is QuickReplyRoute.Rejected -> Log.i(TAG, "MMS quick reply rejected: ${route.reason}")
            else -> Log.i(TAG, "MMS quick reply routed unexpectedly: $route")
        }
    }

    private companion object {
        const val TAG = "MmsRespondViaMessage"
    }
}
