package app.centauri.remote

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SpoolTagTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun encodesLikeElegoosOwnSpool() {
        // Pages 16–24 of "ELEGOO Black PLA 1.bin" in OpenCentauri/Elegoo-Tag-Library.
        val black = hex("36eeeeeeee0000000080766500000000000000ff00be00e60000000000af03e80036c800")
        assertArrayEquals(black, SpoolTag.of(0, color = 0x000000).encode())
        val petgCf = SpoolTag(1, 1, 0x123456, 240, 270, grams = 500).encode()
        assertEquals(listOf<Byte>(0x80.toByte(), 0x69, 0x84.toByte(), 0x71, 1, 1), petgCf.slice(8..13))
        assertEquals(listOf<Byte>(0x12, 0x34, 0x56), petgCf.slice(16..18))
        assertEquals(listOf<Byte>(0x01, 0xF4.toByte()), petgCf.slice(30..31))
    }

    @Test
    fun trayPicksTheMatchingSubtype() {
        fun tray(type: String, name: String, color: Int? = 0x2F6FB5) = Tray(0, 0, true, type, name, "ELEGOO", color)
        assertEquals(SpoolTag(1, 5, 0x2F6FB5, 230, 260), SpoolTag.forTray(tray("PETG", "Rapid PETG")))
        assertEquals("RAPID PETG", SpoolTag.forTray(tray("PETG", "Rapid PETG")).name)
        // Name unknown: the type names the subtype, then the family.
        assertEquals(SpoolTag.of(0, 1, 0x2F6FB5), SpoolTag.forTray(tray("PLA+", "Super PLA+")))
        assertEquals(SpoolTag.of(2, color = 0xFFFFFF), SpoolTag.forTray(tray("ABS-GF", "", null)))
        assertEquals(SpoolTag.of(13, color = 0x2F6FB5), SpoolTag.forTray(tray("PPA-CF", "")))
        assertEquals(SpoolTag.of(0, color = 0x2F6FB5), SpoolTag.forTray(tray("", "")))
    }

    /** An NTAG213: 45 pages, WRITE sets one, READ answers four. */
    private class FakeTag(val ignoreWrites: Boolean = false) {
        val mem = ByteArray(45 * 4)
        fun transceive(cmd: ByteArray): ByteArray {
            val page = cmd[1].toInt()
            return when (cmd[0]) {
                0xA2.toByte() -> { if (!ignoreWrites) cmd.copyInto(mem, page * 4, 2, 6); byteArrayOf(0x0A) }
                else -> ByteArray(16) { mem.getOrElse(page * 4 + it) { 0 } }
            }
        }
    }

    @Test
    fun writesPages16To24AndChecksThem() {
        val data = SpoolTag.of(0, 6, 0xFF3700).encode()
        val tag = FakeTag()
        writeSpoolTag(data, tag::transceive)
        assertArrayEquals(data, tag.mem.copyOfRange(64, 100))
        assertEquals(0, tag.mem.copyOfRange(100, 180).count { it != 0.toByte() })
        assertThrows(IllegalStateException::class.java) { writeSpoolTag(data, FakeTag(ignoreWrites = true)::transceive) }
    }
}
