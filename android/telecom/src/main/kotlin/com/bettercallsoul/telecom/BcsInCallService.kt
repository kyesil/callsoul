package com.bettercallsoul.telecom

import com.bettercallsoul.diag.DebugLog
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.annotation.RequiresApi
import android.telecom.CallAudioState
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.telecom.Call
import android.telecom.CallEndpoint
import android.telecom.InCallService
import com.bettercallsoul.island.CallNotificationContent
import com.bettercallsoul.island.CallNotifications
import com.bettercallsoul.island.CallOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Telecom binds this service for every call once the app holds the dialer role. */
class BcsInCallService : InCallService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * One background thread, in order, for what talks to the system and draws nothing: the call
     * notification, the proximity lock and the sensors. Each is a binder call into the system, and
     * together they took about a tenth of a second on the main thread just as a call was answered,
     * which froze the call screen's opening animation halfway.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val systemWork = Dispatchers.Default.limitedParallelism(1)
    private val flip by lazy {
        FlipDetector(
            context = this,
            onFlip = {
                DebugLog.i(TAG, "turned face down, reject=${CallManager.rejectWhenFlipped()}, silent=${CallManager.silentWhenFaceDown()}")
                when {
                    CallManager.rejectWhenFlipped() -> CallManager.rejectRinging()
                    CallManager.silentWhenFaceDown() -> CallManager.silenceRinger()
                }
            },
            onAlreadyDown = {
                DebugLog.i(TAG, "phone face down when the call came, silent=${CallManager.silentWhenFaceDown()}")
                if (CallManager.silentWhenFaceDown()) {
                    CallManager.silenceRinger()
                    startActivity(callScreenIntent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            },
        )
    }
    private val overlay by lazy {
        CallOverlay(
            context = this,
            onOpen = { startActivity(callScreenIntent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
            onAnswer = CallManager::answer,
            onSpeaker = CallManager::toggleSpeaker,
            onHangUp = CallManager::hangUp,
            onSilence = CallManager::silenceFromPill,
        )
    }

    override fun onCreate() {
        super.onCreate()
        CallManager.attach(this)
        CallManager.phoneTurnedOver = flip::turnedOver
        scope.launch(systemWork) {
            CallManager.call.distinctUntilChanged { old, new ->
                old?.phase == new?.phase && old?.caller == new?.caller && old?.connectedAt == new?.connectedAt
            }.collect(::updateNotification)
        }
        // Samsung shows the pop-up over the call screen the full-screen intent just opened, and an
        // update leaves a shown pop-up in place: once the screen is up, the loud notification goes and
        // comes back quiet. Only that way round, so a screen turning off doesn't bring the pop-up back.
        scope.launch {
            CallManager.callScreenVisible.filter { it }.collect {
                val state = CallManager.call.value
                if (postedLoud && state?.phase == CallPhase.Incoming) {
                    DebugLog.i(TAG, "call screen up, notification quiet")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    updateNotification(state)
                }
            }
        }
        scope.launch(systemWork) {
            CallManager.call.map { it?.phase == CallPhase.Incoming }.distinctUntilChanged().collect { ringing ->
                if (ringing) flip.start() else flip.stop()
            }
        }
        scope.launch {
            combine(CallManager.call, CallManager.callScreenVisible, CallManager.audio) { call, screenVisible, audio ->
                call?.takeIf { !screenVisible && it.phase != CallPhase.SelectingAccount }?.let { it to audio.pillRoute }
            }.collect { shown ->
                val call = shown?.first
                when {
                    call == null -> overlay.hide()
                    call.phase == CallPhase.Incoming -> {
                        DebugLog.i(TAG, "pill: ringing")
                        overlay.showRinging(call.caller.title, call.mutedCaller)
                    }
                    else -> overlay.show(call.connectedAt, shown.second)
                }
            }
        }
        scope.launch(systemWork) {
            // Held here rather than in the call screen, so the screen also goes dark for a call
            // answered from the pill or the notification while another app is open. It stays held with
            // the keypad open too: the screen is only dark at the ear, and a menu's digits are typed
            // and then talked over with the phone back at the ear. On the speaker as well, so a phone
            // held to the face or put in a pocket doesn't take touches. And on Bluetooth: Telecom can name a
            // watch or a linked computer as the route while the sound still comes from the earpiece, and
            // the phone goes to the ear then. With real headphones the sensor sees nothing, so no harm.
            // Not while the car has the sound: there a hand or a holder by the sensor would turn the map off.
            combine(CallManager.call, CallManager.audio) { call, audio ->
                call != null && call.phase in EAR_PHASES && audio.routeKnown && !audio.inCar
            }.distinctUntilChanged().collect(::holdProximity)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        holdProximity(false)
        flip.stop()
        CallManager.phoneTurnedOver = { false }
        overlay.hide()
        CallManager.detach()
        super.onDestroy()
    }

    override fun onSilenceRinger() = CallManager.onSilenceRinger()

    override fun onCallAdded(call: Call) {
        if (WhatsAppTelecomCalls.hasOwnScreen(call)) {
            WhatsAppTelecomCalls.onCallAdded(call)
            return
        }
        CallManager.onCallAdded(call)
        // On an unlocked phone a ringing call stays a pop-up, so whatever is on screen isn't interrupted.
        val ringing = call.currentState == Call.STATE_RINGING || call.currentState == Call.STATE_SIMULATED_RINGING
        // A caller muted for a while only gets the notification, on the lock screen too.
        val muted = ringing && CallManager.isMuted(call.details.handle?.schemeSpecificPart.orEmpty())
        val opens = !ringing || (!screenInUse() && !muted)
        DebugLog.i(TAG, "call screen: ${if (opens) "opened" else if (muted) "notification only (muted caller)" else "pop-up only (phone in use)"}")
        if (ringing) {
            // Without the full-screen permission a sleeping, locked phone may not light up for the call.
            val fullScreen = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
                getSystemService(NotificationManager::class.java).canUseFullScreenIntent()
            val awake = getSystemService(PowerManager::class.java).isInteractive
            DebugLog.i(TAG, "ringing: fullScreen=$fullScreen awake=$awake")
            // The phone is in hand and the pill or pop-up is in sight: with the user's say, no ringtone.
            if (screenInUse() && CallManager.silentInUse()) {
                DebugLog.i(TAG, "phone in use: ringing silently")
                CallManager.silenceRinger()
                // Telecom may only start the ringtone after this; quiet it again once it has.
                scope.launch {
                    kotlinx.coroutines.delay(SILENT_AGAIN_MILLIS)
                    if (call.currentState == Call.STATE_RINGING) CallManager.silenceRinger()
                }
            }
        }
        if (opens) {
            // An outgoing call comes up behind the burst on the app; a ringing one keeps the system's opening.
            val opening = if (ringing) 0 else Intent.FLAG_ACTIVITY_NO_ANIMATION
            startActivity(callScreenIntent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or opening))
        }
    }

    override fun onCallRemoved(call: Call) {
        if (WhatsAppTelecomCalls.hasOwnScreen(call)) {
            WhatsAppTelecomCalls.onCallRemoved(call)
            return
        }
        CallManager.onCallRemoved(call)
    }

    override fun onCanAddCallChanged(canAddCall: Boolean) {
        CallManager.onCanAddCallChanged()
    }

    @RequiresApi(34)
    override fun onCallEndpointChanged(callEndpoint: CallEndpoint) {
        CallManager.onRouteChanged(EndpointRoutes.routeOf(callEndpoint))
    }

    @RequiresApi(34)
    override fun onAvailableCallEndpointsChanged(availableEndpoints: List<CallEndpoint>) {
        CallManager.onRoutesChanged(availableEndpoints.map(EndpointRoutes::routeOf))
    }

    @RequiresApi(34)
    override fun onMuteStateChanged(isMuted: Boolean) {
        CallManager.onMuteChanged(isMuted)
    }

    /** Before Android 14 this one callback tells the route, the choices and the mute state. */
    @Deprecated("Android 14 replaced it with the three callbacks above")
    override fun onCallAudioStateChanged(audioState: CallAudioState) {
        if (Build.VERSION.SDK_INT >= 34) return
        CallManager.onRoutesChanged(LegacyRoutes.routesOf(audioState))
        CallManager.onRouteChanged(LegacyRoutes.currentOf(audioState))
        CallManager.onMuteChanged(audioState.isMuted)
    }

    private var photoFor: String? = null
    private var photo: android.graphics.drawable.Icon? = null

    /** The contact photo as a notification icon; read once per caller, since the notification is rebuilt often. */
    private fun photoIcon(uri: String?): android.graphics.drawable.Icon? {
        if (uri != photoFor) {
            photoFor = uri
            photo = uri?.let {
                runCatching {
                    contentResolver.openInputStream(android.net.Uri.parse(it))?.use { stream ->
                        android.graphics.BitmapFactory.decodeStream(stream)?.let { bitmap -> android.graphics.drawable.Icon.createWithBitmap(bitmap) }
                    }
                }.getOrNull()
            }
        }
        return photo
    }

    /** Whether the notification up now is the ringing one that pops up over everything. */
    @Volatile
    private var postedLoud = false

    private fun updateNotification(state: CallUiState?) {
        if (state == null) {
            postedLoud = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            return
        }
        val quiet = CallManager.callScreenVisible.value || ringsInPill(state)
        postedLoud = state.phase == CallPhase.Incoming && !quiet
        val notification = CallNotifications.build(
            context = this,
            smallIcon = R.drawable.ic_call_notification,
            content = CallNotificationContent(
                title = state.caller.title,
                // A contact's labels come first, so "Family" or "Work" shows even when the line is cut.
                subtitle = listOfNotNull(state.caller.labels.joinToString(", ").ifEmpty { null }, state.caller.subtitle)
                    .joinToString(" · ").ifEmpty { null },
                incoming = state.phase == CallPhase.Incoming,
                quiet = quiet,
                connectedAt = state.connectedAt,
                open = PendingIntent.getActivity(
                    this, 0, callScreenIntent(this), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
                answer = CallActionReceiver.pendingIntent(this, CallActionReceiver.ACTION_ANSWER),
                hangUp = CallActionReceiver.pendingIntent(this, CallActionReceiver.ACTION_HANG_UP),
                answerLabel = getString(R.string.notification_answer),
                hangUpLabel = getString(if (state.phase == CallPhase.Incoming) R.string.notification_decline else R.string.notification_end),
                photo = photoIcon(state.caller.photoUri),
                mutedNote = if (state.mutedCaller) getString(R.string.notification_muted_caller) else null,
            ),
        )
        try {
            startForeground(CallNotifications.ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
        } catch (error: RuntimeException) {
            DebugLog.e(TAG, "startForeground failed", error)
        }
    }

    private val proximity by lazy {
        getSystemService(PowerManager::class.java)
            .takeIf { it.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) }
            ?.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "bcs:proximity")
            ?.apply { setReferenceCounted(false) }
    }

    // Only writes to the log how the sensor and the display behave at the ear; the system's lock does the rest.
    private val ear by lazy { EarWatch(this) }

    /** Screen off near the ear; on release, wait until the phone leaves the ear before lighting up. */
    @Synchronized
    private fun holdProximity(near: Boolean) {
        if (near) ear.start() else ear.stop()
        val lock = proximity ?: return
        if (near) {
            if (!lock.isHeld) {
                DebugLog.i(TAG, "proximity lock on")
                lock.acquire()
            }
        } else if (lock.isHeld) {
            DebugLog.i(TAG, "proximity lock off")
            lock.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
        }
    }

    /**
     * A call that comes in while the phone is in use already rings in the pill; with the user's say, the
     * pop-up stays away. On a locked phone the call screen opens as always.
     */
    private fun ringsInPill(state: CallUiState): Boolean =
        state.phase == CallPhase.Incoming && CallManager.ringInPill() && Settings.canDrawOverlays(this) && screenInUse()

    private fun screenInUse(): Boolean =
        getSystemService(PowerManager::class.java).isInteractive &&
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    companion object {
        private const val TAG = "Service"
        private const val SILENT_AGAIN_MILLIS = 600L
        private val EAR_PHASES = setOf(CallPhase.Dialing, CallPhase.Active, CallPhase.OnHold)
        const val ACTION_SHOW_CALL = "com.bettercallsoul.action.SHOW_CALL"

        fun callScreenIntent(context: Context): Intent =
            Intent(ACTION_SHOW_CALL).setPackage(context.packageName)
    }
}
