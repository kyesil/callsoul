package com.bettercallsoul

import com.bettercallsoul.ui.Tab

import com.bettercallsoul.calllog.Birthday
import com.bettercallsoul.calllog.NumberTag
import com.bettercallsoul.calllog.ContactRow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineScope
import com.bettercallsoul.diag.DebugLog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import androidx.core.content.edit
import androidx.compose.runtime.snapshotFlow
import coil3.SingletonImageLoader
import com.bettercallsoul.calllog.CallEntry
import com.bettercallsoul.calllog.CallHistory
import com.bettercallsoul.calllog.WhatsAppCallLog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import com.bettercallsoul.calllog.CallLogRepository
import com.bettercallsoul.calllog.ContactEditor
import com.bettercallsoul.calllog.ContactTrash
import com.bettercallsoul.calllog.ContactExport
import com.bettercallsoul.calllog.NameOrder
import com.bettercallsoul.calllog.ContactsRepository
import com.bettercallsoul.calllog.LocalDatabase
import com.bettercallsoul.calllog.withRingTimes
import com.bettercallsoul.telecom.CallChannels
import com.bettercallsoul.spam.SearchText
import com.bettercallsoul.spam.SpamClient
import com.bettercallsoul.spam.BlockRules
import com.bettercallsoul.spam.CallingCodes
import android.telephony.TelephonyManager
import com.bettercallsoul.telecom.CallManager
import com.bettercallsoul.telecom.WhatsAppTelecomCalls
import com.bettercallsoul.telecom.CallerDirectory
import java.util.UUID

/** A little wider than Android's back gesture zone at its default sensitivity. */
const val DEFAULT_SWIPE_EDGE = 32
const val MAX_SWIPE_EDGE = 80

/** What a left swipe on a contact or call row opens. [key] is what Settings stores. */
enum class SwipeMessage(val key: String) {
    WhatsApp("whatsapp"),
    Sms("sms"),
}

class AppContainer(context: Context) {
    private val appContext: Context = context.applicationContext
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    val contacts = ContactsRepository(context).also { it.myCardKey = { myCardKey } }
    val callLog = CallLogRepository(context)
    val editor = ContactEditor(context) { deleted ->
        // A contact's small photo keeps its address when the picture changes, so the old one has to go.
        SingletonImageLoader.get(context).memoryCache?.clear()
        contacts.refresh(deleted)
        callLog.refresh()
    }
    val store = LocalDatabase.create(context).dao()
    val trash = ContactTrash(context, store, editor)
    val moves = ContactMoves(editor)
    val exports = ContactExports(context, ContactExport(context, editor))
    val history = CallHistory(context, store) { historyDays }
    val whatsApp = WhatsAppCallLog(store, callLog, contacts) { historyDays }
    val muted = MutedCallers(context)
    val allowed = AllowedCallers(context)
    val devices = BluetoothDevices(context, context.getString(R.string.driving_message_default))
    val reminders = Reminders(context)

    /** How many days of calls the app keeps on the phone; a year unless the user picks otherwise. */
    var historyDays by mutableStateOf(prefs.getInt(KEY_HISTORY_DAYS, CallHistory.KEEP_DAYS))
        private set

    /** A shorter time deletes what falls outside it right away. */
    suspend fun saveHistoryDays(days: Int) {
        historyDays = days
        prefs.edit { putInt(KEY_HISTORY_DAYS, days) }
        history.sync()
        whatsApp.prune()
    }
    val spam = SpamClient(listOf(BuildConfig.API_URL) + BuildConfig.API_BACKUP_URLS.split(",").map { it.trim() })
    val directory = CallerDirectory(contacts, callLog, store, spam, { spamLookupEnabled }, allowed::isAllowed)

    /**
     * The lists the tabs show, kept for a while after the last screen stops watching them. A tab
     * opened again then has its rows at once, so it comes back scrolled where it was left.
     */
    private val lists = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error -> DebugLog.w("App", "list failed", error) })
    val contactRows: StateFlow<List<ContactRow>> by lazy { contacts.observe().stateIn(lists, SharingStarted.WhileSubscribed(KEEP_LISTS_MILLIS), emptyList()) }
    /** How many of the log's newest calls are read; the recents ask for more as they are scrolled. */
    private val callLimit = MutableStateFlow(CALL_PAGE)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val callRows: StateFlow<List<CallEntry>> by lazy {
        callLimit.flatMapLatest { limit -> observeCalls(limit) }
            .onEach { callReads.value++ }
            .stateIn(lists, SharingStarted.WhileSubscribed(KEEP_LISTS_MILLIS), emptyList())
    }

    /** The next page of calls, once the one read is nearly full: a log that ended there has no more. */
    fun showMoreCalls() {
        val limit = callLimit.value
        if (callRows.value.count { it.whatsApp == null } >= limit - CALL_PAGE_SLACK) callLimit.value = limit + CALL_PAGE
    }

    /**
     * The calls with [text], from the whole log rather than the pages read: the number, the contact's
     * name or the label given to the number; WhatsApp's and Meet's from their own table.
     */
    suspend fun searchCalls(text: String): List<CallEntry> {
        val wanted = text.trim()
        if (wanted.isEmpty()) return emptyList()
        val labels = store.observeTags().first().associate { it.number to it.label }
        val phone = callLog.search(wanted, labels)
        // One digit is in nearly every number.
        val inNumbers = !SearchText.isNumber(wanted) || wanted.count(Char::isDigit) >= 2
        val apps = if (!whatsAppCallsEnabled) emptyList() else whatsApp.observe().first().filter { call ->
            SearchText.matches(listOfNotNull(call.name, labels[CallerDirectory.keyOf(call.number)], call.number.takeIf { inNumbers }), wanted)
        }
        return (phone + apps).sortedByDescending { it.date }
    }

    /** How many times [callRows] has read the log; 0 while the first read is still running. */
    val callReads = MutableStateFlow(0)

    /** Reads the call log again and waits (at most a few seconds) until the new rows are in. */
    suspend fun refreshCalls() {
        val before = callReads.value
        callLog.refresh()
        withTimeoutOrNull(5_000) { callReads.first { it > before } }
    }
    val tagRows: StateFlow<List<NumberTag>> by lazy { store.observeTags().stateIn(lists, SharingStarted.WhileSubscribed(KEEP_LISTS_MILLIS), emptyList()) }
    val profileRow: StateFlow<ContactRow?> by lazy { contacts.observeProfile().stateIn(lists, SharingStarted.WhileSubscribed(KEEP_LISTS_MILLIS), null) }
    val birthdayRows: StateFlow<List<Birthday>> by lazy { contacts.observeBirthdays().stateIn(lists, SharingStarted.WhileSubscribed(KEEP_LISTS_MILLIS), emptyList()) }

    /** Everything the recents show: the phone's calls and, when switched on, the WhatsApp ones. */
    fun observeCalls(limit: Int = 300): Flow<List<CallEntry>> = combine(
        callLog.observe(limit),
        whatsApp.observe(),
        snapshotFlow { whatsAppCallsEnabled },
        store.observeRingTimes(),
    ) { phone, whatsApp, enabled, rings ->
        val calls = phone.withRingTimes(rings)
        if (enabled && whatsApp.isNotEmpty()) (calls + whatsApp).sortedByDescending { it.date } else calls
    }

    /** A number's calls for its own page: the phone's and, when switched on, the WhatsApp ones. */
    suspend fun callHistory(numbers: Collection<String>, name: String? = null, limit: Int = 50): List<CallEntry> {
        val rings = store.ringTimes()
        val phone = numbers.flatMap { callLog.historyFor(it, limit) }.distinctBy { it.id }.withRingTimes(rings)
        val calls = if (whatsAppCallsEnabled) phone + whatsApp.historyFor(numbers, name) else phone
        return calls.sortedByDescending { it.date }.take(limit)
    }

    /** Removes calls from the phone's log and from the statistics; WhatsApp ones have negative ids. */
    suspend fun deleteCalls(ids: Collection<Long>) {
        val (fromWhatsApp, fromPhone) = ids.partition { it < 0 }
        callLog.delete(fromPhone)
        history.forget(fromPhone)
        whatsApp.forget(fromWhatsApp)
    }

    /** The home screen icon chosen in Settings; see [LauncherIcons]. */
    var launcherIcon by mutableStateOf(
        // "Glass" was the first icon, which is gone: it shows the white one now, as does anything unknown.
        LauncherIcon.entries.firstOrNull { it.name == prefs.getString(KEY_LAUNCHER_ICON, null) } ?: LauncherIcon.Clear,
    )
        private set

    fun saveLauncherIcon(icon: LauncherIcon) {
        launcherIcon = icon
        prefs.edit { putString(KEY_LAUNCHER_ICON, icon.name) }
        LauncherIcons.apply(appContext, icon)
    }

    /** The numbers called by holding a key on the keypad, by key ('1' to '9'). */
    var speedDials by mutableStateOf(
        prefs.getString(KEY_SPEED_DIALS, null)?.lineSequence()
            ?.mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 && it[0].length == 1 && it[1].isNotBlank() } }
            ?.associate { (key, number) -> key[0] to number }
            .orEmpty(),
    )
        private set

    /** Puts [number] on [key], or frees the key with null. */
    fun setSpeedDial(key: Char, number: String?) {
        speedDials = if (number.isNullOrBlank()) speedDials - key else speedDials + (key to number)
        prefs.edit { putString(KEY_SPEED_DIALS, speedDials.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" }) }
    }

    /** What the user searched for and then picked a result of, newest first. It stays on the phone. */
    var recentSearches by mutableStateOf(
        prefs.getString(KEY_RECENT_SEARCHES, null)?.split('\n')?.filter(String::isNotBlank).orEmpty(),
    )
        private set

    /** The recent searches that were a contact label, shown with a label's icon. */
    var labelSearches by mutableStateOf(prefs.getStringSet(KEY_LABEL_SEARCHES, null).orEmpty().toSet())
        private set

    fun rememberSearch(text: String, label: Boolean = false) {
        saveRecentSearches((listOf(text) + recentSearches.filterNot { it.equals(text, ignoreCase = true) }).take(MAX_RECENT_SEARCHES))
        if (label && text !in labelSearches) saveLabelSearches(labelSearches + text)
    }

    fun forgetSearch(text: String) {
        saveRecentSearches(recentSearches - text)
        if (text in labelSearches) saveLabelSearches(labelSearches - text)
    }

    private fun saveLabelSearches(labels: Set<String>) {
        // Only those still among the recent searches are worth keeping.
        labelSearches = labels.filterTo(HashSet()) { it in recentSearches }
        prefs.edit { putStringSet(KEY_LABEL_SEARCHES, labelSearches) }
    }

    private fun saveRecentSearches(searches: List<String>) {
        recentSearches = searches
        prefs.edit { putString(KEY_RECENT_SEARCHES, searches.joinToString("\n")) }
    }

    /**
     * The contacts and numbers the user opened or called from a search, newest first, as
     * [OPENED_CONTACT] or [OPENED_NUMBER] keys. It stays on the phone.
     */
    var openedFromSearch by mutableStateOf(
        prefs.getString(KEY_SEARCH_OPENED, null)?.split('\n')?.filter(String::isNotBlank).orEmpty(),
    )
        private set

    fun rememberOpenedContact(contactId: Long) = rememberOpened(OPENED_CONTACT + contactId)

    fun rememberOpenedNumber(number: String) = rememberOpened(OPENED_NUMBER + number)

    private fun rememberOpened(key: String) = saveOpened((listOf(key) + openedFromSearch.filterNot { it == key }).take(MAX_SEARCH_OPENED))

    fun forgetOpened() = saveOpened(emptyList())

    private fun saveOpened(keys: List<String>) {
        openedFromSearch = keys
        prefs.edit { putString(KEY_SEARCH_OPENED, keys.joinToString("\n")) }
    }

    /** On unless turned off; it works once the user gives notification access, which Android asks for. */
    var whatsAppCallsEnabled by mutableStateOf(prefs.getBoolean(KEY_WHATSAPP_CALLS, true))
        private set

    fun saveWhatsAppCalls(enabled: Boolean) {
        whatsAppCallsEnabled = enabled
        prefs.edit { putBoolean(KEY_WHATSAPP_CALLS, enabled) }
    }

    /** A call coming in while the phone is in use rings in the pill instead of a pop-up, unless turned off. */
    var ringInPill by mutableStateOf(prefs.getBoolean(KEY_RING_IN_PILL, true))
        private set

    fun saveRingInPill(enabled: Boolean) {
        ringInPill = enabled
        prefs.edit { putBoolean(KEY_RING_IN_PILL, enabled) }
    }

    /**
     * The phone held a WhatsApp notification back from the app lately: it stops the app when idle.
     * Forgotten after a few days without another one, or once the user goes to fix it.
     */
    var whatsAppLate by mutableStateOf(System.currentTimeMillis() - prefs.getLong(KEY_WHATSAPP_LATE_AT, 0) < LATE_FOR_MILLIS)
        private set

    /**
     * Until when WhatsApp's and Meet's missed call notifications have been taken in. A later one still in
     * the shade when the listener connects is of a call the app wasn't there for.
     */
    val missedSeenAt: Long get() = prefs.getLong(KEY_MISSED_SEEN_AT, 0)

    fun noteMissedSeen(postedAt: Long) {
        if (postedAt > missedSeenAt) prefs.edit { putLong(KEY_MISSED_SEEN_AT, postedAt) }
    }

    fun noteWhatsAppLate() {
        val now = System.currentTimeMillis()
        whatsAppLate = true
        if (now - prefs.getLong(KEY_WHATSAPP_LATE_AT, 0) > LATE_WRITE_MILLIS) prefs.edit { putLong(KEY_WHATSAPP_LATE_AT, now) }
    }

    fun forgetWhatsAppLate() {
        whatsAppLate = false
        prefs.edit { remove(KEY_WHATSAPP_LATE_AT) }
    }

    /** The call pill in WhatsApp calls. On with the WhatsApp calls, unless turned off. */
    var whatsAppPillEnabled by mutableStateOf(prefs.getBoolean(KEY_WHATSAPP_PILL, true))
        private set

    fun saveWhatsAppPill(enabled: Boolean) {
        whatsAppPillEnabled = enabled
        prefs.edit { putBoolean(KEY_WHATSAPP_PILL, enabled) }
    }

    /** On by default; the user can turn it off in Settings. Contacts are never sent. */
    var spamLookupEnabled: Boolean
        get() = prefs.getBoolean(KEY_LOOKUP, true)
        set(value) = prefs.edit { putBoolean(KEY_LOOKUP, value) }

    /** The phone's own country calling code ("90"), from the SIM or the network, else the language's country. */
    val homeCallingCode: String by lazy {
        val phone = appContext.getSystemService(TelephonyManager::class.java)
        listOf(phone?.simCountryIso, phone?.networkCountryIso, android.content.res.Resources.getSystem().configuration.locales[0].country)
            .firstNotNullOfOrNull { CallingCodes.of(it) } ?: "90"
    }

    /** Names family name first ("Arslan, Deniz") everywhere, lists sorted that way too; off for "Deniz Arslan". */
    var nameFamilyFirst by mutableStateOf(prefs.getBoolean(KEY_NAME_FAMILY_FIRST, false).also { NameOrder.familyFirst = it })
        private set

    fun saveNameFamilyFirst(on: Boolean) {
        nameFamilyFirst = on
        NameOrder.familyFirst = on
        prefs.edit { putBoolean(KEY_NAME_FAMILY_FIRST, on) }
        contacts.refresh()
        callLog.refresh()
    }

    /** Off by default: calls from abroad turned away before they ring, logged with no notice. */
    var blockAbroad by mutableStateOf(prefs.getBoolean(KEY_BLOCK_ABROAD, false))
        private set

    fun saveBlockAbroad(on: Boolean) {
        blockAbroad = on
        prefs.edit { putBoolean(KEY_BLOCK_ABROAD, on) }
    }

    /** The country codes whose calls still ring with [blockAbroad] on; the phone's own one to begin with. */
    var allowedCodes by mutableStateOf(
        prefs.getString(KEY_ALLOWED_CODES, null)?.split(',')?.filter(String::isNotEmpty) ?: listOf(homeCallingCode),
    )
        private set

    fun saveAllowedCodes(codes: List<String>) {
        allowedCodes = codes.distinct()
        prefs.edit { putString(KEY_ALLOWED_CODES, allowedCodes.joinToString(",")) }
    }

    /** Off by default: numbers with at least [spamBlockVotes] spam votes turned away like [blockAbroad]. */
    var blockSpam by mutableStateOf(prefs.getBoolean(KEY_BLOCK_SPAM, false))
        private set

    fun saveBlockSpam(on: Boolean) {
        blockSpam = on
        prefs.edit { putBoolean(KEY_BLOCK_SPAM, on) }
    }

    var spamBlockVotes by mutableStateOf(prefs.getInt(KEY_SPAM_VOTES, BlockRules.DEFAULT_SPAM_VOTES))
        private set

    fun saveSpamBlockVotes(votes: Int) {
        spamBlockVotes = votes.coerceIn(1, 999)
        prefs.edit { putInt(KEY_SPAM_VOTES, spamBlockVotes) }
    }

    /** On by default: a number the user reports as spam goes on the phone's blocked list too. */
    var blockReported by mutableStateOf(prefs.getBoolean(KEY_BLOCK_REPORTED, true))
        private set

    fun saveBlockReported(on: Boolean) {
        blockReported = on
        prefs.edit { putBoolean(KEY_BLOCK_REPORTED, on) }
    }

    /** Off by default: numbers that begin with one of [blockedPrefixes] turned away like [blockAbroad]. */
    var blockPrefixes by mutableStateOf(prefs.getBoolean(KEY_BLOCK_PREFIXES, false))
        private set

    fun saveBlockPrefixes(on: Boolean) {
        blockPrefixes = on
        prefs.edit { putBoolean(KEY_BLOCK_PREFIXES, on) }
    }

    /** Number beginnings as full international digits ("90850" for +90 850); +90 850 to begin with, with the switch off. */
    var blockedPrefixes by mutableStateOf(
        prefs.getString(KEY_BLOCKED_PREFIXES, null)?.split(',')?.filter(String::isNotEmpty) ?: listOf("90850"),
    )
        private set

    fun saveBlockedPrefixes(prefixes: List<String>) {
        blockedPrefixes = prefixes.distinct()
        prefs.edit { putString(KEY_BLOCKED_PREFIXES, blockedPrefixes.joinToString(",")) }
    }

    val blockRules: BlockRules
        get() = BlockRules(blockAbroad, allowedCodes, blockSpam, spamBlockVotes, blockPrefixes, blockedPrefixes, homeCallingCode)

    /** The first-run question about being the default phone app has been answered, either way. */
    var defaultPhoneAsked: Boolean
        get() = prefs.getBoolean(KEY_DEFAULT_ASKED, false)
        set(value) = prefs.edit { putBoolean(KEY_DEFAULT_ASKED, value) }

    /** Whether the question about tel: links was put once, after the phone role came. */
    var telLinksAsked: Boolean
        get() = prefs.getBoolean(KEY_TEL_LINKS_ASKED, false)
        set(value) = prefs.edit { putBoolean(KEY_TEL_LINKS_ASKED, value) }

    /** Whether the question about contacts opened from other apps was put once (setup step or banner). */
    var contactLinksAsked: Boolean
        get() = prefs.getBoolean(KEY_CONTACT_LINKS_ASKED, false)
        set(value) = prefs.edit { putBoolean(KEY_CONTACT_LINKS_ASKED, value) }

    /** Whether contacts from other apps opened here once; their going elsewhere later is then shown on the home screen. */
    var contactLinksWanted: Boolean
        get() = prefs.getBoolean(KEY_CONTACT_LINKS_WANTED, false)
        set(value) = prefs.edit { putBoolean(KEY_CONTACT_LINKS_WANTED, value) }

    /** Whether the question about calls on the lock screen was put once, after the phone role came. */
    var lockCallsAsked: Boolean
        get() = prefs.getBoolean(KEY_LOCK_CALLS_ASKED, false)
        set(value) = prefs.edit { putBoolean(KEY_LOCK_CALLS_ASKED, value) }

    /** Whether the welcome screen went through all its steps; after that, missing pieces are banners. */
    var setupDone: Boolean
        get() = prefs.getBoolean(KEY_SETUP_DONE, false)
        set(value) = prefs.edit { putBoolean(KEY_SETUP_DONE, value) }

    /**
     * Noted on the first start of a version with the stepped setup: one already set up before it
     * (the permissions are there) doesn't go through the welcome again.
     */
    fun noteSetupStart(alreadySetUp: Boolean) {
        if (!prefs.contains(KEY_SETUP_DONE)) setupDone = alreadySetUp
    }

    /** Whether links to numbers opened here once; their going elsewhere later is then shown on the home screen. */
    var telLinksWanted: Boolean
        get() = prefs.getBoolean(KEY_TEL_LINKS_WANTED, false)
        set(value) = prefs.edit { putBoolean(KEY_TEL_LINKS_WANTED, value) }

    /** Whether the WhatsApp step of the welcome screen was skipped. */
    var whatsAppAccessAsked: Boolean
        get() = prefs.getBoolean(KEY_WHATSAPP_ACCESS_ASKED, false)
        set(value) = prefs.edit { putBoolean(KEY_WHATSAPP_ACCESS_ASKED, value) }

    /** A call arriving on a phone lying on its face rings silently, with the screen on. */
    var silentWhenFaceDown: Boolean
        get() = prefs.getBoolean(KEY_FACE_DOWN, false)
        set(value) = prefs.edit { putBoolean(KEY_FACE_DOWN, value) }

    /** Turning a ringing phone face down declines the call. */
    var rejectWhenFlipped: Boolean
        get() = prefs.getBoolean(KEY_FLIP_REJECT, false)
        set(value) = prefs.edit { putBoolean(KEY_FLIP_REJECT, value) }

    /** A call that comes in while the phone is in use rings without sound; the pill or pop-up shows it. */
    var silentInUse: Boolean
        get() = prefs.getBoolean(KEY_SILENT_IN_USE, false)
        set(value) = prefs.edit { putBoolean(KEY_SILENT_IN_USE, value) }

    /** A short beep when a call connects. */
    var toneOnConnect: Boolean
        get() = prefs.getBoolean(KEY_TONE_CONNECT, false)
        set(value) = prefs.edit { putBoolean(KEY_TONE_CONNECT, value) }

    /** Two short beeps when a call ends. */
    var toneOnEnd: Boolean
        get() = prefs.getBoolean(KEY_TONE_END, false)
        set(value) = prefs.edit { putBoolean(KEY_TONE_END, value) }

    /** Where an internet video call goes without asking which app; Ask asks. Compose state, for Settings. */
    var externalVideoApp by mutableStateOf(externalApp(KEY_EXTERNAL_VIDEO))
        private set

    /** The same for an internet voice call. */
    var externalVoiceApp by mutableStateOf(externalApp(KEY_EXTERNAL_VOICE))
        private set

    /** With an app set, the call still asks first, showing only that app. */
    var confirmExternal by mutableStateOf(prefs.getBoolean(KEY_CONFIRM_EXTERNAL, true))
        private set

    fun saveExternalApp(video: Boolean, choice: ExternalApp) {
        if (video) externalVideoApp = choice else externalVoiceApp = choice
        prefs.edit { putString(if (video) KEY_EXTERNAL_VIDEO else KEY_EXTERNAL_VOICE, choice.name) }
    }

    fun saveConfirmExternal(ask: Boolean) {
        confirmExternal = ask
        prefs.edit { putBoolean(KEY_CONFIRM_EXTERNAL, ask) }
    }

    private fun externalApp(key: String) = ExternalApp.entries.firstOrNull { it.name == prefs.getString(key, null) } ?: ExternalApp.Ask

    /** The tab the app opens on, when it is a fixed one. */
    internal var startTab: Tab
        get() = Tab.entries.firstOrNull { it.name == prefs.getString(KEY_START_TAB, null) } ?: Tab.Home
        set(value) = prefs.edit { putString(KEY_START_TAB, value.name) }

    /** The app opens on the tab it was left on instead of a fixed one. */
    var startOnLastTab: Boolean
        get() = prefs.getString(KEY_START_TAB, null) == START_LAST
        set(value) = prefs.edit { putString(KEY_START_TAB, if (value) START_LAST else startTab.name) }

    /** The tab last shown; Settings is a page over the tabs, so it is never this. */
    internal var lastTab: Tab
        get() = Tab.entries.firstOrNull { it.name == prefs.getString(KEY_LAST_TAB, null) } ?: Tab.Home
        set(value) = prefs.edit { putString(KEY_LAST_TAB, value.name) }

    /** The tab to open on now: the one chosen, or the one left. */
    internal fun openingTab(): Tab = if (startOnLastTab) lastTab else startTab

    /** Back after [freshAfterSeconds] or more in the background, the app starts over as if just opened. */
    var freshAfterBreak: Boolean
        get() = prefs.getBoolean(KEY_FRESH_AFTER, false)
        set(value) = prefs.edit { putBoolean(KEY_FRESH_AFTER, value) }

    var freshAfterSeconds: Int
        get() = prefs.getInt(KEY_FRESH_AFTER_SECONDS, 20)
        set(value) = prefs.edit { putInt(KEY_FRESH_AFTER_SECONDS, value) }

    /** Coming back to the app puts the list in view back at its top. */
    var topOnReturn: Boolean
        get() = prefs.getBoolean(KEY_TOP_ON_RETURN, true)
        set(value) = prefs.edit { putBoolean(KEY_TOP_ON_RETURN, value) }

    /**
     * What a number link from another app or a web page does: waits on the keypad ([LinkCallMode.Off],
     * as Samsung's and Google's phone apps do), or starts a phone, WhatsApp or Meet call at once.
     */
    var linkCallMode: LinkCallMode
        get() = LinkCallMode.entries.firstOrNull { it.name == prefs.getString(KEY_LINK_CALL_MODE, null) } ?: LinkCallMode.Off
        set(value) = prefs.edit { putString(KEY_LINK_CALL_MODE, value.name) }

    /** The missed-call notification comes without a sound, for every caller. */
    var missedSilent: Boolean
        get() = prefs.getBoolean(KEY_MISSED_SILENT, false)
        set(value) = prefs.edit { putBoolean(KEY_MISSED_SILENT, value) }

    /** A volume key pressed while a call rings turns it down, instead of only quieting it. */
    var declineOnKey: Boolean
        get() = prefs.getBoolean(KEY_DECLINE_ON_KEY, false)
        set(value) = prefs.edit { putBoolean(KEY_DECLINE_ON_KEY, value) }

    /** Groups of contacts the user said are different people, by their sorted contact ids. */
    var keptApart: Set<String>
        get() = prefs.getStringSet(KEY_KEPT_APART, null).orEmpty().toSet()
        set(value) = prefs.edit { putStringSet(KEY_KEPT_APART, value) }

    /** Light, dark or the phone's; Compose state, so the open screens follow at once. */
    var themeChoice by mutableStateOf(
        runCatching { ThemeChoice.valueOf(prefs.getString(KEY_THEME, null) ?: "") }.getOrDefault(ThemeChoice.System),
    )
        private set

    fun saveTheme(choice: ThemeChoice) {
        themeChoice = choice
        prefs.edit { putString(KEY_THEME, choice.name) }
    }

    /** Compose state, so flipping the switch in Settings restyles the open screens at once. */
    var animationsEnabled by mutableStateOf(prefs.getBoolean(KEY_ANIMATIONS, true))
        private set

    fun setAnimations(enabled: Boolean) {
        animationsEnabled = enabled
        prefs.edit { putBoolean(KEY_ANIMATIONS, enabled) }
    }

    /** The swipe-up menu on the home screen's people; Compose state, so the switch takes effect at once. */
    var quickMenuEnabled by mutableStateOf(prefs.getBoolean(KEY_QUICK_MENU, true))
        private set

    fun setQuickMenu(enabled: Boolean) {
        quickMenuEnabled = enabled
        prefs.edit { putBoolean(KEY_QUICK_MENU, enabled) }
    }

    /**
     * How far from the screen's side edges a swipe on a list row has to start, in dp; closer than
     * that it is left to Android's back gesture. Compose state, so the lists follow the slider.
     */
    var swipeEdgeDp by mutableIntStateOf(prefs.getInt(KEY_SWIPE_EDGE, DEFAULT_SWIPE_EDGE))
        private set

    fun setSwipeEdge(dp: Int) {
        swipeEdgeDp = dp
        prefs.edit { putInt(KEY_SWIPE_EDGE, dp) }
    }

    /** Compose state, so the rows take the chosen colour as soon as it changes. WhatsApp unless changed. */
    var swipeMessage by mutableStateOf(
        SwipeMessage.entries.firstOrNull { it.key == prefs.getString(KEY_SWIPE_MESSAGE, null) } ?: SwipeMessage.WhatsApp,
    )
        private set

    fun saveSwipeMessage(choice: SwipeMessage) {
        swipeMessage = choice
        prefs.edit { putString(KEY_SWIPE_MESSAGE, choice.key) }
    }

    /** The account the last new contact went to, as "type|name", so the next one goes there too. */
    var newContactAccount: String?
        get() = prefs.getString(KEY_NEW_CONTACT_ACCOUNT, null)
        set(value) = prefs.edit { putString(KEY_NEW_CONTACT_ACCOUNT, value) }

    /** The source the contacts list is narrowed to, as [com.bettercallsoul.calllog.ContactSource.key]; null for all. */
    /** The accounts the contact list is narrowed to; none means everyone. */
    var contactsSources: Set<String>
        get() = prefs.getStringSet(KEY_CONTACTS_SOURCES, null) ?: setOfNotNull(prefs.getString(KEY_CONTACTS_SOURCE, null))
        set(value) = prefs.edit { putStringSet(KEY_CONTACTS_SOURCES, value) }

    /** The ready-made texts for turning a call down with a message, editable in Settings. */
    var quickReplies by mutableStateOf(
        prefs.getString(KEY_QUICK_REPLIES, null)?.split(REPLY_SEPARATOR)?.filter(String::isNotBlank)
            ?: context.resources.getStringArray(R.array.quick_replies).toList(),
    )
        private set

    fun saveQuickReplies(replies: List<String>) {
        quickReplies = replies.map(String::trim).filter(String::isNotEmpty)
        prefs.edit { putString(KEY_QUICK_REPLIES, quickReplies.joinToString(REPLY_SEPARATOR)) }
    }

    /** On by default in debug and preview builds, which are the ones handed out for testing. */
    var debugLogEnabled: Boolean
        get() = prefs.getBoolean(KEY_DEBUG_LOG, BuildConfig.LOG_BY_DEFAULT)
        set(value) = prefs.edit { putBoolean(KEY_DEBUG_LOG, value) }

    /** Where the phone hides its profile (Samsung): the lookup key of the contact that is My card. */
    var myCardKey: String?
        get() = prefs.getString(KEY_MY_CARD, null)
        set(value) {
            prefs.edit { putString(KEY_MY_CARD, value) }
            contacts.refresh()
        }

    var ownNumberSeeded: Boolean
        get() = prefs.getBoolean(KEY_OWN_NUMBER, false)
        set(value) = prefs.edit { putBoolean(KEY_OWN_NUMBER, value) }

    /** Random per install, so one phone counts as one vote without identifying its owner. */
    val deviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, null) ?: UUID.randomUUID().toString().also {
            prefs.edit { putString(KEY_DEVICE_ID, it) }
        }

    private companion object {
        const val KEY_LOOKUP = "spam_lookup"
        const val KEY_DEFAULT_ASKED = "default_phone_asked"
        const val KEY_TEL_LINKS_ASKED = "tel_links_asked"
        const val KEY_CONTACT_LINKS_ASKED = "contact_links_asked"
        const val KEY_CONTACT_LINKS_WANTED = "contact_links_wanted"
        const val KEY_LOCK_CALLS_ASKED = "lock_calls_asked"
        const val KEY_WHATSAPP_ACCESS_ASKED = "whatsapp_access_asked"
        const val KEY_SETUP_DONE = "setup_done"
        const val KEY_BLOCK_ABROAD = "block_abroad"
        const val KEY_NAME_FAMILY_FIRST = "name_family_first"
        const val KEY_ALLOWED_CODES = "allowed_codes"
        const val KEY_BLOCK_SPAM = "block_spam"
        const val KEY_SPAM_VOTES = "spam_block_votes"
        const val KEY_BLOCK_PREFIXES = "block_prefixes"
        const val KEY_BLOCK_REPORTED = "block_reported"
        const val KEY_BLOCKED_PREFIXES = "blocked_prefixes"
        const val KEY_TEL_LINKS_WANTED = "tel_links_wanted"
        const val KEY_FACE_DOWN = "silent_face_down"
        const val KEY_FLIP_REJECT = "reject_flipped"
        const val KEY_SILENT_IN_USE = "silent_in_use"
        const val KEY_TONE_CONNECT = "tone_on_connect"
        const val KEY_THEME = "theme"
        const val KEY_TONE_END = "tone_on_end"
        const val KEY_DECLINE_ON_KEY = "decline_on_key"
        const val KEY_MISSED_SILENT = "missed_silent"
        const val KEY_LINK_CALL_MODE = "link_call_mode"
        const val KEY_START_TAB = "start_tab"
        const val START_LAST = "Last"
        const val KEY_LAST_TAB = "last_tab"
        const val KEY_FRESH_AFTER = "fresh_after_break"
        const val KEY_FRESH_AFTER_SECONDS = "fresh_after_seconds"
        const val KEY_TOP_ON_RETURN = "top_on_return"
        const val KEY_EXTERNAL_VIDEO = "external_video_app"
        const val KEY_EXTERNAL_VOICE = "external_voice_app"
        const val KEY_CONFIRM_EXTERNAL = "confirm_external"
        const val CALL_PAGE = 300
        const val CALL_PAGE_SLACK = 5
        const val KEY_KEPT_APART = "duplicates_kept_apart"
        const val KEY_ANIMATIONS = "animations"
        const val KEY_QUICK_MENU = "quick_menu"
        const val KEY_DEBUG_LOG = "debug_log"
        const val KEY_OWN_NUMBER = "own_number_profile"
        const val KEY_MY_CARD = "my_card_key"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_SWIPE_EDGE = "swipe_edge_dp"
        const val KEY_NEW_CONTACT_ACCOUNT = "new_contact_account"
        const val KEY_CONTACTS_SOURCE = "contacts_source"
        const val KEY_CONTACTS_SOURCES = "contacts_sources"
        const val KEY_QUICK_REPLIES = "quick_replies"
        const val KEY_SWIPE_MESSAGE = "swipe_message"
        const val KEY_RECENT_SEARCHES = "recent_searches"
        const val KEY_SPEED_DIALS = "speed_dials"
        const val KEY_LAUNCHER_ICON = "launcher_icon"
        const val KEY_HISTORY_DAYS = "history_days"
        const val KEEP_LISTS_MILLIS = 5 * 60 * 1000L
        const val KEY_LABEL_SEARCHES = "label_searches"
        const val KEY_SEARCH_OPENED = "search_opened"
        const val MAX_SEARCH_OPENED = 20
        const val KEY_WHATSAPP_CALLS = "whatsapp_calls"
        const val KEY_WHATSAPP_PILL = "whatsapp_pill"
        const val KEY_RING_IN_PILL = "ring_in_pill"
        const val KEY_MISSED_SEEN_AT = "missed_seen_at"
        const val KEY_WHATSAPP_LATE_AT = "whatsapp_late_at"
        const val LATE_FOR_MILLIS = 3 * 24 * 60 * 60 * 1000L
        const val LATE_WRITE_MILLIS = 60 * 60 * 1000L
        const val REPLY_SEPARATOR = "\u001F"
    }
}

/** How many past searches the search page keeps and shows. */
const val MAX_RECENT_SEARCHES = 4

/** Keys of what was opened from a search: a contact by id, or a number. */
const val OPENED_CONTACT = "contact:"
const val OPENED_NUMBER = "number:"

class BcsApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        AppLook.matchFormats(this)
        container = AppContainer(this)
        LauncherIcons.moveOld(this)
        DebugLog.init(this) { container.debugLogEnabled }
        DebugLog.i("App", "start ${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TYPE})")
        CallManager.init(
            container.directory,
            silentWhenFaceDown = { container.silentWhenFaceDown },
            rejectWhenFlipped = { container.rejectWhenFlipped },
            ringInPill = { container.ringInPill },
            toneOnConnect = { container.toneOnConnect },
            toneOnEnd = { container.toneOnEnd },
            declineOnKey = { container.declineOnKey },
            silentInUse = { container.silentInUse },
            isMuted = { number -> container.muted.isMuted(number) },
            devices = container.devices,
        )
        WhatsAppTelecomCalls.init { call -> if (container.whatsAppCallsEnabled) container.whatsApp.save(call) }
        CallChannels.create(this, getString(R.string.channel_incoming), getString(R.string.channel_ongoing))
        MissedCallReceiver.createChannel(this)
        ReminderReceiver.createChannel(this)
        container.reminders.scheduleAll()
        WhatsAppCallListener.keepTrying(this)
    }

    // Android sets the phone's language as the default again on every change of language.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        AppLook.matchFormats(this)
    }
}

val Context.container: AppContainer get() = (applicationContext as BcsApp).container

/** What a number link does when it comes: [Off] puts it on the keypad. */
enum class LinkCallMode { Off, Phone, WhatsApp, Meet }
