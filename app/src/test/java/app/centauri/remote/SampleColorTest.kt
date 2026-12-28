package app.centauri.remote

import org.junit.Assert.assertEquals
import org.junit.Test

class SampleColorTest {
    private val orange = 0xFFFF7010.toInt()

    @Test
    fun ignoresGlareAndShadowInThePatch() {
        // One row in four is glare, one in four a shadow.
        val c = sampleColor(200, 200, 100, 100) { _, y -> when (y % 4) { 0 -> -1; 1 -> 0xFF200800.toInt(); else -> orange } }
        assertEquals(0xFF7010, c)
    }

    @Test
    fun readsOnlyAroundThePoint() =
        assertEquals(0xFF7010, sampleColor(200, 100, 150, 50) { x, _ -> if (x in 140..160) orange else 0 })

    @Test
    fun staysInsideThePhoto() {
        for ((x, y) in listOf(0 to 0, 199 to 99, -5 to 500)) {
            assertEquals(0xFF7010, sampleColor(200, 100, x, y) { px, py -> check(px in 0..199 && py in 0..99); orange })
        }
        assertEquals(0xFF7010, sampleColor(1, 1, 0, 0) { _, _ -> orange })
    }
}
