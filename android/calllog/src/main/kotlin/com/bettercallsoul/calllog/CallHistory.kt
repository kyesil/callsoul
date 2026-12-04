package com.bettercallsoul.calllog

import android.content.Context
import android.provider.CallLog.Calls
import androidx.core.database.getStringOrNull
import com.bettercallsoul.stats.CallDirection
import com.bettercallsoul.stats.StatCall
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The app's own copy of the call log, for the statistics. Android trims its log to about the last
 * 500 calls, too few for a year, so calls are copied here as they appear. Nothing older than
 * [keepDays] days is kept, a time the user picks. The phone's own call log is only read.
 */
class CallHistory(context: Context, private val dao: LocalDao, private val keepDays: () -> Int = { KEEP_DAYS }) {
    private val resolver = context.applicationContext.contentResolver

    fun observe(): Flow<List<CallRecord>> = dao.observeCallRecords()

    private val syncing = Mutex()

    /**
     * Drops what has grown too old and copies the calls of the time kept that aren't here yet. The app's
     * start, its coming back and the statistics all ask for it; one runs at a time.
     */
    suspend fun sync(): Unit = withContext(Dispatchers.IO) { syncing.withLock { copy() } }

    private suspend fun copy() {
        val keepFrom = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(keepDays().toLong())
        dao.deleteCallRecordsBefore(keepFrom)
        dao.deleteRingTimesBefore(keepFrom)
        val projection = arrayOf(Calls._ID, Calls.NUMBER, Calls.TYPE, Calls.DATE, Calls.DURATION)
        val cursor = runCatching {
            resolver.query(Calls.CONTENT_URI, projection, "${Calls.DATE} >= ? AND ${CallLogRepository.NOT_INTERNET_APPS}", arrayOf(keepFrom.toString()), null)
        }.getOrNull() ?: return
        val known = dao.callRecordIds(keepFrom).toHashSet()
        val calls = cursor.use {
            buildList {
                while (it.moveToNext()) {
                    if (it.getLong(0) in known) continue
                    add(CallRecord(it.getLong(0), it.getStringOrNull(1).orEmpty(), it.getInt(2), it.getLong(3), it.getLong(4)))
                }
            }
        }
        if (calls.isNotEmpty()) dao.insertCallRecords(calls)
    }

    /** How many calls are kept here: the phone's, and WhatsApp's. */
    suspend fun counts(): Pair<Int, Int> = withContext(Dispatchers.IO) { dao.callRecordCount() to dao.whatsAppCallCount() }

    /** How long the calls with these numbers lasted, over the time kept here. */
    suspend fun talkSeconds(numbers: Collection<String>): Long = withContext(Dispatchers.IO) {
        val tails = numbers.mapTo(HashSet()) { it.filter(Char::isDigit).takeLast(10) }
        dao.callRecords().filter { it.number.filter(Char::isDigit).takeLast(10) in tails }.sumOf { it.seconds }
    }

    /** How often each number was called from this phone, by its last ten digits ([callKey]): for ranking the keypad's matches. */
    suspend fun outgoingCounts(): Map<String, Int> = withContext(Dispatchers.IO) {
        dao.callRecords().filter { it.type == Calls.OUTGOING_TYPE }.groupingBy { callKey(it.number) }.eachCount()
    }

    /** A call deleted from the list by the user stops counting too. */
    suspend fun forget(ids: Collection<Long>): Unit = withContext(Dispatchers.IO) {
        ids.chunked(500).forEach { dao.deleteCallRecords(it) }
    }

    companion object {
        const val KEEP_DAYS = 365

        /** The times the user can choose from: a week, a month, a year, and up to five years. */
        val KEEP_CHOICES = listOf(7, 30, 365, 730, 1095, 1460, 1825)
    }
}

/** The same number however it is written: its last ten digits. */
fun callKey(number: String): String = number.filter(Char::isDigit).takeLast(10)

fun CallRecord.toStatCall(): StatCall = StatCall(
    number = number,
    date = date,
    seconds = seconds,
    direction = when (type) {
        Calls.INCOMING_TYPE, Calls.ANSWERED_EXTERNALLY_TYPE -> CallDirection.Incoming
        Calls.OUTGOING_TYPE -> CallDirection.Outgoing
        Calls.MISSED_TYPE, Calls.REJECTED_TYPE -> CallDirection.Missed
        else -> CallDirection.Other
    },
)
