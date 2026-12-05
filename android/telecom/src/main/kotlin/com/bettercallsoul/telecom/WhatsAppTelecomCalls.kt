package com.bettercallsoul.telecom

import android.telecom.Call
import android.telecom.VideoProfile
import com.bettercallsoul.diag.DebugLog
import com.bettercallsoul.whatsapp.CallApp
import com.bettercallsoul.whatsapp.FinishedCall
import com.bettercallsoul.whatsapp.TelecomCall
import com.bettercallsoul.whatsapp.TelecomCoverage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * WhatsApp's and Meet's calls as they report them to Telecom, with the moments they were answered and
 * ended. They come here only to be written down: they never reach [CallManager], so no screen of ours
 * opens and the app keeps its own. Calls of other apps with their own screens are left alone. The pill
 * and the sound go by both apps' calls.
 */
object WhatsAppTelecomCalls {
    private const val TAG = "WhatsAppCalls"
    private const val NOTICE_SLACK_MILLIS = 5_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val coverage = CallApp.entries.associateWith { TelecomCoverage() }
    private val addedAt = mutableMapOf<CallApp, Long>()
    private val withVideo = mutableSetOf<Call>()
    private val live = mutableSetOf<Call>()
    private var save: suspend (FinishedCall) -> Unit = {}
    private val noticed = mutableMapOf<CallApp, Noticed>()

    /** Who a call's notification names, with the number when it gives one. */
    private class Noticed(val name: String, val number: String, val at: Long)

    private val _inCall = MutableStateFlow(false)

    /** A WhatsApp or Meet call is going on and Telecom knows of it, so its sound can be moved from here. */
    val inCall: StateFlow<Boolean> = _inCall.asStateFlow()

    private val _video = MutableStateFlow(false)

    /**
     * A WhatsApp or Meet call going on right now is a video call. The app tells Telecom so, while
     * WhatsApp's notification text says only "Calling" on some phones.
     */
    val video: StateFlow<Boolean> = _video.asStateFlow()

    private val callback = object : Call.Callback() {
        override fun onDetailsChanged(call: Call, details: Call.Details) = noteVideo(call)
    }

    fun init(save: suspend (FinishedCall) -> Unit) {
        this.save = save
    }

    /**
     * What the app's call notification says of the other side. Someone who keeps their number hidden
     * comes to Telecom as "WhatsApp Call" with no number: the notification still has their name.
     */
    fun noteNotice(app: CallApp, name: String, number: String) {
        if (name.isNotBlank() || number.isNotBlank()) noticed[app] = Noticed(name, number, System.currentTimeMillis())
    }

    /** Whether a call of [app] that began at [start] is one Telecom told about, so its notifications add nothing. */
    fun covers(start: Long, app: CallApp = CallApp.WhatsApp): Boolean = coverage.getValue(app).covers(start)

    /** When Telecom last heard of a call of [app], 0 if never: how a call started from here is seen to go. */
    fun lastAdded(app: CallApp): Long = addedAt[app] ?: 0L

    /** A call with a screen of its own in the app that made it. */
    internal fun hasOwnScreen(call: Call): Boolean = call.details.hasProperty(Call.Details.PROPERTY_SELF_MANAGED)

    internal fun onCallAdded(call: Call) {
        val app = appOf(call) ?: return
        DebugLog.i(TAG, "telecom added, app=$app, incoming=${isIncoming(call)}")
        coverage.getValue(app).opened()
        addedAt[app] = System.currentTimeMillis()
        _inCall.value = coverage.values.any { it.active }
        live += call
        noteVideo(call)
        call.registerCallback(callback)
    }

    internal fun onCallRemoved(call: Call) {
        val app = appOf(call) ?: return
        call.unregisterCallback(callback)
        noteVideo(call)
        live -= call
        _video.value = live.any { VideoProfile.isVideo(it.details.videoState) }
        val details = call.details
        val end = System.currentTimeMillis()
        coverage.getValue(app).closed(end)
        _inCall.value = coverage.values.any { it.active }
        val handle = details.handle?.schemeSpecificPart.orEmpty()
        val notice = noticed.remove(app)?.takeIf { it.at >= details.creationTimeMillis - NOTICE_SLACK_MILLIS }
        val number = handle.takeIf(::isPhoneNumber) ?: notice?.number?.takeIf(::isPhoneNumber).orEmpty()
        val shown = details.callerDisplayName?.takeIf { it.isNotBlank() && it != handle }
        val finished = TelecomCall(
            name = shown ?: notice?.name?.takeIf { it.isNotBlank() } ?: number,
            number = number,
            video = withVideo.remove(call),
            incoming = isIncoming(call),
            createdAt = details.creationTimeMillis,
            connectedAt = details.connectTimeMillis,
            endedAt = end,
            app = app,
        ).finished()
        DebugLog.i(TAG, "telecom $app ${finished.outcome} video=${finished.video} seconds=${finished.seconds}")
        scope.launch { save(finished) }
    }

    /** "WhatsApp Call" is what a hidden number comes as: not a number to call back. */
    private fun isPhoneNumber(text: String) = text.count(Char::isDigit) >= 3 && text.none(Char::isLetter)

    private fun appOf(call: Call): CallApp? =
        if (hasOwnScreen(call)) CallApp.of(call.details.accountHandle?.componentName?.packageName) else null

    private fun isIncoming(call: Call) = call.details.callDirection == Call.Details.DIRECTION_INCOMING

    /** A voice call can turn into a video call on the way. */
    private fun noteVideo(call: Call) {
        if (VideoProfile.isVideo(call.details.videoState)) withVideo += call
        _video.value = live.any { VideoProfile.isVideo(it.details.videoState) }
    }
}
