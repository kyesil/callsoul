package com.bettercallsoul

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.CallLog
import android.util.Log
import kotlin.random.Random

/**
 * Debug builds only: fills the phone's call log with made-up calls, to see how the app copes with a
 * long history. Numbers come from the contacts first, so the calls have names, then from strangers.
 *
 *     adb shell am broadcast -n dev.yesil.callsoul/.SeedCallsReceiver --ei count 15000
 */
class SeedCallsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val count = intent.getIntExtra("count", 1000)
        val pending = goAsync()
        Thread {
            val started = System.currentTimeMillis()
            val resolver = context.contentResolver
            val saved = resolver.query(
                android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null,
            )?.use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }.orEmpty()
            val random = Random(42)
            val now = System.currentTimeMillis()
            val types = intArrayOf(CallLog.Calls.INCOMING_TYPE, CallLog.Calls.OUTGOING_TYPE, CallLog.Calls.MISSED_TYPE, CallLog.Calls.REJECTED_TYPE)
            var written = 0
            // Spread over two years, newest first in time order.
            (0 until count).chunked(500).forEach { chunk ->
                val rows = chunk.map { i ->
                    val number = if (saved.isNotEmpty() && random.nextInt(3) > 0) saved[random.nextInt(saved.size)]
                    else "+90555" + (1_000_000 + random.nextInt(8_999_999))
                    val type = types[random.nextInt(types.size)]
                    ContentValues().apply {
                        put(CallLog.Calls.NUMBER, number)
                        put(CallLog.Calls.TYPE, type)
                        put(CallLog.Calls.DATE, now - (i.toLong() * 2 * 365 * 24 * 3600 * 1000 / count) - random.nextInt(60_000))
                        put(CallLog.Calls.DURATION, if (type == CallLog.Calls.INCOMING_TYPE || type == CallLog.Calls.OUTGOING_TYPE) random.nextInt(1, 1800) else 0)
                        put(CallLog.Calls.NEW, 0)
                    }
                }.toTypedArray()
                written += resolver.bulkInsert(CallLog.Calls.CONTENT_URI, rows)
            }
            Log.i("SeedCalls", "wrote $written calls in ${System.currentTimeMillis() - started}ms")
            pending.finish()
        }.start()
    }
}
