package org.novadialer.phone.messaging

import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import org.novadialer.phone.sms.AndroidSmsRoleGate

/**
 * App-process mark-read action for SMS/MMS notifications and (future) inbox UI.
 *
 * Non-exported: only PendingIntents created by this app can deliver it. The
 * extras carry exact Telephony row ids - there is no thread-wide or
 * provider-wide selector - and the role is re-checked by [MarkReadCoordinator]
 * and again at the provider boundary. Success never cancels a notification
 * here: alerts use one shared notification slot per thread (see
 * AndroidSmsNotifier), so cancelling that shared id on an older row's
 * success could remove a newer unread alert that replaced it (stale-intent
 * TOCTOU). Until an exact notification-instance identity exists
 * (per-delivery notify(tag, id) — deferred future work, not done here),
 * this receiver deliberately omits auto-cancel. Consequence: after
 * mark-as-read the (old) notification remains visible until the user
 * dismisses it or taps its content (the content intent's existing
 * setAutoCancel(true) then removes it); a newer unread alert under the
 * same slot is never removed by an older intent.
 *
 * SIP local read state is not touched here; it stays in the SIP chat store.
 */
class MarkReadReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null || intent.action != ACTION_MARK_READ) return

        val smsIds = intent.getLongArrayExtra(EXTRA_SMS_ROW_IDS) ?: LongArray(0)
        val mmsIds = intent.getLongArrayExtra(EXTRA_MMS_ROW_IDS) ?: LongArray(0)
        val targets = smsIds.map { MarkReadTarget.Sms(it) } +
            mmsIds.map { MarkReadTarget.Mms(it) }
        if (targets.isEmpty()) return

        val smsRoleGate = AndroidSmsRoleGate(context)
        val roleGate = object : MarkReadRoleGate {
            override fun experimentEnabled() = smsRoleGate.experimentEnabled()
            override fun isRoleOwner() = smsRoleGate.isRoleOwner()
        }
        val coordinator = MarkReadCoordinator(
            roleGate = roleGate,
            store = TelephonyMarkReadStore(context, roleGate)
        )
        val report = coordinator.markRead(targets)
        if (report.outcome == MarkReadOutcome.MARKED) {
            // EXTRA_NOTIFICATION_ID is retained for logging/diagnostics only
            // and is never used to cancel: the id is the shared per-thread
            // slot, which may already hold a newer unread alert (see class
            // KDoc). No activeNotifications check-then-cancel either — that
            // races the same slot and is deliberately not done.
            val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, NO_NOTIFICATION_ID)
            if (notificationId != NO_NOTIFICATION_ID) {
                Log.d(TAG, "mark-read applied for notification $notificationId; leaving it in place")
            }
        } else {
            Log.w(TAG, "mark-read ${report.outcome}: ${report.reason.orEmpty()}")
        }
    }

    companion object {
        const val ACTION_MARK_READ = "org.novadialer.phone.action.MARK_READ"
        const val EXTRA_SMS_ROW_IDS = "org.novadialer.phone.extra.SMS_ROW_IDS"
        const val EXTRA_MMS_ROW_IDS = "org.novadialer.phone.extra.MMS_ROW_IDS"
        const val EXTRA_NOTIFICATION_ID = "org.novadialer.phone.extra.NOTIFICATION_ID"
        const val NO_NOTIFICATION_ID = Int.MIN_VALUE

        private const val TAG = "MarkReadReceiver"
    }
}

/**
 * Builds the "Mark as read" notification action for exact provider rows.
 *
 * Returns null when there is nothing exact to mark, so a notification can
 * never offer an action that would fall back to a thread-wide update.
 */
object MarkReadNotificationAction {

    @Suppress("DEPRECATION")
    fun build(
        context: Context,
        notificationId: Int,
        smsRowIds: List<Long> = emptyList(),
        mmsRowIds: List<Long> = emptyList()
    ): Notification.Action? {
        val sms = smsRowIds.filter { it > 0 }.distinct().sorted().toLongArray()
        val mms = mmsRowIds.filter { it > 0 }.distinct().sorted().toLongArray()
        if (sms.isEmpty() && mms.isEmpty()) return null

        val intent = Intent(context, MarkReadReceiver::class.java).apply {
            action = MarkReadReceiver.ACTION_MARK_READ
            data = Uri.Builder()
                .scheme("nova-mark-read")
                .appendPath(notificationId.toString())
                .appendPath("sms")
                .appendPath(sms.joinToString(","))
                .appendPath("mms")
                .appendPath(mms.joinToString(","))
                .build()
            putExtra(MarkReadReceiver.EXTRA_SMS_ROW_IDS, sms)
            putExtra(MarkReadReceiver.EXTRA_MMS_ROW_IDS, mms)
            putExtra(MarkReadReceiver.EXTRA_NOTIFICATION_ID, notificationId)
        }
        val pending = PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Action.Builder(0, "Mark as read", pending).build()
    }
}
