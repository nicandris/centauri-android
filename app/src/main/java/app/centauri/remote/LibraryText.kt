package app.centauri.remote

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.core.net.toUri
import org.json.JSONObject
import kotlin.math.abs

// What Files, the start form and History work out and say, kept out of the composables so it can be unit-tested.

/** CMD_FILE_LIST roots: the printer's own storage and a USB drive (SDCP v3 spec; USB untested, see Lab.USB_STORAGE). */
const val STORAGE_LOCAL = "/local"
const val STORAGE_USB = "/usb"

/** History TaskStatus (SDCP v3: 0 other, 1 completed, 2 exceptional, 3 stopped). */
const val TASK_COMPLETED = 1
private const val TASK_EXCEPTIONAL = 2

enum class Outcome { DONE, STOPPED, FAILED }

/**
 * How a job ended. The printer records a reason (runout, jam…) for a failure and none for a stop
 * from the touchscreen or this app, so a stopped job with a reason counts as failed.
 */
fun outcomeOf(taskStatus: Int, errorReason: Int) = when {
    taskStatus == TASK_COMPLETED -> Outcome.DONE
    taskStatus == TASK_EXCEPTIONAL || errorReason != 0 -> Outcome.FAILED
    else -> Outcome.STOPPED
}

/** A History row's second line: when and how long, or where it stopped or failed and why (runout, jam…). */
fun historyLine(res: Resources, e: HistoryEntry, date: String, took: String?): String = when (e.outcome) {
    // No duration when it can't be known (see [durationS]).
    Outcome.DONE -> if (took == null) date else res.getString(R.string.history_completed, date, took)
    Outcome.STOPPED -> res.getString(R.string.history_cancelled, date, e.layers, e.totalLayers)
    Outcome.FAILED -> listOfNotNull(
        res.getString(R.string.history_failed, date, e.layers, e.totalLayers), errorReasonLabel(res, e.errorReason),
    ).joinToString(" · ")
}

/**
 * How long a job ran, in seconds; null when that can't be known: it began before the printer's clock
 * was set and ended after (a span of decades), or the clock jumped back.
 */
val HistoryEntry.durationS: Int?
    get() = (end - begin).takeIf { it >= 0 && clockUnset(begin) == clockUnset(end) }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()

enum class HistoryFilter { ALL, COMPLETED, FAILED, TIMELAPSES }

fun HistoryEntry.shownUnder(filter: HistoryFilter) = when (filter) {
    HistoryFilter.ALL -> true
    HistoryFilter.COMPLETED -> outcome == Outcome.DONE
    HistoryFilter.FAILED -> outcome == Outcome.FAILED
    HistoryFilter.TIMELAPSES -> timelapseUrl.isNotEmpty()
}

/** History's header: how many prints, how long they ran, how many finished, and grams by filament. */
data class HistoryTotals(val prints: Int, val seconds: Long, val done: Int, val grams: Map<String, Double>)

/**
 * Totals over [entries]. Grams count completed jobs only, from [gramsOf] (details already fetched:
 * no request per entry), by the filament in the file name; jobs whose name or grams are unknown are left out.
 */
fun historyTotals(entries: List<HistoryEntry>, gramsOf: (HistoryEntry) -> Double?): HistoryTotals {
    val grams = linkedMapOf<String, Double>()
    entries.filter { it.outcome == Outcome.DONE }.forEach { e ->
        val filament = jobName(e.path).filament ?: return@forEach
        // Unknown grams come as 0 (or none at all): left out, so no "0 g" filament shows.
        val g = gramsOf(e)?.takeIf { it > 0 } ?: return@forEach
        grams[filament] = (grams[filament] ?: 0.0) + g
    }
    return HistoryTotals(
        prints = entries.size,
        seconds = entries.sumOf { (it.durationS ?: 0).toLong() },
        done = entries.count { it.outcome == Outcome.DONE },
        grams = grams,
    )
}

/** "12 prints · 34h 5m · 83% successful", then "Elegoo PLA+ 120 g · Elegoo Rapid PETG 40 g" when grams are known. */
fun HistoryTotals.lines(res: Resources): List<String> = listOfNotNull(
    res.getString(
        R.string.history_totals, res.getQuantityString(R.plurals.prints, prints, prints),
        formatDuration(res, seconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()), if (prints == 0) 0 else done * 100 / prints,
    ),
    // A total that rounds to "0 g" would only look like a missing value.
    grams.entries.filter { it.value >= 0.5 }.joinToString(" · ") { (filament, g) -> res.getString(R.string.filament_grams, filament, res.getString(R.string.grams, g)) }
        .ifEmpty { null },
)

/**
 * What a delete confirmation lists, one job per line with its slicer profile (two slices of one model
 * share a name): at most [max], then "and 3 more".
 */
fun deleteList(res: Resources, paths: List<String>, max: Int = 5): String {
    val names = paths.take(max).map { path -> jobName(path).let { n -> listOfNotNull(n.title, n.detail(res)).joinToString(" · ") } }
    val more = paths.size - names.size
    return (names + listOfNotNull(res.getQuantityString(R.plurals.and_more, more, more).takeIf { more > 0 })).joinToString("\n")
}

/** Whether [path] is the file being printed, which must not be deleted meanwhile. By name: the status may leave the folder out. */
fun isPrinting(path: String, st: Status?): Boolean =
    st != null && !st.idle && st.print.file.isNotEmpty() && path.substringAfterLast('/') == st.print.file.substringAfterLast('/')

/**
 * All that Files and History read from a status. While it is unchanged they are handed the same
 * [Status], so a temperature tick every few seconds doesn't recompose their lists.
 */
fun libraryKey(st: Status?): List<Any>? = st?.let { listOf(it.idle, it.print.file, it.plate) }

/**
 * The loaded tray holding the filament a file was sliced for ("Elegoo Rapid PETG" → the PETG tray).
 * The longest matching type wins, so "PLA+" beats "PLA"; null when none matches or the name has no filament.
 */
fun matchingTray(filament: String?, loaded: List<Tray>): Tray? {
    if (filament == null) return null
    return loaded.filter { it.type.isNotEmpty() && filament.contains(it.type, ignoreCase = true) }.maxByOrNull { it.type.length }
}

/** The file names a filament ([filament]) that none of the [loaded] trays holds. */
fun trayMismatch(filament: String?, loaded: List<Tray>) = filament != null && loaded.isNotEmpty() && matchingTray(filament, loaded) == null

/** How far apart two colors look, 0 to 765; a color one side doesn't know counts as middling. */
private fun colorGap(a: Int?, b: Int?): Int {
    if (a == null || b == null) return 200
    // ponytail: plain RGB distance, a perceptual one (CIEDE2000) if near shades get picked wrong
    return listOf(16, 8, 0).sumOf { abs((a shr it and 0xFF) - (b shr it and 0xFF)) }
}

/** Whether [tray] holds another material than the file wants. Unknown on either side isn't a mismatch; PLA+ prints as PLA. */
fun wrongMaterial(f: FileFilament, tray: Tray): Boolean {
    fun base(s: String) = s.trim().uppercase().removeSuffix("+")
    return f.type.isNotBlank() && tray.type.isNotBlank() && base(f.type) != base(tray.type)
}

/**
 * The tray for each tool of a file: the right material first, then the nearest colors, then where the printer has the
 * tool now. Every tool gets a tray of its own; empty when there are fewer [loaded] trays than [filaments].
 */
fun suggestTrays(filaments: List<FileFilament>, loaded: List<Tray>): Map<Int, Tray> {
    if (filaments.size > loaded.size) return emptyMap()
    fun material(f: FileFilament, t: Tray) = when {
        wrongMaterial(f, t) -> 100_000
        t.type.isBlank() -> 10_000 // could be anything
        else -> 0
    }
    fun cost(f: FileFilament, t: Tray) = material(f, t) + colorGap(f.color, t.color) * 2 + (if (f.tool in t.tools) 0 else 1)
    // A Canvas has four trays: at most 24 ways.
    fun best(i: Int, free: List<Tray>): Pair<Int, List<Tray>> =
        if (i == filaments.size) 0 to emptyList()
        else free.map { t -> best(i + 1, free - t).let { (c, rest) -> c + cost(filaments[i], t) to listOf(t) + rest } }.minBy { it.first }
    return filaments.map { it.tool }.zip(best(0, loaded).second).toMap()
}

/** [trays] with [tool] on [tray]; a tool that had that tray takes the one this gives up, as each needs its own. */
fun pickTray(trays: Map<Int, Tray>, tool: Int, tray: Tray): Map<Int, Tray> {
    val old = trays[tool]
    val other = trays.entries.firstOrNull { it.key != tool && it.value.sameSlot(tray) }?.key
    return trays + listOfNotNull(tool to tray, if (other != null && old != null) other to old else null)
}

/** What to know before printing [filaments] from [trays], a line each; empty when nothing looks wrong. */
fun trayWarnings(res: Resources, filaments: List<FileFilament>, trays: Map<Int, Tray>, loaded: Int): List<String> =
    if (filaments.size > loaded) listOf(res.getString(R.string.trays_too_few, filaments.size, loaded))
    else filaments.flatMap { f ->
        val t = trays[f.tool] ?: return@flatMap emptyList()
        listOfNotNull(
            res.getString(R.string.tray_wrong_material, t.label, t.type, f.type).takeIf { wrongMaterial(f, t) },
            t.grams?.takeIf { it < f.grams }?.let { res.getString(R.string.tray_too_little, t.label, it, f.grams) },
        )
    }

/** Orca's and Prusa's endings on an object's label ("CUBE.STL_ID_0_COPY_1"). */
private val COPY = Regex("""(\.(STL|3MF|STEP|STP|OBJ))?(_ID_\d+)?(_COPY_\d+)?$""", RegexOption.IGNORE_CASE)

/** An object's label as people named it: "CUBE.STL_ID_0_COPY_1" is "CUBE"; the plate and its number tell copies apart. */
fun objectTitle(name: String): String = name.replaceFirst(COPY, "").replace('_', ' ').trim().ifEmpty { name }

/** Whether there is an object to skip: the last one left is what Stop is for. */
fun canSkipObjects(objects: List<PrintObject>) = objects.count { !it.skipped } > 1

/** The start form's last choices, remembered per printer. */
data class StartChoices(val plate: Int, val autoLevel: Boolean, val timelapse: Boolean) {
    fun encode() = "$plate,$autoLevel,$timelapse"

    /** "Textured · Auto leveling · Timelapse": what Start will use. */
    fun summary(res: Resources) = listOfNotNull(
        res.getString(if (plate == 1) R.string.plate_smooth else R.string.plate_textured),
        res.getString(R.string.auto_level_short).takeIf { autoLevel },
        res.getString(R.string.timelapse_short).takeIf { timelapse },
    ).joinToString(" · ")

    companion object {
        fun decode(s: String?): StartChoices? {
            val parts = s?.split(',')?.takeIf { it.size == 3 } ?: return null
            val plate = parts[0].toIntOrNull() ?: return null
            return StartChoices(plate, parts[1].toBoolean(), parts[2].toBoolean())
        }
    }
}

/** "12.3 GB free on the printer", from its attributes; null until it reports it. */
fun freeSpace(ctx: Context, attributes: JSONObject?): String? =
    (attributes?.opt("RemainingMemory") as? Number)?.let {
        ctx.getString(R.string.free_space, Formatter.formatShortFileSize(ctx, it.toLong()))
    }

/** Whether the printer reports a USB drive plugged in. */
fun usbConnected(attributes: JSONObject?) = attributes?.optInt("UsbDiskStatus") == 1

/** Why a print can't be started right now; null when it can. */
@StringRes
fun blockerFor(st: Status?): Int? = when {
    st == null -> R.string.blocked_offline
    !st.idle -> R.string.blocked_busy
    else -> null
}

/** What to tell the user about the start command's Ack; null when the printer took it (Ack 0). */
fun startRefusal(res: Resources, ack: Int): String? = if (ack == 0) null else res.getString(R.string.print_refused, ack)

/** The demo's timelapses: there is no video, so [playVideo] says so instead of opening a player that fails. */
const val DEMO_TIMELAPSE_URL = "http://demo.invalid/timelapse.mp4"

/** Hands a printer video (a timelapse) to the phone's player; null when it did, else what to tell the user. */
@StringRes
fun playVideo(ctx: Context, url: String): Int? = if (url == DEMO_TIMELAPSE_URL) R.string.demo_no_video else try {
    ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(url.toUri(), "video/*"))
    null
} catch (_: ActivityNotFoundException) {
    R.string.no_video_player
}
