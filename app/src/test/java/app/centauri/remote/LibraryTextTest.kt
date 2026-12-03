package app.centauri.remote

import android.app.Activity
import android.content.Intent
import android.content.res.Resources
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** What Files, the start form and History work out and say. */
@RunWith(RobolectricTestRunner::class)
class LibraryTextTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val res: Resources get() = app.resources

    private fun entry(path: String, outcome: Outcome, seconds: Long = 3600, timelapse: String = "") =
        HistoryEntry("t$path", path, "", 1_800_000_000, 1_800_000_000 + seconds, outcome, 1, 2, timelapseUrl = timelapse)

    @Test
    fun aStopWithAReasonIsAFailure() {
        assertEquals(Outcome.DONE, outcomeOf(1, 0))
        assertEquals(Outcome.FAILED, outcomeOf(2, 0))
        assertEquals(Outcome.FAILED, outcomeOf(3, 6))
        assertEquals(Outcome.STOPPED, outcomeOf(3, 0))
        assertEquals(Outcome.STOPPED, outcomeOf(0, 0))
    }

    @Test
    fun historyRowsSayHowEachJobEnded() {
        assertEquals("Mon · 1h", historyLine(res, entry("/local/a.gcode", Outcome.DONE), "Mon", "1h"))
        assertEquals("Mon · stopped at layer 1 of 2", historyLine(res, entry("/local/a.gcode", Outcome.STOPPED), "Mon", "1h"))
        val failed = entry("/local/a.gcode", Outcome.FAILED)
        assertEquals("Mon · failed at layer 1 of 2", historyLine(res, failed, "Mon", "1h"))
        assertEquals(
            "Mon · failed at layer 1 of 2 · The print came loose from the plate",
            historyLine(res, failed.copy(errorReason = 18), "Mon", "1h"),
        )
    }

    @Test
    fun aJobBegunBeforeTheClockWasSetHasNoDuration() {
        val e = entry("/local/a.gcode", Outcome.DONE)
        assertEquals(3600, e.durationS)
        assertEquals(600, e.copy(begin = 120, end = 720).durationS) // both from before the clock was set: the span is real
        assertNull(e.copy(begin = 120, end = 1_760_000_000).durationS) // would read "488888h 53m"
        assertNull(e.copy(end = e.begin - 5).durationS)
        assertEquals(Int.MAX_VALUE, e.copy(begin = 1_000_000_000, end = 9_000_000_000).durationS)
        assertEquals("Mon", historyLine(res, e, "Mon", null))
        // And it stays out of the totals.
        assertEquals(3600L, historyTotals(listOf(e, e.copy(begin = 120, end = 1_760_000_000))) { null }.seconds)
    }

    @Test
    fun aDeleteNamesWhatGoes() {
        val pla = "/local/ECC_0.4_benchy_Elegoo PLA+ _0.2_1h2m.gcode"
        val petg = "/local/ECC_0.4_benchy_Elegoo Rapid PETG _0.2_1h9m.gcode"
        // Two slices of one model are told apart by their profile.
        assertEquals("benchy · Elegoo PLA+ · 0.2 mm · 1h2m\nbenchy · Elegoo Rapid PETG · 0.2 mm · 1h9m", deleteList(res, listOf(pla, petg)))
        assertEquals("a", deleteList(res, listOf("/local/a.gcode")))
        val many = ('a'..'h').map { "/local/$it.gcode" }
        assertEquals("a\nb\nc\nd\ne\nand 3 more", deleteList(res, many))
        assertEquals("a\nb\nand 1 more", deleteList(res, many.take(3), max = 2))
    }

    @Test
    fun theFileBeingPrintedIsRecognised() {
        fun st(status: Int, file: String) = parseStatus(JSONObject().put("PrintInfo", JSONObject().put("Status", status).put("Filename", file)))
        val printing = st(PrintState.PRINTING, "benchy.gcode") // the status may name the file without its folder
        assertTrue(isPrinting("/local/benchy.gcode", printing))
        assertTrue(isPrinting("/local/benchy.gcode", st(PrintState.PAUSED, "/local/benchy.gcode")))
        assertFalse(isPrinting("/local/gear.gcode", printing))
        assertFalse(isPrinting("/local/benchy.gcode", st(PrintState.COMPLETE, "benchy.gcode")))
        assertFalse(isPrinting("/local/benchy.gcode", st(PrintState.PREHEATING, "")))
        assertFalse(isPrinting("/local/benchy.gcode", null))
    }

    @Test
    fun filesAndHistoryOnlyFollowWhatTheyRead() {
        fun st(json: String) = parseStatus(JSONObject(json))
        val a = st("""{"TempOfNozzle":200,"PrintInfo":{"Status":13,"Filename":"a.gcode","Progress":10}}""")
        val hotter = st("""{"TempOfNozzle":215,"PrintInfo":{"Status":13,"Filename":"a.gcode","Progress":11}}""")
        assertEquals(libraryKey(a), libraryKey(hotter)) // a temperature tick changes nothing for them
        assertFalse(libraryKey(a) == libraryKey(st("""{"PrintInfo":{"Status":9,"Filename":"a.gcode"}}""")))
        assertFalse(libraryKey(a) == libraryKey(st("""{"PrintInfo":{"Status":13,"Filename":"b.gcode"}}""")))
        assertFalse(libraryKey(a) == libraryKey(st("""{"PlatFormType":1,"PrintInfo":{"Status":13,"Filename":"a.gcode"}}""")))
        assertNull(libraryKey(null))
    }

    @Test
    fun filtersPickByOutcomeAndTimelapse() {
        val done = entry("/local/a.gcode", Outcome.DONE, timelapse = "http://p/v.mp4")
        val failed = entry("/local/b.gcode", Outcome.FAILED)
        val stopped = entry("/local/c.gcode", Outcome.STOPPED)
        val all = listOf(done, failed, stopped)
        assertEquals(all, all.filter { it.shownUnder(HistoryFilter.ALL) })
        assertEquals(listOf(done), all.filter { it.shownUnder(HistoryFilter.COMPLETED) })
        assertEquals(listOf(failed), all.filter { it.shownUnder(HistoryFilter.FAILED) })
        assertEquals(listOf(done), all.filter { it.shownUnder(HistoryFilter.TIMELAPSES) })
    }

    @Test
    fun totalsCountGramsOfCompletedJobsByFilament() {
        val pla = "/local/ECC_0.4_a_Elegoo PLA+ _0.2_1h.gcode"
        val petg = "/local/ECC_0.4_b_Elegoo Rapid PETG _0.2_1h.gcode"
        val entries = listOf(
            entry(pla, Outcome.DONE, 3600), entry(pla, Outcome.DONE, 1800), entry(petg, Outcome.FAILED, 600),
            entry("/local/plain.gcode", Outcome.DONE, 600), entry(petg, Outcome.DONE, -5),
        )
        val grams = mapOf(pla to 10.0, petg to 40.0, "/local/plain.gcode" to 99.0)
        val t = historyTotals(entries) { grams[it.path] }
        assertEquals(5, t.prints)
        assertEquals(6600L, t.seconds) // a negative span (clock jump) counts as none
        assertEquals(4, t.done)
        assertEquals(mapOf("Elegoo PLA+" to 20.0, "Elegoo Rapid PETG" to 40.0), t.grams)
        assertEquals(listOf("5 prints · 1h 50m · 80% successful", "Elegoo PLA+ 20 g · Elegoo Rapid PETG 40 g"), t.lines(res))

        // Unknown grams (0) leave the filament out; a total that rounds to "0 g" isn't shown; none known, no grams line.
        val asa = "/local/ECC_0.4_c_Elegoo ASA _0.2_1h.gcode"
        val tiny = "/local/ECC_0.4_d_Elegoo TPU _0.2_1h.gcode"
        val sparse = historyTotals(listOf(entry(asa, Outcome.DONE), entry(tiny, Outcome.DONE), entry(pla, Outcome.DONE))) {
            mapOf(asa to 0.0, tiny to 0.3, pla to 12.0)[it.path]
        }
        assertEquals(mapOf("Elegoo TPU" to 0.3, "Elegoo PLA+" to 12.0), sparse.grams)
        assertEquals("Elegoo PLA+ 12 g", sparse.lines(res)[1])
        assertEquals(1, historyTotals(listOf(entry(asa, Outcome.DONE))) { 0.0 }.lines(res).size)
        val none = historyTotals(listOf(entry(pla, Outcome.STOPPED))) { null }
        assertEquals(listOf("1 print · 1h 0m · 0% successful"), none.lines(res))
        assertEquals("0 prints · 0m · 0% successful", historyTotals(emptyList()) { null }.lines(res).single())
    }

    @Test
    fun theTrayHoldingTheFilesFilamentIsPicked() {
        val pla = Tray(0, 0, true, "PLA", "PLA", "", null)
        val plaPlus = Tray(0, 1, true, "PLA+", "PLA+", "", null)
        val petg = Tray(0, 2, true, "PETG", "Rapid PETG", "", null)
        val blank = Tray(0, 3, true, "", "", "", null)
        val loaded = listOf(pla, plaPlus, petg, blank)
        assertEquals(petg, matchingTray("Elegoo Rapid PETG", loaded))
        assertEquals(plaPlus, matchingTray("Elegoo PLA+", loaded)) // the longest type wins
        assertEquals(pla, matchingTray("elegoo pla", loaded))
        assertNull(matchingTray("TPU", loaded))
        assertNull(matchingTray(null, loaded))

        assertTrue(trayMismatch("TPU", loaded))
        assertFalse(trayMismatch("PETG", loaded))
        assertFalse(trayMismatch(null, loaded))
        assertFalse(trayMismatch("TPU", emptyList())) // no Canvas, or the Lab is off: nothing to warn about
    }

    @Test
    fun startChoicesRoundTripAndSummarise() {
        val c = StartChoices(1, autoLevel = true, timelapse = false)
        assertEquals(c, StartChoices.decode(c.encode()))
        assertNull(StartChoices.decode(null))
        assertNull(StartChoices.decode("1,true"))
        assertNull(StartChoices.decode("x,true,false"))
        assertEquals("Smooth · Auto leveling", c.summary(res))
        assertEquals("Textured · Timelapse", StartChoices(0, autoLevel = false, timelapse = true).summary(res))
    }

    @Test
    fun freeSpaceAndUsbFromTheAttributes() {
        assertTrue(freeSpace(app, JSONObject("""{"RemainingMemory":5300000000}"""))!!.endsWith("free on the printer"))
        assertNull(freeSpace(app, JSONObject("{}")))
        assertNull(freeSpace(app, null))
        assertTrue(usbConnected(JSONObject("""{"UsbDiskStatus":1}""")))
        assertFalse(usbConnected(JSONObject("""{"UsbDiskStatus":0}""")))
        assertFalse(usbConnected(null))
    }

    @Test
    fun aPrintStartsOnlyOnAnIdlePrinterAndOnlyAckZeroIsAccepted() {
        fun status(code: Int) = parseStatus(JSONObject().put("PrintInfo", JSONObject().put("Status", code)))
        assertEquals(R.string.blocked_offline, blockerFor(null))
        assertEquals(R.string.blocked_busy, blockerFor(status(PrintState.PRINTING)))
        assertEquals(R.string.blocked_busy, blockerFor(status(PrintState.PAUSED)))
        assertNull(blockerFor(status(PrintState.IDLE)))
        assertNull(blockerFor(status(PrintState.COMPLETE)))

        assertNull(startRefusal(res, 0))
        assertEquals("Printer refused to start (code 1)", startRefusal(res, 1))
        assertEquals("Printer refused to start (code -1)", startRefusal(res, -1)) // a reply without an Ack
    }

    @Test
    fun aTimelapseGoesToTheSystemPlayer() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get() // the app calls it from its Activity
        assertNull(playVideo(activity, "http://10.0.0.5/video/t1.mp4"))
        val sent = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, sent.action)
        assertEquals("video/*", sent.type)
        assertEquals("http://10.0.0.5/video/t1.mp4", sent.dataString)

        shadowOf(app).checkActivities(true) // no player installed
        assertEquals(R.string.no_video_player, playVideo(activity, "http://10.0.0.5/video/t1.mp4"))
        // The demo's timelapse has no video behind it: say so, without trying a player.
        shadowOf(app).checkActivities(false)
        assertEquals(R.string.demo_no_video, playVideo(activity, DEMO_TIMELAPSE_URL))
        assertNull(shadowOf(activity).nextStartedActivity)
    }
}
