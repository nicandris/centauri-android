package app.centauri.remote

// Elegoo Canvas spool tags: an NTAG213/215/216 sticker the Canvas reads to know a spool's filament.
// The layout matches the tags on Elegoo's own spools (dumps in OpenCentauri/Elegoo-Tag-Library);
// material and subtype codes come from Savion/elegoo-rfid-editor (MIT License, Copyright (c) 2026
// Savion). Elegoo's own guide (elegooofficial/ELEGOO-RFID-Tag-Guide) has the offsets wrong.

/** A filament family as the tag names it: [code] fills page 18, [subtypes] maps page 19's second byte to a name. */
class TagMaterial(val name: String, val code: Long, val minTemp: Int, val maxTemp: Int, val subtypes: Map<Int, String>)

/**
 * Family index (page 19's first byte) is the position in this list. Subtypes Savion found the
 * CC2 doesn't show are left out. Temperatures are only defaults for the form.
 */
val TAG_MATERIALS = listOf(
    TagMaterial(
        "PLA", 0x00807665, 190, 230,
        mapOf(
            0 to "PLA", 1 to "PLA+", 2 to "PLA Pro", 3 to "PLA Silk", 4 to "PLA-CF", 6 to "PLA Matte", 7 to "PLA Fluo",
            8 to "PLA Wood", 9 to "PLA Basic", 10 to "RAPID PLA+", 11 to "PLA Marble", 12 to "PLA Galaxy", 13 to "PLA Red Copper",
        ),
    ),
    TagMaterial(
        "PETG", 0x80698471, 230, 260,
        mapOf(0 to "PETG", 1 to "PETG-CF", 2 to "PETG-GF", 3 to "PETG Pro", 4 to "PETG Translucent", 5 to "RAPID PETG"),
    ),
    TagMaterial("ABS", 0x00656683, 240, 280, mapOf(0 to "ABS")),
    TagMaterial("TPU", 0x00848085, 220, 240, mapOf(0 to "TPU", 1 to "TPU 95A", 2 to "RAPID TPU 95A")),
    TagMaterial("PA", 0x00008065, 260, 300, mapOf(0 to "PA", 3 to "PAHT-CF")),
    TagMaterial("CPE", 0x00678069, 250, 270, mapOf(0 to "CPE")),
    TagMaterial("PC", 0x00008067, 260, 290, mapOf(0 to "PC", 2 to "PC-FR")),
    TagMaterial("PVA", 0x00808665, 190, 220, mapOf(0 to "PVA")),
    TagMaterial("ASA", 0x00658365, 240, 280, mapOf(0 to "ASA")),
    TagMaterial("BVOH", 0x42564F48, 190, 220, mapOf(0 to "BVOH")),
    TagMaterial("EVA", 0x00455641, 190, 220, mapOf(0 to "EVA")),
    TagMaterial("HIPS", 0x48495053, 230, 250, mapOf(0 to "HIPS")),
    TagMaterial("PP", 0x00005050, 220, 250, mapOf(0 to "PP")),
    TagMaterial("PPA", 0x00505041, 290, 320, mapOf(0 to "PPA")),
    TagMaterial("PPS", 0x00505053, 300, 340, mapOf(0 to "PPS")),
)

/** What a tag says: [material] indexes [TAG_MATERIALS], [subtype] is a key of its subtypes, [color] is 0xRRGGBB. */
data class SpoolTag(val material: Int, val subtype: Int, val color: Int, val minTemp: Int, val maxTemp: Int, val grams: Int = 1000) {
    val family get() = TAG_MATERIALS[material]
    val name get() = family.subtypes.getValue(subtype)

    /** Pages 16–24, laid out as on Elegoo's spools: 1.75 mm, maker "ELEGOO" (EE…), the same trailer. */
    fun encode(): ByteArray {
        val b = ByteArray(TAG_BYTES)
        fun put(at: Int, value: Long, size: Int) = repeat(size) { b[at + it] = (value shr (8 * (size - 1 - it))).toByte() }
        b[0] = 0x36
        put(1, 0xEEEEEEEE, 4)
        put(8, family.code, 4)
        b[12] = material.toByte()
        b[13] = subtype.toByte()
        put(16, color.toLong(), 3)
        b[19] = 0xFF.toByte()
        put(20, minTemp.toLong(), 2)
        put(22, maxTemp.toLong(), 2)
        put(28, 175, 2)
        put(30, grams.toLong(), 2)
        put(32, 0x0036C800, 4)
        return b
    }

    companion object {
        /**
         * What a tag's pages 16–24 say, so a spool's tag can be copied: null when its material code is none of
         * [TAG_MATERIALS]. An unknown subtype reads as the family's plain one.
         */
        fun decode(b: ByteArray): SpoolTag? {
            if (b.size < TAG_BYTES) return null
            fun get(at: Int, size: Int) = (0 until size).fold(0L) { v, i -> v shl 8 or (b[at + i].toLong() and 0xFF) }
            val material = TAG_MATERIALS.indexOfFirst { it.code == get(8, 4) }.takeIf { it >= 0 } ?: return null
            val subtype = (b[13].toInt() and 0xFF).takeIf { it in TAG_MATERIALS[material].subtypes } ?: 0
            return SpoolTag(material, subtype, get(16, 3).toInt(), get(20, 2).toInt(), get(22, 2).toInt(), get(30, 2).toInt())
        }

        /** The Canvas reads pages 0–44, so NTAG213 (45 pages) is the smallest tag that works. */
        const val FIRST_PAGE = 16
        const val TAG_BYTES = 36
        val WEIGHTS = listOf(1000, 750, 500, 250)

        fun of(material: Int, subtype: Int = 0, color: Int = 0xFFFFFF) =
            TAG_MATERIALS[material].let { SpoolTag(material, subtype, color, it.minTemp, it.maxTemp) }

        /** A tag for what the printer reports in a tray: its filament name, else its type; PLA when neither is known. */
        fun forTray(t: Tray): SpoolTag {
            val color = t.color ?: 0xFFFFFF
            for (wanted in listOf(t.name, t.type)) TAG_MATERIALS.forEachIndexed { i, m ->
                m.subtypes.entries.firstOrNull { it.value.equals(wanted, ignoreCase = true) }?.let { return of(i, it.key, color) }
            }
            // Longest name first, so "PPA-CF" is PPA, not PP.
            val family = TAG_MATERIALS.filter { t.type.startsWith(it.name, ignoreCase = true) }.maxByOrNull { it.name.length }
            return of(TAG_MATERIALS.indexOf(family).coerceAtLeast(0), color = color)
        }
    }
}

/** GET_VERSION's storage-size byte of an NTAG213, 215 and 216, to the last page that is user memory (NXP's data sheet). */
private val NTAG_LAST_USER_PAGE = mapOf(0x0F.toByte() to 39, 0x11.toByte() to 129, 0x13.toByte() to 225)

/**
 * Writes [data] from page [SpoolTag.FIRST_PAGE] with NTAG WRITE (A2) and reads it back with READ (30,
 * four pages per answer). Throws before writing anything when the tag isn't an NTAG213/215/216 or [data]
 * would run past its user memory, and when the tag refuses a page or reads back different: a locked
 * Elegoo tag or a tag pulled away too soon.
 */
fun writeSpoolTag(data: ByteArray, transceive: (ByteArray) -> ByteArray) {
    val pages = data.size / 4
    // Reader mode hands over any NFC-A tag near the phone. On another kind these pages can be someone's data or
    // the tag's lock and configuration bytes, so find where its user memory ends first. The capability container
    // (page 3: E1, version, data-area size in 8-byte units) says so on any formatted Type 2 tag, NTAG clones too,
    // which often don't answer GET_VERSION; an unformatted tag must be a real NTAG (GET_VERSION; byte 2 is 04).
    val cc = transceive(byteArrayOf(0x30, 3))
    val lastUserPage = if (cc.size >= 4 && cc[0] == 0xE1.toByte() && cc[2] != 0.toByte()) 3 + 2 * (cc[2].toInt() and 0xFF)
    else transceive(byteArrayOf(0x60)).takeIf { it.size == 8 && it[2] == 0x04.toByte() }?.let { NTAG_LAST_USER_PAGE[it[6]] }
        ?: error("Not an NTAG213, 215 or 216")
    check(SpoolTag.FIRST_PAGE + pages - 1 <= lastUserPage) { "The data doesn't fit the tag" }
    repeat(pages) { i -> val _ = transceive(byteArrayOf(0xA2.toByte(), (SpoolTag.FIRST_PAGE + i).toByte()) + data.copyOfRange(4 * i, 4 * i + 4)) }
    check(readSpoolTag(transceive, data.size).contentEquals(data)) { "The tag read back different data" }
}

/** [bytes] from page [SpoolTag.FIRST_PAGE] on, with READ (30), which answers four pages at a time. */
fun readSpoolTag(transceive: (ByteArray) -> ByteArray, bytes: Int = SpoolTag.TAG_BYTES): ByteArray =
    (0 until bytes / 4 step 4).flatMap { i -> transceive(byteArrayOf(0x30, (SpoolTag.FIRST_PAGE + i).toByte())).take(16) }
        .take(bytes).toByteArray()
