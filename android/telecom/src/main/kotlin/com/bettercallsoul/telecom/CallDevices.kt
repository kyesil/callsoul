package com.bettercallsoul.telecom

/** What the user set for one Bluetooth device in the device menu; none means the general rule. */
enum class DeviceRule { Always, KeepCall, Never }

/** What happens to a call that rings while the phone is in a car. */
enum class DrivingAction { Nothing, Answer, DeclineWithMessage, Silent }

/**
 * The Bluetooth menu, as the calls see it. Each part has a switch of its own; one that is off changes
 * nothing. Telecom names a device by its name, and before Android 14 by its address as well;
 * [address] is null where it doesn't.
 */
interface CallDevices {
    /** The rules set for each device apply, and a headset that drops leaves the call at the ear. */
    val rulesEnabled: Boolean

    /** The general rule: a device that connects during a call doesn't take the sound. */
    val keepRoute: Boolean

    /** The device's own rule, or null when it has none or the rules are off. */
    fun ruleFor(name: String, address: String?): DeviceRule?

    fun isCar(name: String, address: String?): Boolean

    /** The call's sound went through this device for [seconds]; written down only when the user wants it. */
    fun used(name: String, address: String?, seconds: Long)

    /** In a car by the phone's own account: Android Auto, or a car's Bluetooth connected. */
    fun driving(): Boolean

    /** Nothing while the driving switch is off. */
    val drivingAction: DrivingAction
    val drivingDelaySeconds: Int
    /** The text a declined call gets; empty sends none. */
    val drivingMessage: String

    /** Starred contacts ring as usual while driving. */
    val drivingSparesFavourites: Boolean

    fun isFavourite(number: String): Boolean

    companion object {
        val None: CallDevices = object : CallDevices {
            override val rulesEnabled = false
            override val keepRoute = false
            override fun ruleFor(name: String, address: String?): DeviceRule? = null
            override fun isCar(name: String, address: String?) = false
            override fun used(name: String, address: String?, seconds: Long) = Unit
            override fun driving() = false
            override val drivingAction = DrivingAction.Nothing
            override val drivingDelaySeconds = 0
            override val drivingMessage = ""
            override val drivingSparesFavourites = false
            override fun isFavourite(number: String) = false
        }
    }
}
