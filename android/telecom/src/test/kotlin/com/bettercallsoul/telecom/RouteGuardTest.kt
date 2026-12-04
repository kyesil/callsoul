package com.bettercallsoul.telecom

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RouteGuardTest {
    private var clock = 0L
    private val guard = RouteGuard { clock }
    private val bluetooth: (String) -> Boolean = { it.startsWith("bt") }

    private fun start(vararg ids: String) {
        guard.onAvailable(ids.toList(), bluetooth, inCall = false)
        guard.onAvailable(ids.toList(), bluetooth, inCall = true)
    }

    @Test
    fun aHeadsetJoiningMidCallIsSentBack() {
        start("earpiece", "speaker")
        clock = 30_000
        guard.onAvailable(listOf("earpiece", "speaker", "bt-car"), bluetooth, inCall = true)
        clock += 2_000
        assertTrue(guard.shouldReturn("earpiece", "bt-car", toBluetooth = true, enabled = true))
    }

    @Test
    fun nothingHappensWithTheSettingOff() {
        start("earpiece")
        guard.onAvailable(listOf("earpiece", "bt-car"), bluetooth, inCall = true)
        assertFalse(guard.shouldReturn("earpiece", "bt-car", toBluetooth = true, enabled = false))
    }

    @Test
    fun aDeviceThatWasThereAtTheStartIsLeftAlone() {
        start("earpiece", "bt-headset")
        clock = 60_000
        assertFalse(guard.shouldReturn("earpiece", "bt-headset", toBluetooth = true, enabled = true))
    }

    @Test
    fun theUsersOwnPickStays() {
        start("earpiece")
        guard.onAvailable(listOf("earpiece", "bt-car"), bluetooth, inCall = true)
        guard.onAsked("bt-car")
        clock += 1_000
        assertFalse(guard.shouldReturn("earpiece", "bt-car", toBluetooth = true, enabled = true))
    }

    @Test
    fun aRouteNamedBeforeItIsListedCountsAsNew() {
        start("earpiece")
        assertTrue(guard.shouldReturn("earpiece", "bt-new", toBluetooth = true, enabled = true))
    }

    @Test
    fun aLateMoveIsLeftAlone() {
        start("earpiece")
        guard.onAvailable(listOf("earpiece", "bt-car"), bluetooth, inCall = true)
        clock += RouteGuard.NEW_FOR_MILLIS + 1
        assertFalse(guard.shouldReturn("earpiece", "bt-car", toBluetooth = true, enabled = true))
    }

    @Test
    fun aPhoneThatInsistsWinsAfterTwoTries() {
        start("earpiece")
        guard.onAvailable(listOf("earpiece", "bt-car"), bluetooth, inCall = true)
        assertTrue(guard.shouldReturn("earpiece", "bt-car", toBluetooth = true, enabled = true))
        assertTrue(guard.shouldReturn("earpiece", "bt-car", toBluetooth = true, enabled = true))
        assertFalse(guard.shouldReturn("earpiece", "bt-car", toBluetooth = true, enabled = true))
    }

    @Test
    fun aDeviceKnownFromTheLastCallIsNoNewcomerInTheNext() {
        start("earpiece")
        guard.onAvailable(listOf("earpiece", "bt-car"), bluetooth, inCall = true)
        guard.newCall()
        guard.onAvailable(listOf("earpiece", "bt-car"), bluetooth, inCall = true)
        assertFalse(guard.shouldReturn("earpiece", "bt-car", toBluetooth = true, enabled = true))
    }

    @Test
    fun aWiredHeadsetIsNotTouched() {
        start("earpiece")
        guard.onAvailable(listOf("earpiece", "wired"), bluetooth, inCall = true)
        assertFalse(guard.shouldReturn("earpiece", "wired", toBluetooth = false, enabled = true))
    }
}
