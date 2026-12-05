package com.bettercallsoul

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.widget.Toast
import androidx.core.net.toUri
import com.bettercallsoul.calllog.WhatsAppAction
import com.bettercallsoul.calllog.WhatsAppKind
import com.bettercallsoul.diag.DebugLog
import com.bettercallsoul.telecom.WhatsAppTelecomCalls
import com.bettercallsoul.ui.openWhatsAppChat
import com.bettercallsoul.whatsapp.CallApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The app a voice or video call over the internet goes to without asking which; [Ask] asks each time. */
enum class ExternalApp(val app: CallApp?) { Ask(null), WhatsApp(CallApp.WhatsApp), Meet(CallApp.Meet) }

/**
 * Calls that other apps make: WhatsApp's and Google Meet's. They are opened the way Android's own
 * contacts app opens them, waiting for a result, so the other app can see who asked; and since some
 * WhatsApp versions close their screen without a call, a call that shows no sign of starting falls
 * back to the chat. A call button that isn't one app's own asks which app, which is also the yes; a
 * video call on one app's own button asks first.
 */
object ExternalCalls {
    private const val TAG = "ExternalCall"
    const val MEET_PACKAGE = "com.google.android.apps.tachyon"

    /** Meet's own action for a phone number: tel:, voice with the audio-only extra. */
    private const val MEET_CALL = "com.google.android.apps.tachyon.action.CALL"
    private const val MEET_AUDIO_ONLY = "com.google.android.apps.tachyon.extra.IS_AUDIO_ONLY"
    private const val REQUEST = 7301
    private const val MIN_DIGITS = 7

    /** Back in the app this soon with no sign of a call: the other app closed without one. */
    private const val NO_CALL_MILLIS = 2_500L

    private class Pending(val app: CallApp, val number: String, val at: Long)

    private var pending: Pending? = null
    private val noticeAt = mutableMapOf<CallApp, Long>()
    private val _asking = MutableStateFlow(false)

    /** A video call is waiting for the user's yes; a screen that closes by itself waits for it. */
    val asking: StateFlow<Boolean> = _asking.asStateFlow()

    fun meetInstalled(context: Context): Boolean =
        runCatching { context.packageManager.getPackageInfo(MEET_PACKAGE, 0) }.isSuccess

    /** A WhatsApp call from the contact's own WhatsApp row; a video call asks first unless [asked]. */
    fun whatsApp(context: Context, action: WhatsAppAction, who: String, asked: Boolean = false) {
        val video = action.kind == WhatsAppKind.Video
        confirmIf(video && !asked, context, who, CallApp.WhatsApp) {
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(action.dataUri.toUri(), action.mimeType).setPackage(action.packageName)
            if (start(context, intent, CallApp.WhatsApp, "whatsapp ${action.kind}")) {
                pending = Pending(CallApp.WhatsApp, action.account, System.currentTimeMillis())
            } else {
                Toast.makeText(context, R.string.whatsapp_missing, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * The number with its country code, "+905321234567": Meet turns a number written the local way
     * ("05321234567") down as one it can't call. The country is the phone's own.
     */
    private fun international(context: Context, number: String): String {
        if (number.trim().startsWith("+")) return number
        val phone = context.getSystemService(android.telephony.TelephonyManager::class.java)
        val country = listOf(phone?.simCountryIso, phone?.networkCountryIso, java.util.Locale.getDefault().country)
            .firstOrNull { !it.isNullOrBlank() }?.uppercase() ?: return number
        return android.telephony.PhoneNumberUtils.formatNumberToE164(number, country) ?: number
    }

    /** A Meet call to [number]; a video call asks first unless [asked]. */
    fun meet(context: Context, number: String, video: Boolean, who: String, asked: Boolean = false) {
        confirmIf(video && !asked, context, who, CallApp.Meet) {
            // Meet also calls a Google account by its address.
            val target = if ('@' in number) Uri.fromParts("mailto", number, null) else Uri.fromParts("tel", international(context, number), null)
            val intent = Intent(MEET_CALL, target).setPackage(MEET_PACKAGE)
            if (!video) intent.putExtra(MEET_AUDIO_ONLY, true)
            if (start(context, intent, CallApp.Meet, "meet video=$video")) {
                pending = Pending(CallApp.Meet, number, System.currentTimeMillis())
            } else {
                Toast.makeText(context, R.string.meet_missing, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * A voice or video call over the internet to [number]: WhatsApp in green and Meet in yellow to pick
     * from, which is also the yes. WhatsApp calls only someone it has put on the contact, else its chat
     * opens, where the call button is; Meet calls any number. Apps that aren't here aren't offered.
     */
    fun choose(context: Context, number: String, whatsApp: List<WhatsAppAction>, who: String, video: Boolean) {
        val viaWhatsApp = whatsApp.firstOrNull { it.kind == (if (video) WhatsAppKind.Video else WhatsAppKind.Voice) }
        val options = buildList {
            if (viaWhatsApp != null || WhatsAppCallListener.whatsAppInstalled(context)) add(CallApp.WhatsApp)
            if (meetInstalled(context)) add(CallApp.Meet)
        }
        if (options.isEmpty()) {
            Toast.makeText(context, R.string.video_app_missing, Toast.LENGTH_SHORT).show()
            return
        }
        val go: (CallApp) -> Unit = { app ->
            when {
                app == CallApp.Meet -> meet(context, number, video, who, asked = true)
                viaWhatsApp != null -> whatsApp(context, viaWhatsApp, who, asked = true)
                openWhatsAppChat(context, number) -> Toast.makeText(context, R.string.whatsapp_chat_call, Toast.LENGTH_LONG).show()
                else -> Toast.makeText(context, R.string.whatsapp_missing, Toast.LENGTH_SHORT).show()
            }
        }
        // The app set in Settings for this kind of call, when it is here; the box then shows only it, as
        // a yes, or nothing at all when the user wants no question.
        val app = context.container
        val preferred = (if (video) app.externalVideoApp else app.externalVoiceApp).app?.takeIf { it in options }
        if (preferred != null && !app.confirmExternal) {
            go(preferred)
            return
        }
        val shown = preferred?.let(::listOf) ?: options
        val activity = context as? Activity
        if (activity == null || activity.isFinishing) {
            go(shown.first())
            return
        }
        CallChooser.show(activity, who, video, shown, go, onShown = { _asking.value = it })
    }

    /**
     * Calls back a Meet call from the recents. Meet tells Android of its calls by an id of its own, not
     * a number: then Meet itself opens, with the call in its history.
     */
    fun meetBack(context: Context, handle: String, video: Boolean, who: String) {
        val callable = '@' in handle || handle.count(Char::isDigit) >= MIN_DIGITS
        if (callable) {
            meet(context, handle, video, who)
            return
        }
        val open = context.packageManager.getLaunchIntentForPackage(MEET_PACKAGE)
        if (open == null) Toast.makeText(context, R.string.meet_missing, Toast.LENGTH_SHORT).show()
        else context.startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Whether an internet call can be made at all: WhatsApp's row, Meet, or WhatsApp's chat. */
    fun canCall(context: Context, whatsApp: List<WhatsAppAction>): Boolean =
        whatsApp.isNotEmpty() || meetInstalled(context) || WhatsAppCallListener.whatsAppInstalled(context)

    /** A call notification of [app] came: a call started from here is under way. */
    fun noteCallNotice(app: CallApp) {
        noticeAt[app] = System.currentTimeMillis()
    }

    /**
     * The app is in front again. Right after a call was handed over and with no sign of it in Telecom
     * or the notifications, the other app closed without calling: WhatsApp's chat opens, where its
     * call button is; Meet says so.
     */
    fun onResumed(activity: Activity) {
        val call = pending ?: return
        pending = null
        val since = System.currentTimeMillis() - call.at
        val seen = maxOf(WhatsAppTelecomCalls.lastAdded(call.app), noticeAt[call.app] ?: 0L) >= call.at
        DebugLog.i(TAG, "${call.app} back after ${since}ms, call seen=$seen")
        if (since > NO_CALL_MILLIS || seen) return
        when (call.app) {
            CallApp.WhatsApp -> {
                Toast.makeText(activity, R.string.whatsapp_no_call, Toast.LENGTH_LONG).show()
                if (call.number.isNotBlank()) openWhatsAppChat(activity, call.number)
            }
            CallApp.Meet -> Toast.makeText(activity, R.string.meet_no_call, Toast.LENGTH_LONG).show()
        }
    }

    /** Opens [intent], waiting for a result where a screen can, which lets the other app see who asked. */
    private fun start(context: Context, intent: Intent, app: CallApp, what: String): Boolean {
        val activity = context as? Activity
        return try {
            if (activity != null) activity.startActivityForResult(intent, REQUEST)
            else context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            DebugLog.i(TAG, "$what: opened ${intent.resolveActivity(context.packageManager)?.className ?: "?"}")
            true
        } catch (error: ActivityNotFoundException) {
            DebugLog.w(TAG, "$what: nothing opens it")
            false
        } catch (error: SecurityException) {
            DebugLog.e(TAG, "$what: refused", error)
            false
        }
    }

    /** Asks before a video call, naming who and with which app; anything else goes ahead at once. */
    private fun confirmIf(video: Boolean, context: Context, who: String, app: CallApp, go: () -> Unit) {
        val activity = context as? Activity
        if (!video || activity == null || activity.isFinishing) {
            go()
            return
        }
        val appName = context.getString(if (app == CallApp.Meet) R.string.meet else R.string.whatsapp)
        _asking.value = true
        // Light or dark as the app is, which may differ from the phone.
        val night = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val theme = if (night) android.R.style.Theme_DeviceDefault_Dialog_Alert else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
        AlertDialog.Builder(activity, theme)
            .setTitle(R.string.video_confirm_title)
            .setMessage(context.getString(R.string.video_confirm_body, who, appName))
            .setPositiveButton(R.string.action_call) { _, _ -> go() }
            .setNegativeButton(R.string.action_cancel, null)
            .setOnDismissListener { _asking.value = false }
            .show()
    }
}

