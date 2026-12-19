package com.bettercallsoul.calllog

import android.annotation.SuppressLint
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.CallLog.Calls
import android.provider.ContactsContract
import android.provider.ContactsContract.PhoneLookup
import androidx.core.database.getStringOrNull
import com.bettercallsoul.diag.DebugLog
import com.bettercallsoul.spam.SearchText
import com.bettercallsoul.whatsapp.CallApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.map
import kotlin.math.abs
import kotlinx.coroutines.withContext

enum class CallType { Incoming, Outgoing, Missed, Rejected, Blocked, Other }

data class CallEntry(
    val id: Long,
    val number: String,
    val name: String?,
    val photoUri: String?,
    val type: CallType,
    val date: Long,
    val durationSeconds: Long,
    /** Set for a WhatsApp call read from its notification; its id is negative and [number] may be empty. */
    val whatsApp: WhatsAppKind? = null,
    /** How long a missed or declined call rang, when this app was the one that saw it ring. */
    val ringSeconds: Long? = null,
    /** A call of Google Meet's, read like WhatsApp's: [whatsApp] then says only voice or video. */
    val meet: Boolean = false,
    /** For an internet call the calling app also wrote into the phone's log: that row, to call back through. */
    val logId: Long? = null,
)

/**
 * Puts each unanswered call's ring time on it. The log has no field for it, so the two are matched
 * by number and start: the log dates a call by when it was created, as [RingTime.date] does.
 */
fun List<CallEntry>.withRingTimes(rings: List<RingTime>): List<CallEntry> {
    if (rings.isEmpty()) return this
    val byNumber = rings.groupBy { it.number.filter(Char::isDigit).takeLast(10) }
    return map { call ->
        if (call.type != CallType.Missed && call.type != CallType.Rejected) return@map call
        val ring = byNumber[call.number.filter(Char::isDigit).takeLast(10)].orEmpty()
            .filter { abs(it.date - call.date) <= RING_MATCH_MILLIS }
            .minByOrNull { abs(it.date - call.date) }
        if (ring == null) call else call.copy(ringSeconds = ring.seconds)
    }
}

private const val RING_MATCH_MILLIS = 30_000L

/** A number's contact: the name and small photo the address book has for it. */
data class KnownCaller(val name: String, val photoUri: String?)

class CallLogRepository(context: Context) {
    private val resolver = context.applicationContext.contentResolver

    internal companion object {
        /** Up to this many numbers are looked up one by one, which matches formats exactly. */
        private const val ONE_BY_ONE = 60
        private const val TAIL_DIGITS = 9
        private const val SEARCH_LIMIT = 500
        private const val MAX_NAMED = 200
        private const val MIN_TAIL = 6
        private const val ANDROID_17 = 37
        private const val APP_CALLS = 300

        /** Leaves out the log's rows of the internet call apps this app records on its own. */
        val NOT_INTERNET_APPS = listOf("com.google.android.apps.tachyon", "com.whatsapp", "com.whatsapp.w4b")
            .joinToString(" AND ", prefix = "(${Calls.PHONE_ACCOUNT_COMPONENT_NAME} IS NULL OR (", postfix = "))") {
                "${Calls.PHONE_ACCOUNT_COMPONENT_NAME} NOT LIKE '$it/%'"
            }
    }
    private val refreshes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Reads the calls again now: a contact changed here, so the names beside them may have too. */
    fun refresh() {
        refreshes.tryEmit(Unit)
    }

    /**
     * Ticks once at the start and whenever a contact changes, here or in another app: names and photos
     * shown beside calls come from the address book.
     */
    fun contactChanges(): Flow<Unit> = merge(changes(ContactsContract.Contacts.CONTENT_URI), refreshes).conflate()

    /** Re-reads when the log changes, and when contacts do, since names come from the address book. */
    fun observe(limit: Int = 300): Flow<List<CallEntry>> =
        merge(changes(Calls.CONTENT_URI), changes(ContactsContract.Contacts.CONTENT_URI), refreshes)
            .conflate()
            .map { query(null, emptyArray(), limit) }
            .flowOn(Dispatchers.IO)

    /** Ticks at the start and when the log changes, where it can hold the calling apps' own rows. */
    fun appCallChanges(): Flow<Unit> = if (holdsAppCalls) changes(Calls.CONTENT_URI) else flowOf(Unit)

    private val holdsAppCalls = Build.VERSION.SDK_INT >= ANDROID_17

    /**
     * WhatsApp's and Meet's calls as those apps wrote them into the phone's log: from Android 17 on they
     * may, and Android leaves such rows out unless asked for them. Empty while they don't take part.
     */
    suspend fun appCalls(): List<CallEntry> = withContext(Dispatchers.IO) {
        if (!holdsAppCalls) return@withContext emptyList()
        val uri = withAppCalls().buildUpon().appendQueryParameter(Calls.LIMIT_PARAM_KEY, APP_CALLS.toString()).build()
        val projection = arrayOf(
            Calls._ID, Calls.NUMBER, Calls.CACHED_NAME, Calls.TYPE, Calls.DATE, Calls.DURATION, Calls.FEATURES,
            Calls.PHONE_ACCOUNT_COMPONENT_NAME, Calls.PREFERRED_DISPLAY_NAME,
        )
        runCatching {
            resolver.query(uri, projection, "${Calls.UUID} IS NOT NULL", null, "${Calls.DATE} DESC")?.use {
                buildList {
                    while (it.moveToNext()) {
                        val app = CallApp.of(it.getStringOrNull(7)?.substringBefore('/')) ?: continue
                        val number = it.getStringOrNull(1).orEmpty().takeIf(::looksLikeNumber).orEmpty()
                        add(
                            CallEntry(
                                id = it.getLong(0),
                                number = number,
                                name = (it.getStringOrNull(8)?.ifBlank { null } ?: it.getStringOrNull(2)?.ifBlank { null })
                                    ?.takeUnless { name -> number.isNotEmpty() && looksLikeNumber(name) },
                                photoUri = null,
                                type = callType(it.getInt(3)),
                                date = it.getLong(4),
                                durationSeconds = it.getLong(5),
                                whatsApp = if (it.getInt(6) and Calls.FEATURES_VIDEO != 0) WhatsAppKind.Video else WhatsAppKind.Voice,
                                meet = app == CallApp.Meet,
                                logId = it.getLong(0),
                            ),
                        )
                    }
                }
            }
        }.onFailure { DebugLog.w("CallLog", "app calls: ${it.javaClass.simpleName}") }.getOrNull().orEmpty()
    }

    @SuppressLint("NewApi") // Only asked where [holdsAppCalls].
    private fun withAppCalls(): Uri = Calls.CONTENT_URI_WITH_VOIP_CALLS.buildUpon()
        .apply { if (Calls.CONTENT_URI_WITH_VOIP_CALLS.getQueryParameter(Calls.INCLUDE_VOIP_CALLS_PARAM_KEY) == null) appendQueryParameter(Calls.INCLUDE_VOIP_CALLS_PARAM_KEY, "true") }
        .build()

    suspend fun historyFor(number: String, limit: Int = 50): List<CallEntry> =
        withContext(Dispatchers.IO) {
            // The log stores the same line as 0532..., +90532... and so on.
            val tail = number.filter(Char::isDigit).takeLast(10)
            if (tail.isEmpty()) emptyList() else query("${Calls.NUMBER} LIKE ?", arrayOf("%$tail"), limit)
        }

    suspend fun lastCall(number: String): CallEntry? = historyFor(number, limit = 1).firstOrNull()

    private fun changes(uri: Uri): Flow<Unit> = callbackFlow {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                trySend(Unit)
            }
        }
        resolver.registerContentObserver(uri, true, observer)
        trySend(Unit)
        awaitClose { resolver.unregisterContentObserver(observer) }
    }.conflate()

    private fun query(selection: String?, args: Array<String>, limit: Int): List<CallEntry> {
        val projection = arrayOf(
            Calls._ID, Calls.NUMBER, Calls.CACHED_NAME, Calls.CACHED_PHOTO_URI,
            Calls.TYPE, Calls.DATE, Calls.DURATION,
        )
        val uri = Calls.CONTENT_URI.buildUpon()
            .appendQueryParameter(Calls.LIMIT_PARAM_KEY, limit.toString())
            .build()
        // Meet writes its calls to a number into the log too, under its own account. This app keeps
        // those itself, as Meet's, so the log's copy would show the same call twice, as a phone call.
        val where = listOfNotNull(selection?.let { "($it)" }, NOT_INTERNET_APPS).joinToString(" AND ")
        val cursor = resolver.query(uri, projection, where, args, "${Calls.DATE} DESC")
            ?: return emptyList()
        // The log's cached name is only what the dialer of the day wrote down: missing when another
        // app was the dialer or the contact was added afterwards, stale after a rename or delete.
        // So each number is looked up in the address book once per read, and the cached name is
        // used only when contacts can't be read. Many numbers are matched against the saved ones,
        // read once, rather than looked up one by one.
        class Row(val id: Long, val number: String, val cachedName: String?, val photo: String?, val type: Int, val date: Long, val seconds: Long)
        val rows = cursor.use {
            buildList {
                while (it.moveToNext()) {
                    add(
                        Row(
                            it.getLong(0), it.getStringOrNull(1).orEmpty(), it.getStringOrNull(2)?.takeIf(String::isNotBlank),
                            it.getStringOrNull(3), it.getInt(4), it.getLong(5), it.getLong(6),
                        ),
                    )
                }
            }
        }
        val numbers = rows.mapTo(HashSet()) { it.number }.filter(String::isNotBlank)
        var canLookUp = true
        val people: (String) -> KnownCaller? = try {
            if (numbers.size > ONE_BY_ONE) {
                val saved = savedNumbers()
                // Nothing saved, or contacts that can't be read: the log's own names, then.
                if (saved.isEmpty()) canLookUp = false
                ({ number -> saved[tailOf(number)] })
            } else {
                val found = numbers.associateWith { lookUp(it) }
                ({ number -> found[number] })
            }
        } catch (_: SecurityException) {
            canLookUp = false
            ({ _ -> null })
        }
        return rows.map { row ->
            val person = if (canLookUp && row.number.isNotBlank()) people(row.number) else null
            CallEntry(
                id = row.id,
                number = row.number,
                name = if (canLookUp) person?.name else row.cachedName,
                photoUri = if (canLookUp) person?.photoUri else row.photo,
                type = callType(row.type),
                date = row.date,
                durationSeconds = row.seconds,
            )
        }
    }

    /**
     * The calls with [text] in them: digits anywhere in the number, or a contact or one of [labels] (by
     * number) that has every word of it, in any order. Asked of the log itself, so the whole history is
     * searched, not only what the recents have read.
     */
    suspend fun search(text: String, labels: Map<String, String>, limit: Int = SEARCH_LIMIT): List<CallEntry> =
        withContext(Dispatchers.IO) {
            val tails = LinkedHashSet<String>()
            labels.forEach { (number, label) -> if (SearchText.matches(listOf(label, number), text)) tails += tailOf(number) }
            val parts = ArrayList<String>()
            val args = ArrayList<String>()
            if (SearchText.isNumber(text)) {
                SearchText.digitForms(text).filter { it.length >= 2 }.forEach {
                    parts += "${Calls.NUMBER} LIKE ?"
                    args += "%$it%"
                }
            }
            if (text.any(Char::isLetterOrDigit)) {
                val tagged = labels.entries.associate { (number, label) -> tailOf(number) to label }
                // The best matches first, should there be more than the log can be asked for at once.
                tails += savedNumbers().mapNotNull { (tail, person) ->
                    val fields = listOfNotNull(person.name, tagged[tail], tail)
                    if (SearchText.matches(fields, text)) tail to (SearchText.match(person.name, text)?.ordinal ?: Int.MAX_VALUE) else null
                }.sortedBy { it.second }.map { it.first }
            }
            tails.filter { it.length >= MIN_TAIL }.take(MAX_NAMED).forEach {
                parts += "${Calls.NUMBER} LIKE ?"
                args += "%$it"
            }
            if (parts.isEmpty()) emptyList() else query(parts.joinToString(" OR "), args.toTypedArray(), limit)
        }

    /** Removes the calls from the phone's call log; the app is the default phone app, so it may. */
    suspend fun delete(ids: Collection<Long>): Unit = withContext(Dispatchers.IO) {
        val uri = if (holdsAppCalls) withAppCalls() else Calls.CONTENT_URI
        ids.chunked(500).forEach { chunk ->
            resolver.delete(uri, "${Calls._ID} IN (${chunk.joinToString()})", null)
        }
    }

    /** The contact behind each of [numbers]; numbers outside the contacts are left out. */
    suspend fun knownCallers(numbers: Collection<String>): Map<String, KnownCaller> = withContext(Dispatchers.IO) {
        val wanted = numbers.filter(String::isNotBlank)
        // A long history has more numbers than it is worth asking about one by one: the saved numbers
        // are read once and matched by their last digits.
        if (wanted.size > ONE_BY_ONE) {
            val saved = savedNumbers()
            return@withContext wanted.mapNotNull { number -> saved[tailOf(number)]?.let { number to it } }.toMap()
        }
        wanted.mapNotNull { number ->
            runCatching { lookUp(number) }.getOrNull()?.let { number to it }
        }.toMap()
    }

    /** Every saved number by its last digits, with the name and photo of its contact. */
    private fun savedNumbers(): Map<String, KnownCaller> {
        val phone = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER,
            NameOrder.nameColumn, ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI,
        )
        val found = HashMap<String, KnownCaller>()
        runCatching {
            resolver.query(phone, projection, null, null, null)?.use {
                while (it.moveToNext()) {
                    val name = it.getStringOrNull(2)?.takeIf(String::isNotBlank) ?: continue
                    val number = it.getStringOrNull(1) ?: it.getStringOrNull(0) ?: continue
                    found.putIfAbsent(tailOf(number), KnownCaller(name, it.getStringOrNull(3)))
                }
            }
        }
        return found
    }

    private fun tailOf(number: String) = number.filter(Char::isDigit).takeLast(TAIL_DIGITS)

    private fun lookUp(number: String): KnownCaller? {
        val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        val projection = arrayOf(NameOrder.nameColumn, PhoneLookup.PHOTO_THUMBNAIL_URI)
        return resolver.query(uri, projection, null, null, null)?.use {
            if (it.moveToFirst()) it.getStringOrNull(0)?.takeIf(String::isNotBlank)?.let { name -> KnownCaller(name, it.getStringOrNull(1)) } else null
        }
    }

    private fun callType(value: Int): CallType = when (value) {
        Calls.INCOMING_TYPE, Calls.ANSWERED_EXTERNALLY_TYPE -> CallType.Incoming
        Calls.OUTGOING_TYPE -> CallType.Outgoing
        Calls.MISSED_TYPE -> CallType.Missed
        Calls.REJECTED_TYPE -> CallType.Rejected
        Calls.BLOCKED_TYPE -> CallType.Blocked
        else -> CallType.Other
    }
}
