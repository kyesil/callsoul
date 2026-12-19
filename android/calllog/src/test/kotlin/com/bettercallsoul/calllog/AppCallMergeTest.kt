package com.bettercallsoul.calllog

import kotlin.test.Test
import kotlin.test.assertEquals

class AppCallMergeTest {
    private fun call(id: Long, date: Long, type: CallType = CallType.Missed, meet: Boolean = false, logId: Long? = null) =
        CallEntry(id, "+905321000001", "Ali", null, type, date, 0, WhatsAppKind.Voice, meet = meet, logId = logId)

    @Test
    fun theSameCallIsShownOnce() {
        val merged = withLogged(listOf(call(-1, 100_000)), listOf(call(7, 104_000, logId = 7)))
        assertEquals(listOf(-1L to 7L), merged.map { it.id to it.logId })
    }

    @Test
    fun aCallOnlyTheLogHasIsAdded() {
        val merged = withLogged(
            listOf(call(-1, 100_000)),
            listOf(call(7, 900_000, logId = 7), call(8, 101_000, CallType.Outgoing, logId = 8), call(9, 100_000, meet = true, logId = 9)),
        )
        assertEquals(setOf(-1L, 7L, 8L, 9L), merged.map { it.id }.toSet())
        assertEquals(7L, merged.first().id)
    }
}
