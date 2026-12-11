package org.novadialer.phone.sms

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import org.novadialer.phone.R
import org.novadialer.phone.messaging.VoipMessageRepository
import org.novadialer.phone.messaging.VoipMessageSendResult
import org.novadialer.phone.model.VoipMessageStatus
import org.novadialer.phone.model.VoipMessageTransport
import org.novadialer.phone.service.UnifiedCallCoordinator

/** Maps the quick-reply SIP status vocabulary onto the existing chat store. */
fun SipMessageStatus.toVoipMessageStatus(): VoipMessageStatus = when (this) {
    SipMessageStatus.QUEUED -> VoipMessageStatus.QUEUED
    SipMessageStatus.SENDING -> VoipMessageStatus.SENDING
    SipMessageStatus.SENT -> VoipMessageStatus.SENT
    SipMessageStatus.DELIVERED -> VoipMessageStatus.DELIVERED
    SipMessageStatus.FAILED -> VoipMessageStatus.FAILED
}

/**
 * SIP chat persistence for quick replies, backed by the existing
 * VoipMessageRepository. The QUEUED row is written before the SIP engine is
 * asked to send; the row is then re-keyed to the engine message id so the
 * existing SIP state callbacks keep updating it.
 */
class AndroidSipMessageStore(private val repository: VoipMessageRepository) : SipMessageStore {

    override fun persistQueued(
        accountId: String,
        address: String,
        displayName: String,
        body: String,
        token: String
    ): String = repository.recordOutgoing(
        accountId = accountId,
        remoteAddress = address,
        remoteDisplayName = displayName,
        body = body,
        status = VoipMessageStatus.QUEUED,
        transport = VoipMessageTransport.SIP_SIMPLE,
        externalId = token
    ).id

    override fun adoptExternalId(localId: String, externalId: String): Boolean =
        repository.adoptExternalId(localId, externalId)

    override fun updateStatus(messageId: String, status: SipMessageStatus, errorDetail: String) {
        repository.updateStatus(messageId, status.toVoipMessageStatus(), errorDetail)
    }
}

/**
 * SIP MESSAGE dispatch through the existing UnifiedCallCoordinator
 * implementation. Persistence is disabled here because the quick-reply
 * coordinator already wrote the durable row first; this prevents a second row
 * and keeps exactly one SIP send path.
 */
class AndroidSipMessageDispatcher(
    private val coordinator: UnifiedCallCoordinator
) : SipMessageDispatcher {

    override fun dispatch(accountId: String, target: String, body: String): SipDispatchResult =
        when (val result = coordinator.sendSipMessage(accountId, target, body, persist = false)) {
            is VoipMessageSendResult.Dispatched -> SipDispatchResult.Dispatched(result.externalMessageId)
            is VoipMessageSendResult.Failed -> SipDispatchResult.Failed(result.reason)
        }
}

/**
 * Graceful, explicit SIM selection when a quick reply has no valid active
 * subscription: opens the compose surface prefilled with the reply, where the
 * user must still pick a SIM. Never guesses a default SIM.
 */
class QuickReplySimChooser(private val context: Context) {

    fun prompt(address: String, body: String) {
        val intent = Intent(context, SmsComposeActivity::class.java).apply {
            data = Uri.parse("smsto:${Uri.encode(address)}")
            putExtra(Intent.EXTRA_TEXT, body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager == null || !notificationsAllowed()) {
            runCatching { context.startActivity(intent) }
            return
        }
        ensureChannel(manager)
        val pending = PendingIntent.getActivity(
            context,
            address.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Choose a SIM to send")
            .setContentText("Quick reply to $address needs an explicit SIM")
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun notificationsAllowed(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun ensureChannel(manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "SMS quick replies",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Asks for an explicit SIM when a quick reply has no active subscription"
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
        )
    }

    private companion object {
        const val CHANNEL_ID = "novadialer_sms_quick_reply"
        const val NOTIFICATION_ID = 0x53401001
    }
}
