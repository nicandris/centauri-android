package app.centauri.remote

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class CentauriApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Hub.init(this)
        // A new process knows nothing live yet: widgets left showing a print's progress and buttons say "open the app".
        updateWidgets(this, Hub.client.value, null, connected = false, controls = false)
    }
}

/**
 * Process-wide printer connection, shared by the UI and [PrintMonitorService] so a running print
 * keeps one WebSocket whether the app is open or not. Initialised once by [CentauriApp]; it owns
 * no Activity or View references, so it can't leak one.
 */
object Hub {
    private val lanTracker = LanTracker()
    /** The network the printer is on when the default route would miss it (see [pickLan]); null for the default. */
    val lan get() = lanTracker.network

    // Protocol-level ping every 30 s, same heartbeat as the HA client. No redirects: the printer's
    // thumbnail and video URLs must not lead the app to another host. Everything goes to the one
    // printer, so OkHttp's 5-per-host limit would queue thumbnails behind the camera; 8 keeps them
    // ahead of it without crowding the printer's small web server.
    val http: OkHttpClient = OkHttpClient.Builder().pingInterval(30, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false)
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = 8 })
        .socketFactory(LanSocketFactory { lan }).build()
    // Fire-and-forget work (widget paints, shortcuts, snackbars) runs here: a throw in one is logged, not a crash
    // that takes the monitor of a running print with it.
    val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e -> Log.w(TAG, "background job failed", e) },
    )

    private val _client = MutableStateFlow<PrinterLink?>(null)
    private val _notifications = MutableStateFlow(true)
    private val _presets = MutableStateFlow<List<Preset>>(emptyList())
    val client: StateFlow<PrinterLink?> = _client.asStateFlow()
    val notifications: StateFlow<Boolean> = _notifications.asStateFlow()
    val presets: StateFlow<List<Preset>> = _presets.asStateFlow()
    private val _labs = MutableStateFlow<Set<Lab>>(emptySet())
    /** Untested features the user switched on in Labs; none by default. */
    val labs: StateFlow<Set<Lab>> = _labs.asStateFlow()
    private val _order = MutableStateFlow(ListOrder())
    /** How Files and History are sorted. */
    val order: StateFlow<ListOrder> = _order.asStateFlow()
    private val _clockWarning = MutableStateFlow(true)
    /** Whether the status screen warns while the printer's clock is stuck at 1970. */
    val clockWarning: StateFlow<Boolean> = _clockWarning.asStateFlow()
    private val _timeChip = MutableStateFlow(true)
    /** The progress Live Update's time-left chip in the status bar (Android 16+). */
    val timeChip: StateFlow<Boolean> = _timeChip.asStateFlow()
    private val _remindBefore = MutableStateFlow(DEFAULT_REMIND)
    /** Minutes before the end of a print for the time-left alert (one of [REMIND_CHOICES]), when that's on. */
    val remindBefore: StateFlow<Int> = _remindBefore.asStateFlow()
    private val _notices = MutableStateFlow(Notice.defaults)
    /** The kinds of notification the user has on, under the [notifications] master switch. */
    val notices: StateFlow<Set<Notice>> = _notices.asStateFlow()

    private val _dynamicColor = MutableStateFlow(false)
    /** Material You colours from the wallpaper instead of the GitHub palette; off by default. */
    val dynamicColor: StateFlow<Boolean> = _dynamicColor.asStateFlow()

    private val _spoolTab = MutableStateFlow(false)
    /** A bottom-bar tab for writing spool tags, while that lab is on; off by default. */
    val spoolTab: StateFlow<Boolean> = _spoolTab.asStateFlow()

    private val _spoolServer = MutableStateFlow(SpoolServerSettings())
    /** The spool manager lab's server and choices; nothing is sent while its address is blank or the lab is off. */
    val spoolServer: StateFlow<SpoolServerSettings> = _spoolServer.asStateFlow()

    private val _moonraker = MutableStateFlow(false)
    /** Experimental: printers running OpenCentauri COSMOS (Klipper + Moonraker); off by default. */
    val moonraker: StateFlow<Boolean> = _moonraker.asStateFlow()

    private val _updateCheck = MutableStateFlow(true)
    /** Ask GitHub for a newer version when the app starts; on by default. */
    val updateCheck: StateFlow<Boolean> = _updateCheck.asStateFlow()
    private val _update = MutableStateFlow<UpdateCheck.Available?>(null)
    /** A newer release the start-up check found and the user hasn't dismissed; null otherwise. */
    val update: StateFlow<UpdateCheck.Available?> = _update.asStateFlow()
    /** The start-up check has run (or is running): once per process, not on every rotation. */
    internal var updateChecked = false

    private val _searching = MutableStateFlow(false)
    /** [relocate] is looking for the printer. */
    val searching: StateFlow<Boolean> = _searching.asStateFlow()
    /** The camera frame the monitor took when a job finished, with that job's task id; cleared once the next one runs. */
    val finishFrame = MutableStateFlow<Pair<String, Bitmap>?>(null)
    /** The newest frame while the app's camera view streams, null otherwise; alerts take it rather than open a second stream. */
    var liveFrame: Bitmap? = null

    private lateinit var app: Application
    private lateinit var prefs: SharedPreferences
    private var nameSaver: Job? = null
    /** Waits to save an address [relocate] found until the printer there has identified itself. */
    private var addressSaver: Job? = null

    private fun use(c: PrinterLink?) {
        _client.value = c
        nameSaver?.cancel()
        addressSaver?.cancel()
        // Saves the printer's own name, also after a rename on its touchscreen; the demo isn't saved.
        if (c != null && c !is DemoPrinter) nameSaver = scope.launch { c.name.collect(::rememberName) }
    }

    fun init(app: Application) {
        this.app = app
        prefs = app.getSharedPreferences("printer", Context.MODE_PRIVATE)
        createChannels(app)
        app.getSystemService(ConnectivityManager::class.java)?.let(lanTracker::register)
        _notifications.value = prefs.getBoolean(KEY_NOTIFY, true)
        _presets.value = presetsFromJson(prefs.getString(KEY_PRESETS, null))
        // Names no longer in Lab (a feature that graduated or was dropped) are ignored.
        _labs.value = prefs.getStringSet(KEY_LABS, emptySet())!!.mapNotNull { n -> Lab.entries.firstOrNull { it.name == n } }.toSet()
        _clockWarning.value = prefs.getBoolean(KEY_CLOCK_WARNING, true)
        _timeChip.value = prefs.getBoolean(KEY_TIME_CHIP, true)
        _remindBefore.value = prefs.getInt(KEY_REMIND, DEFAULT_REMIND)
        val on = prefs.getStringSet(KEY_NOTICES, null)
        // A kind added since the choice was saved starts at its default, not off. Saved before this list was kept:
        // every kind counts as known.
        val known = prefs.getStringSet(KEY_NOTICES_KNOWN, null)
        _notices.value = if (on == null) Notice.defaults
            else Notice.entries.filter { it.name in on || (known != null && it.onByDefault && it.name !in known) }.toSet()
        _dynamicColor.value = prefs.getBoolean(KEY_DYNAMIC_COLOR, false)
        _spoolTab.value = prefs.getBoolean(KEY_SPOOL_TAB, false)
        fun saved(key: String, default: String) = prefs.getString(key, default)!!
        _spoolServer.value = SpoolServerSettings().let { d ->
            SpoolServerSettings(
                SpoolProvider.entries.firstOrNull { it.name == prefs.getString(KEY_SPOOL_PROVIDER, null) } ?: d.provider,
                saved(KEY_SPOOLMAN, d.spoolmanUrl), saved(KEY_FILAMAN, d.filamanUrl), saved(KEY_FILAMAN_KEY, d.filamanKey),
                prefs.getBoolean(KEY_STICKER_FILAMENT, d.linkFilament), saved(KEY_SPOOL_STORAGE, d.storage),
            )
        }
        _updateCheck.value = prefs.getBoolean(KEY_UPDATE_CHECK, true)
        _moonraker.value = prefs.getBoolean(KEY_MOONRAKER, false)
        _order.value = ListOrder(
            SortBy.entries.firstOrNull { it.name == prefs.getString(KEY_SORT, null) } ?: SortBy.NEWEST,
            prefs.getBoolean(KEY_UNKNOWN_FIRST, true),
        )
        restore()
    }

    /** Connects to the saved printer, if there is one; a Moonraker one only while its switch is on (it stays saved meanwhile). */
    private fun restore() {
        val ip = prefs.getString(KEY_IP, null) ?: return
        val p = Printer(
            prefs.getString(KEY_NAME, "")!!, ip, prefs.getString(KEY_ID, "")!!, prefs.getString(KEY_CONN, "")!!,
            // Saved before there were backends: SDCP.
            Backend.entries.firstOrNull { it.name == prefs.getString(KEY_BACKEND, null) } ?: Backend.SDCP,
        )
        if (p.backend == Backend.MOONRAKER && !_moonraker.value) return
        _client.value?.shutdown()
        use(connect(p))
    }

    private fun connect(p: Printer): PrinterLink = when (p.backend) {
        Backend.SDCP -> SdcpClient(http, p, scope)
        Backend.MOONRAKER -> MoonrakerClient(http, p, scope)
    }

    fun pick(p: Printer) {
        save(p)
        _client.value?.shutdown()
        use(connect(p))
    }

    private fun save(p: Printer) = prefs.edit {
        putString(KEY_IP, p.ip); putString(KEY_NAME, p.name)
        putString(KEY_ID, p.mainboardId); putString(KEY_CONN, p.connId); putString(KEY_BACKEND, p.backend.name)
    }

    /**
     * The printer at a typed-in address: SDCP discovery as ever, then, only while the Moonraker switch is on,
     * its /server/info (COSMOS answers no discovery). Null when neither answers.
     */
    suspend fun findAt(
        ip: String, port: Int = MOONRAKER_PORT, windowMs: Long = DISCOVERY_WINDOW_MS, discoveryPort: Int = DISCOVERY_PORT,
    ): Printer? =
        discover(listOf(ip), untilFirst = true, windowMs, discoveryPort) { lanDatagramSocket(lan) }.firstOrNull()
            ?: if (_moonraker.value) probeMoonraker(http, ip, port) else null

    /**
     * Connects to [p], an address nobody chose: a discovery reply is one unauthenticated UDP packet, whose
     * id and even source address anyone on the network can make up. So it is used for this session only and
     * saved once the printer there has answered over SDCP under the same mainboard id ([SdcpClient.identified]).
     */
    private fun adopt(p: Printer) {
        _client.value?.shutdown()
        val next = SdcpClient(http, p, scope) // only SDCP printers are looked for ([relocate])
        use(next)
        addressSaver = scope.launch { next.identified.first { it }; save(p) }
    }

    /**
     * The saved printer stopped answering: look for its mainboard id on the network. At the same address it
     * just reconnects; at a new one (DHCP gave it another) nothing changes until [moveTo] is called with it.
     * Returns where it answered; null when it didn't, or for the demo or a Moonraker printer (no discovery to ask).
     */
    suspend fun relocate(find: suspend () -> List<Printer> = ::scan): Printer? {
        val c = _client.value as? SdcpClient
        if (c == null || _searching.value) return null
        _searching.value = true
        try {
            val p = relocated(c.printer, find()) ?: return null
            if (_client.value !== c) return null // switched printers meanwhile
            if (p.ip == c.printer.ip) c.reconnect()
            return p
        } finally {
            _searching.value = false
        }
    }

    /** Use the address [relocate] found, saved once the printer there proves to be this one (see [adopt]). */
    fun moveTo(p: Printer) {
        val c = _client.value as? SdcpClient
        if (c?.printer?.mainboardId == p.mainboardId && c.printer.ip != p.ip) adopt(p)
    }

    private suspend fun scan() = discover(broadcastTargets(app)) { lanDatagramSocket(lan) }

    /** Keep the saved printer's name in step after a rename (the demo isn't saved). */
    fun rememberName(name: String) {
        if (prefs.contains(KEY_IP)) prefs.edit { putString(KEY_NAME, name) }
    }

    /** Try the app with a simulated printer; nothing is saved, so a restart returns to the welcome screen. */
    fun startDemo() {
        _client.value?.shutdown()
        use(DemoPrinter(scope))
    }

    fun forget() {
        _client.value?.shutdown()
        // Its remembered start choices go with it.
        val id = prefs.getString(KEY_ID, null)
        prefs.edit {
            remove(KEY_IP); remove(KEY_NAME); remove(KEY_ID); remove(KEY_CONN); remove(KEY_BACKEND)
            if (id != null) remove(KEY_START + id)
        }
        use(null)
    }

    /** User-saved presets (built-ins live in [builtInPresets]); kept on this phone. */
    fun savePreset(p: Preset) {
        // Saving under an existing name replaces that preset.
        val list = _presets.value.filterNot { it.name.equals(p.name, ignoreCase = true) } + p
        prefs.edit { putString(KEY_PRESETS, presetsToJson(list)) }
        _presets.value = list
    }

    fun deletePreset(p: Preset) {
        val list = _presets.value - p
        prefs.edit { putString(KEY_PRESETS, presetsToJson(list)) }
        _presets.value = list
    }

    fun setNotifications(on: Boolean) {
        prefs.edit { putBoolean(KEY_NOTIFY, on) }
        _notifications.value = on
    }

    fun setClockWarning(on: Boolean) {
        prefs.edit { putBoolean(KEY_CLOCK_WARNING, on) }
        _clockWarning.value = on
    }

    fun setTimeChip(on: Boolean) {
        prefs.edit { putBoolean(KEY_TIME_CHIP, on) }
        _timeChip.value = on
    }

    fun setRemindBefore(minutes: Int) {
        prefs.edit { putInt(KEY_REMIND, minutes) }
        _remindBefore.value = minutes
    }

    fun setNotice(notice: Notice, on: Boolean) {
        val set = if (on) _notices.value + notice else _notices.value - notice
        prefs.edit {
            putStringSet(KEY_NOTICES, set.map { it.name }.toSet())
            putStringSet(KEY_NOTICES_KNOWN, Notice.entries.map { it.name }.toSet())
        }
        _notices.value = set
    }

    fun setDynamicColor(on: Boolean) {
        prefs.edit { putBoolean(KEY_DYNAMIC_COLOR, on) }
        _dynamicColor.value = on
    }

    fun setSpoolTab(on: Boolean) {
        prefs.edit { putBoolean(KEY_SPOOL_TAB, on) }
        _spoolTab.value = on
    }

    fun setSpoolServer(s: SpoolServerSettings) {
        prefs.edit {
            putString(KEY_SPOOL_PROVIDER, s.provider.name)
            putString(KEY_SPOOLMAN, s.spoolmanUrl)
            putString(KEY_FILAMAN, s.filamanUrl)
            putString(KEY_FILAMAN_KEY, s.filamanKey)
            putBoolean(KEY_STICKER_FILAMENT, s.linkFilament)
            putString(KEY_SPOOL_STORAGE, s.storage)
        }
        _spoolServer.value = s
    }

    /** Whether switching to [on] is confirmed first: on always (experimental), off when it disconnects the printer in use. */
    fun moonrakerSwitchAsks(on: Boolean) = on || _client.value?.printer?.backend == Backend.MOONRAKER

    /**
     * Switching it off lets go of a connected Moonraker printer: back to the welcome screen, as if none was saved.
     * Switching it on from the demo (the way back to this switch) returns to the saved one.
     */
    fun setMoonraker(on: Boolean) {
        prefs.edit { putBoolean(KEY_MOONRAKER, on) }
        _moonraker.value = on
        val c = _client.value
        if (!on && c?.printer?.backend == Backend.MOONRAKER) {
            c.shutdown()
            use(null)
        } else if (on && (c == null || c is DemoPrinter)) restore()
    }

    fun setUpdateCheck(on: Boolean) {
        prefs.edit { putBoolean(KEY_UPDATE_CHECK, on) }
        _updateCheck.value = on
        if (!on) _update.value = null
    }

    /** Once it has an answer per process, and only while [updateCheck] is on: puts a newer release in [update], unless that one was dismissed. */
    suspend fun checkForUpdateAtStart(current: String, url: String) {
        if (updateChecked || !_updateCheck.value) return
        updateChecked = true // from here, so a rotation mid-check doesn't start a second one
        var found: UpdateCheck = UpdateCheck.Failed
        try {
            found = checkForUpdate(http, current, url)
        } finally {
            // Not done until it got an answer (no internet yet, a rate limit, a cancelled check): the next start asks again.
            if (found == UpdateCheck.Failed) updateChecked = false
        }
        _update.value = (found as? UpdateCheck.Available)
            ?.takeIf { it.version != prefs.getString(KEY_UPDATE_DISMISSED, null) }
    }

    /** Hides the banner until a newer release than this one comes out. */
    fun dismissUpdate() {
        _update.value?.let { prefs.edit { putString(KEY_UPDATE_DISMISSED, it.version) } }
        _update.value = null
    }

    fun setOrder(order: ListOrder) {
        prefs.edit { putString(KEY_SORT, order.by.name); putBoolean(KEY_UNKNOWN_FIRST, order.unknownFirst) }
        _order.value = order
    }

    /** The start form's last choices on the printer with [mainboardId]; null before its first start from here. */
    fun startChoices(mainboardId: String) = StartChoices.decode(prefs.getString(KEY_START + mainboardId, null))

    fun rememberStart(mainboardId: String, choices: StartChoices) {
        prefs.edit { putString(KEY_START + mainboardId, choices.encode()) }
    }

    fun setLab(lab: Lab, on: Boolean) {
        val set = if (on) _labs.value + lab else _labs.value - lab
        prefs.edit { putStringSet(KEY_LABS, set.map { it.name }.toSet()) }
        _labs.value = set
    }

    private const val KEY_LABS = "labs"
    private const val KEY_DYNAMIC_COLOR = "dynamicColor"
    private const val KEY_SPOOL_TAB = "spoolTab"
    private const val KEY_SPOOLMAN = "spoolman"
    private const val KEY_SPOOL_PROVIDER = "spoolProvider"
    private const val KEY_FILAMAN = "filaman"
    private const val KEY_FILAMAN_KEY = "filamanKey"
    private const val KEY_STICKER_FILAMENT = "stickerFilament"
    private const val KEY_SPOOL_STORAGE = "spoolStorage"
    private const val KEY_START = "start:"
    private const val KEY_SORT = "sort"
    private const val KEY_CLOCK_WARNING = "clockWarning"
    private const val KEY_TIME_CHIP = "timeChip"
    private const val KEY_REMIND = "remindBefore"
    private const val KEY_NOTICES = "notices"
    private const val KEY_NOTICES_KNOWN = "noticesKnown"
    private const val DEFAULT_REMIND = 10
    private const val KEY_UNKNOWN_FIRST = "unknownFirst"
    private const val KEY_IP = "ip"
    /** Logcat tag. */
    internal const val TAG = "Centauri"
    private const val KEY_NAME = "name"
    private const val KEY_ID = "id"
    private const val KEY_CONN = "conn"
    private const val KEY_BACKEND = "backend"
    private const val KEY_MOONRAKER = "moonraker"
    private const val KEY_NOTIFY = "notify"
    private const val KEY_PRESETS = "presets"
    private const val KEY_UPDATE_CHECK = "updateCheck"
    private const val KEY_UPDATE_DISMISSED = "updateDismissed"
}
