package com.bettercallsoul.whatsapp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WhatsAppNoticesTest {
    private fun read(title: String?, text: String?, category: String? = "call", chronometer: Boolean = false) =
        WhatsAppNotices.read(title, text, category, chronometer)

    @Test
    fun incomingVoiceAndVideo() {
        assertEquals(CallNotice("Ali", video = false, phase = CallPhase.Ringing), read("Ali", "Gelen sesli arama"))
        assertEquals(CallNotice("Ali", video = true, phase = CallPhase.Ringing), read("Ali", "Incoming video call"))
        assertEquals(true, read("Ali", "GELEN GÖRÜNTÜLÜ ARAMA")?.video)
    }

    @Test
    fun ongoingAndDialing() {
        assertEquals(CallPhase.Ongoing, read("Ali", "Ongoing voice call")?.phase)
        assertEquals(CallPhase.Ongoing, read("Ali", "00:12", chronometer = true)?.phase)
        assertEquals(CallPhase.Dialing, read("Ali", "Aranıyor…")?.phase)
    }

    @Test
    fun missedWithTheLabelOnEitherLine() {
        assertEquals(CallNotice("Ali", video = false, phase = CallPhase.Missed), read("Ali", "Cevapsız sesli arama", category = null))
        assertEquals(CallNotice("Ali", video = true, phase = CallPhase.Missed), read("Missed video call", "Ali", category = null))
    }

    /** As WhatsApp wrote them on a phone in English: a ring has no text at all. */
    @Test
    fun theWordsSeenOnARealPhone() {
        assertEquals(CallPhase.Ringing, read("Ali", "")?.phase)
        assertEquals(CallPhase.Dialing, read("Ali", "Calling…")?.phase)
        assertEquals(CallPhase.Dialing, read("Ali", "Ringing…")?.phase)
        assertEquals(CallPhase.Ongoing, read("Ali", "Ongoing voice call", chronometer = true)?.phase)
        assertEquals(CallPhase.Missed, read("Ali", "3 missed calls", category = "missed_call")?.phase)
    }

    @Test
    fun anUnknownLanguageStillCounts() {
        assertEquals(CallNotice("Ali", video = false, phase = CallPhase.Ringing), read("Ali", "Eingehender Sprachanruf"))
    }

    /** The newer languages, in the words WhatsApp uses for them. */
    @Test
    fun theOtherLanguages() {
        val ringing = CallNotice("Ali", video = false, phase = CallPhase.Ringing)
        assertEquals(ringing, read("Ali", "Llamada de voz entrante"))
        assertEquals(ringing, read("Ali", "Chamada de voz recebida"))
        assertEquals(ringing, read("Ali", "Appel vocal entrant"))
        assertEquals(ringing, read("Ali", "Chiamata vocale in arrivo"))
        assertEquals(ringing, read("Ali", "Panggilan suara masuk"))
        assertEquals(true, read("Ali", "Videollamada entrante")?.video)
        assertEquals(true, read("Ali", "Chamada de vídeo recebida")?.video)
        assertEquals(true, read("Ali", "Appel vidéo entrant")?.video)
        assertEquals(true, read("Ali", "Eingehender Videoanruf")?.video)
        assertEquals(CallPhase.Missed, read("Ali", "Verpasster Sprachanruf", category = null)?.phase)
        assertEquals(CallPhase.Missed, read("Llamada perdida", "Ali", category = null)?.phase)
        assertEquals(CallPhase.Missed, read("Ali", "Appel vocal manqué", category = null)?.phase)
        assertEquals(CallPhase.Missed, read("Ali", "Chiamata vocale persa", category = null)?.phase)
        assertEquals(CallPhase.Missed, read("Ali", "Panggilan suara tak terjawab", category = null)?.phase)
        assertEquals(CallPhase.Ongoing, read("Ali", "Llamada de voz en curso")?.phase)
        assertEquals(CallPhase.Ongoing, read("Ali", "Chiamata vocale in corso")?.phase)
        assertEquals(CallPhase.Dialing, read("Ali", "Llamando…")?.phase)
        assertEquals(CallPhase.Dialing, read("Ali", "Squilla…")?.phase)
        assertEquals(CallPhase.Dialing, read("Ali", "Memanggil…")?.phase)
    }

    @Test
    fun messagesAreNotCalls() {
        assertNull(read("Ali", "Cevapsız arama için özür dilerim", category = "msg"))
        assertNull(read("Ali", "Yarın geliyorum", category = null))
        assertNull(read("Ali", "Bu mesaj çok uzun ve içinde arama kelimesi geçiyor ama bir arama değil", category = null))
    }

    @Test
    fun aSummaryWithNoNameIsLeftOut() {
        assertNull(read("WhatsApp", "2 cevapsız arama", category = null))
    }
}

class WhatsAppCallTrackerTest {
    private val ring = CallNotice("Ali", video = true, phase = CallPhase.Ringing)
    private val talk = CallNotice("Ali", video = false, phase = CallPhase.Ongoing)
    private val dial = CallNotice("Ali", video = false, phase = CallPhase.Dialing)
    private val missed = CallNotice("Ali", video = false, phase = CallPhase.Missed)

    @Test
    fun anAnsweredCall() {
        val tracker = WhatsAppCallTracker()
        tracker.onNotice(ring, 1_000)
        tracker.onRemoved(5_000)
        tracker.onNotice(talk, 6_000)
        tracker.onRemoved(66_000)
        assertNull(tracker.flush(67_000, 3_000))
        val call = assertNotNull(tracker.flush(70_000, 3_000))
        assertEquals(CallOutcome.Incoming, call.outcome)
        assertEquals(60, call.seconds)
        assertEquals(1_000, call.date)
        assertTrue(call.video)
    }

    @Test
    fun aRingThatEndsIsMissedAndItsNoteDoesntCountTwice() {
        val tracker = WhatsAppCallTracker()
        tracker.onNotice(ring, 1_000)
        tracker.onRemoved(9_000)
        val call = assertNotNull(tracker.flush(12_000, 3_000))
        assertEquals(CallOutcome.Missed, call.outcome)
        assertEquals(8, call.seconds)
        assertNull(tracker.onNotice(missed, 13_000))
    }

    @Test
    fun aRingEndedByItsMissedNoteKeepsTheRingTime() {
        val tracker = WhatsAppCallTracker()
        tracker.onNotice(ring, 1_000)
        val call = assertNotNull(tracker.onNotice(missed, 46_000))
        assertEquals(CallOutcome.Missed, call.outcome)
        assertEquals(45, call.seconds)
    }

    @Test
    fun aMissedNoteAloneCounts() {
        val call = assertNotNull(WhatsAppCallTracker().onNotice(missed, 1_000))
        assertEquals(CallOutcome.Missed, call.outcome)
    }

    @Test
    fun anOutgoingCall() {
        val tracker = WhatsAppCallTracker()
        tracker.onNotice(dial, 1_000)
        tracker.onNotice(talk, 4_000)
        tracker.onRemoved(34_000)
        val call = assertNotNull(tracker.flush(40_000, 3_000))
        assertEquals(CallOutcome.Outgoing, call.outcome)
        assertEquals(30, call.seconds)
    }

    /** The phone handed the notifications over at the end of the call, all within the same moment. */
    @Test
    fun theNotificationsTimerGivesTheTalkTimeEvenIfTheyArriveLate() {
        val tracker = WhatsAppCallTracker()
        tracker.onNotice(ring, 2_000)
        tracker.onNotice(talk.copy(talkingSince = 10_000), 10_100)
        tracker.onRemoved(47_000)
        val call = assertNotNull(tracker.flush(50_100, 3_000))
        assertEquals(CallOutcome.Incoming, call.outcome)
        assertEquals(37, call.seconds)
        assertEquals(2_000, call.date)
    }

    @Test
    fun aTimerThatStartsInTheFutureCountsFromTheNotice() {
        val tracker = WhatsAppCallTracker()
        tracker.onNotice(talk.copy(talkingSince = 90_000), 10_000)
        tracker.onRemoved(40_000)
        assertEquals(30, assertNotNull(tracker.flush(43_000, 3_000)).seconds)
    }

    @Test
    fun aNewNoticeCancelsTheRemoval() {
        val tracker = WhatsAppCallTracker()
        tracker.onNotice(ring, 1_000)
        tracker.onRemoved(2_000)
        tracker.onNotice(talk, 3_000)
        assertNull(tracker.flush(10_000, 3_000))
    }
}

class TelecomCallTest {
    private val call = TelecomCall("Ali", "+905321234567", video = false, incoming = true, createdAt = 2_000, connectedAt = 10_083, endedAt = 45_406)

    @Test
    fun anAnsweredCallCountsFromTheAnswer() {
        val finished = call.finished()
        assertEquals(CallOutcome.Incoming, finished.outcome)
        assertEquals(35, finished.seconds)
        assertEquals(2_000, finished.date)
        assertEquals(CallOutcome.Outgoing, call.copy(incoming = false).finished().outcome)
        assertEquals(35, call.copy(incoming = false).finished().seconds)
    }

    @Test
    fun anUnansweredCallThatCameInIsMissedWithItsRingTime() {
        val finished = call.copy(connectedAt = 0, endedAt = 9_000).finished()
        assertEquals(CallOutcome.Missed, finished.outcome)
        assertEquals(7, finished.seconds)
    }

    @Test
    fun anUnansweredCallWeMadeHasNoTime() {
        val finished = call.copy(incoming = false, connectedAt = 0).finished()
        assertEquals(CallOutcome.Outgoing, finished.outcome)
        assertEquals(0, finished.seconds)
    }
}

class TelecomCoverageTest {
    @Test
    fun nothingIsCoveredBeforeTelecomSpeaks() {
        assertFalse(TelecomCoverage().covers(1_000_000))
    }

    @Test
    fun aCallIsCoveredWhileItLastsAndItsNotificationsAfterwards() {
        val coverage = TelecomCoverage()
        coverage.opened()
        assertTrue(coverage.active)
        assertTrue(coverage.covers(1_000_000))
        coverage.closed(1_000_000)
        assertFalse(coverage.active)
        assertTrue(coverage.covers(990_000))
        assertTrue(coverage.covers(1_030_000))
    }

    @Test
    fun aCallLongAfterIsNot() {
        val coverage = TelecomCoverage()
        coverage.opened()
        coverage.closed(1_000_000)
        assertFalse(coverage.covers(1_100_000))
    }
}

class CallStyleNoticesTest {
    private fun read(title: String?, text: String? = "", category: String? = "call", chronometer: Boolean = false, type: Int = 0, video: Boolean = false) =
        CallStyleNotices.read(title, text, category, chronometer, type, video)

    @Test
    fun theStyleSaysWhetherItRingsOrIsOn() {
        assertEquals(CallNotice("Ayşe", video = false, phase = CallPhase.Ringing), read("Ayşe", "Meet", type = CallStyleNotices.TYPE_INCOMING))
        assertEquals(CallPhase.Dialing, read("Ayşe", "Calling…", type = CallStyleNotices.TYPE_ONGOING)?.phase)
        assertEquals(CallPhase.Ongoing, read("Ayşe", "", chronometer = true, type = CallStyleNotices.TYPE_ONGOING)?.phase)
    }

    @Test
    fun videoFromTheFlagOrTheWords() {
        assertTrue(read("Ayşe", type = CallStyleNotices.TYPE_INCOMING, video = true)?.video == true)
        assertTrue(read("Ayşe", "Incoming video call", type = CallStyleNotices.TYPE_INCOMING)?.video == true)
    }

    @Test
    fun missedCallsAndOtherNotifications() {
        assertEquals(CallPhase.Missed, read("Ayşe", "Missed call", category = "missed_call")?.phase)
        assertEquals(CallPhase.Missed, read("Ayşe", "", category = "missed_call")?.phase)
        assertNull(read("Meet", "Your meeting starts soon", category = "reminder"))
        assertNull(read("", "", type = CallStyleNotices.TYPE_INCOMING, category = "msg"))
    }

    /** As Meet posted them on a Galaxy S21 (2026-12-04): the call in its call style, the missed ones as messages. */
    @Test
    fun theNotificationsSeenFromMeet() {
        assertEquals(
            CallNotice("Kamil Yeşil", video = false, phase = CallPhase.Ongoing),
            read("Kamil Yeşil", "Tap to return to the call", category = null, chronometer = true, type = CallStyleNotices.TYPE_ONGOING),
        )
        assertEquals(CallNotice("Kamil Yeşil", video = false, phase = CallPhase.Missed), read("Kamil Yeşil", "Missed audio call", category = "missed_call"))
        assertEquals(CallNotice("Kamil Yeşil", video = true, phase = CallPhase.Missed), read("Kamil Yeşil", "Missed video call", category = "missed_call"))
        // The ringing one names nobody: Telecom has that call.
        assertNull(read("", "", category = "call"))
    }

    @Test
    fun theTrackerNamesItsApp() {
        val tracker = WhatsAppCallTracker(CallApp.Meet)
        tracker.onNotice(CallNotice("Ayşe", false, CallPhase.Dialing), 1_000)
        tracker.onNotice(CallNotice("Ayşe", false, CallPhase.Ongoing, talkingSince = 2_000), 2_000)
        tracker.onRemoved(12_000)
        val call = assertNotNull(tracker.flush(20_000, 3_000))
        assertEquals(CallApp.Meet, call.app)
        assertEquals(CallOutcome.Outgoing, call.outcome)
        assertEquals(10, call.seconds)
        assertEquals(CallApp.Meet, CallApp.of("com.google.android.apps.tachyon"))
        assertFalse(CallApp.of("com.example") != null)
    }
}

class LateNewsTest {
    private val tracker = WhatsAppCallTracker()

    @Test
    fun anEndToldLateHasNoLength() {
        tracker.onNotice(CallNotice("Ali", video = false, phase = CallPhase.Ringing), 1_000)
        tracker.onNotice(CallNotice("Ali", video = false, phase = CallPhase.Ongoing), 5_000)
        tracker.onRemoved(5_000_000, endKnown = false)
        val call = assertNotNull(tracker.flush(5_010_000, 0))
        assertEquals(0, call.seconds)
        assertFalse(tracker.following)
    }

    @Test
    fun aKnownEndKeepsItsLength() {
        tracker.onNotice(CallNotice("Ali", video = false, phase = CallPhase.Ringing), 1_000)
        tracker.onNotice(CallNotice("Ali", video = false, phase = CallPhase.Ongoing), 5_000)
        tracker.onRemoved(65_000)
        assertEquals(60, tracker.flush(70_000, 0)?.seconds)
    }

    @Test
    fun aGapInTheTicksIsAFreeze() {
        val watch = FreezeWatch()
        watch.tick(100_000)
        assertTrue(watch.isLive(104_000))
        assertFalse(watch.isLive(400_000))
        // The tick may run before the removal is heard of.
        watch.tick(400_000)
        assertFalse(watch.isLive(400_100))
        watch.tick(405_000)
        assertTrue(watch.isLive(405_100))
        watch.rest()
        assertTrue(watch.isLive(900_000))
    }

    @Test
    fun aNoteIsOfTheRingItFollows() {
        assertTrue(isSameMissed(date = 100_000, seconds = 30, noted = 131_000))
        assertTrue(isSameMissed(date = 131_000, seconds = 0, noted = 131_000))
        assertFalse(isSameMissed(date = 100_000, seconds = 30, noted = 400_000))
        assertFalse(isSameMissed(date = 400_000, seconds = 0, noted = 131_000))
    }
}
