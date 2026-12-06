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
    fun decodesWhatItEncodesAndElegoosOwnSpool() {
        val black = hex("36eeeeeeee0000000080766500000000000000ff00be00e60000000000af03e80036c800")
        assertEquals(SpoolTag.of(0, color = 0x000000), SpoolTag.decode(black))
        val petgCf = SpoolTag(1, 1, 0x123456, 240, 270, grams = 500)
        assertEquals(petgCf, SpoolTag.decode(petgCf.encode()))
        // An unknown subtype is the family's plain one; an unknown material or a short read isn't a spool tag.
        assertEquals(SpoolTag.of(0, color = 0x000000), SpoolTag.decode(black.copyOf().also { it[13] = 99 }))
        assertEquals(null, SpoolTag.decode(ByteArray(36)))
        assertEquals(null, SpoolTag.decode(black.copyOf(20)))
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

    /** An NTAG213 unless told otherwise: 45 pages, GET_VERSION says which tag, WRITE sets one page, READ answers four. */
    private class FakeTag(
        val ignoreWrites: Boolean = false, val version: ByteArray? = byteArrayOf(0, 4, 4, 2, 1, 0, 0x0F, 3), pages: Int = 45,
    ) {
        val mem = ByteArray(pages * 4)
        var writes = 0
        fun transceive(cmd: ByteArray): ByteArray = when (cmd[0]) {
            // A tag without GET_VERSION (plain Ultralight, NTAG203) doesn't answer it.
            0x60.toByte() -> version ?: throw java.io.IOException("Transceive failed")
            0xA2.toByte() -> { writes++; if (!ignoreWrites) cmd.copyInto(mem, cmd[1] * 4, 2, 6); byteArrayOf(0x0A) }
            else -> ByteArray(16) { mem.getOrElse(cmd[1] * 4 + it) { 0 } }
        }
    }

    @Test
    fun writesPages16To24AndChecksThem() {
        val data = SpoolTag.of(0, 6, 0xFF3700).encode()
        val tag = FakeTag()
        writeSpoolTag(data, tag::transceive)
        assertArrayEquals(data, tag.mem.copyOfRange(64, 100))
        assertArrayEquals(data, readSpoolTag(tag::transceive))
        assertEquals(0, tag.mem.copyOfRange(100, 180).count { it != 0.toByte() })
        assertThrows(IllegalStateException::class.java) { writeSpoolTag(data, FakeTag(ignoreWrites = true)::transceive) }
    }

    @Test
    fun onlyAnNtag213To216IsWrittenAndOnlyWithinItsUserMemory() {
        val data = SpoolTag.of(0).encode()
        // NTAG210 (20 pages: 16–19 are its configuration), Ultralight EV1 (product type 03), and a bare NAK.
        val others = listOf(byteArrayOf(0, 4, 4, 1, 1, 0, 0x0B, 3), byteArrayOf(0, 4, 3, 1, 1, 0, 0x0F, 3), byteArrayOf(0))
        for (version in others) {
            val tag = FakeTag(version = version)
            assertThrows(IllegalStateException::class.java) { writeSpoolTag(data, tag::transceive) }
            assertEquals(0, tag.writes)
        }
        val silent = FakeTag(version = null)
        assertThrows(java.io.IOException::class.java) { writeSpoolTag(data, silent::transceive) }
        assertEquals(0, silent.writes)

        // A formatted clone that doesn't answer GET_VERSION: its capability container sizes it (NTAG213, 144 bytes).
        val clone = FakeTag(version = null).apply { byteArrayOf(0xE1.toByte(), 0x10, 0x12, 0).copyInto(mem, 12) }
        writeSpoolTag(data, clone::transceive)
        assertArrayEquals(data, clone.mem.copyOfRange(64, 100))
        // An Ultralight's container says 48 bytes, so pages 16–24 aren't its user memory.
        val ultralight = FakeTag(version = null).apply { byteArrayOf(0xE1.toByte(), 0x10, 0x06, 0).copyInto(mem, 12) }
        assertThrows(IllegalStateException::class.java) { writeSpoolTag(data, ultralight::transceive) }
        assertEquals(0, ultralight.writes)

        // Pages 16–40 would run into the NTAG213's lock bytes at page 40; the NTAG216 has room.
        val long = ByteArray(25 * 4) { 1 }
        val small = FakeTag()
        assertThrows(IllegalStateException::class.java) { writeSpoolTag(long, small::transceive) }
        assertEquals(0, small.writes)
        val big = FakeTag(version = byteArrayOf(0, 4, 4, 2, 1, 0, 0x13, 3), pages = 231)
        writeSpoolTag(long, big::transceive)
        assertArrayEquals(long, big.mem.copyOfRange(64, 164))
    }
}
