package com.bettercallsoul

import android.app.Notification
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.bettercallsoul.diag.DebugLog
import com.bettercallsoul.telecom.WhatsAppTelecomCalls
import com.bettercallsoul.whatsapp.CallApp
import com.bettercallsoul.whatsapp.CallNotice
import com.bettercallsoul.whatsapp.CallStyleNotices
import com.bettercallsoul.whatsapp.CallPhase
import com.bettercallsoul.whatsapp.FinishedCall
import com.bettercallsoul.whatsapp.WhatsAppCallTracker
import com.bettercallsoul.whatsapp.WhatsAppNotices
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Notices WhatsApp's and Google Meet's call notifications, for the recents. Android hands every app's
 * notifications to a listener; all but theirs are dropped on arrival, and nothing read here leaves the
 * phone. The pill goes with both apps' calls, the muting with WhatsApp's only. Works only with Settings' switch on and the
 * notification access Android asks the user for.
 */
class WhatsAppCallListener : NotificationListenerService() {
    private val scope = MainScope()
    private val trackers = CallApp.entries.associateWith { WhatsAppCallTracker(it) }
    private val pill by lazy { WhatsAppPill(this) }
    private val quieter by lazy { WhatsAppRingQuieter(this) }

    override fun onCreate() {
        super.onCreate()
        // Telecom may learn that a call is a video call after its notification came, or a voice call
        // may turn into one: the pill goes then.
        scope.launch {
            WhatsAppTelecomCalls.video.collect { video -> if (video) pill.hide() }
        }
    }

    override fun onDestroy() {
        connected = false
        quieter.giveBack()
        pill.close()
        scope.cancel()
        super.onDestroy()
    }

    override fun onListenerConnected() {
        connected = true
        DebugLog.i(TAG, "listener connected")
        quieter.giveBack()
    }

    override fun onListenerDisconnected() {
        connected = false
        DebugLog.i(TAG, "listener disconnected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        // Any app's notification arriving long after it was posted means the phone stopped this app,
        // which would cost WhatsApp's calls too: Settings then says how to let it run. Only the timing
        // is looked at, never what a notification says.
        if (sbn.packageName != packageName && container.whatsAppCallsEnabled &&
            System.currentTimeMillis() - sbn.postTime > ANY_LATE_MILLIS
        ) {
            container.noteWhatsAppLate()
        }
        val app = appOf(sbn.packageName)
        val notice = notice(sbn) ?: return
        ExternalCalls.noteCallNotice(app)
        if (notice.phase != CallPhase.Missed) WhatsAppTelecomCalls.noteNotice(app, notice.name, notice.number)
        // Some phones hold an idle app's notifications back and hand them over together, so the time
        // of arrival says little: the time of posting is the one that counts.
        val late = System.currentTimeMillis() - sbn.postTime
        DebugLog.i(TAG, "notice $app ${notice.phase} video=${notice.video} category=${sbn.notification.category} late=${late}ms")
        // Settings then tells the user how to let the app run in the background.
        if (late > LATE_MILLIS) container.noteWhatsAppLate()
        trackers.getValue(app).onNotice(notice, sbn.postTime)?.let(::store)
        // Someone muted on their page rings without sound; any later stage of the call gives it back.
        if (app == CallApp.WhatsApp) {
            if (notice.phase == CallPhase.Ringing && late < LATE_MILLIS &&
                container.muted.isMuted(notice.number.ifEmpty { null }, notice.name)
            ) {
                quieter.quiet(sbn.key)
            } else if (notice.phase != CallPhase.Ringing) {
                quieter.stopped(null)
            }
        }
        // A notification that arrives late may be of a call that is already over.
        if (container.whatsAppPillEnabled && callStillShown(app)) {
            // A video call has WhatsApp's own screen in front, and a voice call turned into one does
            // too: the pill would only sit on the picture.
            val video = notice.video || sbn.notification.extras.getBoolean(EXTRA_CALL_IS_VIDEO) || WhatsAppTelecomCalls.video.value
            when {
                video -> pill.hide()
                notice.phase in PILL_PHASES -> {
                    val answered = notice.talkingSince ?: sbn.postTime
                    pill.show(sbn.notification, answered.takeIf { notice.phase == CallPhase.Ongoing })
                }
                notice.phase == CallPhase.Ringing && container.ringInPill -> pill.ring(sbn.notification, notice.name)
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        // Also with the switch turned off in the middle of a call, when no notice comes out of it.
        val app = appOf(sbn.packageName)
        if (sbn.packageName in watched() && CallApp.entries.none(::callStillShown)) pill.hide()
        if (app == CallApp.WhatsApp && sbn.packageName in watched()) quieter.stopped(sbn.key)
        val notice = notice(sbn) ?: return
        if (notice.phase == CallPhase.Missed) return
        // One stage of a call may give way to the next as a separate notification: the call goes on.
        if (callStillShown(app)) return
        val tracker = trackers.getValue(app)
        tracker.onRemoved(System.currentTimeMillis())
        scope.launch {
            delay(GRACE_MILLIS + 100)
            tracker.flush(System.currentTimeMillis(), GRACE_MILLIS)?.let(::store)
        }
    }

    private fun callStillShown(app: CallApp = CallApp.WhatsApp): Boolean =
        runCatching { activeNotifications }.getOrNull().orEmpty().any { shown ->
            appOf(shown.packageName) == app && notice(shown)?.let { it.phase != CallPhase.Missed } == true
        }

    private fun notice(sbn: StatusBarNotification): CallNotice? {
        if (sbn.packageName !in watched() || !container.whatsAppCallsEnabled) return null
        val notification = sbn.notification
        val extras = notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val chronometer = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER)
        val notice = when (appOf(sbn.packageName)) {
            // Meet posts Android's own call style, which says what the call is doing.
            CallApp.Meet -> CallStyleNotices.read(
                title, text, notification.category, chronometer,
                callType = extras.getInt(EXTRA_CALL_TYPE), video = extras.getBoolean(EXTRA_CALL_IS_VIDEO),
            )
            CallApp.WhatsApp -> WhatsAppNotices.read(title, text, notification.category, chronometer)
        } ?: return null
        val timer = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER)
        return notice.copy(number = numberIn(sbn), talkingSince = notification.`when`.takeIf { timer && it > 0 })
    }

    /** WhatsApp names the other side as a tel: person or as a "905321234567@s.whatsapp.net" id, when it does. */
    private fun numberIn(sbn: StatusBarNotification): String {
        val extras = sbn.notification.extras
        @Suppress("DEPRECATION")
        val people = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST, Person::class.java)
        } else {
            extras.getParcelableArrayList<Person>(Notification.EXTRA_PEOPLE_LIST)
        }
        val tel = people?.firstNotNullOfOrNull { it.uri?.takeIf { uri -> uri.startsWith("tel:") }?.removePrefix("tel:") }
        if (tel != null) return tel
        val id = listOfNotNull(sbn.notification.shortcutId, sbn.tag).firstOrNull { it.endsWith(WHATSAPP_ID) }
        return id?.removeSuffix(WHATSAPP_ID)?.takeIf { it.all(Char::isDigit) }?.let { "+$it" }.orEmpty()
    }

    private fun store(call: FinishedCall) {
        val known = WhatsAppTelecomCalls.covers(call.date, call.app)
        DebugLog.i(TAG, "call ${call.app} ${call.outcome} video=${call.video} seconds=${call.seconds} telecomHasIt=$known")
        if (!known) scope.launch { container.whatsApp.save(call) }
    }

    companion object {
        private const val TAG = "WhatsAppCalls"
        private const val WHATSAPP_ID = "@s.whatsapp.net"
        private const val GRACE_MILLIS = 3_000L
        private val WHATSAPP_PACKAGES = CallApp.WhatsApp.packages
        private const val EXTRA_CALL_TYPE = "android.callType"
        private val PILL_PHASES = setOf(CallPhase.Dialing, CallPhase.Ongoing)
        /** Set by a call notification of the CallStyle kind when the call is a video call (Android 12). */
        private const val EXTRA_CALL_IS_VIDEO = "android.callIsVideo"
        private const val LATE_MILLIS = 10_000L
        private const val ANY_LATE_MILLIS = 30_000L

        /** Debug builds also take the shell's test notifications for WhatsApp's. */
        private fun watched() = (if (BuildConfig.DEBUG) WHATSAPP_PACKAGES + "com.android.shell" else WHATSAPP_PACKAGES) + CallApp.Meet.packages

        /** The shell's test notifications count as WhatsApp's. */
        private fun appOf(packageName: String) = CallApp.of(packageName) ?: CallApp.WhatsApp

        @Volatile
        private var connected = false

        /** Whether the user has given this app notification access in Android's settings. */
        fun hasAccess(context: Context): Boolean =
            context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)

        /** Whether WhatsApp, WhatsApp Business or Meet is on the phone, so there is something to listen to. */
        fun callAppInstalled(context: Context): Boolean = (WHATSAPP_PACKAGES + CallApp.Meet.packages).any { app ->
            runCatching { context.packageManager.getPackageInfo(app, 0) }.isSuccess
        }

        /** Whether WhatsApp or WhatsApp Business is on the phone. */
        fun whatsAppInstalled(context: Context): Boolean = (watched() - CallApp.Meet.packages).any { app ->
            runCatching { context.packageManager.getPackageInfo(app, 0) }.isSuccess
        }

        /** Only the user can give notification access, on Android's page for this listener. */
        fun openAccess(context: Context) {
            val listener = ComponentName(context, WhatsAppCallListener::class.java)
            val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, listener.flattenToString())
            val list = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && runCatching { context.startActivity(detail) }.isSuccess) return
            runCatching { context.startActivity(list) }
        }

        /**
         * Some phones, Honor's among them, don't connect a listener again after the app was updated
         * or stopped, and the calls then go unseen with nothing to show for it. Turning the component
         * off and on makes Android look at it anew, now that the app is running.
         */
        fun reconnect(context: Context) {
            if (connected || !hasAccess(context)) return
            DebugLog.i(TAG, "listener not connected, asking again")
            val listener = ComponentName(context, WhatsAppCallListener::class.java)
            val packages = context.packageManager
            packages.setComponentEnabledSetting(listener, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            packages.setComponentEnabledSetting(listener, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
        }
    }
}
