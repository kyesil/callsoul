package com.bettercallsoul.telecom

/**
 * With the user's choice, a call stays on the device it was on when a Bluetooth device connects in
 * the middle of it: Android moves the sound to whatever headset or car joins, and this says when to
 * move it back. A device the user picks on the call screen is theirs to use, and one that has been
 * around for a while is no newcomer. Plain ids and times, so it can be tested without a phone.
 */
internal class RouteGuard(private val now: () -> Long = System::currentTimeMillis) {
    private val appearedAt = mutableMapOf<String, Long>()
    private val sentBack = mutableMapOf<String, Int>()
    private var known = emptySet<String>()
    private var askedFor: String? = null
    private var askedAt = 0L

    /** The devices on offer changed. [inCall]: a call is up and its first route is known. */
    fun onAvailable(ids: Collection<String>, bluetooth: (String) -> Boolean, inCall: Boolean) {
        if (inCall) ids.filter { it !in known && bluetooth(it) }.forEach { appearedAt[it] = now() }
        known = ids.toSet()
    }

    /** The user, or this guard, asked for [id]. */
    fun onAsked(id: String) {
        askedFor = id
        askedAt = now()
    }

    /** The user, or this guard, asked for [id] a moment ago. */
    fun askedRecently(id: String): Boolean = askedFor == id && now() - askedAt < ASKED_FOR_MILLIS

    /**
     * Whether the move from [from] to [to] is Android's own, onto a Bluetooth device that only just
     * connected, and should be undone. Some phones name the new route before they list it, so a
     * device never listed counts as new too.
     */
    fun shouldReturn(from: String?, to: String, toBluetooth: Boolean, enabled: Boolean): Boolean {
        if (!enabled || from == null || from == to || !toBluetooth) return false
        if (askedRecently(to)) return false
        val appeared = appearedAt[to] ?: if (to !in known) now() else return false
        if (now() - appeared > NEW_FOR_MILLIS) return false
        // Some phones insist; after two tries the device keeps the sound rather than flip back and forth.
        val tries = sentBack[to] ?: 0
        if (tries >= MAX_TRIES) return false
        sentBack[to] = tries + 1
        return true
    }

    /** A new call: the devices around stay known, but none of them is new any more. */
    fun newCall() {
        appearedAt.clear()
        sentBack.clear()
        askedFor = null
    }

    fun reset() {
        appearedAt.clear()
        sentBack.clear()
        known = emptySet()
        askedFor = null
    }

    companion object {
        /** A headset's call audio can come up a few seconds after it shows up in the list. */
        const val NEW_FOR_MILLIS = 10_000L
        const val ASKED_FOR_MILLIS = 5_000L
        const val MAX_TRIES = 2
    }
}
