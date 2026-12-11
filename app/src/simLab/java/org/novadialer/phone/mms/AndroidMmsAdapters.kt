package org.novadialer.phone.mms

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.provider.Telephony
import android.telephony.CarrierConfigManager
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import org.novadialer.phone.BuildConfig
import org.novadialer.phone.R
import org.novadialer.phone.messaging.MarkReadNotificationAction
import org.novadialer.phone.ui.MainActivity
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Android adapters for the MMS-lab pipeline. The pure decisions stay in the
 * mms package; this file only touches the platform.
 */

/** Gate: both the SMS-role experiment and the separate MMS-lab flag must be on. */
class AndroidMmsRoleGate(private val context: Context) : MmsRoleGate {

    override fun experimentEnabled(): Boolean = BuildConfig.SMS_ROLE_EXPERIMENT

    override fun mmsLabEnabled(): Boolean = BuildConfig.MMS_LAB_ENABLED

    override fun isRoleOwner(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val roleManager = context.getSystemService(android.app.role.RoleManager::class.java) ?: return false
        return roleManager.isRoleAvailable(android.app.role.RoleManager.ROLE_SMS) &&
            roleManager.isRoleHeld(android.app.role.RoleManager.ROLE_SMS)
    }
}

/**
 * Carrier facts for the explicit subscription. The MMSC comes from the APN
 * row (mms type) for that subscription or a carrier-wide (-1) MMS APN row;
 * there is no fallback to another subscription or to a default SIM.
 */
class AndroidMmsConfig(private val context: Context) : MmsConfigSource {

    override fun mmscFor(subscriptionId: Int): String? {
        if (subscriptionId < 0) return null
        return try {
            context.contentResolver.query(
                Telephony.Carriers.CONTENT_URI,
                arrayOf(Telephony.Carriers.MMSC, Telephony.Carriers.TYPE, "sub_id"),
                "${Telephony.Carriers.CURRENT}=1",
                null,
                null
            )?.use { cursor ->
                var found: String? = null
                while (cursor.moveToNext()) {
                    val mmsc = cursor.getString(0)?.trim().orEmpty()
                    val type = cursor.getString(1).orEmpty()
                    val apnSubscription = if (cursor.isNull(2)) -1 else cursor.getInt(2)
                    val isMmsApn = type.split(',')
                        .any { it.trim().equals("mms", ignoreCase = true) }
                    if (mmsc.isNotEmpty() && isMmsApn &&
                        (apnSubscription == subscriptionId || apnSubscription == -1)
                    ) {
                        found = mmsc
                        break
                    }
                }
                found
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun hasMmsNetwork(subscriptionId: Int): Boolean {
        if (subscriptionId < 0) return false
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_MMS)) return false
        val subscriptionIds: Set<Int>? = capabilities.subscriptionIds
        return subscriptionIds.isNullOrEmpty() || subscriptionIds.contains(subscriptionId)
    }

    override fun maxMessageSize(subscriptionId: Int): Long {
        val carrier = context.getSystemService(CarrierConfigManager::class.java)
        val max = try {
            carrier?.getConfigForSubId(subscriptionId)
                ?.getInt(CarrierConfigManager.KEY_MMS_MAX_MESSAGE_SIZE_INT)
                ?: 0
        } catch (_: Exception) {
            0
        }
        return if (max > 0) max.toLong() else DEFAULT_MAX_SIZE
    }

    companion object {
        const val DEFAULT_MAX_SIZE = 300L * 1024L
    }
}

/**
 * Bounded, subscription-bound HTTP GET.
 *
 * The subscription is validated against the active list first and the request
 * is bound to an MMS-capable network for the duration. Redirects are refused,
 * the content type must be the MMS encapsulation type, and the body is capped.
 */
class AndroidMmsDownloader(private val context: Context) : MmsDownloader {

    override fun download(location: String, subscriptionId: Int, maxBytes: Long): MmsFetchResult {
        if (subscriptionId < 0) {
            return MmsFetchResult.Failed("no subscription for MMS download")
        }
        val subscriptions = context.getSystemService(SubscriptionManager::class.java)
            ?: return MmsFetchResult.Failed("no SubscriptionManager", retryable = true)
        val active = try {
            subscriptions.isActiveSubscriptionId(subscriptionId)
        } catch (_: SecurityException) {
            false
        }
        if (!active) {
            return MmsFetchResult.Failed("subscription $subscriptionId is not active")
        }

        val parsed = try {
            URL(location)
        } catch (_: Exception) {
            return MmsFetchResult.Failed("invalid MMSC location")
        }
        if (parsed.protocol != "http" && parsed.protocol != "https") {
            return MmsFetchResult.Failed("unsupported MMSC scheme: ${parsed.protocol}")
        }

        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val network = connectivity?.activeNetwork
        val previous = connectivity?.boundNetworkForProcess
        if (connectivity != null && network != null) {
            val capabilities = connectivity.getNetworkCapabilities(network)
            if (capabilities == null ||
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_MMS)
            ) {
                return MmsFetchResult.Failed("no MMS-capable network", retryable = true)
            }
            connectivity.bindProcessToNetwork(network)
        }

        var connection: HttpURLConnection? = null
        return try {
            connection = (parsed.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("Accept", MMS_CONTENT_TYPE)
            }
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                return MmsFetchResult.Failed("MMSC HTTP $code", retryable = code >= 500)
            }
            val contentType = connection.contentType.orEmpty()
            if (!contentType.contains(MMS_CONTENT_TYPE)) {
                return MmsFetchResult.Failed("unexpected MMSC content type: $contentType")
            }
            val bytes = connection.inputStream.use { readBounded(it, maxBytes) }
                ?: return MmsFetchResult.Failed("MMS response exceeds $maxBytes bytes")
            MmsFetchResult.Fetched(bytes)
        } catch (e: Exception) {
            MmsFetchResult.Failed("MMS download failed: ${e.javaClass.simpleName}", retryable = true)
        } finally {
            connection?.disconnect()
            if (connectivity != null) connectivity.bindProcessToNetwork(previous)
        }
    }

    private fun readBounded(stream: InputStream, maxBytes: Long): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private companion object {
        const val TIMEOUT_MS = 10_000
        const val MMS_CONTENT_TYPE = "application/vnd.wap.mms-message"
    }
}

/**
 * System Telephony MMS provider: one mms row per message, ordered part rows and
 * addr rows under it. Dates are stored in seconds, as the platform does.
 */
class TelephonyMmsProviderStore(context: Context) : MmsProviderStore {

    private val app = context.applicationContext
    private val resolver = app.contentResolver

    override fun threadIdFor(address: String): Long =
        Telephony.Threads.getOrCreateThreadId(app, address)

    override fun findOrphan(
        messageId: String?,
        dateMillis: Long,
        threadId: Long,
        subscriptionId: Int
    ): Long? {
        if (messageId.isNullOrBlank()) return null
        return resolver.query(
            Telephony.Mms.CONTENT_URI,
            arrayOf(Telephony.Mms._ID),
            "${Telephony.Mms.MESSAGE_ID}=? AND ${Telephony.Mms.DATE}=? AND " +
                "${Telephony.Mms.THREAD_ID}=? AND ${Telephony.Mms.SUBSCRIPTION_ID}=?",
            arrayOf(
                messageId,
                (dateMillis / 1000).toString(),
                threadId.toString(),
                subscriptionId.toString()
            ),
            null
        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
    }

    override fun insertMessage(row: MmsRow): Long {
        val values = ContentValues().apply {
            put(Telephony.Mms.THREAD_ID, row.threadId)
            put(Telephony.Mms.DATE, row.dateMillis / 1000)
            put(Telephony.Mms.DATE_SENT, row.dateSentMillis / 1000)
            put(Telephony.Mms.MESSAGE_BOX, row.messageBox)
            put(Telephony.Mms.SUBSCRIPTION_ID, row.subscriptionId)
            put(Telephony.Mms.MESSAGE_TYPE, row.messageType)
            row.contentType?.let { put(Telephony.Mms.CONTENT_TYPE, it) }
            row.messageId?.let { put(Telephony.Mms.MESSAGE_ID, it) }
            row.transactionId?.let { put(Telephony.Mms.TRANSACTION_ID, it) }
            row.subject?.let { put(Telephony.Mms.SUBJECT, it) }
            put(Telephony.Mms.MESSAGE_SIZE, row.messageSize)
            put(Telephony.Mms.READ, row.read)
            put(Telephony.Mms.SEEN, row.seen)
        }
        val uri = resolver.insert(Telephony.Mms.CONTENT_URI, values)
            ?: throw IOException("MMS provider insert returned null")
        val rowId = uri.lastPathSegment?.toLongOrNull()
            ?: throw IOException("MMS provider returned no row id: $uri")
        if (rowId <= 0) throw IOException("MMS provider returned invalid row id: $uri")
        return rowId
    }

    override fun insertPart(mmsRowId: Long, part: MmsPart): Long {
        val uri = Telephony.Mms.Part.getPartUriForMessage(mmsRowId.toString())
        val values = ContentValues().apply {
            put(Telephony.Mms.Part.MSG_ID, mmsRowId)
            put(Telephony.Mms.Part.SEQ, part.seq)
            put(Telephony.Mms.Part.CONTENT_TYPE, part.contentType)
            part.name?.let { put(Telephony.Mms.Part.NAME, it) }
            part.charset?.let { put(Telephony.Mms.Part.CHARSET, it) }
            part.contentId?.let { put(Telephony.Mms.Part.CONTENT_ID, it) }
            part.contentLocation?.let { put(Telephony.Mms.Part.CONTENT_LOCATION, it) }
            if (part.text != null) {
                put(Telephony.Mms.Part.TEXT, part.text)
            } else {
                put("data", part.data)
            }
        }
        val inserted = resolver.insert(uri, values)
            ?: throw IOException("MMS part insert returned null")
        return inserted.lastPathSegment?.toLongOrNull() ?: -1L
    }

    override fun insertAddress(mmsRowId: Long, address: MmsAddress): Long {
        val uri = Telephony.Mms.Addr.getAddrUriForMessage(mmsRowId.toString())
        val values = ContentValues().apply {
            put(Telephony.Mms.Addr.MSG_ID, mmsRowId)
            put(Telephony.Mms.Addr.ADDRESS, address.address)
            put(Telephony.Mms.Addr.TYPE, address.type)
            put(Telephony.Mms.Addr.CHARSET, 106)
        }
        val inserted = resolver.insert(uri, values)
            ?: throw IOException("MMS addr insert returned null")
        return inserted.lastPathSegment?.toLongOrNull() ?: -1L
    }

    override fun verify(mmsRowId: Long, expected: List<MmsPart>): Boolean {
        resolver.query(
            ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, mmsRowId),
            arrayOf(Telephony.Mms._ID),
            null,
            null,
            null
        )?.use { if (!it.moveToFirst()) return false } ?: return false

        val stored = HashMap<Int, Triple<String, String?, ByteArray?>>()
        resolver.query(
            Telephony.Mms.Part.getPartUriForMessage(mmsRowId.toString()),
            arrayOf(Telephony.Mms.Part.SEQ, Telephony.Mms.Part.CONTENT_TYPE, Telephony.Mms.Part.TEXT, "data"),
            null,
            null,
            "${Telephony.Mms.Part.SEQ} ASC"
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                stored[cursor.getInt(0)] = Triple(
                    cursor.getString(1).orEmpty(),
                    cursor.getString(2),
                    cursor.getBlob(3)
                )
            }
        } ?: return false

        if (stored.size != expected.size) return false
        for (part in expected) {
            val row = stored[part.seq] ?: return false
            if (row.first != part.contentType) return false
            if (part.text != null) {
                if (row.second != part.text) return false
            } else {
                val data = row.third ?: return false
                if (part.data == null || !data.contentEquals(part.data)) return false
            }
        }
        return true
    }

    override fun deleteMessage(mmsRowId: Long) {
        resolver.delete(ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, mmsRowId), null, null)
    }
}

/** App-private MMS delivery ledger; reserve is a single atomic upsert/read. */
class AndroidMmsLedger(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION), MmsLedger {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE (
                id TEXT PRIMARY KEY,
                state TEXT NOT NULL,
                mms_row_id INTEGER NOT NULL,
                message_id TEXT,
                thread_id INTEGER,
                stored_at INTEGER NOT NULL,
                cause TEXT
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    override fun reserve(identity: String): MmsReservation {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val inserted = db.insertWithOnConflict(
                TABLE,
                null,
                ContentValues().apply {
                    put("id", identity)
                    put("state", MmsLedgerState.RESERVED.name)
                    put("mms_row_id", -1L)
                    put("stored_at", System.currentTimeMillis())
                },
                SQLiteDatabase.CONFLICT_IGNORE
            )
            val result = if (inserted != -1L) {
                MmsReservation.Reserved(MmsLedgerRow(identity, MmsLedgerState.RESERVED))
            } else {
                val existing = load(db, identity)
                    ?: throw IllegalStateException("reserved row vanished: $identity")
                when (existing.state) {
                    MmsLedgerState.COMMITTED -> MmsReservation.Duplicate(existing)
                    MmsLedgerState.RESERVED -> MmsReservation.InProgress(existing)
                    MmsLedgerState.FAILED -> {
                        db.update(
                            TABLE,
                            ContentValues().apply {
                                put("state", MmsLedgerState.RESERVED.name)
                                put("cause", null as String?)
                            },
                            "id=?",
                            arrayOf(identity)
                        )
                        MmsReservation.Reserved(existing.copy(state = MmsLedgerState.RESERVED))
                    }
                }
            }
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    override fun commit(identity: String, mmsRowId: Long, messageId: String?, threadId: Long?) {
        val updated = writableDatabase.update(
            TABLE,
            ContentValues().apply {
                put("state", MmsLedgerState.COMMITTED.name)
                put("mms_row_id", mmsRowId)
                put("message_id", messageId)
                put("thread_id", threadId)
                put("stored_at", System.currentTimeMillis())
                put("cause", null as String?)
            },
            "id=?",
            arrayOf(identity)
        )
        if (updated != 1) throw IllegalStateException("no ledger row to commit: $identity")
    }

    override fun markFailed(identity: String, cause: String) {
        writableDatabase.update(
            TABLE,
            ContentValues().apply {
                put("state", MmsLedgerState.FAILED.name)
                put("cause", cause)
            },
            "id=?",
            arrayOf(identity)
        )
    }

    override fun findByMessage(messageId: String, threadId: Long): MmsLedgerRow? {
        var row: MmsLedgerRow? = null
        readableDatabase.query(
            TABLE,
            arrayOf("id", "state", "mms_row_id", "message_id", "thread_id"),
            "message_id=? AND thread_id=?",
            arrayOf(messageId, threadId.toString()),
            null,
            null,
            null
        ).use { cursor ->
            if (cursor.moveToFirst()) row = readRow(cursor)
        }
        return row
    }

    private fun load(db: SQLiteDatabase, identity: String): MmsLedgerRow? {
        var row: MmsLedgerRow? = null
        db.query(
            TABLE,
            arrayOf("id", "state", "mms_row_id", "message_id", "thread_id"),
            "id=?",
            arrayOf(identity),
            null,
            null,
            null
        ).use { cursor ->
            if (cursor.moveToFirst()) row = readRow(cursor)
        }
        return row
    }

    private fun readRow(cursor: android.database.Cursor): MmsLedgerRow =
        MmsLedgerRow(
            identity = cursor.getString(0),
            state = runCatching { MmsLedgerState.valueOf(cursor.getString(1)) }
                .getOrDefault(MmsLedgerState.FAILED),
            mmsRowId = cursor.getLong(2),
            messageId = cursor.getString(3),
            threadId = if (cursor.isNull(4)) null else cursor.getLong(4)
        )

    private companion object {
        const val DB_NAME = "mms_delivery_ledger.db"
        const val DB_VERSION = 1
        const val TABLE = "mms_delivery"
    }
}

/** Separate MMS channel, private lockscreen content, clean public version. */
class AndroidMmsNotifier(private val context: Context) : MmsNotifier {

    private val manager = context.getSystemService(NotificationManager::class.java)

    override fun canAlert(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        ensureChannel()
        val channel = manager?.getNotificationChannel(CHANNEL_ID) ?: return false
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    override fun post(message: StoredMms): Boolean {
        // No exact persisted row, no notification: the mark-read action must
        // never be attached to (or implied for) a guessed row id.
        if (message.mmsRowId <= 0) return false
        val notificationManager = manager ?: return false
        ensureChannel()

        // Public version: no sender, no body, no attachment name.
        val publicVersion = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("New message")
            .setContentText("Message received")
            .build()

        val openIntent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val contentIntent = PendingIntent.getActivity(
            context,
            message.threadId.toInt(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notificationId = threadNotificationId(message.address)
        val markReadAction = MarkReadNotificationAction.build(
            context,
            notificationId,
            mmsRowIds = listOf(message.mmsRowId)
        ) ?: return false

        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(message.address)
            .setContentText("New message")
            .setStyle(Notification.BigTextStyle().bigText(message.textPreview))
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
        notificationManager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "MMS messages",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Incoming MMS from known contacts"
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
        )
    }

    private fun threadNotificationId(address: String): Int =
        NOTIFICATION_ID_BASE + (address.hashCode() and 0x0fff)

    private companion object {
        const val CHANNEL_ID = "novadialer_mms_inbox"
        const val NOTIFICATION_ID_BASE = 0x4D4D0000
    }
}

/** Durable OUTBOX row + text part + TO addr, written before dispatch. */
class TelephonyOutgoingMmsStore(context: Context) : MmsOutgoingStore {

    private val app = context.applicationContext
    private val resolver = app.contentResolver

    override fun persistOutbox(message: OutgoingMms, timestampMillis: Long): Long {
        val threadId = Telephony.Threads.getOrCreateThreadId(app, message.address)
        val bodyBytes = message.body.toByteArray(Charsets.UTF_8)
        val values = ContentValues().apply {
            put(Telephony.Mms.THREAD_ID, threadId)
            put(Telephony.Mms.DATE, timestampMillis / 1000)
            put(Telephony.Mms.MESSAGE_BOX, Telephony.Mms.MESSAGE_BOX_OUTBOX)
            put(Telephony.Mms.SUBSCRIPTION_ID, message.subscriptionId)
            put(Telephony.Mms.MESSAGE_TYPE, MMS_MESSAGE_TYPE_SEND_REQ)
            put(Telephony.Mms.CONTENT_TYPE, MULTIPART_MIXED)
            put(Telephony.Mms.TRANSACTION_ID, message.token)
            message.subject?.let { put(Telephony.Mms.SUBJECT, it) }
            put(Telephony.Mms.MESSAGE_SIZE, bodyBytes.size.toLong())
            put(Telephony.Mms.READ, 1)
            put(Telephony.Mms.SEEN, 1)
        }
        val uri = resolver.insert(Telephony.Mms.CONTENT_URI, values)
            ?: throw IOException("outgoing MMS insert returned null")
        val rowId = uri.lastPathSegment?.toLongOrNull()
            ?: throw IOException("outgoing MMS returned no row id: $uri")
        try {
            val partUri = Telephony.Mms.Part.getPartUriForMessage(rowId.toString())
            resolver.insert(partUri, ContentValues().apply {
                put(Telephony.Mms.Part.MSG_ID, rowId)
                put(Telephony.Mms.Part.SEQ, 0)
                put(Telephony.Mms.Part.CONTENT_TYPE, "text/plain")
                put(Telephony.Mms.Part.CHARSET, 106)
                put(Telephony.Mms.Part.TEXT, message.body)
            }) ?: throw IOException("outgoing MMS text part insert returned null")

            val addrUri = Telephony.Mms.Addr.getAddrUriForMessage(rowId.toString())
            resolver.insert(addrUri, ContentValues().apply {
                put(Telephony.Mms.Addr.MSG_ID, rowId)
                put(Telephony.Mms.Addr.ADDRESS, message.address)
                put(Telephony.Mms.Addr.TYPE, MMS_ADDR_TYPE_TO)
                put(Telephony.Mms.Addr.CHARSET, 106)
            }) ?: throw IOException("outgoing MMS addr insert returned null")
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
        return rowId
    }

    override fun markDispatched(rowId: Long) {
        resolver.update(
            ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, rowId),
            ContentValues().apply {
                put(Telephony.Mms.MESSAGE_BOX, Telephony.Mms.MESSAGE_BOX_OUTBOX)
                put(Telephony.Mms.READ, 1)
                put(Telephony.Mms.SEEN, 1)
            },
            null,
            null
        )
    }

    override fun markSent(rowId: Long, messageId: String?) {
        resolver.update(
            ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, rowId),
            ContentValues().apply {
                put(Telephony.Mms.MESSAGE_BOX, Telephony.Mms.MESSAGE_BOX_SENT)
                put(Telephony.Mms.DATE_SENT, System.currentTimeMillis() / 1000)
                messageId?.let { put(Telephony.Mms.MESSAGE_ID, it) }
            },
            null,
            null
        )
    }

    override fun markFailed(rowId: Long, errorCode: Int) {
        resolver.update(
            ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, rowId),
            ContentValues().apply {
                put(Telephony.Mms.MESSAGE_BOX, Telephony.Mms.MESSAGE_BOX_FAILED)
                put(Telephony.Mms.RESPONSE_STATUS, errorCode)
            },
            null,
            null
        )
    }

    /** The token is the transaction id; late callbacks must not update another row. */
    fun tokenMatches(rowId: Long, token: String): Boolean =
        resolver.query(
            ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, rowId),
            arrayOf(Telephony.Mms.TRANSACTION_ID),
            null,
            null,
            null
        )?.use { cursor ->
            cursor.moveToFirst() && cursor.getString(0) == token
        } ?: false

    companion object {
        const val MULTIPART_MIXED = "application/vnd.wap.multipart.mixed"
    }
}

/** SmsManager.sendMultimediaMessage for the explicit subscription. */
class AndroidMmsTextSender(private val context: Context) : MmsTextSender {

    override fun send(message: OutgoingMms, rowId: Long): MmsSendResult {
        val subscriptionId = message.subscriptionId
        if (subscriptionId < 0) return MmsSendResult.Failed("no subscription")
        val subscriptions = context.getSystemService(SubscriptionManager::class.java)
        val active = try {
            subscriptions?.isActiveSubscriptionId(subscriptionId) == true
        } catch (_: SecurityException) {
            false
        }
        if (!active) return MmsSendResult.Failed("subscription is not active")

        val mmsc = AndroidMmsConfig(context).mmscFor(subscriptionId)
            ?: return MmsSendResult.Failed("no MMSC configured for the subscription")

        val contentUri = ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, rowId)
        val sentIntent = PendingIntent.getBroadcast(
            context,
            (rowId.hashCode() * 31) + message.token.hashCode(),
            Intent(context, MmsSentReceiver::class.java).apply {
                action = MmsSentReceiver.ACTION_MMS_SENT
                putExtra(MmsSentReceiver.EXTRA_ROW_ID, rowId)
                putExtra(MmsSentReceiver.EXTRA_TOKEN, message.token)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return try {
            @Suppress("DEPRECATION")
            val smsManager = SmsManager.getDefault().createForSubscriptionId(subscriptionId)
            smsManager.sendMultimediaMessage(context, contentUri, mmsc, Bundle(), sentIntent)
            MmsSendResult.Dispatched(message.token)
        } catch (e: Exception) {
            Log.e(TAG, "MMS dispatch failed", e)
            MmsSendResult.Failed("MMS dispatch failed: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val TAG = "AndroidMmsTextSender"
    }
}

/** Outcome receiver for the sendMultimediaMessage PendingIntent. */
class MmsSentReceiver : android.content.BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.component?.packageName != context.packageName) return
        if (intent.action != ACTION_MMS_SENT) return
        val rowId = intent.getLongExtra(EXTRA_ROW_ID, -1L)
        val token = intent.getStringExtra(EXTRA_TOKEN).orEmpty()
        if (rowId < 0L || token.isBlank()) return

        val gate = AndroidMmsRoleGate(context)
        if (!gate.experimentEnabled() || !gate.mmsLabEnabled()) return

        val store = TelephonyOutgoingMmsStore(context)
        if (!store.tokenMatches(rowId, token)) return
        if (resultCode == Activity.RESULT_OK) {
            store.markSent(rowId, null)
        } else {
            store.markFailed(rowId, resultCode)
        }
    }

    companion object {
        const val ACTION_MMS_SENT = "org.novadialer.phone.mms.MMS_SENT"
        const val EXTRA_ROW_ID = "org.novadialer.phone.mms.ROW_ID"
        const val EXTRA_TOKEN = "org.novadialer.phone.mms.TOKEN"
    }
}
