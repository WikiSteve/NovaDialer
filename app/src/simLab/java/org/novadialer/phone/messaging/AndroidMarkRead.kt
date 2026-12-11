package org.novadialer.phone.messaging

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.Telephony

/**
 * Telephony provider implementation of exact-row mark-read.
 *
 * Only item URIs are written:
 *  - SMS: `content://sms/<rowId>`
 *  - MMS: `content://mms/<rowId>`
 *
 * The collection URI is never updated and no null selection is used, so a bug
 * cannot mark every message read. The affected row count is returned to
 * [MarkReadCoordinator], which requires exactly one row and then verifies
 * READ+SEEN with an independent query.
 *
 * The role is re-checked here, at the provider boundary, so a role lost
 * between the coordinator check and the write still results in no write.
 */
class TelephonyMarkReadStore(
    context: Context,
    private val roleGate: MarkReadRoleGate
) : MarkReadStore {

    private val resolver: ContentResolver = context.applicationContext.contentResolver

    override fun markReadAndSeen(target: MarkReadTarget): Int {
        if (!roleGate.isRoleOwner()) return 0
        when (readState(target)) {
            MarkReadRowState.MISSING, MarkReadRowState.NOT_INBOUND -> return 0
            else -> Unit
        }
        if (!roleGate.isRoleOwner()) return 0
        return when (target) {
            is MarkReadTarget.Sms -> updateSms(target.rowId)
            is MarkReadTarget.Mms -> updateMms(target.rowId)
        }
    }

    private fun updateSms(rowId: Long): Int = resolver.update(
        ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, rowId),
        ContentValues().apply {
            put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.SEEN, 1)
        },
        Telephony.Sms.TYPE + " = ?",
        arrayOf(Telephony.Sms.MESSAGE_TYPE_INBOX.toString())
    )

    private fun updateMms(rowId: Long): Int = resolver.update(
        ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, rowId),
        ContentValues().apply {
            put(Telephony.Mms.READ, 1)
            put(Telephony.Mms.SEEN, 1)
        },
        Telephony.Mms.MESSAGE_BOX + " = ?",
        arrayOf(Telephony.Mms.MESSAGE_BOX_INBOX.toString())
    )

    override fun readState(target: MarkReadTarget): MarkReadRowState = when (target) {
        is MarkReadTarget.Sms -> readSms(target.rowId)
        is MarkReadTarget.Mms -> readMms(target.rowId)
    }

    private fun readSms(rowId: Long): MarkReadRowState =
        resolver.query(
            ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, rowId),
            arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.READ,
                Telephony.Sms.SEEN,
                Telephony.Sms.TYPE
            ),
            null,
            null,
            null
        )?.use { cursor ->
            if (!cursor.moveToFirst() || cursor.getLong(0) != rowId) return MarkReadRowState.MISSING
            if (cursor.getInt(3) != Telephony.Sms.MESSAGE_TYPE_INBOX) {
                return MarkReadRowState.NOT_INBOUND
            }
            stateOf(cursor.getInt(1), cursor.getInt(2))
        } ?: MarkReadRowState.MISSING

    private fun readMms(rowId: Long): MarkReadRowState =
        resolver.query(
            ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, rowId),
            arrayOf(
                Telephony.Mms._ID,
                Telephony.Mms.READ,
                Telephony.Mms.SEEN,
                Telephony.Mms.MESSAGE_BOX
            ),
            null,
            null,
            null
        )?.use { cursor ->
            if (!cursor.moveToFirst() || cursor.getLong(0) != rowId) return MarkReadRowState.MISSING
            if (cursor.getInt(3) != Telephony.Mms.MESSAGE_BOX_INBOX) {
                return MarkReadRowState.NOT_INBOUND
            }
            stateOf(cursor.getInt(1), cursor.getInt(2))
        } ?: MarkReadRowState.MISSING

    private fun stateOf(read: Int, seen: Int): MarkReadRowState {
        val isRead = read == 1
        val isSeen = seen == 1
        return when {
            isRead && isSeen -> MarkReadRowState.READ_AND_SEEN
            isRead -> MarkReadRowState.READ_NOT_SEEN
            isSeen -> MarkReadRowState.SEEN_NOT_READ
            else -> MarkReadRowState.UNREAD
        }
    }
}
