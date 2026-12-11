package org.novadialer.phone.sms

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import java.io.IOException

/**
 * SubscriptionManager-backed list of active SIM subscriptions.
 *
 * The list is only a chooser source: nothing here picks a subscription. The
 * caller must pass the user's explicit choice to [SubscriptionSelector].
 */
class AndroidSubscriptionSelector(private val context: Context) {

    fun activeSubscriptions(): List<ActiveSubscription> {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val manager = context.getSystemService(SubscriptionManager::class.java) ?: return emptyList()
        val infos = try {
            manager.activeSubscriptionInfoList
        } catch (_: SecurityException) {
            null
        } ?: return emptyList()

        return infos
            .sortedBy { it.simSlotIndex }
            .map { info ->
                ActiveSubscription(
                    subscriptionId = info.subscriptionId,
                    slotIndex = info.simSlotIndex,
                    carrierName = info.carrierName?.toString().orEmpty(),
                    displayName = info.displayName?.toString().orEmpty()
                )
            }
    }
}

/**
 * Telephony.Sms projection plus the durable per-part ledger for outbound SMS.
 *
 * The provider row is inserted as a true QUEUED row (no DATE_SENT, no SENT
 * type) before the radio is touched. The ledger is the source of truth for
 * per-part aggregation and is updated with a revision-checked transaction, so
 * concurrent or late PendingIntent callbacks cannot lose an update.
 */
class TelephonyOutgoingSmsStore(context: Context) : OutgoingAttemptStore {

    private val app = context.applicationContext
    private val ledger = OutboundAttemptLedger(app)

    override fun persistQueued(outgoing: OutgoingSms, timestampMillis: Long): Long {
        val resolver = app.contentResolver
        val threadId = Telephony.Threads.getOrCreateThreadId(app, outgoing.address)
        val values = ContentValues().apply {
            put(Telephony.Sms.THREAD_ID, threadId)
            put(Telephony.Sms.ADDRESS, outgoing.address)
            put(Telephony.Sms.BODY, outgoing.body)
            put(Telephony.Sms.DATE, timestampMillis)
            put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.SEEN, 1)
            put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_QUEUED)
            put(Telephony.Sms.SUBSCRIPTION_ID, outgoing.subscriptionId)
            put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_PENDING)
            // Deliberately no DATE_SENT: nothing has been sent yet.
        }
        val uri = resolver.insert(Telephony.Sms.CONTENT_URI, values)
            ?: throw IOException("outgoing SMS provider insert returned null")
        val rowId = uri.lastPathSegment?.toLongOrNull()
            ?: throw IOException("outgoing SMS provider returned no row id: $uri")
        try {
            ledger.createAttempt(rowId, outgoing)
        } catch (t: Throwable) {
            // Never leave an orphan provider row without its durable attempt.
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
        return rowId
    }

    override fun load(rowId: Long): AttemptState? = ledger.load(rowId)

    override fun compareAndSet(expected: AttemptState, next: AttemptState): Boolean =
        ledger.compareAndSet(expected, next)

    override fun writeProviderRow(state: AttemptState) {
        val uri = ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, state.attempt.rowId)
        val values = ContentValues().apply {
            when (state.stage) {
                AttemptStage.QUEUED -> {
                    put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_QUEUED)
                    put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_PENDING)
                }

                AttemptStage.DISPATCHED, AttemptStage.SENT_PARTIAL -> {
                    put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_OUTBOX)
                    put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_PENDING)
                }

                AttemptStage.SENT -> {
                    put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_SENT)
                    put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_NONE)
                    put(Telephony.Sms.DATE_SENT, System.currentTimeMillis())
                }

                AttemptStage.DELIVERED -> {
                    put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_SENT)
                    put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_NONE)
                }

                AttemptStage.FAILED -> {
                    put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_FAILED)
                    put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_FAILED)
                    put(Telephony.Sms.ERROR_CODE, state.errorCode)
                }
            }
        }
        app.contentResolver.update(uri, values, null, null)
    }

    /** Durable per-attempt/per-part ledger with revision-checked updates. */
    private class OutboundAttemptLedger(context: Context) :
        SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE $TABLE_ATTEMPT (
                    row_id INTEGER PRIMARY KEY,
                    token TEXT NOT NULL UNIQUE,
                    subscription_id INTEGER NOT NULL,
                    address TEXT NOT NULL,
                    parts INTEGER NOT NULL,
                    stage TEXT NOT NULL,
                    error_code INTEGER NOT NULL DEFAULT 0,
                    revision INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE $TABLE_PART (
                    row_id INTEGER NOT NULL,
                    part_index INTEGER NOT NULL,
                    sent TEXT NOT NULL,
                    delivered TEXT NOT NULL,
                    error_code INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY(row_id, part_index)
                )
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

        fun createAttempt(rowId: Long, outgoing: OutgoingSms) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.insertOrThrow(
                    TABLE_ATTEMPT,
                    null,
                    ContentValues().apply {
                        put("row_id", rowId)
                        put("token", outgoing.token)
                        put("subscription_id", outgoing.subscriptionId)
                        put("address", outgoing.address)
                        put("parts", outgoing.parts)
                        put("stage", AttemptStage.QUEUED.name)
                        put("error_code", 0)
                        put("revision", 1L)
                    }
                )
                for (index in 0 until outgoing.parts) {
                    db.insertOrThrow(
                        TABLE_PART,
                        null,
                        ContentValues().apply {
                            put("row_id", rowId)
                            put("part_index", index)
                            put("sent", PartStage.NONE.name)
                            put("delivered", PartStage.NONE.name)
                            put("error_code", 0)
                        }
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        fun load(rowId: Long): AttemptState? {
            val db = readableDatabase
            var attempt: SendAttempt? = null
            var stage = AttemptStage.QUEUED
            var errorCode = 0
            var revision = 1L
            db.query(
                TABLE_ATTEMPT,
                arrayOf("token", "subscription_id", "address", "parts", "stage", "error_code", "revision"),
                "row_id = ?",
                arrayOf(rowId.toString()),
                null,
                null,
                null
            ).use { cursor ->
                if (!cursor.moveToFirst()) return null
                attempt = SendAttempt(
                    rowId = rowId,
                    subscriptionId = cursor.getInt(1),
                    address = cursor.getString(2),
                    parts = cursor.getInt(3),
                    token = cursor.getString(0)
                )
                stage = runCatching { AttemptStage.valueOf(cursor.getString(4)) }
                    .getOrDefault(AttemptStage.FAILED)
                errorCode = cursor.getInt(5)
                revision = cursor.getLong(6)
            }
            val exact = attempt ?: return null
            val parts = MutableList(exact.parts) { PartRecord() }
            db.query(
                TABLE_PART,
                arrayOf("part_index", "sent", "delivered", "error_code"),
                "row_id = ?",
                arrayOf(rowId.toString()),
                null,
                null,
                "part_index ASC"
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val index = cursor.getInt(0)
                    if (index !in 0 until exact.parts) return null
                    parts[index] = PartRecord(
                        sent = runCatching { PartStage.valueOf(cursor.getString(1)) }
                            .getOrDefault(PartStage.FAILED),
                        delivered = runCatching { PartStage.valueOf(cursor.getString(2)) }
                            .getOrDefault(PartStage.FAILED),
                        errorCode = cursor.getInt(3)
                    )
                }
            }
            return AttemptState(exact, stage, parts, errorCode, revision)
        }

        /**
         * Conditional update: the revision is verified and written inside one
         * SQLite transaction, so two racing callbacks serialize and only the
         * one that still sees [expected]'s revision commits.
         */
        fun compareAndSet(expected: AttemptState, next: AttemptState): Boolean {
            if (next.revision != expected.revision + 1) return false
            val db = writableDatabase
            db.beginTransaction()
            try {
                val storedRevision = db.query(
                    TABLE_ATTEMPT,
                    arrayOf("revision"),
                    "row_id = ? AND token = ?",
                    arrayOf(expected.attempt.rowId.toString(), expected.attempt.token),
                    null,
                    null,
                    null
                ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
                if (storedRevision != expected.revision) return false

                val rows = db.update(
                    TABLE_ATTEMPT,
                    ContentValues().apply {
                        put("stage", next.stage.name)
                        put("error_code", next.errorCode)
                        put("revision", next.revision)
                    },
                    "row_id = ? AND revision = ?",
                    arrayOf(expected.attempt.rowId.toString(), expected.revision.toString())
                )
                if (rows != 1) return false

                for (index in next.parts.indices) {
                    val part = next.parts[index]
                    if (part == expected.parts[index]) continue
                    db.update(
                        TABLE_PART,
                        ContentValues().apply {
                            put("sent", part.sent.name)
                            put("delivered", part.delivered.name)
                            put("error_code", part.errorCode)
                        },
                        "row_id = ? AND part_index = ?",
                        arrayOf(expected.attempt.rowId.toString(), index.toString())
                    )
                }
                db.setTransactionSuccessful()
                return true
            } finally {
                db.endTransaction()
            }
        }
    }

    private companion object {
        const val DB_NAME = "sms_outbound_attempts.db"
        const val DB_VERSION = 1
        const val TABLE_ATTEMPT = "attempt"
        const val TABLE_PART = "part"
    }
}

/**
 * SmsManager boundary: explicit subscription, multipart split through
 * divideMessage, and per-part sent/delivered PendingIntents bound to the exact
 * durable attempt token + provider row + subscription.
 */
class AndroidSmsSender(private val context: Context) : SmsSender {

    private val app = context.applicationContext

    @Suppress("DEPRECATION")
    override fun divideMessage(body: String): List<String> =
        SmsManager.getDefault().divideMessage(body).toList()

    @Suppress("DEPRECATION")
    override fun send(attempt: SendAttempt, parts: List<String>): Boolean {
        if (attempt.subscriptionId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) return false
        if (parts.isEmpty()) return false
        // Re-check at dispatch: a stale choice must never fall back to a default SIM.
        if (!isActiveSubscription(attempt.subscriptionId)) return false

        val manager = SmsManager.getDefault().createForSubscriptionId(attempt.subscriptionId)
        val sentIntents = ArrayList<PendingIntent>(parts.size)
        val deliveredIntents = ArrayList<PendingIntent>(parts.size)
        for (index in parts.indices) {
            sentIntents.add(statusIntent(attempt, index, CallbackKind.SENT))
            deliveredIntents.add(statusIntent(attempt, index, CallbackKind.DELIVERED))
        }
        return try {
            manager.sendMultipartTextMessage(
                attempt.address,
                null,
                ArrayList(parts),
                sentIntents,
                deliveredIntents
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "SMS dispatch failed", e)
            false
        }
    }

    private fun isActiveSubscription(subscriptionId: Int): Boolean {
        val manager = app.getSystemService(SubscriptionManager::class.java) ?: return false
        val active = try {
            manager.activeSubscriptionInfoList
        } catch (_: SecurityException) {
            null
        } ?: return false
        return active.any { it.subscriptionId == subscriptionId }
    }

    private fun statusIntent(attempt: SendAttempt, partIndex: Int, kind: CallbackKind): PendingIntent {
        val intent = Intent(app, OutgoingSmsStatusReceiver::class.java).apply {
            action = when (kind) {
                CallbackKind.SENT -> ACTION_SMS_SENT
                CallbackKind.DELIVERED -> ACTION_SMS_DELIVERED
            }
            putExtra(EXTRA_TOKEN, attempt.token)
            putExtra(EXTRA_ROW_ID, attempt.rowId)
            putExtra(EXTRA_SUBSCRIPTION_ID, attempt.subscriptionId)
            putExtra(EXTRA_PART_INDEX, partIndex)
        }
        // Token + row + part + stage: collisions only overwrite extras, and the
        // receiver rejects anything whose token does not match the durable row.
        var requestCode = attempt.token.hashCode()
        requestCode = 31 * requestCode + attempt.rowId.hashCode()
        requestCode = 31 * requestCode + partIndex
        requestCode = 31 * requestCode + if (kind == CallbackKind.DELIVERED) 1 else 0
        return PendingIntent.getBroadcast(
            app,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        private const val TAG = "AndroidSmsSender"
        const val ACTION_SMS_SENT = "org.novadialer.phone.sms.SMS_SENT"
        const val ACTION_SMS_DELIVERED = "org.novadialer.phone.sms.SMS_DELIVERED"
        const val EXTRA_TOKEN = "org.novadialer.phone.sms.ATTEMPT_TOKEN"
        const val EXTRA_ROW_ID = "org.novadialer.phone.sms.ROW_ID"
        const val EXTRA_SUBSCRIPTION_ID = "org.novadialer.phone.sms.SUBSCRIPTION_ID"
        const val EXTRA_PART_INDEX = "org.novadialer.phone.sms.PART_INDEX"
    }
}

/**
 * Applies one sent/delivered PendingIntent to the durable attempt.
 *
 * The pending intents are explicit, immutable and target a non-exported
 * receiver; the token/row/subscription/part extras are re-validated against
 * the ledger before anything is written.
 */
class OutgoingSmsStatusReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.component?.packageName != context.packageName) return
        val kind = when (intent.action) {
            AndroidSmsSender.ACTION_SMS_SENT -> CallbackKind.SENT
            AndroidSmsSender.ACTION_SMS_DELIVERED -> CallbackKind.DELIVERED
            else -> return
        }
        val token = intent.getStringExtra(AndroidSmsSender.EXTRA_TOKEN).orEmpty()
        val rowId = intent.getLongExtra(AndroidSmsSender.EXTRA_ROW_ID, -1L)
        val subscriptionId = intent.getIntExtra(
            AndroidSmsSender.EXTRA_SUBSCRIPTION_ID,
            NO_SUBSCRIPTION_ID
        )
        val partIndex = intent.getIntExtra(AndroidSmsSender.EXTRA_PART_INDEX, -1)
        if (token.isBlank() || rowId < 0L || subscriptionId == NO_SUBSCRIPTION_ID || partIndex < 0) {
            return
        }

        val roleGate = AndroidSmsRoleGate(context)
        if (!roleGate.experimentEnabled()) return
        OutgoingAttemptReporter(
            roleGate = roleGate,
            store = TelephonyOutgoingSmsStore(context)
        ).onCallback(
            PartCallback(
                token = token,
                rowId = rowId,
                subscriptionId = subscriptionId,
                partIndex = partIndex,
                kind = kind,
                resultCode = resultCode
            )
        )
    }
}
