package org.novadialer.phone.sms

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.Telephony
import android.util.Log
import org.novadialer.phone.BuildConfig
import org.novadialer.phone.R
import org.novadialer.phone.messaging.MarkReadNotificationAction
import org.novadialer.phone.ui.MainActivity
import java.io.IOException
import java.security.MessageDigest

/** Android ROLE_SMS gate. The role is never requested from this packet. */
class AndroidSmsRoleGate(private val context: Context) : SmsRoleGate {

    override fun experimentEnabled(): Boolean = BuildConfig.SMS_ROLE_EXPERIMENT

    override fun isRoleOwner(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val roleManager = context.getSystemService(RoleManager::class.java) ?: return false
        return roleManager.isRoleAvailable(RoleManager.ROLE_SMS) &&
            roleManager.isRoleHeld(RoleManager.ROLE_SMS)
    }

    /**
     * Intent for the explicit experimental UI only. Deliberately not called in
     * this packet: no role is switched.
     */
    fun requestRoleIntent(): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val roleManager = context.getSystemService(RoleManager::class.java) ?: return null
        return if (roleManager.isRoleAvailable(RoleManager.ROLE_SMS)) {
            roleManager.createRequestRoleIntent(RoleManager.ROLE_SMS)
        } else {
            null
        }
    }
}

/**
 * Parses one SMS_DELIVER intent.
 *
 * A single Telephony.Sms.Intents.getMessagesFromIntent(intent) call is used so
 * the platform decides the phone type (3GPP or 3GPP2). Its result is paired 1:1
 * with the original raw PDU array: the counts must match and every pair must be
 * non-null. Raw bytes are used only for the per-delivery identity digest.
 */
data class ParsedDelivery(
    val parts: List<InboundSmsPart>,
    val malformed: Int,
    val reason: String? = null
)

object AndroidSmsPduParser {

    fun parse(intent: Intent, subscriptionId: Int): ParsedDelivery {
        val raw = intent.extras?.get("pdus") as? Array<*>
            ?: return ParsedDelivery(emptyList(), malformed = 0, reason = "no pdus extra")

        val messages = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull()
        if (messages == null || messages.size != raw.size) {
            return ParsedDelivery(
                emptyList(),
                malformed = raw.size,
                reason = "parsed count ${messages?.size ?: "null"} != raw count ${raw.size}"
            )
        }

        val sender = messages.firstNotNullOfOrNull { it?.originatingAddress }
        val parts = ArrayList<InboundSmsPart>(raw.size)
        var malformed = 0
        for (index in raw.indices) {
            val pdu = raw[index] as? ByteArray
            val message = messages[index]
            if (pdu == null || message == null) {
                malformed++
                continue
            }
            val body = message.messageBody.orEmpty()
            if (body.isEmpty() || message.originatingAddress != sender) {
                malformed++
                continue
            }
            parts.add(
                InboundSmsPart(
                    originatingAddress = message.originatingAddress,
                    displayOriginatingAddress = message.displayOriginatingAddress,
                    body = body,
                    timestampMillis = message.timestampMillis,
                    subscriptionId = subscriptionId,
                    pduSha256 = sha256(pdu)
                )
            )
        }
        return ParsedDelivery(parts, malformed)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString(separator = "") { "%02x".format(it) }
}

/** Writes normal inbox rows into the system Telephony provider and keeps a delivery ledger. */
class TelephonySmsInboxStore(context: Context) : SmsInboxStore {

    private val app = context.applicationContext
    private val ledger = DeliveryLedger(app)

    @Suppress("DEPRECATION")
    override fun insertIfNew(message: AssembledSms): StoreResult {
        val db = ledger.writableDatabase
        db.beginTransaction()
        try {
            // Reserve the delivery identity first: the PRIMARY KEY makes this
            // atomic, so two receivers racing on a redelivery cannot both insert.
            val reserved = db.insertWithOnConflict(
                "delivery",
                null,
                ContentValues().apply {
                    put("id", message.deliveryId)
                    put("sms_row_id", -1L)
                    put("stored_at", System.currentTimeMillis())
                },
                SQLiteDatabase.CONFLICT_IGNORE
            )
            if (reserved == -1L) {
                db.setTransactionSuccessful()
                return StoreResult.Duplicate
            }
            val resolver = app.contentResolver
            val threadId = Telephony.Threads.getOrCreateThreadId(app, message.address)
            val values = ContentValues().apply {
                put(Telephony.Sms.THREAD_ID, threadId)
                put(Telephony.Sms.ADDRESS, message.address)
                put(Telephony.Sms.BODY, message.body)
                put(Telephony.Sms.DATE, message.timestampMillis)
                put(Telephony.Sms.DATE_SENT, message.timestampMillis)
                put(Telephony.Sms.READ, 0)
                put(Telephony.Sms.SEEN, 0)
                put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
                put(Telephony.Sms.SUBSCRIPTION_ID, message.subscriptionId)
            }
            val uri: Uri = resolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values)
                ?: throw IOException("SMS provider insert returned null")
            val rowId = uri.lastPathSegment?.toLongOrNull()
                ?: throw IOException("SMS provider returned no row id: $uri")
            if (rowId <= 0) throw IOException("SMS provider returned invalid row id: $uri")
            db.update(
                "delivery",
                ContentValues().apply { put("sms_row_id", rowId) },
                "id=?",
                arrayOf(message.deliveryId)
            )
            db.setTransactionSuccessful()
            return StoreResult.Inserted(rowId)
        } finally {
            db.endTransaction()
        }
    }

    private class DeliveryLedger(context: Context) :
        SQLiteOpenHelper(context, "sms_delivery_ledger.db", null, 1) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE delivery(" +
                    "id TEXT PRIMARY KEY," +
                    "sms_row_id INTEGER NOT NULL," +
                    "stored_at INTEGER NOT NULL)"
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }
}

/** Fresh PhoneLookup under READ_CONTACTS for alert eligibility only. */
class AndroidContactResolver(private val context: Context) : ContactResolver {

    override fun lookup(address: String): ContactLookup {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return ContactLookup.PERMISSION_DENIED
        }
        if (address.isBlank() || WITHHELD_ADDRESSES.any { address.equals(it, ignoreCase = true) }) {
            return ContactLookup.WITHHELD
        }
        return try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(address)
            )
            val projection = arrayOf(ContactsContract.PhoneLookup._ID)
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) ContactLookup.KNOWN else ContactLookup.UNKNOWN
            } ?: ContactLookup.UNKNOWN
        } catch (_: SecurityException) {
            ContactLookup.PERMISSION_DENIED
        } catch (_: Exception) {
            ContactLookup.PROVIDER_ERROR
        }
    }

    private companion object {
        val WITHHELD_ADDRESSES = listOf("anonymous", "unknown", "withheld", "private", "-1", "")
    }
}

/** Separate SMS channel, thread notification id, private lockscreen content. */
class AndroidSmsNotifier(private val context: Context) : SmsNotifier {

    private val manager = context.getSystemService(NotificationManager::class.java)

    override fun canAlert(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        ensureChannel()
        val channel = manager?.getNotificationChannel(CHANNEL_ID) ?: return false
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    override fun post(message: AssembledSms, rowId: Long): Boolean {
        // No exact inserted row, no notification: a mark-read action (or a
        // notification implying one) must never be posted for a guessed row.
        if (rowId <= 0) return false
        val notificationManager = manager ?: return false
        ensureChannel()

        val publicVersion = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("New SMS")
            .setContentText("Message received")
            .build()

        val openIntent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notificationId = threadNotificationId(message.address)
        val markReadAction = MarkReadNotificationAction.build(
            context,
            notificationId,
            smsRowIds = listOf(rowId)
        ) ?: return false

        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(message.address)
            .setContentText("New message")
            .setStyle(Notification.BigTextStyle().bigText(message.body))
            .setWhen(message.timestampMillis)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(contentIntent)
            .addAction(markReadAction)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(notificationId, notification)
        return true
    }

    private fun ensureChannel() {
        val notificationManager = manager ?: return
        if (notificationManager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SMS messages",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Incoming SMS from known contacts"
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun threadNotificationId(address: String): Int =
        NOTIFICATION_ID_BASE + (address.hashCode() and 0x0fff)

    private companion object {
        const val CHANNEL_ID = "novadialer_sms_inbox"
        const val NOTIFICATION_ID_BASE = 0x53400000
    }
}
