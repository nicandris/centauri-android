package app.centauri.remote

import android.content.res.Resources
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.annotation.StringRes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.ContinuationInterceptor
import kotlin.math.roundToInt

// Moonraker (JSON-RPC 2.0 over WebSocket, files over HTTP) for a Centauri Carbon running OpenCentauri
// COSMOS: Klipper with COSMOS's object names (led case, fan_generic aux_fan/case_fan, temperature_sensor
// chamber) and the AFC add-on's Canvas lanes. Methods follow Arksine/moonraker's API docs.
// The functions outside [MoonrakerClient] are pure (no I/O) so they can be unit-tested on the JVM.
const val MOONRAKER_PORT = 80
private const val PROBE_DEADLINE_MS = 5_000L
/** Causes kept from the console, and how far back its history is read (Moonraker keeps 1000 lines). */
private const val HEARD_MAX = 20
private const val STORE_LINES = 300

/** The AFC name of a tray's lane, as COSMOS's canvas.cfg has it. */
private val Tray.lane get() = "CANVAS_${trayId + 1}"

/** The Canvas's four lanes, as COSMOS's canvas.cfg names them. */
private val LANES = (1..4).map { "AFC_canvas_lane CANVAS_$it" }

/** Everything [parseMoonrakerStatus] and [parseLanes] read; Moonraker ignores the ones a printer doesn't have. */
private val OBJECTS = listOf(
    "print_stats", "virtual_sdcard", "display_status", "gcode_move", "extruder", "heater_bed", "temperature_sensor chamber",
    "fan", "fan_generic aux_fan", "fan_generic case_fan", "led case", "webhooks", "exclude_object",
) + LANES

private fun JSONObject.obj(key: String) = optJSONObject(key) ?: JSONObject()

/** A text field; "" when it is missing or null (Android's optString would say "null"). */
private fun JSONObject.str(key: String) = if (isNull(key)) "" else optString(key)

/** Folds a notify_status_update [delta] into the held snapshot: only the fields that changed are sent. */
fun mergeStatus(into: JSONObject, delta: JSONObject) {
    for (key in delta.keys()) {
        val change = delta.opt(key)
        val held = into.optJSONObject(key)
        if (change is JSONObject && held != null) mergeStatus(held, change) else into.put(key, change)
    }
}

/**
 * A subscription snapshot as the app's [Status], with Klipper's print states as SDCP's codes so alerts and
 * screens treat both alike. [job] is the printing file's metadata: Klipper itself knows no estimate.
 */
fun parseMoonrakerStatus(s: JSONObject, job: FileInfo? = null): Status {
    val stats = s.obj("print_stats")
    // Only set when the G-code calls SET_PRINT_STATS_INFO.
    val layers = stats.obj("info")
    val state = when (stats.str("state")) {
        "printing" -> PrintState.PRINTING
        "paused" -> PrintState.PAUSED
        "complete" -> PrintState.COMPLETE
        "cancelled" -> PrintState.STOPPED
        "error" -> PrintState.ERROR
        else -> PrintState.IDLE // standby
    }
    fun pct(obj: String, key: String, missing: Double = 0.0) = (s.obj(obj).optDouble(key, missing) * 100).roundToInt()
    return Status(
        machine = if (state == PrintState.PRINTING || state == PrintState.PAUSED) 1 else 0, // MACHINE_STATUS: printing, idle
        nozzle = s.obj("extruder").optDouble("temperature", 0.0), nozzleTarget = s.obj("extruder").optDouble("target", 0.0),
        bed = s.obj("heater_bed").optDouble("temperature", 0.0), bedTarget = s.obj("heater_bed").optDouble("target", 0.0),
        chamber = s.obj("temperature_sensor chamber").optDouble("temperature", 0.0),
        modelFan = pct("fan", "speed"), auxFan = pct("fan_generic aux_fan", "speed"), boxFan = pct("fan_generic case_fan", "speed"),
        // [led case] has a white channel only: color_data is [[r, g, b, w]].
        light = (s.obj("led case").optJSONArray("color_data")?.optJSONArray(0)?.optDouble(3, 0.0) ?: 0.0) > 0,
        rgb = emptyList(), canvas = parseLanes(s) != null, plate = 0,
        print = PrintInfo(
            status = state, layer = layers.optInt("current_layer"),
            totalLayers = layers.optInt("total_layer").takeIf { it > 0 } ?: job?.layers ?: 0,
            elapsedS = stats.optDouble("print_duration", 0.0).toInt(), totalS = job?.estS ?: 0,
            // display_status follows M73, and the file position without it; a printer without one answers {}.
            progress = ((s.obj("display_status").takeIf { it.has("progress") } ?: s.obj("virtual_sdcard")).optDouble("progress", 0.0) * 100).toInt(),
            // Klipper has no job id; the file name stands in for one.
            file = stats.str("filename"), taskId = stats.str("filename"), speedPct = pct("gcode_move", "speed_factor", 1.0),
        ),
    )
}

/** The Canvas's lanes (AFC add-on) as trays A1–A4, by lane name; null when the printer has none. Untested on a real Canvas. */
fun parseLanes(s: JSONObject): Canvas? {
    val lanes = LANES.mapIndexedNotNull { i, name -> s.optJSONObject(name)?.takeIf { it.length() > 0 }?.let { i to it } }
    if (lanes.isEmpty()) return null
    val trays = lanes.map { (i, lane) ->
        Tray(
            canvasId = 0, trayId = i, loaded = lane.optBoolean("prep") || lane.optBoolean("load"),
            type = lane.str("material"), name = "", brand = "", color = hexColor(lane.str("color")),
            tools = laneTools(lane), grams = lane.optDouble("weight", 0.0).takeIf { it > 0 },
        )
    }
    return Canvas(trays, 0, lanes.firstOrNull { it.second.optBoolean("tool_loaded") }?.first ?: -1)
}

/** The tools a lane feeds, from its "map": a list (["T0"]), or one name in older AFC versions; "NONE" and "" are none. */
private fun laneTools(lane: JSONObject): List<Int> {
    val names = lane.optJSONArray("map")?.let { a -> List(a.length()) { a.optString(it) } } ?: listOf(lane.str("map"))
    return names.mapNotNull { it.removePrefix("T").toIntOrNull() }
}

/** Something COSMOS says on its console as it pauses a print. [detail] is a tray label or, without a [label], the message itself. */
data class PauseReason(@param:StringRes val label: Int?, val detail: String = "") {
    fun text(res: Resources): String = if (label == null) detail else res.getString(label, detail)
}

private val RUNOUT_LANE = Regex("""for lane CANVAS_(\d)""")
/** M109's reports while the nozzle heats ("B:60.0 /60.0 T0:201.3 /220.0"): COSMOS lets it cool in a pause, so a resume always has them. */
private val HEATING = Regex("""^(ok )?(B|T\d?):-?\d""")
private const val MAX_MESSAGE = 120

/**
 * What a console [line] says about a pause, from COSMOS's machine.cfg and canvas.cfg macros and the AFC add-on's
 * messages; null when it is about something else. An error none of them knows is quoted.
 */
fun pauseCause(line: String): PauseReason? = when {
    "Filament tangle detected" in line -> PauseReason(R.string.reason_tangle)
    "Front cover has fallen off" in line -> PauseReason(R.string.reason_cover)
    "Runout triggered" in line || "Minimum weight threshold reached" in line ->
        RUNOUT_LANE.find(line)?.let { PauseReason(R.string.reason_tray_empty, "A${it.groupValues[1]}") } ?: PauseReason(R.string.reason_runout)
    "Possible filament break or jam" in line -> PauseReason(R.string.reason_jam)
    "Refill filament" in line || "Paused for runout" in line -> PauseReason(R.string.reason_runout)
    line.startsWith("!!") -> line.removePrefix("!!").trim().lineSequence().first().take(MAX_MESSAGE).takeIf { it.isNotEmpty() }?.let { PauseReason(null, it) }
    else -> null
}

/** A [reason] heard on the console [at] this many ms. */
data class HeardCause(val at: Long, val reason: PauseReason)

/** How long before a pause its cause can be said: Klipper finishes the moves it has queued first. */
private const val CAUSE_WINDOW_MS = 15_000L

/**
 * Why the print paused at [pausedAt]: the last cause heard just before it, a known one over a quoted error. Without
 * one, the first known cause since: a runout that unloads first is only named afterwards. Null for a pause by hand.
 */
fun pauseReason(heard: List<HeardCause>, pausedAt: Long): PauseReason? {
    val before = heard.filter { it.at in pausedAt - CAUSE_WINDOW_MS..pausedAt }
    return (before.lastOrNull { it.reason.label != null } ?: before.lastOrNull() ?: heard.firstOrNull { it.at > pausedAt && it.reason.label != null })?.reason
}

/**
 * Why an already paused print paused, from server.gcode_store's result. When it did isn't known then, so only
 * known causes count, and none from before the nozzle last heated: that pause was resumed.
 */
fun storedPauseReason(result: JSONObject): PauseReason? {
    val lines = result.optJSONArray("gcode_store").objects().filter { it.str("type") == "response" }.map { it.str("message") }
    return lines.asReversed().takeWhile { !HEATING.containsMatchIn(it) }.firstNotNullOfOrNull { l -> pauseCause(l)?.takeIf { it.label != null } }
}

/** One of a job's objects, as the slicer labelled it. [outline] is its footprint on the plate in mm; empty when the file has none. */
data class PrintObject(val name: String, val skipped: Boolean, val printing: Boolean, val outline: List<Pair<Float, Float>>)

/** Klipper's exclude_object: the objects the file declared, in its order (by name). */
fun parseObjects(s: JSONObject): List<PrintObject> {
    val o = s.obj("exclude_object")
    val skipped = o.optJSONArray("excluded_objects")?.let { a -> List(a.length()) { a.optString(it) } }.orEmpty()
    return o.optJSONArray("objects").objects().map { obj ->
        val name = obj.str("name")
        val points = obj.optJSONArray("polygon")
        val outline = (0 until (points?.length() ?: 0)).mapNotNull { i ->
            points!!.optJSONArray(i)?.let { it.optDouble(0, 0.0).toFloat() to it.optDouble(1, 0.0).toFloat() }
        }
        PrintObject(name, name in skipped, name == o.str("current_object"), outline)
    }
}

/** How a history job ended, from its status: completed, cancelled, or one of the failures (error, klippy_shutdown…). */
fun outcomeFor(status: String) = when (status) {
    "completed" -> Outcome.DONE
    "cancelled" -> Outcome.STOPPED
    else -> Outcome.FAILED
}

/** The largest thumbnail in a file's [metadata], as a path under gcodes (it sits beside the file); "" when there is none. */
private fun thumbnailPath(file: String, metadata: JSONObject): String {
    val best = metadata.optJSONArray("thumbnails").objects().maxByOrNull { it.optInt("width") }?.str("relative_path").orEmpty()
    if (best.isEmpty()) return ""
    return file.substringBeforeLast('/', "").let { dir -> if (dir.isEmpty()) best else "$dir/$best" }
}

/** server.history.list's result, newest first as asked for. A job still printing isn't history yet. */
fun parseJobs(result: JSONObject): List<HistoryEntry> =
    result.optJSONArray("jobs").objects().filter { it.str("status") != "in_progress" }.map {
        val metadata = it.obj("metadata")
        val outcome = outcomeFor(it.str("status"))
        val total = metadata.optInt("layer_count")
        HistoryEntry(
            it.str("job_id"), it.str("filename"), thumbnailPath(it.str("filename"), metadata),
            it.optDouble("start_time", 0.0).toLong(), it.optDouble("end_time", 0.0).toLong(), outcome,
            // Moonraker doesn't record the layer a job stopped at.
            layers = if (outcome == Outcome.DONE) total else 0, totalLayers = total,
        )
    }

/** server.files.list's result (files of every folder, paths relative to gcodes). */
fun parseMoonrakerFiles(result: JSONArray?): List<PrinterFile> =
    result.objects().map { PrinterFile(it.str("path"), it.optLong("size"), it.optDouble("modified", 0.0).toLong()) }

/** server.files.metadata's result for [path]; the thumbnail is a path under gcodes. Zeros for what the slicer left out. */
fun parseMetadata(path: String, result: JSONObject): FileInfo {
    // Some slicers' files get the weight per filament only.
    val weights = result.optJSONArray("filament_weights")
    val grams = result.optDouble("filament_weight_total", (0 until (weights?.length() ?: 0)).sumOf { weights!!.optDouble(it, 0.0) })
    return FileInfo(
        thumbnailPath(path, result), result.optDouble("estimated_time", 0.0).toInt(), grams, result.optInt("layer_count"),
        filaments = parseFilaments(result),
    )
}

/** A metadata list: a JSON array, or one written into a string (["PLA","PETG"]), or a single value. */
private fun JSONObject.strings(key: String): List<String> {
    val a = optJSONArray(key) ?: str(key).let { s -> runCatching { JSONArray(s) }.getOrElse { if (s.isEmpty()) JSONArray() else JSONArray().put(s) } }
    return List(a.length()) { a.optString(it).trim() }
}

/**
 * The filaments a file uses, from its metadata: the tools with a weight, else those the slicer lists as used, else
 * its only one. Empty when it names several and doesn't say which are used.
 */
fun parseFilaments(metadata: JSONObject): List<FileFilament> {
    val types = metadata.strings("filament_type")
    val colors = metadata.strings("filament_colors")
    val grams = metadata.strings("filament_weights").map { it.toDoubleOrNull() ?: 0.0 }
    val used = grams.indices.filter { grams[it] > 0 }
        .ifEmpty { metadata.strings("referenced_tools").mapNotNull { it.toIntOrNull() } }
        .ifEmpty { if (types.size == 1) listOf(0) else emptyList() }
    return used.map { FileFilament(it, types.getOrElse(it) { "" }, hexColor(colors.getOrElse(it) { "" }), grams.getOrElse(it) { 0.0 }) }
}

/**
 * A webcam's stream_url as a full URL: COSMOS gives ":8080/stream", others a path or a whole URL.
 * Null unless it is on the printer itself: like SDCP's URLs, it must not lead the app to another host.
 */
fun webcamUrl(ip: String, port: Int, stream: String): String? = when {
    stream.startsWith("http") -> stream
    stream.startsWith(":") -> "http://$ip$stream"
    else -> "http://$ip:$port/${stream.removePrefix("/")}"
}.takeIf { it.toHttpUrlOrNull()?.host == ip }

/**
 * The printer answering at [ip], from its /server/info reply; null when that isn't Moonraker's.
 * Moonraker has no mainboard id, so the address stands in for one.
 */
fun moonrakerPrinter(ip: String, body: String): Printer? {
    val result = runCatching { JSONObject(body) }.getOrNull()?.optJSONObject("result") ?: return null
    if (!result.has("klippy_state")) return null
    return Printer("", ip, "moonraker:$ip", "", Backend.MOONRAKER)
}

/** Asks [ip] whether it runs Moonraker (COSMOS needs no API key on the LAN); null when it doesn't answer as one. */
suspend fun probeMoonraker(http: OkHttpClient, ip: String, port: Int = MOONRAKER_PORT): Printer? = orNull {
    moonrakerPrinter(ip, String(http.fetchBytes("http://$ip:$port/server/info", maxBytes = 64 * 1024, deadlineMs = PROBE_DEADLINE_MS)))
}

/** printer.info and machine.system_info under the keys [printerDetails] reads. */
fun moonrakerAttributes(ip: String, klippy: JSONObject, system: JSONObject): JSONObject {
    val networks = system.obj("system_info").obj("network")
    val mac = networks.keys().asSequence().map { networks.obj(it).str("mac_address") }.firstOrNull { it.isNotEmpty() }
    return JSONObject()
        .put("FirmwareVersion", klippy.str("software_version").let { if (it.isEmpty()) "" else "Klipper $it" })
        .put("MainboardIP", ip).put("MainboardMAC", mac.orEmpty())
}

/**
 * One printer's Moonraker connection, shaped like [SdcpClient]: all state is confined to [scope]'s
 * dispatcher, socket callbacks hop onto it and suspend APIs switch to it.
 */
class MoonrakerClient(
    private val http: OkHttpClient,
    override val printer: Printer,
    private val scope: CoroutineScope,
    private val port: Int = MOONRAKER_PORT,
    private val requestTimeoutMs: Long = 10_000L,
    private val minRetryMs: Long = MIN_RETRY_MS,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
) : PrinterLink {
    private val confined = scope.coroutineContext[ContinuationInterceptor] ?: Dispatchers.Main.immediate

    override val features = setOf<Feature>() // none of the stock firmware's extras

    private val _connected = MutableStateFlow(false)
    private val _status = MutableStateFlow<Status?>(null)
    private val _videoUrl = MutableStateFlow<String?>(null)
    private val _videoProblem = MutableStateFlow<Int?>(null)
    private val _thumbnail = MutableStateFlow<Bitmap?>(null)
    private val _name = MutableStateFlow(printer.name)
    private val _canvas = MutableStateFlow<Canvas?>(null)
    private val _attributes = MutableStateFlow<JSONObject?>(null)
    /**
     * The socket is open and Klipper is ready (Moonraker also answers while Klipper is down), or Klipper went
     * down under a print: that shows as a failed job on a printer still in reach, as on stock firmware.
     */
    override val connected: StateFlow<Boolean> = _connected.asStateFlow()
    override val status: StateFlow<Status?> = _status.asStateFlow()
    override val videoUrl: StateFlow<String?> = _videoUrl.asStateFlow()
    override val videoProblem: StateFlow<Int?> = _videoProblem.asStateFlow()
    override val thumbnail: StateFlow<Bitmap?> = _thumbnail.asStateFlow()
    override val name: StateFlow<String> = _name.asStateFlow()
    override val canvas: StateFlow<Canvas?> = _canvas.asStateFlow()
    private val _pauseReason = MutableStateFlow<PauseReason?>(null)
    override val pauseReason: StateFlow<PauseReason?> = _pauseReason.asStateFlow()
    private val _objects = MutableStateFlow<List<PrintObject>>(emptyList())
    override val objects: StateFlow<List<PrintObject>> = _objects.asStateFlow()
    override val attributes: StateFlow<JSONObject?> = _attributes.asStateFlow()

    private var ws: WebSocket? = null
    /** [ws] finished its handshake. */
    private var open = false
    /** Klipper is ready: only then can it run a command. */
    private var ready = false
    private var running = false
    private var users = 0
    private var retryDelayMs = minRetryMs
    private var nextId = 1
    /** The id of the last printer.objects.subscribe: its reply is the new [snapshot]. */
    private var subscribeId = 0
    private val pending = HashMap<Int, CompletableDeferred<JSONObject>>()

    /** The subscribed objects as last reported: the first reply in full, then merged deltas. */
    private var snapshot = JSONObject()
    /** The file [jobInfo] and the thumbnail belong to. */
    private var jobFile = ""
    private var jobInfo: FileInfo? = null
    private var jobLoader: Job? = null
    private var lastHistory: List<HistoryEntry>? = null

    /** The last few causes for a pause heard on the console, on this connection. */
    private val heard = ArrayDeque<HeardCause>()
    /** Whether the print was paused when last seen; null before the first look on a connection. */
    private var wasPaused: Boolean? = null
    /** When it paused, if that was seen to happen. */
    private var pausedAt: Long? = null

    /** The first webcam's stream, once Moonraker listed it; it streams whether or not anyone watches. */
    private var camera: String? = null
    private var videoUsers = 0

    /** Ref-counted: the UI and the print-monitor service each hold the connection while they need it. */
    override fun start() {
        if (users++ > 0) return
        running = true
        open()
    }

    override fun stop() {
        if (users == 0 || --users > 0) return
        shutdown()
    }

    /** Drop the connection now, whoever holds it (also used when switching printers). */
    override fun shutdown() {
        users = 0
        running = false
        open = false
        ready = false
        jobLoader?.cancel()
        failPending(R.string.err_lost)
        ws?.close(1000, null)
        ws = null
        _connected.value = false
        // A later start() is a fresh session: nothing shown (or alerted on) as it was when we let go.
        _status.value = null
        _canvas.value = null
        _attributes.value = null
        _thumbnail.value = null
        _videoUrl.value = null
        _videoProblem.value = null
        camera = null
        videoUsers = 0
        snapshot = JSONObject()
        jobFile = ""
        jobInfo = null
        lastHistory = null
        forgetPause()
        _objects.value = emptyList()
        retryDelayMs = minRetryMs
    }

    /** What was heard and seen on a connection says nothing about the next: a pause may have come and gone in between. */
    private fun forgetPause() {
        heard.clear()
        wasPaused = null
        pausedAt = null
        _pauseReason.value = null
    }

    private fun open() {
        val req = try {
            Request.Builder().url("ws://${printer.ip}:$port/websocket").build()
        } catch (_: IllegalArgumentException) {
            return // unusable address; stay disconnected rather than crash
        }
        // OkHttp calls these on its own threads; each hops to the client's scope and ignores
        // sockets that have since been replaced.
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                scope.launch { if (webSocket === ws) opened() }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                // Parsed here, off the main thread; replies can be large (history).
                val j = runCatching { JSONObject(text) }.getOrNull() ?: return
                scope.launch { if (webSocket === ws) handle(j) }
            }
            // Moonraker closing first: answer the handshake, or onClosed never comes.
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scope.launch { lost(webSocket) }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                scope.launch { lost(webSocket) }
            }
        })
    }

    private fun opened() {
        open = true
        retryDelayMs = minRetryMs
        forgetPause()
        // A job whose estimate and picture never arrived (a lost reply) is looked up again.
        if (jobInfo == null) jobFile = ""
        subscribe()
        ask {
            val cams = call("server.webcams.list").obj("result").optJSONArray("webcams").objects()
            camera = cams.firstOrNull()?.str("stream_url")?.takeIf { it.isNotEmpty() }?.let { webcamUrl(printer.ip, port, it) }
            _videoProblem.value = if (camera == null) R.string.camera_missing else null
            _videoUrl.value = camera.takeIf { videoUsers > 0 }
        }
    }

    /** The full state, then deltas from here on; also who the printer is. Asked again whenever Klipper comes (back) up. */
    private fun subscribe() {
        val id = nextId++
        subscribeId = id
        scope.launch {
            val objects = JSONObject().apply { OBJECTS.forEach { put(it, JSONObject.NULL) } } // null: every field
            val unanswered = orNull { call("printer.objects.subscribe", JSONObject().put("objects", objects), id) } == null
            // Unanswered on a healthy socket, nothing would ask again: drop it, and the usual backoff reconnects.
            // A refusal (Klipper is down) needs no retry: notify_klippy_ready subscribes again.
            if (unanswered && open && id == subscribeId) ws?.cancel()
        }
        ask {
            val klippy = call("printer.info").obj("result")
            _attributes.value = moonrakerAttributes(printer.ip, klippy, call("machine.system_info").obj("result"))
            klippy.str("hostname").takeIf { it.isNotBlank() }?.let { _name.value = it }
        }
    }

    /** Background questions: a lost or refused one is asked again on the next connection, not reported. */
    private fun ask(block: suspend () -> Unit) = scope.launch { orNull(block) }

    /** Retry now instead of waiting out the backoff; also when Moonraker answers but Klipper wasn't ready. */
    override fun reconnect() {
        if (!running || connected.value) return
        retryDelayMs = minRetryMs
        ws?.cancel()
        // The socket being replaced may be open (Klipper wasn't ready): nothing more goes out on it, nobody waits on it.
        open = false
        ready = false
        failPending(R.string.err_lost)
        open()
    }

    private fun lost(socket: WebSocket) {
        if (socket !== ws) return
        open = false
        ready = false
        _connected.value = false
        // Anyone waiting on a reply would otherwise sit out the full request timeout.
        failPending(R.string.err_lost)
        if (!running) return
        val wait = retryDelayMs
        retryDelayMs = nextRetryMs(retryDelayMs)
        scope.launch { delay(wait); if (running && ws === socket) open() }
    }

    private fun failPending(reason: Int) {
        // Copy first: on Main.immediate a failed waiter resumes inline and removes itself from [pending].
        val waiting = pending.values.toList()
        pending.clear()
        waiting.forEach { it.completeExceptionally(PrinterException(reason)) }
    }

    private fun JSONObject.refused() = has("error")

    /** Fire-and-forget call. Returns false when there is no connection to send it on. */
    private fun send(method: String, params: JSONObject = JSONObject(), id: Int = nextId++): Boolean {
        // OkHttp queues frames on a socket still handshaking and says "sent"; that isn't a connection yet.
        if (!open) return false
        val frame = JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params).put("id", id)
        return ws?.send(frame.toString()) == true
    }

    private fun script(gcode: String) = JSONObject().put("script", gcode)

    /** A command for Klipper: not sent (false) while it is down, rather than refused unseen. */
    private fun command(method: String, params: JSONObject = JSONObject()) = ready && send(method, params)

    private fun gcode(script: String) = command("printer.gcode.script", script(script))

    /**
     * Calls [method] and waits for Moonraker's reply (matched on id): the whole reply, with "result" or "error".
     * Fails with [PrinterException] when not connected, when the connection drops, or on timeout.
     */
    suspend fun call(method: String, params: JSONObject = JSONObject(), ownId: Int? = null): JSONObject = withContext(confined) {
        val id = ownId ?: nextId++
        val reply = CompletableDeferred<JSONObject>()
        pending[id] = reply
        try {
            if (!send(method, params, id)) throw PrinterException(R.string.err_not_connected)
            withTimeoutOrNull(requestTimeoutMs) { reply.await() } ?: throw PrinterException(R.string.err_timeout)
        } finally {
            pending.remove(id)
        }
    }

    private fun handle(j: JSONObject) {
        if (j.has("id")) {
            val id = j.optInt("id")
            // Taken here, not where the call resumes: a delta handled in between would be overwritten.
            if (id == subscribeId) j.optJSONObject("result")?.optJSONObject("status")?.let { snapshot = it; rebuild() }
            pending.remove(id)?.complete(j)
            return
        }
        when (j.optString("method")) {
            "notify_status_update" -> j.optJSONArray("params")?.optJSONObject(0)?.let { mergeStatus(snapshot, it); rebuild() }
            "notify_gcode_response" -> j.optJSONArray("params")?.optString(0)?.let(::pauseCause)?.let {
                if (heard.size == HEARD_MAX) heard.removeFirst()
                heard += HeardCause(clockMs(), it)
                explainPause()
            }
            "notify_klippy_ready" -> subscribe()
            // A disconnected Klipper sends no updates of its own, and whatever it was printing has failed.
            "notify_klippy_shutdown", "notify_klippy_disconnected" -> {
                snapshot.put("webhooks", JSONObject().put("state", "shutdown"))
                val stats = snapshot.obj("print_stats")
                if (stats.str("state") == "printing" || stats.str("state") == "paused") stats.put("state", "error")
                rebuild()
            }
            // A job started or ended: the cached history shows it as it was.
            "notify_history_changed" -> lastHistory = null
        }
    }

    /** Publishes [snapshot]; also while Klipper isn't ready, so a print it took down with it shows (and alerts) as failed. */
    private fun rebuild() {
        ready = snapshot.obj("webhooks").str("state") == "ready"
        val file = snapshot.obj("print_stats").str("filename")
        if (file != jobFile) {
            // New job: drop the old estimate and picture now rather than show them on the wrong print.
            jobFile = file
            jobInfo = null
            _thumbnail.value = null
            jobLoader?.cancel()
            if (file.isNotEmpty()) jobLoader = ask {
                jobInfo = fileInfo(file)
                rebuild()
                jobInfo?.thumbnail?.takeIf { it.isNotEmpty() }?.let { url ->
                    _thumbnail.value = orNull { withContext(Dispatchers.IO) { decodeScaled(http.fetchBytes(url), THUMBNAIL_PX) } }
                }
            }
        }
        val status = parseMoonrakerStatus(snapshot, jobInfo)
        _status.value = status
        _canvas.value = parseLanes(snapshot)
        _objects.value = parseObjects(snapshot)
        followPause(status.print.status == PrintState.PAUSED)
        _connected.value = ready || status.print.status == PrintState.ERROR
    }

    private fun followPause(paused: Boolean) {
        val before = wasPaused
        wasPaused = paused
        if (paused == before) return
        pausedAt = if (paused && before == false) clockMs() else null
        _pauseReason.value = null
        if (!paused) return
        explainPause()
        // Paused before we connected: the console's history may still tell.
        if (before == null) ask {
            val reason = call("server.gcode_store", JSONObject().put("count", STORE_LINES)).optJSONObject("result")?.let(::storedPauseReason)
            if (wasPaused == true && pausedAt == null) _pauseReason.value = reason
        }
    }

    private fun explainPause() {
        pausedAt?.let { _pauseReason.value = pauseReason(heard, it) }
    }

    /** Where Moonraker serves a file under gcodes; "" for no path. */
    private fun fileUrl(path: String) = if (path.isEmpty()) "" else
        HttpUrl.Builder().scheme("http").host(printer.ip).port(port).addPathSegments("server/files/gcodes/$path").build().toString()

    override suspend fun renamePrinter(name: String) = false // its name is the host's

    override suspend fun deleteFiles(paths: List<String>) =
        paths.map { call("server.files.delete_file", JSONObject().put("path", "gcodes/$it")).refused() }.none { it }

    override suspend fun deleteHistory(taskIds: List<String>) =
        taskIds.map { call("server.history.delete_job", JSONObject().put("uid", it)).refused() }.none { it }

    override suspend fun files(storage: String): List<PrinterFile> =
        if (storage != STORAGE_LOCAL) emptyList()
        else parseMoonrakerFiles(call("server.files.list", JSONObject().put("root", "gcodes")).optJSONArray("result"))

    /** Fails when Moonraker has no metadata for the file (not scanned yet), so the job's lookup is tried again. */
    override suspend fun fileInfo(path: String): FileInfo {
        val result = call("server.files.metadata", JSONObject().put("filename", path)).optJSONObject("result")
            ?: throw PrinterException(R.string.err_bad_reply)
        return parseMetadata(path, result).let { it.copy(thumbnail = fileUrl(it.thumbnail)) }
    }

    override suspend fun history(cached: Boolean): List<HistoryEntry> = withContext(confined) {
        lastHistory?.takeIf { cached }?.let { return@withContext it }
        // Limit 0: every job (Moonraker's default is the newest 50).
        val result = call("server.history.list", JSONObject().put("limit", 0).put("order", "desc")).optJSONObject("result")
            ?: throw PrinterException(R.string.err_bad_reply)
        parseJobs(result).map { it.copy(thumbnail = fileUrl(it.thumbnail)) }.also { lastHistory = it }
    }

    /** Only asked for a job's error reason, which Moonraker doesn't have. */
    override suspend fun taskDetails(taskId: String): HistoryEntry? = null

    /** 0 when started, else Moonraker's error code. Leveling, timelapse and plate are Klipper's own business. */
    override suspend fun startPrint(path: String, autoLevel: Boolean, timelapse: Boolean, plate: Int, trays: Map<Int, Tray>): Int {
        fun JSONObject.ack() = optJSONObject("error")?.let { e -> e.optInt("code").takeIf { it != 0 } ?: -1 } ?: 0
        // AFC swaps: the lane gets the tool, the tool's old lane gets what this one had. Tools on different lanes
        // don't undo each other, so any order does. Untested on a real Canvas.
        trays.forEach { (tool, tray) ->
            call("printer.gcode.script", script("SET_MAP LANE=${tray.lane} MAP=T$tool")).ack().let { if (it != 0) return it }
        }
        // A mapping AFC refuses is only a line on its console, and the print would come out in the wrong colors: look.
        if (trays.isNotEmpty()) {
            val lanes = JSONObject().apply { trays.values.forEach { put("AFC_canvas_lane ${it.lane}", JSONArray().put("map")) } }
            val now = call("printer.objects.query", JSONObject().put("objects", lanes)).obj("result").obj("status")
            if (trays.any { (tool, tray) -> tool !in laneTools(now.obj("AFC_canvas_lane ${tray.lane}")) }) throw PrinterException(R.string.err_tray_map)
        }
        return call("printer.print.start", JSONObject().put("filename", path)).ack()
    }

    override fun pause() = command("printer.print.pause")
    override fun resume() = command("printer.print.resume")
    /** A failed print stays "error" until its file is let go of: cancelling does nothing to it (Klipper's print_stats). */
    override fun stopPrint() =
        if (_status.value?.print?.status == PrintState.ERROR) gcode("SDCARD_RESET_FILE") else command("printer.print.cancel")
    /** Only a name the running job declared, quoted; one that could end the quotes or the command isn't sent. */
    override fun skipObject(name: String) = busy && name.none { it in "\"\\;\n\r" } &&
        objects.value.any { it.name == name && !it.skipped } && gcode("EXCLUDE_OBJECT NAME=\"$name\"")
    override fun setLight(on: Boolean) = gcode("SET_LED LED=case WHITE=${if (on) 1 else 0}")
    override fun setSpeed(pct: Int) = gcode("M220 S${pct.coerceIn(50, 160)}")
    override fun setNozzle(c: Int) = gcode("M104 S${c.coerceIn(0, 320)}")
    override fun setBed(c: Int) = gcode("M140 S${c.coerceIn(0, 110)}")
    override fun setFans(model: Int, aux: Int, box: Int) = gcode(
        "M106 S${(model.coerceIn(0, 100) * 2.55).roundToInt()}\n" +
            "SET_FAN_SPEED FAN=aux_fan SPEED=${aux.coerceIn(0, 100) / 100.0}\n" +
            "SET_FAN_SPEED FAN=case_fan SPEED=${box.coerceIn(0, 100) / 100.0}",
    )
    /** Klipper runs gcode sent mid-print between the job's own lines: a dialog left open must not move the head then. */
    private val busy get() = status.value?.idle == false
    /** [axis] is the letters to home: "XYZ" homes all. */
    override fun home(axis: String) = !busy && gcode("G28 " + axis.toList().joinToString(" "))
    /** A relative move, then back to absolute. Capped at 10 mm like the stock firmware's. */
    override fun jog(axis: String, mm: Double) =
        !busy && gcode("G91\nG1 $axis${mm.coerceIn(-10.0, 10.0)} F${if (axis == "Z") 600 else 6000}\nG90")
    override fun skipPreheat() = false
    override fun stopFeed() = false

    /** Ref-counted like [SdcpClient]'s, but nothing to ask for: the webcam streams anyway. */
    override fun video(enable: Boolean) {
        if (enable) videoUsers++ else if (videoUsers > 0) videoUsers--
        _videoUrl.value = camera.takeIf { videoUsers > 0 }
    }
}
