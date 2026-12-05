package com.bettercallsoul

import android.Manifest
import android.annotation.SuppressLint
import android.app.UiModeManager
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.core.content.edit
import com.bettercallsoul.telecom.CallDevices
import com.bettercallsoul.telecom.DeviceRule
import com.bettercallsoul.telecom.DrivingAction
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

enum class DeviceKind { Car, Headset, Speaker, Watch, Computer, Other }

/**
 * The Bluetooth menu: the phone's paired Bluetooth devices and the ones calls went through, what kind
 * each is, and the user's rule for each. Devices are kept by address; Telecom names them only by name
 * from Android 14 on, so a name finds them too. Each part has its own switch, all off at first.
 */
class BluetoothDevices(context: Context, defaultMessage: String) : CallDevices {
    /** One device as the menu shows it. [kind] is the user's choice, or else what the device says it is. */
    data class Device(
        val key: String,
        val name: String,
        val nickname: String?,
        val kind: DeviceKind,
        val kindChosen: Boolean,
        val rule: DeviceRule?,
        val lastUsed: Long,
        val seconds: Long,
    ) {
        val shownName: String get() = nickname ?: name
    }

    private class Saved(
        val name: String,
        val nickname: String?,
        val kind: DeviceKind?,
        val rule: DeviceRule?,
        val lastUsed: Long,
        val seconds: Long,
        val hidden: Boolean,
    )

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("devices", Context.MODE_PRIVATE)
    private val fallbackMessage = defaultMessage
    private val _changes = MutableStateFlow(0)

    /** Ticks on every change, so the open menu reads the list again. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    override val rulesEnabled: Boolean get() = prefs.getBoolean(KEY_RULES, false)
    override val keepRoute: Boolean get() = prefs.getBoolean(KEY_KEEP_ROUTE, false)

    /** The device rules reach WhatsApp calls too, through the pill. */
    val whatsAppRules: Boolean get() = prefs.getBoolean(KEY_WHATSAPP_RULES, false)

    /** Which device calls went through, and for how long. */
    val trackUsage: Boolean get() = prefs.getBoolean(KEY_TRACK_USAGE, false)
    val drivingEnabled: Boolean get() = prefs.getBoolean(KEY_DRIVING_ON, false)

    /** The action picked for the car, kept while the switch is off. */
    val drivingChoice: DrivingAction
        get() = DrivingAction.entries.firstOrNull { it.name == prefs.getString(KEY_DRIVING, null) && it != DrivingAction.Nothing }
            ?: DrivingAction.DeclineWithMessage
    override val drivingAction: DrivingAction get() = if (drivingEnabled) drivingChoice else DrivingAction.Nothing
    override val drivingDelaySeconds: Int get() = prefs.getInt(KEY_DRIVING_DELAY, 5)
    // The default text until the user writes one; a text wiped to nothing means decline without one.
    override val drivingMessage: String get() = prefs.getString(KEY_DRIVING_MESSAGE, null) ?: fallbackMessage
    override val drivingSparesFavourites: Boolean get() = prefs.getBoolean(KEY_DRIVING_FAVOURITES, false)

    override fun isFavourite(number: String): Boolean {
        if (number.isBlank()) return false
        if (app.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return false
        val uri = android.net.Uri.withAppendedPath(android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI, android.net.Uri.encode(number))
        return runCatching {
            app.contentResolver.query(uri, arrayOf(android.provider.ContactsContract.PhoneLookup.STARRED), null, null, null)?.use { c ->
                var starred = false
                while (c.moveToNext()) if (c.getInt(0) == 1) starred = true
                starred
            } ?: false
        }.getOrDefault(false)
    }

    fun setRules(value: Boolean) = change { putBoolean(KEY_RULES, value) }
    fun setWhatsAppRules(value: Boolean) = change { putBoolean(KEY_WHATSAPP_RULES, value) }
    fun setTrackUsage(value: Boolean) = change { putBoolean(KEY_TRACK_USAGE, value) }
    fun setDriving(value: Boolean) = change { putBoolean(KEY_DRIVING_ON, value) }
    fun setKeepRoute(value: Boolean) = change { putBoolean(KEY_KEEP_ROUTE, value) }
    fun setDrivingAction(value: DrivingAction) = change { putString(KEY_DRIVING, value.name) }
    fun setDrivingDelay(seconds: Int) = change { putInt(KEY_DRIVING_DELAY, seconds) }
    fun setDrivingMessage(text: String) = change { putString(KEY_DRIVING_MESSAGE, text) }
    fun setDrivingSparesFavourites(value: Boolean) = change { putBoolean(KEY_DRIVING_FAVOURITES, value) }

    /** Listing the paired devices needs the Bluetooth permission from Android 12 on. */
    fun canList(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** The paired devices that can carry sound, and those calls went through; the last used first. */
    fun list(): List<Device> {
        val saved = readAll()
        val paired = paired()
        val keys = (paired.keys + saved.keys).distinct()
        return keys.mapNotNull { key ->
            val stored = saved[key]
            val device = paired[key]
            if (stored?.hidden == true) return@mapNotNull null
            val guessed = device?.let(::kindOf)
            // Keyboards, mice and the like never carry a call.
            if (stored == null && guessed == null) return@mapNotNull null
            Device(
                key = key,
                name = device?.let(::nameOf) ?: stored?.name ?: key,
                nickname = stored?.nickname,
                kind = stored?.kind ?: guessed ?: DeviceKind.Other,
                kindChosen = stored?.kind != null,
                rule = stored?.rule,
                lastUsed = stored?.lastUsed ?: 0,
                seconds = stored?.seconds ?: 0,
            )
        }.sortedWith(compareByDescending<Device> { it.lastUsed }.thenBy { it.shownName.lowercase() })
    }

    fun save(device: Device, nickname: String?, kind: DeviceKind?, rule: DeviceRule?) {
        val old = readAll()[device.key]
        write(
            device.key,
            Saved(device.name, nickname?.trim()?.ifEmpty { null }, kind, rule, old?.lastUsed ?: device.lastUsed, old?.seconds ?: device.seconds, false),
        )
    }

    /** Off the list until a call goes through it again; its settings go with it. */
    fun remove(device: Device) = write(device.key, Saved(device.name, null, null, null, 0, 0, hidden = true))

    override fun ruleFor(name: String, address: String?): DeviceRule? =
        if (!rulesEnabled) null else find(name, address)?.second?.rule

    override fun isCar(name: String, address: String?): Boolean {
        val (key, saved) = find(name, address) ?: (keyOf(name, address) to null)
        if (saved?.kind != null) return saved.kind == DeviceKind.Car
        return paired()[key]?.let(::kindOf) == DeviceKind.Car
    }

    override fun used(name: String, address: String?, seconds: Long) {
        if (!trackUsage) return
        val (key, old) = find(name, address) ?: (keyOf(name, address) to null)
        write(
            key,
            Saved(
                old?.name ?: name, old?.nickname, old?.kind, old?.rule,
                System.currentTimeMillis(), (old?.seconds ?: 0) + seconds, hidden = false,
            ),
        )
    }

    override fun driving(): Boolean {
        if (app.getSystemService(UiModeManager::class.java)?.currentModeType == Configuration.UI_MODE_TYPE_CAR) return true
        val sound = app.getSystemService(AudioManager::class.java) ?: return false
        return sound.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type in BLUETOOTH_OUTPUTS }
            .any { isCar(it.productName?.toString().orEmpty(), it.address.ifBlank { null }) }
    }

    /** The saved device Telecom means: by address where it gives one, else by name. */
    private fun find(name: String, address: String?): Pair<String, Saved>? {
        val all = readAll()
        address?.let { key -> all[key]?.let { return key to it } }
        all.entries.firstOrNull { it.value.name == name }?.let { return it.key to it.value }
        // Not saved yet: a paired device of that name has its rule under its address.
        val pairedKey = paired().entries.firstOrNull { nameOf(it.value) == name }?.key ?: return null
        return all[pairedKey]?.let { pairedKey to it }
    }

    private fun keyOf(name: String, address: String?): String =
        address ?: paired().entries.firstOrNull { nameOf(it.value) == name }?.key ?: "name:$name"

    @SuppressLint("MissingPermission") // Asked before; without it the list is only what calls saw.
    private fun paired(): Map<String, BluetoothDevice> {
        if (!canList()) return emptyMap()
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyMap()
        return runCatching { adapter.bondedDevices.orEmpty().associateBy { it.address } }.getOrDefault(emptyMap())
    }

    @SuppressLint("MissingPermission")
    private fun nameOf(device: BluetoothDevice): String =
        runCatching { (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) device.alias else null) ?: device.name }.getOrNull()
            ?: device.address

    /** What the device says it is; null for what never carries sound. */
    @SuppressLint("MissingPermission")
    private fun kindOf(device: BluetoothDevice): DeviceKind? {
        val type = runCatching { device.bluetoothClass }.getOrNull() ?: return DeviceKind.Other
        return when (type.majorDeviceClass) {
            BluetoothClass.Device.Major.AUDIO_VIDEO -> when (type.deviceClass) {
                BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE, BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO -> DeviceKind.Car
                BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER, BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO,
                BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO -> DeviceKind.Speaker
                else -> DeviceKind.Headset
            }
            BluetoothClass.Device.Major.WEARABLE -> DeviceKind.Watch
            BluetoothClass.Device.Major.COMPUTER -> DeviceKind.Computer
            BluetoothClass.Device.Major.PERIPHERAL, BluetoothClass.Device.Major.IMAGING,
            BluetoothClass.Device.Major.HEALTH, BluetoothClass.Device.Major.TOY -> null
            else -> DeviceKind.Other
        }
    }

    private fun readAll(): Map<String, Saved> = prefs.all.mapNotNull { (key, value) ->
        if (!key.startsWith(DEVICE)) return@mapNotNull null
        val json = runCatching { JSONObject(value as String) }.getOrNull() ?: return@mapNotNull null
        key.removePrefix(DEVICE) to Saved(
            name = json.optString("name"),
            nickname = json.optString("nickname").ifEmpty { null },
            kind = DeviceKind.entries.firstOrNull { it.name == json.optString("kind") },
            rule = DeviceRule.entries.firstOrNull { it.name == json.optString("rule") },
            lastUsed = json.optLong("lastUsed"),
            seconds = json.optLong("seconds"),
            hidden = json.optBoolean("hidden"),
        )
    }.toMap()

    private fun write(key: String, saved: Saved) {
        val json = JSONObject()
            .put("name", saved.name)
            .put("nickname", saved.nickname.orEmpty())
            .put("kind", saved.kind?.name.orEmpty())
            .put("rule", saved.rule?.name.orEmpty())
            .put("lastUsed", saved.lastUsed)
            .put("seconds", saved.seconds)
            .put("hidden", saved.hidden)
        change { putString(DEVICE + key, json.toString()) }
    }

    private fun change(edit: android.content.SharedPreferences.Editor.() -> Unit) {
        prefs.edit(action = edit)
        _changes.value++
    }

    private companion object {
        const val KEY_RULES = "rules"
        const val KEY_WHATSAPP_RULES = "whatsapp_rules"
        const val KEY_TRACK_USAGE = "track_usage"
        const val KEY_DRIVING_ON = "driving"
        const val KEY_KEEP_ROUTE = "keep_call_route"
        const val KEY_DRIVING = "driving_action"
        const val KEY_DRIVING_DELAY = "driving_delay"
        const val KEY_DRIVING_MESSAGE = "driving_message"
        const val KEY_DRIVING_FAVOURITES = "driving_spare_favourites"
        const val DEVICE = "device:"
        val BLUETOOTH_OUTPUTS = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
        )
    }
}
