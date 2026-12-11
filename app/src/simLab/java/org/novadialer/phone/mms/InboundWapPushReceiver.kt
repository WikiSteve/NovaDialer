package org.novadialer.phone.mms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SubscriptionManager
import android.util.Log
import org.novadialer.phone.sms.AndroidContactResolver
import org.novadialer.phone.sms.AndroidSubscriptionSelector

/**
 * WAP_PUSH_DELIVER receiver for MMS.
 *
 * The manifest requires android.permission.BROADCAST_WAP_PUSH (system-only
 * sender), the MMS encapsulation MIME type and the lab flag. Every gate is
 * re-checked here. The push is handed to the real pipeline on a worker thread
 * with goAsync(); a malformed or unsupported push ends in an explicit logged
 * outcome, never a silent drop presented as success.
 */
class InboundWapPushReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION) return
        if (intent.type != MMS_CONTENT_TYPE) return

        val gate = AndroidMmsRoleGate(context)
        if (!gate.experimentEnabled() || !gate.mmsLabEnabled() || !gate.isRoleOwner()) {
            Log.i(TAG, "ignored: MMS lab disabled or ROLE_SMS not held")
            return
        }

        val pushData = intent.getByteArrayExtra("data")
            ?: intent.extras?.get("pdus")?.let { pdus ->
                when (pdus) {
                    is Array<*> -> pdus.firstOrNull() as? ByteArray
                    is ByteArray -> pdus
                    else -> null
                }
            }
            ?: run {
                Log.e(TAG, "MALFORMED_PUSH: no MMS push payload")
                return
            }
        val subscriptionId = intent.getIntExtra(
            SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX,
            SubscriptionManager.INVALID_SUBSCRIPTION_ID
        )

        val pendingResult = goAsync()
        Thread {
            try {
                val parser = WapMmsPduParser()
                val coordinator = MmsInboundCoordinator(
                    roleGate = gate,
                    subscriptions = { AndroidSubscriptionSelector(context).activeSubscriptions() },
                    config = AndroidMmsConfig(context),
                    pushParser = parser,
                    downloader = AndroidMmsDownloader(context),
                    retrieveParser = parser,
                    ledger = AndroidMmsLedger(context),
                    store = TelephonyMmsProviderStore(context),
                    contacts = AndroidContactResolver(context),
                    notifier = AndroidMmsNotifier(context)
                )
                val report = coordinator.onWapPush(pushData, subscriptionId)
                if (report.outcome in EXPLICIT_FAILURES) {
                    Log.e(
                        TAG,
                        "MMS ${report.outcome} sub=$subscriptionId identity=${report.identity?.take(12)} " +
                            "reason=${report.reason}"
                    )
                } else {
                    Log.i(
                        TAG,
                        "MMS ${report.outcome} sub=$subscriptionId row=${report.mmsRowId} " +
                            "thread=${report.threadId} alerted=${report.alerted}"
                    )
                }
            } catch (t: Throwable) {
                Log.e(TAG, "MMS pipeline crashed", t)
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    private companion object {
        const val TAG = "InboundWapPush"
        const val MMS_CONTENT_TYPE = "application/vnd.wap.mms-message"
        val EXPLICIT_FAILURES = setOf(
            MmsPushOutcome.MALFORMED_PUSH,
            MmsPushOutcome.MALFORMED_RETRIEVE,
            MmsPushOutcome.MISMATCH,
            MmsPushOutcome.PROVIDER_ERROR,
            MmsPushOutcome.PERMISSION_DENIED,
            MmsPushOutcome.DOWNLOAD_FAILED,
            MmsPushOutcome.RETRYABLE,
            MmsPushOutcome.PENDING_NO_SUB,
            MmsPushOutcome.PENDING_NO_MMSC,
            MmsPushOutcome.PENDING_NO_NET,
            MmsPushOutcome.NOT_ROLE_OWNER
        )
    }
}
