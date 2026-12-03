package app.centauri.remote

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class JpegSplitterTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun framesSplitAcrossChunksAndBoundaryJunk() {
        val frame1 = bytes(0xFF, 0xD8, 1, 2, 0xFF, 0xD9)
        val frame2 = bytes(0xFF, 0xD8, 3, 0xFF, 0xD9)
        val stream = "--boundary\r\nContent-Type: image/jpeg\r\n\r\n".toByteArray() + frame1 +
            "\r\n--boundary\r\n\r\n".toByteArray() + frame2
        val s = JpegSplitter()
        // Feed in 3-byte chunks so markers straddle chunk edges.
        val out = stream.toList().chunked(3).flatMap { c -> s.feed(c.toByteArray(), c.size) }
        assertEquals(2, out.size)
        assertArrayEquals(frame1, out[0])
        assertArrayEquals(frame2, out[1])
    }

    @Test
    fun oversizeFrameResyncs() {
        val s = JpegSplitter(maxFrame = 4)
        assertEquals(0, s.feed(bytes(0xFF, 0xD8, 1, 2, 3, 4, 5), 7).size)
        val ok = bytes(0xFF, 0xD8, 0xFF, 0xD9)
        assertArrayEquals(ok, s.feed(ok, 4).single())
    }

    @Test
    fun aFrameIsTheSameHoweverTheStreamIsChunked() {
        val frame = bytes(0xFF, 0xD8, 1, 0xFF, 0x00, 2, 3, 0xFF, 0xD9)
        val stream = bytes(9, 0xFF) + frame + bytes(0xD8, 7) + frame + bytes(0xFF)
        for (size in 1..stream.size) {
            val s = JpegSplitter()
            val out = stream.toList().chunked(size).flatMap { c -> s.feed(c.toByteArray(), c.size) }
            assertEquals("chunks of $size", 2, out.size)
            out.forEach { assertArrayEquals("chunks of $size", frame, it) }
        }
        // Only the first n bytes of a read buffer are the stream's.
        assertEquals(0, JpegSplitter().feed(frame, 4).size)
        // A frame over the cap is dropped across chunks too.
        val capped = JpegSplitter(maxFrame = 6)
        assertEquals(0, (capped.feed(frame, 5) + capped.feed(bytes(4, 5, 6, 0xFF, 0xD9), 5)).size)
    }
}
