package com.bettercallsoul.whatsapp

import com.bettercallsoul.spam.SearchText

enum class CallPhase { Ringing, Dialing, Ongoing, Missed }

/** The internet calling apps whose calls are followed: their name is what the log keeps. */
enum class CallApp(val packages: Set<String>) {
    WhatsApp(setOf("com.whatsapp", "com.whatsapp.w4b")),
    Meet(setOf("com.google.android.apps.tachyon"));

    companion object {
        fun of(packageName: String?): CallApp? = entries.firstOrNull { packageName in it.packages }
    }
}

data class CallNotice(
    val name: String,
    val video: Boolean,
    val phase: CallPhase,
    val number: String = "",
    /** Where the notification's timer counts from: the moment the call was answered. */
    val talkingSince: Long? = null,
)

enum class CallOutcome { Incoming, Outgoing, Missed }

data class FinishedCall(
    val name: String,
    val number: String,
    val video: Boolean,
    val outcome: CallOutcome,
    val date: Long,
    /** How long the two talked; for a missed call, how long it rang, when that was seen. */
    val seconds: Long,
    val app: CallApp = CallApp.WhatsApp,
)

/** What Telecom knows of a finished call: exact times, where the notifications leave a guess. */
data class TelecomCall(
    val name: String,
    val number: String,
    val video: Boolean,
    val incoming: Boolean,
    val createdAt: Long,
    /** 0 if nobody answered. */
    val connectedAt: Long,
    val endedAt: Long,
    val app: CallApp = CallApp.WhatsApp,
) {
    fun finished(): FinishedCall {
        val answered = connectedAt > 0
        val outcome = when {
            !incoming -> CallOutcome.Outgoing
            answered -> CallOutcome.Incoming
            else -> CallOutcome.Missed
        }
        val millis = when {
            answered -> endedAt - connectedAt
            outcome == CallOutcome.Missed -> endedAt - createdAt
            else -> 0
        }
        return FinishedCall(name, number, video, outcome, createdAt, millis.coerceAtLeast(0) / 1000, app)
    }
}

/** Remembers Telecom's calls, so that the notifications of the same call aren't stored a second time. */
class TelecomCoverage {
    private var live = 0
    private var lastEnd = 0L

    /** Whether a call is going on right now. */
    val active: Boolean get() = live > 0

    fun opened() {
        live++
    }

    fun closed(end: Long) {
        live = (live - 1).coerceAtLeast(0)
        lastEnd = maxOf(lastEnd, end)
    }

    /** Whether a call that began at [start] is one of them. A missed call's note comes just after its end. */
    fun covers(start: Long): Boolean = live > 0 || start <= lastEnd + MARGIN_MILLIS

    private companion object {
        const val MARGIN_MILLIS = 60_000L
    }
}

/**
 * Reads a WhatsApp notification. WhatsApp offers no other way to learn about its calls, so this goes
 * by the notification's category and the words of its text, in the app's languages. The words
 * are a guess at WhatsApp's own: a call in another language still counts, as a voice call.
 */
object WhatsAppNotices {
    private const val CATEGORY_CALL = "call"
    private const val CATEGORY_MISSED = "missed_call"
    private const val CATEGORY_MESSAGE = "msg"
    private const val LONGEST_LABEL = 40

    // English, Turkish, Arabic, Russian, then German, Spanish, French, Italian, Portuguese, Indonesian.
    private val VIDEO = words("video", "görüntülü", "فيديو", "видео", "vídeo", "vidéo")
    private val CALL = words(
        "call", "arama", "aranıyor", "çalıyor", "مكالمة", "вызов", "звонок",
        "anruf", "llamada", "llamando", "appel", "chiamata", "chamada", "chamando", "panggilan", "memanggil",
    )
    private val MISSED = words("missed", "cevapsız", "فائت", "пропущ", "verpasst", "perdida", "manqué", "persa", "tak terjawab")
    private val INCOMING = words("incoming", "gelen", "وارد", "входящ", "eingehend", "entrante", "entrant", "in arrivo", "recebida", "masuk")
    private val ONGOING = words("ongoing", "devam eden", "جارية", "текущ", "laufend", "aktuell", "en curso", "en cours", "in corso", "em andamento", "berlangsung")
    private val DIALING = words(
        "calling", "ringing", "aranıyor", "çalıyor", "جارٍ الاتصال", "вызов", "звонок",
        "klingelt", "wird angerufen", "llamando", "sonando", "sonnerie", "squilla", "chiamando", "chamando", "tocando", "memanggil", "berdering",
    )

    private fun words(vararg list: String) = list.map(SearchText::fold)

    private fun String.hasAny(words: List<String>) = words.any { it in this }

    fun read(title: String?, text: String?, category: String?, chronometer: Boolean): CallNotice? {
        if (category == CATEGORY_MESSAGE) return null
        val first = title.orEmpty().trim()
        val second = text.orEmpty().trim()
        // A missed call may put its label in the title and the name in the text.
        val swapped = SearchText.fold(first).hasAny(MISSED)
        val who = if (swapped) second else first
        val label = SearchText.fold(if (swapped) first else second)
        val marked = category == CATEGORY_CALL || category == CATEGORY_MISSED
        if (who.isEmpty() || who.equals("WhatsApp", ignoreCase = true)) return null
        if (!marked && (!label.hasAny(CALL) || label.length > LONGEST_LABEL)) return null
        val phase = when {
            category == CATEGORY_MISSED || label.hasAny(MISSED) -> CallPhase.Missed
            chronometer || label.hasAny(ONGOING) -> CallPhase.Ongoing
            label.hasAny(INCOMING) -> CallPhase.Ringing
            label.hasAny(DIALING) -> CallPhase.Dialing
            marked -> CallPhase.Ringing
            else -> return null
        }
        return CallNotice(who, label.hasAny(VIDEO), phase)
    }
}

/**
 * Reads a call notification of Android's own call style, as Google Meet posts them: the kind of
 * notification says whether the call rings or is on, the title names the other side. Where the style
 * says nothing, the words are read as WhatsApp's are.
 */
object CallStyleNotices {
    private const val CATEGORY_CALL = "call"
    private const val CATEGORY_MISSED = "missed_call"

    /** Android's Notification.CallStyle kinds. */
    const val TYPE_INCOMING = 1
    const val TYPE_ONGOING = 2
    const val TYPE_SCREENING = 3

    fun read(title: String?, text: String?, category: String?, chronometer: Boolean, callType: Int, video: Boolean): CallNotice? {
        val who = title.orEmpty().trim()
        if (category == CATEGORY_MISSED) {
            val words = WhatsAppNotices.read(title, text, category, chronometer)
            return words?.copy(video = words.video || video) ?: who.takeIf { it.isNotEmpty() }?.let { CallNotice(it, video, CallPhase.Missed) }
        }
        val phase = when (callType) {
            TYPE_INCOMING, TYPE_SCREENING -> CallPhase.Ringing
            TYPE_ONGOING -> if (chronometer) CallPhase.Ongoing else CallPhase.Dialing
            else -> null
        }
        if (phase == null || who.isEmpty()) {
            if (category != CATEGORY_CALL) return null
            val words = WhatsAppNotices.read(title, text, category, chronometer) ?: return null
            return words.copy(video = words.video || video)
        }
        val label = SearchText.fold(text.orEmpty())
        return CallNotice(who, video || VIDEO.any { it in label }, phase)
    }

    private val VIDEO = listOf("video", "görüntülü", "فيديو", "видео", "vídeo", "vidéo").map(SearchText::fold)
}

/**
 * Follows a call through its notifications: ringing or dialing, maybe talking, then gone. Notifications
 * replace one another as a call moves on, so a removal only counts after [flush] finds nothing new
 * came within the grace time. One call at a time, as WhatsApp itself does.
 */
class WhatsAppCallTracker(private val app: CallApp = CallApp.WhatsApp) {
    private class Live(val name: String, var number: String, var video: Boolean, val incoming: Boolean, val startedAt: Long) {
        var answeredAt: Long? = null
        var removedAt: Long? = null

        /** False when the app heard of the end only later, so the length would be made up. */
        var endKnown = true
    }

    private var live: Live? = null
    private var lastMissedName: String? = null
    private var lastMissedAt = 0L

    /** A call is being followed right now. */
    val following: Boolean get() = live != null

    /** Takes in a notification; a call that it ends, if any, comes back to be stored. */
    fun onNotice(notice: CallNotice, now: Long): FinishedCall? {
        if (notice.phase == CallPhase.Missed) return onMissed(notice, now)
        val previous = live?.takeIf { it.name != notice.name }
        val finished = previous?.let { finish(it, now) }
        if (previous != null) live = null
        val call = live ?: Live(notice.name, notice.number, notice.video, notice.phase == CallPhase.Ringing, now).also { live = it }
        call.removedAt = null
        call.endKnown = true
        call.video = call.video || notice.video
        if (call.number.isEmpty()) call.number = notice.number
        if (notice.phase == CallPhase.Ongoing && call.answeredAt == null) {
            call.answeredAt = notice.talkingSince?.coerceAtMost(now) ?: now
        }
        return finished
    }

    /** [endKnown] is false when the removal was told late: the call ended at some moment before [now]. */
    fun onRemoved(now: Long, endKnown: Boolean = true) {
        live?.removedAt = now
        live?.endKnown = endKnown
    }

    /** The call, once its last notification has been gone for [graceMillis]. */
    fun flush(now: Long, graceMillis: Long): FinishedCall? {
        val call = live ?: return null
        val removed = call.removedAt ?: return null
        if (now - removed < graceMillis) return null
        live = null
        return finish(call, removed)
    }

    private fun onMissed(notice: CallNotice, now: Long): FinishedCall? {
        val call = live?.takeIf { it.name == notice.name }
        if (call != null) {
            live = null
            // The note itself says when the ringing ended.
            call.endKnown = true
            return finish(call, now)
        }
        // WhatsApp's "missed call" note for a ring already counted when it stopped.
        if (notice.name == lastMissedName && now - lastMissedAt < SAME_MISSED_MILLIS) return null
        remember(notice.name, now)
        return FinishedCall(notice.name, notice.number, notice.video, CallOutcome.Missed, now, 0, app)
    }

    private fun finish(call: Live, end: Long): FinishedCall {
        val answered = call.answeredAt
        val outcome = when {
            !call.incoming -> CallOutcome.Outgoing
            answered != null -> CallOutcome.Incoming
            else -> CallOutcome.Missed
        }
        if (outcome == CallOutcome.Missed) remember(call.name, end)
        val seconds = when {
            !call.endKnown -> 0
            answered != null -> (end - answered).coerceAtLeast(0) / 1000
            outcome == CallOutcome.Missed -> (end - call.startedAt) / 1000
            else -> 0
        }
        return FinishedCall(call.name, call.number, call.video, outcome, call.startedAt, seconds, app)
    }

    private fun remember(name: String, at: Long) {
        lastMissedName = name
        lastMissedAt = at
    }

    private companion object {
        const val SAME_MISSED_MILLIS = 120_000L
    }
}

/**
 * Knows when the phone had the app frozen. Some phones stop an idle app and hand it everything at once
 * later: what it hears then happened at some earlier moment, not now. Told of each tick while a call is
 * followed and of each notification that came late.
 */
class FreezeWatch {
    private var lastTick = 0L
    private var thawedAt = 0L

    fun tick(now: Long) {
        if (gap(now)) thawedAt = now
        lastTick = now
    }

    fun late(now: Long) {
        thawedAt = now
    }

    /** No call is followed any more, so the ticks stop. */
    fun rest() {
        lastTick = 0
    }

    /** Whether something heard of at [now] also happened about then. */
    fun isLive(now: Long): Boolean = !gap(now) && now - thawedAt > SETTLE_MILLIS

    private fun gap(now: Long) = lastTick > 0 && now - lastTick > GAP_MILLIS

    companion object {
        const val TICK_MILLIS = 5_000L
        private const val GAP_MILLIS = 15_000L
        private const val SETTLE_MILLIS = 2_000L
    }
}

/**
 * Whether a missed call kept as starting at [date] and ringing for [seconds] is the one a note posted at
 * [noted] is about: the note comes as the ringing stops.
 */
fun isSameMissed(date: Long, seconds: Long, noted: Long): Boolean =
    date <= noted + MISSED_AFTER_MILLIS && date + seconds * 1000 >= noted - MISSED_BEFORE_MILLIS

private const val MISSED_AFTER_MILLIS = 5_000L
private const val MISSED_BEFORE_MILLIS = 30_000L
