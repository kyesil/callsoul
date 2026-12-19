package com.bettercallsoul.telecom

import com.bettercallsoul.diag.DebugLog
import com.bettercallsoul.island.PillRoute
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.telecom.Call
import android.telecom.DisconnectCause
import android.telecom.InCallService
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A call's state, which moved into its details in Android 12. */
@Suppress("DEPRECATION")
internal val Call.currentState: Int
    get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) details.state else state

enum class CallPhase { SelectingAccount, Incoming, Dialing, Active, OnHold }

data class CallUiState(
    val phase: CallPhase,
    val caller: CallerInfo,
    val connectedAt: Long?,
    /** The other side called. */
    val incoming: Boolean = false,
    val canHold: Boolean,
    val canAddCall: Boolean = false,
    /** The other call on the line, waiting while this one is shown. */
    val held: HeldCall? = null,
    val canMerge: Boolean = false,
    /** The caller is muted on their page for a while: the call rings without sound and not full screen. */
    val mutedCaller: Boolean = false,
)

data class HeldCall(val title: String)

data class AudioDevice(val id: String, val name: String)

data class AudioUiState(
    val muted: Boolean = false,
    val routeType: AudioRouteType = AudioRouteType.Earpiece,
    val bluetoothDevices: List<AudioDevice> = emptyList(),
    /** The device in use, or the only one there is. */
    val bluetoothName: String? = null,
    /** False until Telecom has said where the sound goes; [routeType] is only a guess before that. */
    val routeKnown: Boolean = false,
    /** The sound comes from the car, so the phone has no reason to be at the ear. */
    val inCar: Boolean = false,
) {
    val speakerOn: Boolean get() = routeType == AudioRouteType.Speaker

    /** For the pill's button. */
    val pillRoute: PillRoute
        get() = when (routeType) {
            AudioRouteType.Speaker -> PillRoute.Speaker
            AudioRouteType.Bluetooth -> PillRoute.Bluetooth
            AudioRouteType.Wired -> PillRoute.Wired
            AudioRouteType.Earpiece, AudioRouteType.Other -> PillRoute.Earpiece
        }
    val onBluetooth: Boolean get() = routeType == AudioRouteType.Bluetooth
}

/** Why a call didn't go through or broke off: the screen says so while the network's tone plays. */
enum class CallFailure {
    Busy, NoSuchNumber, Unreachable, Congestion, NoService, SignalLost, AirplaneMode, SimError, Barred, Restricted,
    EmergencyOnly, WifiCalling, LowBattery, Failed;

    companion object {
        /**
         * The phone's own cause, which only system apps may read as a number, is named at the end of
         * the reason ("…, BUSY"). Where it says nothing more, the coarse code decides.
         */
        fun of(code: Int?, reason: String?): CallFailure? {
            val names = reason.orEmpty().split(',', ' ', '(', ')').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            NAMED.firstOrNull { (name, _) -> name in names }?.let { return it.second }
            return when (code) {
                DisconnectCause.BUSY -> Busy
                DisconnectCause.RESTRICTED -> Restricted
                DisconnectCause.ERROR -> Failed
                else -> null
            }
        }

        private val NAMED = listOf(
            "BUSY" to Busy,
            "INVALID_NUMBER" to NoSuchNumber,
            "UNOBTAINABLE_NUMBER" to NoSuchNumber,
            "NO_PHONE_NUMBER_SUPPLIED" to NoSuchNumber,
            "NUMBER_UNREACHABLE" to Unreachable,
            "SERVER_UNREACHABLE" to Unreachable,
            "CONGESTION" to Congestion,
            "OUT_OF_SERVICE" to NoService,
            "OUT_OF_NETWORK" to NoService,
            "LOST_SIGNAL" to SignalLost,
            "WIFI_LOST" to SignalLost,
            "POWER_OFF" to AirplaneMode,
            "ICC_ERROR" to SimError,
            "CALL_BARRED" to Barred,
            "FDN_BLOCKED" to Barred,
            "CS_RESTRICTED_NORMAL" to EmergencyOnly,
            "CS_RESTRICTED" to Restricted,
            "IMS_ACCESS_BLOCKED" to Restricted,
            "WFC_SERVICE_NOT_AVAILABLE_IN_THIS_LOCATION" to WifiCalling,
            "LOW_BATTERY" to LowBattery,
            "DIAL_LOW_BATTERY" to LowBattery,
        )
    }
}

data class EndedCall(
    val caller: CallerInfo,
    val durationSeconds: Long,
    val failure: CallFailure?,
    val failureText: String?,
    val outgoing: Boolean = false,
    /** The SIM it went through, for calling again the same way. */
    val account: PhoneAccountHandle? = null,
) {
    val failed: Boolean get() = failure != null

    /** A call from here that didn't go through: the screen offers to call again. */
    val canRetry: Boolean get() = failed && outgoing && caller.number.isNotBlank()
}

/** The single source of truth for calls. The service feeds it, the screens read and command it. */
object CallManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private const val TAG = "Call"
    private const val AUDIO = "Audio"
    private const val QUIET_ECHO_MILLIS = 1_500L
    private const val MAX_CORRECTIONS = 4

    /** How long after the ringer is quieted the screen is watched for the power key turning it off. */
    private const val POWER_KEY_MILLIS = 1_000L
    private const val POWER_KEY_STEP = 50L

    private lateinit var directory: CallerDirectory
    internal var silentWhenFaceDown: () -> Boolean = { false }
        private set

    /** The user's choice that turning a ringing phone face down declines the call. */
    internal var rejectWhenFlipped: () -> Boolean = { false }
        private set

    /** Whether the phone faces away now or did a moment ago; set by the in-call service while it watches. */
    internal var phoneTurnedOver: () -> Boolean = { false }

    /** The user's choice that a call coming in while the phone is in use rings in the pill, not a pop-up. */
    internal var ringInPill: () -> Boolean = { false }

    /** The user's choice that a call coming in while the phone is in use rings without sound. */
    internal var silentInUse: () -> Boolean = { false }
        private set

    /** The user's choices for a short tone when a call connects and when it ends. */
    private var toneOnConnect: () -> Boolean = { false }
    private var toneOnEnd: () -> Boolean = { false }

    /** The user's choice that a volume key pressed while a call rings turns it down, not only quiets it. */
    internal var declineOnKey: () -> Boolean = { false }
        private set

    /** The device menu: rules for Bluetooth devices and for calls in the car. */
    private var devices: CallDevices = CallDevices.None
    private val routeGuard = RouteGuard()

    /** The user picked where the sound goes during this call: the device rules leave it there. */
    private var userPicked = false

    /** How often the rules moved this call's sound, so they never fight Telecom for long. */
    private var corrections = 0

    /** The Bluetooth device the sound has gone through since [usedSince], for the device menu. */
    private var usedRoute: AudioRoute? = null
    private var usedSince = 0L

    /** Whether the user muted this number on its page for a while. */
    internal var isMuted: (String) -> Boolean = { false }
        private set

    /** Set while the app itself quiets the ringer, so Telecom's echo of it is not taken for a key. */
    private var quietingItself = false

    /** Calls that have connected, so a call taken off hold doesn't sound the tone again. */
    private val connected = mutableSetOf<Call>()

    private var service: InCallService? = null
    private val calls = mutableListOf<Call>()
    private val callers = mutableMapOf<Call, CallerInfo>()
    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            DebugLog.i(TAG, "state ${DebugLog.mask(numberOf(call))} -> ${stateName(state)}")
            if (state == Call.STATE_ACTIVE && connected.add(call) && call.parent == null && toneOnConnect()) CallTones.connected()
            if (state == Call.STATE_DISCONNECTED && connected.remove(call) && call.parent == null && toneOnEnd()) CallTones.ended()
            publish()
        }
        override fun onDetailsChanged(call: Call, details: Call.Details) = publish()
        override fun onParentChanged(call: Call, parent: Call?) = publish()
        override fun onChildrenChanged(call: Call, children: List<Call>) = publish()
        override fun onConferenceableCallsChanged(call: Call, conferenceableCalls: List<Call>) = publish()
    }

    private var routes: List<AudioRoute> = emptyList()
    private var currentRoute: AudioRoute? = null
    private var routeBeforeSpeaker: AudioRoute? = null

    private val _call = MutableStateFlow<CallUiState?>(null)
    val call: StateFlow<CallUiState?> = _call.asStateFlow()

    private val _audio = MutableStateFlow(AudioUiState())
    val audio: StateFlow<AudioUiState> = _audio.asStateFlow()

    private val _callScreenVisible = MutableStateFlow(false)
    val callScreenVisible: StateFlow<Boolean> = _callScreenVisible.asStateFlow()

    private val _ended = MutableStateFlow<EndedCall?>(null)
    val ended: StateFlow<EndedCall?> = _ended.asStateFlow()
    private var endedCall: Call? = null

    fun init(
        directory: CallerDirectory,
        silentWhenFaceDown: () -> Boolean,
        rejectWhenFlipped: () -> Boolean = { false },
        ringInPill: () -> Boolean = { false },
        toneOnConnect: () -> Boolean = { false },
        toneOnEnd: () -> Boolean = { false },
        declineOnKey: () -> Boolean = { false },
        silentInUse: () -> Boolean = { false },
        isMuted: (String) -> Boolean = { false },
        devices: CallDevices = CallDevices.None,
    ) {
        this.directory = directory
        this.silentWhenFaceDown = silentWhenFaceDown
        this.rejectWhenFlipped = rejectWhenFlipped
        this.ringInPill = ringInPill
        this.toneOnConnect = toneOnConnect
        this.toneOnEnd = toneOnEnd
        this.declineOnKey = declineOnKey
        this.silentInUse = silentInUse
        this.isMuted = isMuted
        this.devices = devices
    }

    @SuppressLint("MissingPermission") // The app opens only once the phone permission is granted.
    fun place(context: Context, number: String, account: PhoneAccountHandle? = null) {
        val telecom = context.getSystemService(TelecomManager::class.java)
        DebugLog.i(TAG, "place ${DebugLog.mask(number)}")
        val extras = Bundle()
        if (account != null) extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, account)
        telecom.placeCall(Uri.fromParts("tel", number, null), extras)
    }

    /** Calls back through the app that wrote this row of the phone's log (Android 17). */
    @SuppressLint("MissingPermission")
    fun callBackLogged(context: Context, logId: Long) {
        DebugLog.i(TAG, "call back through the log")
        context.getSystemService(TelecomManager::class.java)
            .placeCall(ContentUris.withAppendedId(android.provider.CallLog.Calls.CONTENT_URI, logId), Bundle())
    }

    internal fun attach(service: InCallService) {
        this.service = service
    }

    internal fun detach() {
        service = null
        routes = emptyList()
        currentRoute = null
        routeBeforeSpeaker = null
        routeGuard.reset()
        noteUse()
        userPicked = false
        corrections = 0
        // The next call starts without knowing its route, so the proximity lock waits for Telecom.
        _audio.value = AudioUiState()
    }

    internal fun onCallAdded(call: Call) {
        _ended.value = null
        endedCall = null
        if (calls.isEmpty()) {
            userPicked = false
            corrections = 0
            routeGuard.newCall()
        }
        calls += call
        call.registerCallback(callback)
        val number = numberOf(call)
        DebugLog.i(TAG, "added ${DebugLog.mask(number)} ${stateName(call.currentState)}, calls=${calls.size}, conference=${isConference(call)}")
        callers[call] = CallerInfo(number = number, title = number)
        publish()
        if (isConference(call)) return
        whileDriving(call)
        scope.launch {
            val local = directory.local(number)
            learned(call, local)
            learned(call, directory.remote(local))
        }
    }

    /** A call that fails at once is over before its caller is looked up: the name then goes to the ended screen. */
    private fun learned(call: Call, caller: CallerInfo) {
        if (call in calls) {
            callers[call] = caller
            publish()
        } else if (call === endedCall) {
            _ended.update { it?.copy(caller = caller) }
        }
    }

    internal fun onCallRemoved(call: Call) {
        call.unregisterCallback(callback)
        val cause = call.details.disconnectCause
        DebugLog.i(TAG, "removed ${DebugLog.mask(numberOf(call))} cause=${cause?.code} ${cause?.reason.orEmpty()}, left=${calls.size - 1}")
        noteRingTime(call)
        connected -= call
        val caller = callers.remove(call)
        calls -= call
        if (calls.isEmpty() && caller != null && !isConference(call)) {
            endedCall = call
            _ended.value = endedOf(call, caller)
        }
        if (calls.isEmpty()) noteUse()
        publish()
    }

    internal fun onCanAddCallChanged() = publish()

    internal fun onRouteChanged(route: AudioRoute) {
        DebugLog.i(AUDIO, "route -> ${routeName(route)}")
        val before = currentRoute
        currentRoute = route
        if (route.type != AudioRouteType.Speaker) routeBeforeSpeaker = route
        publishAudio()
        if (route != before) noteUse()
        if (calls.isEmpty()) return
        if (route.type == AudioRouteType.Bluetooth && usedRoute == null) {
            usedRoute = route
            usedSince = System.currentTimeMillis()
        }
        followRules(before, route)
    }

    /**
     * The device menu's rules, once Telecom has moved the sound. A device's own rule comes first, the
     * general one after; what the user picks on the call screen stays.
     */
    private fun followRules(before: AudioRoute?, route: AudioRoute) {
        if (corrections >= MAX_CORRECTIONS) return
        val rule = ruleOf(route)
        val keep = rule == DeviceRule.KeepCall || (rule == null && devices.keepRoute)
        val target = when {
            rule == DeviceRule.Never && !routeGuard.askedRecently(route.id) -> {
                DebugLog.i(AUDIO, "rule: ${routeName(route)} never takes calls")
                before?.takeIf { it != route && it in routes && ruleOf(it) != DeviceRule.Never } ?: nearest()
            }
            before != null && route.type == AudioRouteType.Bluetooth &&
                routeGuard.shouldReturn(before.id, route.id, toBluetooth = true, enabled = keep) -> {
                DebugLog.i(AUDIO, "rule: a Bluetooth device joined mid-call, back to ${routeName(before)}")
                routes.firstOrNull { it == before } ?: before
            }
            // A headset that drops leaves the call at the ear, not on the speaker.
            devices.rulesEnabled && before?.type == AudioRouteType.Bluetooth && route.type == AudioRouteType.Speaker &&
                before !in routes && !routeGuard.askedRecently(route.id) -> {
                DebugLog.i(AUDIO, "rule: the headset went, to the ear rather than the speaker")
                nearest()
            }
            else -> alwaysRoute()?.takeIf { it != route }
        } ?: return
        if (target == route) return
        corrections++
        route(target)
    }

    /** The device the user wants every call on, when it is there and the user hasn't picked another. */
    private fun alwaysRoute(): AudioRoute? =
        if (userPicked) null else routes.firstOrNull { it.type == AudioRouteType.Bluetooth && ruleOf(it) == DeviceRule.Always }

    private fun nearest(): AudioRoute? =
        routes.firstOrNull { it.type == AudioRouteType.Wired } ?: routes.firstOrNull { it.type == AudioRouteType.Earpiece }

    private fun ruleOf(route: AudioRoute): DeviceRule? =
        if (route.type == AudioRouteType.Bluetooth) devices.ruleFor(route.name, route.address) else null

    /** Time on a Bluetooth device goes to the device menu once the sound leaves it or the call ends. */
    private fun noteUse() {
        val route = usedRoute ?: return
        usedRoute = null
        val seconds = (System.currentTimeMillis() - usedSince) / 1000
        if (seconds > 0) devices.used(route.name, route.address, seconds)
    }

    /**
     * A call that rings in the car: with the user's choice, at once or after a few seconds, it goes
     * silent, or is answered, or is turned down with a text (none if the text was wiped), unless the
     * phone was picked up first. Favourites can be left to ring as usual. Not while another call is on.
     */
    private fun whileDriving(call: Call) {
        if (call.currentState != Call.STATE_RINGING || calls.size > 1) return
        val action = devices.drivingAction
        if (action == DrivingAction.Nothing) return
        val inCar = devices.driving() || routes.any { it.type == AudioRouteType.Bluetooth && devices.isCar(it.name, it.address) }
        DebugLog.i(TAG, "ringing, driving=$inCar, action=$action")
        if (!inCar) return
        val number = numberOf(call)
        scope.launch {
            if (devices.drivingSparesFavourites &&
                kotlinx.coroutines.withContext(Dispatchers.IO) { devices.isFavourite(number) }
            ) {
                DebugLog.i(TAG, "driving: a favourite, rings as usual")
                return@launch
            }
            kotlinx.coroutines.delay(devices.drivingDelaySeconds * 1000L)
            if (call.currentState != Call.STATE_RINGING || calls.size > 1) return@launch
            when (action) {
                // Rings on without a sound; the call stays on screen to answer or let go.
                DrivingAction.Silent -> {
                    DebugLog.i(TAG, "driving: silent ring")
                    silenceRinger()
                }
                DrivingAction.Answer -> {
                    DebugLog.i(TAG, "driving: answered")
                    call.answer(0)
                }
                DrivingAction.DeclineWithMessage -> {
                    val text = devices.drivingMessage.trim()
                    DebugLog.i(TAG, if (text.isEmpty()) "driving: declined, no text" else "driving: declined with a text")
                    if (text.isEmpty()) call.reject(false, null) else call.reject(true, text)
                }
                DrivingAction.Nothing -> Unit
            }
        }
    }

    internal fun onRoutesChanged(available: List<AudioRoute>) {
        DebugLog.i(AUDIO, "available: ${available.joinToString { routeName(it) }}")
        routes = available
        val bluetooth = available.filter { it.type == AudioRouteType.Bluetooth }.map { it.id }.toSet()
        routeGuard.onAvailable(available.map { it.id }, { it in bluetooth }, inCall = calls.isNotEmpty() && currentRoute != null)
        publishAudio()
        // A device the user wants every call on came within reach.
        val now = currentRoute ?: return
        if (calls.isEmpty() || !devices.rulesEnabled || corrections >= MAX_CORRECTIONS) return
        alwaysRoute()?.takeIf { it != now }?.let {
            DebugLog.i(AUDIO, "rule: ${routeName(it)} takes every call")
            corrections++
            route(it)
        }
    }

    internal fun onMuteChanged(muted: Boolean) {
        _audio.update { it.copy(muted = muted) }
    }

    fun answer() {
        DebugLog.i(TAG, "answer")
        primary()?.takeIf { it.currentState == Call.STATE_RINGING }?.answer(0)
    }

    fun hangUp() {
        val call = primary() ?: return
        DebugLog.i(TAG, if (call.currentState == Call.STATE_RINGING) "reject" else "hang up")
        if (call.currentState == Call.STATE_RINGING) call.reject(false, null) else call.disconnect()
    }

    /** Turns the ringing call down with [message]; Telecom sends it as an SMS to the caller. */
    fun rejectWithMessage(message: String) {
        val call = primary()?.takeIf { it.currentState == Call.STATE_RINGING } ?: return
        DebugLog.i(TAG, "reject with message")
        call.reject(true, message)
    }

    fun toggleHold() {
        val call = primary() ?: return
        DebugLog.i(TAG, "hold toggle from ${stateName(call.currentState)}")
        if (call.currentState == Call.STATE_HOLDING) call.unhold() else call.hold()
    }

    /** Declines the ringing call, if one is still ringing. */
    internal fun rejectRinging() {
        val call = primary()?.takeIf { it.currentState == Call.STATE_RINGING } ?: return
        DebugLog.i(TAG, "reject on turning face down")
        call.reject(false, null)
    }

    /** Quiets the ringing call from the pill: a long press, since the phone is in hand anyway. */
    fun silenceFromPill() {
        if (primary()?.currentState != Call.STATE_RINGING) return
        DebugLog.i(TAG, "silenced from the pill")
        silenceRinger()
    }

    /** The ringing caller was muted or unmuted from the call screen: the ring stops at once, the mark follows. */
    fun mutedCallerChanged() {
        val call = primary()?.takeIf { it.currentState == Call.STATE_RINGING } ?: return
        if (isMuted(numberOf(call))) silenceRinger()
        publish()
    }

    /** Stops the ringing only: the call keeps coming in, and the default phone app is allowed to do this. */
    @SuppressLint("MissingPermission")
    internal fun silenceRinger() {
        DebugLog.i(TAG, "silence ringer")
        quietingItself = true
        service?.getSystemService(TelecomManager::class.java)?.silenceRinger()
        scope.launch {
            kotlinx.coroutines.delay(QUIET_ECHO_MILLIS)
            quietingItself = false
        }
    }

    /**
     * Telecom quieted the ringing: Android does that for a volume key or the power key pressed
     * while a call rings, before any app sees the key, and doesn't say which. With the user's choice
     * a volume key declines; the power key only quiets, as on any phone. The power key is the one that
     * turns the screen off (or on), so a screen that changes just after tells them apart. Some phones
     * also quiet it themselves when turned over; that is no key either.
     */
    internal fun onSilenceRinger() {
        val call = primary()?.takeIf { it.currentState == Call.STATE_RINGING }
        DebugLog.i(TAG, "ringer silenced by the system, self=$quietingItself, decline=${declineOnKey()}, turned=${phoneTurnedOver()}")
        if (call == null || quietingItself || !declineOnKey() || phoneTurnedOver()) return
        val power = service?.getSystemService(PowerManager::class.java)
        val screenWasOn = power?.isInteractive
        scope.launch {
            // Android turns the screen off only once the key is up and the wait for a double press is
            // over, so it is watched for a while rather than checked once.
            repeat((POWER_KEY_MILLIS / POWER_KEY_STEP).toInt()) {
                kotlinx.coroutines.delay(POWER_KEY_STEP)
                if (screenWasOn != null && power.isInteractive != screenWasOn) {
                    DebugLog.i(TAG, "power key: only quieted")
                    return@launch
                }
            }
            if (call.currentState != Call.STATE_RINGING) return@launch
            if (phoneTurnedOver()) {
                DebugLog.i(TAG, "turned over: only quieted")
                return@launch
            }
            DebugLog.i(TAG, "reject on volume key")
            call.reject(false, null)
        }
    }

    /** Going to the waiting call puts the current one on hold; Telecom takes care of that. */
    fun swap() {
        val current = primary() ?: return
        DebugLog.i(TAG, "swap")
        topLevel().firstOrNull { it != current }?.unhold()
    }

    fun merge() {
        val call = primary() ?: return
        val partner = call.conferenceableCalls.firstOrNull()
        DebugLog.i(TAG, "merge, partner=${partner != null}")
        if (partner != null) call.conference(partner) else call.mergeConference()
    }

    fun toggleMute() {
        DebugLog.i(AUDIO, "mute toggle")
        service?.setMuted(!_audio.value.muted)
    }

    /** One tap leaves any route, Bluetooth included, for the speaker; the next tap goes back. */
    fun toggleSpeaker() {
        DebugLog.i(AUDIO, "speaker toggle")
        userPicked = true
        val target = if (_audio.value.speakerOn) {
            routeBeforeSpeaker?.takeIf { it in routes }
                ?: routes.firstOrNull { it.type == AudioRouteType.Bluetooth }
                ?: routes.firstOrNull { it.type != AudioRouteType.Speaker }
        } else {
            routes.firstOrNull { it.type == AudioRouteType.Speaker }
        }
        route(target)
    }

    /** Off Bluetooth this goes to the first device; the screen asks first when there are several. */
    fun toggleBluetooth() {
        DebugLog.i(AUDIO, "bluetooth toggle")
        userPicked = true
        route(
            if (_audio.value.onBluetooth) {
                routes.firstOrNull { it.type == AudioRouteType.Earpiece }
                    ?: routes.firstOrNull { it.type != AudioRouteType.Bluetooth }
            } else {
                routes.firstOrNull { it.type == AudioRouteType.Bluetooth }
            },
        )
    }

    fun selectBluetooth(device: AudioDevice) {
        userPicked = true
        route(routes.firstOrNull { it.id == device.id })
    }

    private fun route(target: AudioRoute?) {
        val service = service ?: return
        if (target == null) {
            DebugLog.w(AUDIO, "no route to switch to; available: ${routes.joinToString { routeName(it) }}")
            return
        }
        DebugLog.i(AUDIO, "request ${routeName(target)}")
        routeGuard.onAsked(target.id)
        if (Build.VERSION.SDK_INT >= 34) EndpointRoutes.request(service, target) else LegacyRoutes.request(service, target)
    }

    private fun routeName(route: AudioRoute): String =
        if (route.type == AudioRouteType.Bluetooth) "bluetooth(${route.name})" else route.type.name.lowercase()

    private fun stateName(state: Int) = when (state) {
        Call.STATE_NEW -> "NEW"
        Call.STATE_DIALING -> "DIALING"
        Call.STATE_RINGING -> "RINGING"
        Call.STATE_HOLDING -> "HOLDING"
        Call.STATE_ACTIVE -> "ACTIVE"
        Call.STATE_DISCONNECTED -> "DISCONNECTED"
        Call.STATE_SELECT_PHONE_ACCOUNT -> "SELECT_ACCOUNT"
        Call.STATE_CONNECTING -> "CONNECTING"
        Call.STATE_DISCONNECTING -> "DISCONNECTING"
        Call.STATE_PULLING_CALL -> "PULLING"
        Call.STATE_AUDIO_PROCESSING -> "AUDIO_PROCESSING"
        Call.STATE_SIMULATED_RINGING -> "SIMULATED_RINGING"
        else -> "STATE_$state"
    }

    fun playDtmf(digit: Char) {
        primary()?.run {
            playDtmfTone(digit)
            stopDtmfTone()
        }
    }

    fun selectAccount(account: PhoneAccountHandle) {
        calls.firstOrNull { it.currentState == Call.STATE_SELECT_PHONE_ACCOUNT }?.phoneAccountSelected(account, false)
    }

    fun setCallScreenVisible(visible: Boolean) {
        _callScreenVisible.value = visible
    }

    fun dismissEnded() {
        _ended.value = null
    }

    /** A ringing call takes over the screen; otherwise show the one that is on the line. */
    private fun primary(): Call? = topLevel().minByOrNull {
        when (it.currentState) {
            Call.STATE_RINGING, Call.STATE_SIMULATED_RINGING -> 0
            Call.STATE_SELECT_PHONE_ACCOUNT -> 1
            Call.STATE_ACTIVE -> 2
            Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_PULLING_CALL -> 3
            Call.STATE_HOLDING -> 4
            else -> 5
        }
    }

    /** The calls inside a conference stay out of the list; the conference stands for them. */
    private fun topLevel(): List<Call> = calls.filter { it.parent == null }

    private fun isConference(call: Call) = call.details.hasProperty(Call.Details.PROPERTY_CONFERENCE)

    private fun callerOf(call: Call): CallerInfo? {
        if (!isConference(call)) return callers[call]
        return CallerInfo(number = "", title = call.children.mapNotNull { callers[it]?.title }.joinToString(", "))
    }

    private fun publish() {
        val call = primary()
        val caller = call?.let(::callerOf)
        val other = topLevel().firstOrNull { it != call }
        val phase = call?.let(::phaseOf)
        _call.value = if (call == null || caller == null || phase == null) null else CallUiState(
            phase = phase,
            caller = caller,
            connectedAt = call.details.connectTimeMillis.takeIf { it > 0 },
            incoming = call.details.callDirection == Call.Details.DIRECTION_INCOMING,
            canHold = call.details.can(Call.Details.CAPABILITY_HOLD),
            canAddCall = service?.canAddCall() == true,
            held = other?.let(::callerOf)?.let { HeldCall(it.title) },
            canMerge = other != null &&
                (call.conferenceableCalls.isNotEmpty() || call.details.can(Call.Details.CAPABILITY_MERGE_CONFERENCE)),
            mutedCaller = phase == CallPhase.Incoming && isMuted(numberOf(call)),
        )
    }

    private fun publishAudio() {
        val bluetooth = routes.filter { it.type == AudioRouteType.Bluetooth }
        val inUse = currentRoute?.takeIf { it.type == AudioRouteType.Bluetooth } ?: bluetooth.singleOrNull()
        _audio.update { state ->
            state.copy(
                routeType = currentRoute?.type ?: state.routeType,
                routeKnown = currentRoute != null,
                inCar = soundInCar(),
                bluetoothDevices = bluetooth.map { AudioDevice(it.id, it.name) },
                bluetoothName = inUse?.name,
            )
        }
    }

    /** On the car's own Bluetooth, or on the speaker with the phone in its car mode. At the ear it never is. */
    private fun soundInCar(): Boolean {
        val route = currentRoute ?: return false
        return when (route.type) {
            AudioRouteType.Bluetooth -> devices.isCar(route.name, route.address)
            AudioRouteType.Speaker -> devices.driving()
            else -> false
        }
    }

    private fun phaseOf(call: Call): CallPhase = when (call.currentState) {
        Call.STATE_SELECT_PHONE_ACCOUNT -> CallPhase.SelectingAccount
        Call.STATE_RINGING, Call.STATE_SIMULATED_RINGING -> CallPhase.Incoming
        Call.STATE_ACTIVE -> CallPhase.Active
        Call.STATE_HOLDING -> CallPhase.OnHold
        else -> CallPhase.Dialing
    }

    private fun numberOf(call: Call): String = call.details.handle?.schemeSpecificPart.orEmpty()

    /** A call that came in and was never answered: how long it rang, which the phone's log doesn't say. */
    private fun noteRingTime(call: Call) {
        val details = call.details
        if (details.callDirection != Call.Details.DIRECTION_INCOMING || details.connectTimeMillis > 0) return
        val number = numberOf(call)
        if (number.isBlank()) return
        val created = details.creationTimeMillis
        val seconds = ((System.currentTimeMillis() - created + 500) / 1000).coerceAtLeast(1)
        DebugLog.i(TAG, "rang ${seconds}s")
        scope.launch { directory.saveRingTime(number, created, seconds) }
    }

    private fun endedOf(call: Call, caller: CallerInfo): EndedCall {
        val connectedAt = call.details.connectTimeMillis
        val cause = call.details.disconnectCause
        return EndedCall(
            caller = caller,
            durationSeconds = if (connectedAt > 0) (System.currentTimeMillis() - connectedAt) / 1000 else 0,
            failure = CallFailure.of(cause?.code, cause?.reason),
            failureText = cause?.description?.toString()?.ifBlank { null },
            outgoing = call.details.callDirection == Call.Details.DIRECTION_OUTGOING,
            account = call.details.accountHandle,
        )
    }
}
