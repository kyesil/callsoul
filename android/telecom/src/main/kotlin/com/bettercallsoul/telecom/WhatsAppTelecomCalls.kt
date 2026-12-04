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
 * and the sound go by WhatsApp's calls only.
 */
object WhatsAppTelecomCalls {
    private const val TAG = "WhatsAppCalls"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val coverage = CallApp.entries.associateWith { TelecomCoverage() }
    private val addedAt = mutableMapOf<CallApp, Long>()
    private val withVideo = mutableSetOf<Call>()
    private val live = mutableSetOf<Call>()
    private var save: suspend (FinishedCall) -> Unit = {}

    private val _inCall = MutableStateFlow(false)

    /** A WhatsApp call is going on and Telecom knows of it, so its sound can be moved from here. */
    val inCall: StateFlow<Boolean> = _inCall.asStateFlow()

    private val _video = MutableStateFlow(false)

    /**
     * A WhatsApp call going on right now is a video call. WhatsApp tells Telecom so, while its
     * notification text says only "Calling" on some phones.
     */
    val video: StateFlow<Boolean> = _video.asStateFlow()

    private val callback = object : Call.Callback() {
        override fun onDetailsChanged(call: Call, details: Call.Details) = noteVideo(call)
    }

    fun init(save: suspend (FinishedCall) -> Unit) {
        this.save = save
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
        _inCall.value = coverage.getValue(CallApp.WhatsApp).active
        if (app != CallApp.WhatsApp) return
        live += call
        noteVideo(call)
        call.registerCallback(callback)
    }

    internal fun onCallRemoved(call: Call) {
        val app = appOf(call) ?: return
        if (app == CallApp.WhatsApp) {
            call.unregisterCallback(callback)
            noteVideo(call)
            live -= call
            _video.value = live.any { VideoProfile.isVideo(it.details.videoState) }
        } else if (VideoProfile.isVideo(call.details.videoState)) {
            withVideo += call
        }
        val details = call.details
        val end = System.currentTimeMillis()
        coverage.getValue(app).closed(end)
        _inCall.value = coverage.getValue(CallApp.WhatsApp).active
        val number = details.handle?.schemeSpecificPart.orEmpty()
        val finished = TelecomCall(
            name = details.callerDisplayName?.takeIf { it.isNotBlank() } ?: number,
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

    private fun appOf(call: Call): CallApp? =
        if (hasOwnScreen(call)) CallApp.of(call.details.accountHandle?.componentName?.packageName) else null

    private fun isIncoming(call: Call) = call.details.callDirection == Call.Details.DIRECTION_INCOMING

    /** A voice call can turn into a video call on the way. */
    private fun noteVideo(call: Call) {
        if (VideoProfile.isVideo(call.details.videoState)) withVideo += call
        _video.value = live.any { VideoProfile.isVideo(it.details.videoState) }
    }
}
