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

/** The Spoolman lab's settings: [url] is blank until set up; spools taken out of a tray are put in [storage]. */
data class SpoolmanSettings(val url: String = "", val linkFilament: Boolean = false, val storage: String = "Storage")

/** One of Spoolman's spools. [uids] are the stickers linked to the spool itself, [filamentUids] those of its filament. */
data class SpoolmanSpool(
    val id: Int, val filamentId: Int, val brand: String, val name: String, val material: String, val color: Int?,
    val nozzle: Int?, val size: Double?, val remaining: Double?, val location: String,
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
        val temp = nozzle?.takeIf { it in 150..400 }
        return tag.copy(
            minTemp = minOf(tag.minTemp, temp ?: tag.minTemp), maxTemp = maxOf(tag.maxTemp, temp ?: tag.maxTemp),
            grams = size?.let { g -> SpoolTag.WEIGHTS.minBy { abs(it - g) } } ?: tag.grams,
        )
    }

    private fun words(s: String) = s.lowercase().split(' ').filter { it.isNotEmpty() }.toSet()

    companion object {
        fun parse(o: JSONObject): SpoolmanSpool {
            val f = o.getJSONObject("filament")
            fun JSONObject.text(key: String) = if (isNull(key)) "" else optString(key).trim()
            fun JSONObject.number(key: String) = optDouble(key).takeUnless { it.isNaN() }
            fun JSONObject.uids() = optJSONArray("tags").objects().map { it.getString("uid") }.toSet()
            // A multi-colour filament has a list instead of one colour; either may end in an alpha byte.
            val hex = f.text("color_hex").ifEmpty { f.text("multi_color_hexes").substringBefore(',') }.removePrefix("#")
            return SpoolmanSpool(
                o.getInt("id"), f.getInt("id"), f.optJSONObject("vendor")?.text("name").orEmpty(), f.text("name"), f.text("material"),
                hexColor(hex.take(6)), f.number("settings_extruder_temp")?.toInt(), o.number("initial_weight") ?: f.number("weight"),
                o.number("remaining_weight"), o.text("location"), o.uids(), f.uids(),
            )
        }
    }
}

/** The spools a scanned sticker stands for: the one it's linked to, or every spool of the filament it's linked to. */
fun List<SpoolmanSpool>.withTag(uid: String) = filter { uid in it.uids }.ifEmpty { filter { uid in it.filamentUids } }

/** The spools Spoolman has in [tray]; more than one is a mistake in its data. */
fun List<SpoolmanSpool>.inTray(tray: Tray) = filter { it.location.equals(tray.location, ignoreCase = true) }

/** [Tray]'s location name in Spoolman, "Canvas 1" for A1; a second unit counts on from 5. */
val Tray.location get() = "Canvas ${canvasId * 4 + trayId + 1}"

/**
 * A sticker's hardware id as Spoolman stores it; null for a random one (four bytes starting 08), which phones and
 * bank cards make up anew on every read.
 */
fun tagUid(id: ByteArray): String? =
    id.takeUnless { it.isEmpty() || (it.size == 4 && it[0] == 8.toByte()) }?.joinToString("") { "%02X".format(it) }

/** What the user typed as a server address, as the base of its API; null when it isn't a web address. */
fun spoolmanUrl(typed: String): String? {
    val s = typed.trim().trimEnd('/').removeSuffix("/api/v1")
    val url = if ("://" in s) s else "http://$s"
    return url.takeIf { runCatching { Request.Builder().url(it) }.isSuccess }
}

/** Spoolman said no: [code] is the HTTP status, or 0 for an answer that isn't Spoolman's (a login page). */
class SpoolmanException(val code: Int, message: String) : IOException(message) {
    /** Something in front of Spoolman wants a login, or the address redirects (http to https). */
    val blocked get() = code == 0 || code in 300..399 || code == 401 || code == 403
}

/** What a sticker is linked to. */
data class TagTarget(val filament: Boolean, val id: Int) {
    val path get() = "${if (filament) "filament" else "spool"}/$id/tag"
}

/** The sticker already belongs to [holder]; null when Spoolman doesn't say to what. */
class TagTakenException(val holder: TagTarget?) : IOException("Tag already linked")

/** Spoolman's REST API at [base] (see [spoolmanUrl]). Linking stickers needs Spoolman 0.27. */
class Spoolman(http: OkHttpClient, private val base: String) {
    // Small JSON calls: one that hangs is given up on rather than left spinning.
    private val http = http.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()

    private suspend fun call(method: String, path: String, body: JSONObject? = null): String = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("$base/api/v1/$path").header("Accept", "application/json")
            .method(method, body?.toString()?.toRequestBody("application/json".toMediaType())).build()
        http.newCall(request).execute().use {
            val text = it.body.string()
            if (it.code == 409) throw TagTakenException(holder(text))
            if (!it.isSuccessful) throw SpoolmanException(it.code, "HTTP ${it.code}")
            text
        }
    }

    private fun holder(conflict: String): TagTarget? {
        val o = parsed(conflict, ::JSONObject)
        fun id(key: String) = o.optInt(key).takeIf { it > 0 }
        return id("spool_id")?.let { TagTarget(false, it) } ?: id("filament_id")?.let { TagTarget(true, it) }
    }

    /** An answer [parse] can't read means something other than Spoolman is answering. */
    private fun <T> parsed(text: String, parse: (String) -> T): T = try {
        parse(text)
    } catch (_: JSONException) {
        throw SpoolmanException(0, "Not Spoolman's answer")
    }

    suspend fun version(): String = parsed(call("GET", "info")) { JSONObject(it).getString("version") }

    /** Every spool that isn't archived. */
    suspend fun spools(): List<SpoolmanSpool> = parsed(call("GET", "spool")) { JSONArray(it).objects().map(SpoolmanSpool::parse) }

    /** Links sticker [uid] to [target], taking it off [from] first. Throws [TagTakenException] when something else holds it. */
    suspend fun link(uid: String, target: TagTarget, from: TagTarget? = null) {
        val body = JSONObject().put("uid", uid)
        if (from != null) call("DELETE", "${from.path}/$uid")
        try {
            call("POST", target.path, body)
        } catch (e: IOException) {
            // Put back what was there; if that fails too, the first failure is the one to report.
            if (from != null) orNull { call("POST", from.path, body) }
            throw e
        }
    }

    /**
     * Puts [spool] in [tray] and whatever else Spoolman had there in [storage]: print tools that book filament by
     * location need exactly one spool per tray. Returns the spools taken out.
     */
    suspend fun place(spool: SpoolmanSpool, tray: Tray, storage: String): List<SpoolmanSpool> {
        val out = spools().inTray(tray).filter { it.id != spool.id }
        out.forEach { move(it, storage) }
        move(spool, tray.location)
        return out
    }

    private suspend fun move(spool: SpoolmanSpool, location: String) {
        call("PATCH", "spool/${spool.id}", JSONObject().put("location", location))
    }
}
