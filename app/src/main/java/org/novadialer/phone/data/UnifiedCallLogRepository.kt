package org.novadialer.phone.data

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.provider.CallLog
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.novadialer.phone.model.CallDirection
import org.novadialer.phone.model.CallLineId
import org.novadialer.phone.model.CallTransportType
import org.novadialer.phone.model.FavoriteContact
import org.novadialer.phone.model.UnifiedCallRecord
import java.util.concurrent.atomic.AtomicLong

/**
 * Unified Call Log & Favorites repository:
 * - Persists SIP call history and Favorites (with optional pinned CallLineId) in local SQLite.
 * - Reads Android's system CallLog.Calls (GSM/VoLTE/CDMA) and resolves custom SIM names.
 * - Merges both streams chronologically into [callLogs].
 */
class UnifiedCallLogRepository(
    context: Context,
    private val simRepository: SimRepository,
    private val sipAccountRepository: SipAccountRepository
) : SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private val appContext = context.applicationContext
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshGeneration = AtomicLong(0L)

    private val _callLogs = MutableStateFlow<List<UnifiedCallRecord>>(emptyList())
    val callLogs: StateFlow<List<UnifiedCallRecord>> = _callLogs.asStateFlow()

    private val _favorites = MutableStateFlow<List<FavoriteContact>>(emptyList())
    val favorites: StateFlow<List<FavoriteContact>> = _favorites.asStateFlow()

    init {
        refreshAll()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE sip_call_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                remote_number TEXT NOT NULL,
                remote_name TEXT NOT NULL,
                account_id TEXT NOT NULL,
                account_label TEXT NOT NULL,
                direction TEXT NOT NULL,
                timestamp_ms INTEGER NOT NULL,
                duration_sec INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE favorites (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                number TEXT NOT NULL,
                pinned_line_key TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS sip_call_logs")
        db.execSQL("DROP TABLE IF EXISTS favorites")
        onCreate(db)
    }

    fun refreshAll() {
        val gen = refreshGeneration.incrementAndGet()
        ioScope.launch {
            val sipLogs = readLocalSipLogs()
            val cellularLogs = readSystemCellularLogs()
            val merged = (sipLogs + cellularLogs)
                .sortedByDescending { it.timestampMs }
                .take(300)
            val favs = readFavorites()
            // Latest-wins guard: prevent slower stale IO query from overwriting newer data
            if (gen == refreshGeneration.get()) {
                _callLogs.value = merged
                _favorites.value = favs
            }
        }
    }

    fun addSipCallRecord(
        remoteNumber: String,
        remoteName: String,
        accountId: String,
        accountLabel: String,
        direction: CallDirection,
        timestampMs: Long,
        durationSec: Long
    ) {
        ioScope.launch {
            val values = ContentValues().apply {
                put("remote_number", remoteNumber)
                put("remote_name", remoteName)
                put("account_id", accountId)
                put("account_label", accountLabel)
                put("direction", direction.name)
                put("timestamp_ms", timestampMs)
                put("duration_sec", durationSec)
            }
            writableDatabase.insert("sip_call_logs", null, values)
            refreshAll()
        }
    }

    fun clearSipCallLogs() {
        ioScope.launch {
            writableDatabase.delete("sip_call_logs", null, null)
            refreshAll()
        }
    }

    fun deleteCallRecord(record: UnifiedCallRecord) {
        deleteCallRecords(listOf(record))
    }

    fun deleteCallRecords(records: List<UnifiedCallRecord>) {
        if (records.isEmpty()) return
        ioScope.launch {
            val localIds = records.mapNotNull { it.localDbId }
            localIds.chunked(200).forEach { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                writableDatabase.delete(
                    "sip_call_logs",
                    "id IN ($placeholders)",
                    chunk.map { it.toString() }.toTypedArray()
                )
            }

            val sysIds = records.mapNotNull { it.systemCallLogId }
            if (sysIds.isNotEmpty() &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.WRITE_CALL_LOG)
                == PackageManager.PERMISSION_GRANTED
            ) {
                sysIds.chunked(200).forEach { chunk ->
                    val placeholders = chunk.joinToString(",") { "?" }
                    runCatching {
                        appContext.contentResolver.delete(
                            CallLog.Calls.CONTENT_URI,
                            "${CallLog.Calls._ID} IN ($placeholders)",
                            chunk.map { it.toString() }.toTypedArray()
                        )
                    }
                }
            }
            refreshAll()
        }
    }

    fun addFavorite(contact: FavoriteContact) {
        ioScope.launch {
            val values = ContentValues().apply {
                put("name", contact.name)
                put("number", contact.number)
                put("pinned_line_key", contact.pinnedLineKey)
            }
            writableDatabase.insert("favorites", null, values)
            _favorites.value = readFavorites()
        }
    }

    fun removeFavorite(id: Long) {
        ioScope.launch {
            writableDatabase.delete("favorites", "id = ?", arrayOf(id.toString()))
            _favorites.value = readFavorites()
        }
    }

    private fun readLocalSipLogs(): List<UnifiedCallRecord> {
        val list = mutableListOf<UnifiedCallRecord>()
        runCatching {
            readableDatabase.rawQuery(
                "SELECT id, remote_number, remote_name, account_id, account_label, direction, timestamp_ms, duration_sec " +
                    "FROM sip_call_logs ORDER BY timestamp_ms DESC LIMIT 200",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val number = cursor.getString(1)
                    val name = cursor.getString(2)
                    val accountId = cursor.getString(3)
                    val storedLabel = cursor.getString(4)
                    val liveLabel = sipAccountRepository.getAccount(accountId)?.effectiveLabel
                        ?: storedLabel.ifBlank { "SIP" }
                    val direction = runCatching {
                        CallDirection.valueOf(cursor.getString(5))
                    }.getOrDefault(CallDirection.OUTGOING)

                    list.add(
                        UnifiedCallRecord(
                            uniqueKey = "sip_$id",
                            localDbId = id,
                            transportType = CallTransportType.SIP,
                            lineId = if (accountId.isNotBlank()) CallLineId.Sip(accountId) else null,
                            lineLabel = liveLabel,
                            remoteNumber = number,
                            remoteName = name.ifBlank { number },
                            direction = direction,
                            timestampMs = cursor.getLong(6),
                            durationSec = cursor.getLong(7)
                        )
                    )
                }
            }
        }
        return list
    }

    private fun readSystemCellularLogs(): List<UnifiedCallRecord> {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_CALL_LOG)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }

        val list = mutableListOf<UnifiedCallRecord>()
        val projection = arrayOf(
            CallLog.Calls._ID,
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION,
            CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME,
            CallLog.Calls.PHONE_ACCOUNT_ID
        )

        runCatching {
            appContext.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { cursor ->
                var count = 0
                while (cursor.moveToNext() && count < 200) {
                    val sysId = cursor.getLong(0)
                    val number = cursor.getString(1).orEmpty()
                    val cachedName = cursor.getString(2).orEmpty()
                    val callType = cursor.getInt(3)
                    val dateMs = cursor.getLong(4)
                    val durationSec = cursor.getLong(5)
                    val compName = cursor.getString(6)
                    val phoneAccId = cursor.getString(7)

                    // Avoid duplicating our own SIP account entries if Android ever logs them
                    if (compName?.contains(appContext.packageName) == true) continue

                    val (simLineId, simLabel) = simRepository.resolveBySystemLogIds(compName, phoneAccId)
                    val direction = when (callType) {
                        CallLog.Calls.INCOMING_TYPE -> CallDirection.INCOMING
                        CallLog.Calls.OUTGOING_TYPE -> CallDirection.OUTGOING
                        CallLog.Calls.MISSED_TYPE,
                        CallLog.Calls.REJECTED_TYPE,
                        CallLog.Calls.BLOCKED_TYPE -> CallDirection.MISSED
                        else -> CallDirection.OUTGOING
                    }

                    list.add(
                        UnifiedCallRecord(
                            uniqueKey = "cell_$sysId",
                            systemCallLogId = sysId,
                            transportType = CallTransportType.CELLULAR,
                            lineId = simLineId,
                            lineLabel = simLabel,
                            remoteNumber = number,
                            remoteName = cachedName.ifBlank { number.ifBlank { "Unknown" } },
                            direction = direction,
                            timestampMs = dateMs,
                            durationSec = durationSec
                        )
                    )
                    count++
                }
            }
        }
        return list
    }

    private fun readFavorites(): List<FavoriteContact> {
        val list = mutableListOf<FavoriteContact>()
        runCatching {
            readableDatabase.rawQuery(
                "SELECT id, name, number, pinned_line_key FROM favorites ORDER BY name ASC",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(
                        FavoriteContact(
                            id = cursor.getLong(0),
                            name = cursor.getString(1),
                            number = cursor.getString(2),
                            pinnedLineKey = cursor.getString(3)
                        )
                    )
                }
            }
        }
        return list
    }

    companion object {
        private const val DB_NAME = "novadialer.db"
        private const val DB_VERSION = 1
    }
}
