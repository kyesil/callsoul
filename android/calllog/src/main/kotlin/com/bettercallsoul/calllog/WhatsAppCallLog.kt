package com.bettercallsoul.calllog

import com.bettercallsoul.whatsapp.CallApp
import com.bettercallsoul.whatsapp.CallOutcome
import com.bettercallsoul.whatsapp.FinishedCall
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * The WhatsApp calls read from its notifications. They live in the app's own table and go into the
 * recents beside the phone's calls, with negative ids so the two can't clash. Kept for a year.
 */
class WhatsAppCallLog(
    private val dao: LocalDao,
    private val callLog: CallLogRepository,
    private val contacts: ContactsRepository,
    private val keepDays: () -> Int = { CallHistory.KEEP_DAYS },
) {
    /** Read again when a contact changes too, so a new name or photo shows on the calls already kept. */
    fun observe(): Flow<List<CallEntry>> = combine(dao.observeWhatsAppCalls(), callLog.contactChanges()) { rows, _ -> rows }
        .conflate()
        .map { rows ->
            val known = callLog.knownCallers(rows.mapTo(HashSet()) { it.number })
            rows.map { row ->
                val caller = known[row.number]
                entry(row, caller?.name ?: shownName(row), caller?.photoUri)
            }
        }
        .flowOn(Dispatchers.IO)

    /** The calls with these numbers, or under [name] when a notification gave no number. */
    suspend fun historyFor(numbers: Collection<String>, name: String? = null): List<CallEntry> = withContext(Dispatchers.IO) {
        val tails = numbers.mapTo(HashSet(), ::tail)
        dao.whatsAppCalls()
            .filter { row -> if (callable(row).isBlank()) row.name == name else tail(row.number) in tails }
            .map { row -> entry(row, shownName(row), null) }
    }

    /**
     * Someone who isn't saved comes from WhatsApp with their number as the name: that is left out, so
     * the row shows the label given to the number, or the number itself, like any other unsaved caller.
     */
    private fun shownName(row: WhatsAppCall): String? =
        row.name.takeUnless { row.number.isNotBlank() && looksLikeNumber(it) }

    /** Older versions kept "WhatsApp Call", what a hidden number comes as, in place of the number. */
    private fun callable(row: WhatsAppCall) = row.number.takeIf { it.any(Char::isDigit) }.orEmpty()

    private fun tail(number: String) = number.filter(Char::isDigit).takeLast(10)

    private fun entry(row: WhatsAppCall, name: String?, photoUri: String?) = CallEntry(
        id = -row.id,
        number = callable(row),
        name = name,
        photoUri = photoUri,
        type = when (row.outcome) {
            CallOutcome.Incoming.name -> CallType.Incoming
            CallOutcome.Outgoing.name -> CallType.Outgoing
            else -> CallType.Missed
        },
        date = row.date,
        durationSeconds = if (missed(row)) 0 else row.seconds,
        whatsApp = if (row.video) WhatsAppKind.Video else WhatsAppKind.Voice,
        ringSeconds = row.seconds.takeIf { missed(row) && it > 0 },
        meet = row.app == CallApp.Meet.name,
    )

    private fun missed(row: WhatsAppCall) = row.outcome == CallOutcome.Missed.name

    /**
     * Stores a call. WhatsApp's notifications give only a name, so the number comes from the contacts;
     * someone who isn't saved shows as their number, which then is the name.
     */
    suspend fun save(call: FinishedCall): Unit = withContext(Dispatchers.IO) {
        val number = call.number.ifEmpty {
            call.name.takeIf(::looksLikeNumber)
                ?: contacts.numberOf(call.name).orEmpty()
        }
        dao.saveWhatsAppCall(
            WhatsAppCall(
                name = call.name,
                number = number,
                video = call.video,
                outcome = call.outcome.name,
                date = call.date,
                seconds = call.seconds,
                app = call.app.name,
            ),
        )
        prune()
    }

    /** Drops the calls older than the time kept. */
    suspend fun prune(): Unit = withContext(Dispatchers.IO) {
        dao.deleteWhatsAppCallsBefore(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(keepDays().toLong()))
    }

    /** [ids] as they are in the recents: negative. */
    suspend fun forget(ids: Collection<Long>): Unit = withContext(Dispatchers.IO) {
        ids.chunked(500).forEach { chunk -> dao.deleteWhatsAppCalls(chunk.map { -it }) }
    }
}

/** A name that is only a phone number, as WhatsApp gives for someone who isn't saved ("+90 532 123 45 67"). */
internal fun looksLikeNumber(name: String): Boolean = name.count(Char::isDigit) >= 7 && name.none(Char::isLetter)
