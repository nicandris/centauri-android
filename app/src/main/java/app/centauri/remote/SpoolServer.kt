package app.centauri.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** The spool managers the app can talk to. */
enum class SpoolProvider(val label: String, val example: String) {
    SPOOLMAN("Spoolman", "http://192.168.1.10:7912"),
    FILAMAN("FilaMan", "http://192.168.1.10:8083"),
}

/**
 * The spool manager lab's settings. Each provider keeps its own address, so switching back needs no typing; an
 * address is blank until set up. Spools taken out of a tray are put in [storage].
 */
data class SpoolServerSettings(
    val provider: SpoolProvider = SpoolProvider.SPOOLMAN, val spoolmanUrl: String = "", val filamanUrl: String = "",
    val filamanKey: String = "", val linkFilament: Boolean = false, val storage: String = "Storage",
) {
    val url get() = if (provider == SpoolProvider.SPOOLMAN) spoolmanUrl else filamanUrl

    /** FilaMan links stickers to single spools only. */
    val linksFilament get() = linkFilament && provider == SpoolProvider.SPOOLMAN

    /** The server in use; null until it's set up. */
    fun server(http: OkHttpClient): SpoolServer? = when {
        url.isEmpty() -> null
        provider == SpoolProvider.SPOOLMAN -> Spoolman(http, url)
        filamanKey.isEmpty() -> null
        else -> FilaMan(http, url, filamanKey)
    }
}

/**
 * A spool in the spool manager. [uids] are the stickers linked to the spool itself, [filamentUids] those of its
 * filament; [nozzle] is its temperature range, often a single value.
 */
data class StockSpool(
    val id: Int, val filamentId: Int, val brand: String, val name: String, val material: String, val color: Int?,
    val nozzle: IntRange?, val size: Double?, val remaining: Double?, val location: String,
    val uids: Set<String>, val filamentUids: Set<String>,
) {
    val title get() = listOf(brand, material, name).filter { it.isNotEmpty() }.joinToString(" ")

    /**
     * This filament as a Canvas tag; null when the Canvas has no code for its material. The subtype is the one with
     * the most words that all occur in the spool's material and name: "PLA" + "Matte Teal Green" is PLA Matte.
     */
    fun toTag(): SpoolTag? {
        val family = TAG_MATERIALS.filter { material.startsWith(it.name, ignoreCase = true) }.maxByOrNull { it.name.length } ?: return null
        val words = words("$material $name") + family.name.lowercase()
        // The plain type (the family's own name) always matches, so there is always one.
        val subtype = family.subtypes.entries.filter { words.containsAll(words(it.value)) }
            .maxBy { words(it.value).size * 100 + it.value.length }
        val tag = SpoolTag.of(TAG_MATERIALS.indexOf(family), subtype.key, color ?: 0xFFFFFF)
        val temp = nozzle?.takeIf { it.first in 150..400 && it.last in it.first..400 }
        return tag.copy(
            // A real range is the filament's own; a single temperature only has to fall inside the family's.
            minTemp = temp?.let { if (it.first < it.last) it.first else minOf(tag.minTemp, it.first) } ?: tag.minTemp,
            maxTemp = temp?.let { if (it.first < it.last) it.last else maxOf(tag.maxTemp, it.last) } ?: tag.maxTemp,
            grams = size?.let { g -> SpoolTag.WEIGHTS.minBy { abs(it - g) } } ?: tag.grams,
        )
    }

    private fun words(s: String) = s.lowercase().split(' ').filter { it.isNotEmpty() }.toSet()
}

private fun JSONObject.text(key: String) = if (isNull(key)) "" else optString(key).trim()
private fun JSONObject.number(key: String) = optDouble(key).takeUnless { it.isNaN() }

/** The spools a scanned sticker stands for: the one it's linked to, or every spool of the filament it's linked to. */
fun List<StockSpool>.withTag(uid: String) = filter { uid in it.uids }.ifEmpty { filter { uid in it.filamentUids } }

/** The spools the server has in [tray]; more than one is a mistake in its data. */
fun List<StockSpool>.inTray(tray: Tray) = filter { it.location.equals(tray.location, ignoreCase = true) }

/** [Tray]'s location name on the server, "Canvas 1" for A1; a second unit counts on from 5. */
val Tray.location get() = "Canvas ${canvasId * 4 + trayId + 1}"

/**
 * A sticker's hardware id as it's stored; null for a random one (four bytes starting 08), which phones and
 * bank cards make up anew on every read.
 */
fun tagUid(id: ByteArray): String? =
    id.takeUnless { it.isEmpty() || (it.size == 4 && it[0] == 8.toByte()) }?.joinToString("") { "%02X".format(it) }

/** What the user typed as a server address, as the base of its API; null when it isn't a web address. */
fun serverUrl(typed: String): String? {
    val s = typed.trim().trimEnd('/').removeSuffix("/api/v1")
    val url = if ("://" in s) s else "http://$s"
    return url.takeIf { runCatching { Request.Builder().url(it) }.isSuccess }
}

/** The server said no: [code] is the HTTP status, or 0 for an answer that isn't the server's (a login page); [body] is what it sent. */
class SpoolServerException(val code: Int, val body: String = "") : IOException("HTTP $code") {
    /** A login page or a redirect (http to https) answered. */
    val blocked get() = code == 0 || code in 300..399
    /** A wrong API key, or a login in front of the server. */
    val denied get() = code == 401 || code == 403
    /** FilaMan's own words for why it refused, like a slot that can't change during a print. */
    val reason get() = runCatching { JSONObject(body).getJSONObject("detail").getString("message") }.getOrNull()?.ifBlank { null }
}

/** What a sticker is linked to. */
data class TagTarget(val filament: Boolean, val id: Int)

/** The sticker already belongs to [holder]; null when the server doesn't say to what. */
class TagTakenException(val holder: TagTarget?) : IOException("Tag already linked")

/** The spool has no room for another sticker. */
class TagsFullException : IOException("No free tag slot")

/** What the app needs from a spool manager. */
interface SpoolServer {
    val provider: SpoolProvider

    /** Every spool that isn't archived. */
    suspend fun spools(): List<StockSpool>

    /** The spools the server has in [tray]; more than one is a mistake in its data. */
    suspend fun inTray(tray: Tray): List<StockSpool> = spools().inTray(tray)

    /** Links sticker [uid] to [target], taking it off [from]. Throws [TagTakenException] when something else holds it. */
    suspend fun link(uid: String, target: TagTarget, from: TagTarget? = null)

    /**
     * Puts [spool] in [tray] and whatever else the server had there in [storage]: print tools that book filament by
     * location need exactly one spool per tray. Returns the spools taken out.
     */
    suspend fun place(spool: StockSpool, tray: Tray, storage: String): List<StockSpool>
}

/** JSON over HTTP below [base]; [authorization] goes along as that header. */
private class JsonApi(http: OkHttpClient, private val base: String, private val authorization: String? = null) {
    // Small JSON calls: one that hangs is given up on rather than left spinning.
    private val http = http.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()

    suspend fun call(method: String, path: String, body: JSONObject? = null): String = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("$base/api/v1/$path").header("Accept", "application/json")
            .apply { authorization?.let { header("Authorization", it) } }
            .method(method, body?.toString()?.toRequestBody("application/json".toMediaType())).build()
        http.newCall(request).execute().use {
            val text = it.body.string()
            if (!it.isSuccessful) throw SpoolServerException(it.code, text)
            text
        }
    }

    /** [call], where an answer [parse] can't read means something else is answering. */
    suspend fun <T> get(path: String, parse: (String) -> T): T = parsed(call("GET", path), parse)

    fun <T> parsed(text: String, parse: (String) -> T): T = try {
        parse(text)
    } catch (_: JSONException) {
        throw SpoolServerException(0)
    }
}

/** Spoolman at [base] (see [serverUrl]), which has no login of its own. Linking stickers needs version 0.27. */
class Spoolman(http: OkHttpClient, base: String) : SpoolServer {
    override val provider get() = SpoolProvider.SPOOLMAN
    private val api = JsonApi(http, base)

    private val TagTarget.path get() = "${if (filament) "filament" else "spool"}/$id/tag"

    override suspend fun spools(): List<StockSpool> = api.get("spool") { JSONArray(it).objects().map(::parse) }

    private fun parse(o: JSONObject): StockSpool {
        val f = o.getJSONObject("filament")
        fun JSONObject.uids() = optJSONArray("tags").objects().map { it.getString("uid") }.toSet()
        // A multi-colour filament has a list instead of one colour; either may end in an alpha byte.
        val hex = f.text("color_hex").ifEmpty { f.text("multi_color_hexes").substringBefore(',') }.removePrefix("#")
        return StockSpool(
            o.getInt("id"), f.getInt("id"), f.optJSONObject("vendor")?.text("name").orEmpty(), f.text("name"), f.text("material"),
            hexColor(hex.take(6)), f.number("settings_extruder_temp")?.toInt()?.let { it..it }, o.number("initial_weight") ?: f.number("weight"),
            o.number("remaining_weight"), o.text("location"), o.uids(), f.uids(),
        )
    }

    override suspend fun link(uid: String, target: TagTarget, from: TagTarget?) {
        val body = JSONObject().put("uid", uid)
        if (from != null) api.call("DELETE", "${from.path}/$uid")
        try {
            api.call("POST", target.path, body)
        } catch (e: IOException) {
            // Put back what was there; if that fails too, the first failure is the one to report.
            if (from != null) orNull { api.call("POST", from.path, body) }
            throw if (e is SpoolServerException && e.code == 409) TagTakenException(holder(e.body)) else e
        }
    }

    private fun holder(conflict: String): TagTarget? {
        val o = api.parsed(conflict, ::JSONObject)
        fun id(key: String) = o.optInt(key).takeIf { it > 0 }
        return id("spool_id")?.let { TagTarget(false, it) } ?: id("filament_id")?.let { TagTarget(true, it) }
    }

    override suspend fun place(spool: StockSpool, tray: Tray, storage: String): List<StockSpool> {
        val out = spools().inTray(tray).filter { it.id != spool.id }
        out.forEach { move(it, storage) }
        move(spool, tray.location)
        return out
    }

    private suspend fun move(spool: StockSpool, location: String) {
        api.call("PATCH", "spool/${spool.id}", JSONObject().put("location", location))
    }
}

/**
 * FilaMan (Fire-Devils/filaman-system, 3.x) at [base], with a user's API [key]. With its Centauri Carbon plugin
 * (Un0kNow/filaman-centauri-cc1) a tray is one of the plugin's Canvas slots, and the plugin keeps the spool's location;
 * without it a tray is a location, as in Spoolman.
 */
class FilaMan(http: OkHttpClient, base: String, key: String) : SpoolServer {
    override val provider get() = SpoolProvider.FILAMAN
    private val api = JsonApi(http, base, "ApiKey $key")

    /** Every page of a list. */
    private suspend fun all(path: String): List<JSONObject> {
        val items = mutableListOf<JSONObject>()
        var page = 1
        do {
            val (got, total) = api.get("$path${if ('?' in path) '&' else '?'}page=${page++}&page_size=200") {
                JSONObject(it).run { getJSONArray("items").objects() to getInt("total") }
            }
            items += got
        } while (got.isNotEmpty() && items.size < total)
        return items
    }

    override suspend fun spools() = spools("spools")

    private suspend fun spools(path: String): List<StockSpool> {
        val locations = all("locations").associate { it.getInt("id") to it.text("name") }
        return all(path).map { parse(it, locations) }
    }

    private fun parse(o: JSONObject, locations: Map<Int, String>): StockSpool {
        val f = o.optJSONObject("filament") ?: JSONObject()
        val temp = f.optJSONObject("extruder_temp_range_c")
        val min = (temp?.number("min") ?: temp?.number("max"))?.toInt()
        val max = (temp?.number("max") ?: temp?.number("min"))?.toInt()
        val hex = f.optJSONArray("colors").objects().minByOrNull { it.optInt("position") }?.optJSONObject("color")?.text("hex_code").orEmpty()
        return StockSpool(
            o.getInt("id"), o.getInt("filament_id"), f.optJSONObject("manufacturer")?.text("name").orEmpty(), f.text("designation"),
            listOf(f.text("material_type"), f.text("material_subgroup")).filter { it.isNotEmpty() }.joinToString(" "),
            hexColor(hex.removePrefix("#").take(6)), if (min != null && max != null) min..max else null,
            f.number("raw_material_weight_g"), o.number("remaining_weight_g"), locations[o.optInt("location_id")].orEmpty(),
            // Typed in by hand or by its own scale, with or without colons.
            listOf("rfid_uid", "rfid_uid_2").map { k -> o.text(k).uppercase().filter { it.isLetterOrDigit() } }.filter { it.isNotEmpty() }.toSet(),
            emptySet(),
        )
    }

    /** FilaMan takes a sticker off its old spool without a word, so this looks for that spool first. */
    override suspend fun link(uid: String, target: TagTarget, from: TagTarget?) {
        val all = spools("spools?include_archived=true")
        val spool = all.firstOrNull { it.id == target.id } ?: throw SpoolServerException(404)
        if (uid in spool.uids) return
        all.firstOrNull { uid in it.uids }?.let { if (it.id != from?.id) throw TagTakenException(TagTarget(false, it.id)) }
        if (spool.uids.size > 1) throw TagsFullException()
        api.call("PATCH", "spools/${spool.id}", JSONObject().put(if (spool.uids.isEmpty()) "rfid_uid" else "rfid_uid_2", uid))
    }

    /** The plugin's slots: [printer] is FilaMan's id for it, [spools] which spool is in which slot ("1-0" is A1). */
    private class Slots(val printer: Int, val spools: Map<String, Int?>)

    /** Null without the plugin, or before it has seen a Canvas. */
    private suspend fun slots(): Slots? {
        // ponytail: with two Centauri Carbons in FilaMan this can't tell which is ours, so it uses locations; match on
        // driver_config.host when someone has two.
        val printer = all("printers").filter { it.text("driver_key") == "centauri_cc1" && it.optBoolean("is_active") }.singleOrNull() ?: return null
        val id = printer.getInt("id")
        val canvas = api.get("printers/$id/slots") { JSONArray(it).objects() }
            .filter { it.optBoolean("is_active") && it.optJSONObject("custom_fields")?.optBoolean("cc1_canvas") == true }
        if (canvas.isEmpty()) return null
        return Slots(id, canvas.associate { s ->
            s.getJSONObject("custom_fields").text("slot_index") to s.optJSONObject("assignment")?.number("spool_id")?.toInt()
        })
    }

    private val Tray.slot get() = "${canvasId + 1}-$trayId"

    override suspend fun inTray(tray: Tray): List<StockSpool> {
        val slots = slots() ?: return super.inTray(tray)
        return slots.spools[tray.slot]?.let { id -> spools().filter { it.id == id } }.orEmpty()
    }

    /** Has the plugin do [action] with [spool] in [slot]; it refuses during a print and for an empty tray. */
    private suspend fun act(printer: Int, action: String, spool: StockSpool, slot: String, more: JSONObject = JSONObject()) {
        val (unit, tray) = slot.split('-').map { it.toInt() }
        val params = more.put("ams_id", unit).put("tray_id", tray).put("spool_id", spool.id)
        api.call("POST", "printers/$printer/driver/action", JSONObject().put("action", action).put("params", params))
    }

    private suspend fun placeInSlot(slots: Slots, spool: StockSpool, slot: String, storage: String): List<StockSpool> {
        val old = slots.spools[slot]
        if (old == spool.id) return emptyList()
        // The plugin allows a spool in one slot only.
        slots.spools.entries.firstOrNull { it.value == spool.id }?.let { act(slots.printer, "remove_spool", spool, it.key) }
        act(slots.printer, "send_filament_to_tray", spool, slot, JSONObject().put("filament_data", JSONObject()))
        val out = spools().filter { it.id == old }
        // The plugin leaves the one it took out without a location.
        if (out.isNotEmpty()) locationId(storage)?.let { to -> out.forEach { move(it, to) } }
        return out
    }

    override suspend fun place(spool: StockSpool, tray: Tray, storage: String): List<StockSpool> {
        slots()?.let { return placeInSlot(it, spool, tray.slot, storage) }
        val out = spools().inTray(tray).filter { it.id != spool.id }
        if (out.isNotEmpty()) {
            val to = locationId(storage)
            out.forEach { move(it, to) }
        }
        move(spool, locationId(tray.location))
        return out
    }

    /** The id of the location called [name], made if there is none; null for no location. */
    private suspend fun locationId(name: String): Int? {
        if (name.isEmpty()) return null
        all("locations").firstOrNull { it.text("name").equals(name, ignoreCase = true) }?.let { return it.getInt("id") }
        return api.parsed(api.call("POST", "locations", JSONObject().put("name", name))) { JSONObject(it).getInt("id") }
    }

    private suspend fun move(spool: StockSpool, location: Int?) {
        api.call("POST", "spools/${spool.id}/move", JSONObject().put("location_id", location ?: JSONObject.NULL))
    }
}
