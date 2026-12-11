package org.novadialer.phone.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log

/**
 * SMS_DELIVER receiver.
 *
 * The manifest requires android.permission.BROADCAST_SMS (system-only sender)
 * and disables this component unless the experimental build flag is on. The
 * role and experiment flag are re-checked here before any provider access.
 */
class InboundSmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return

        val roleGate = AndroidSmsRoleGate(context)
        if (!roleGate.experimentEnabled() || !roleGate.isRoleOwner()) return

        val subscriptionId = intent.getIntExtra("subscription", -1)
        val parsed = AndroidSmsPduParser.parse(intent, subscriptionId)
        if (parsed.parts.isEmpty() && parsed.malformed == 0) return

        val coordinator = InboundSmsCoordinator(
            roleGate = roleGate,
            store = TelephonySmsInboxStore(context),
            contacts = AndroidContactResolver(context),
            notifier = AndroidSmsNotifier(context)
        )
        val report = coordinator.deliver(parsed.parts, parsed.malformed)
        when (report.outcome) {
            DeliverOutcome.MALFORMED, DeliverOutcome.PERSIST_FAILED ->
                Log.e(
                    TAG,
                    "SMS_DELIVER ${report.outcome} (parsed=${parsed.parts.size} " +
                        "malformed=${parsed.malformed}): ${parsed.reason ?: report.reason}"
                )
            else -> Unit
        }
    }

    private companion object {
        const val TAG = "InboundSmsReceiver"
    }
}
