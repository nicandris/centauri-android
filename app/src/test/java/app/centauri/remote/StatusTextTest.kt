package app.centauri.remote

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.res.Resources
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.graphics.Bitmap
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.MediaStore
import kotlinx.coroutines.runBlocking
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
import java.io.File
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** What the top bar and the Status screen say, and the finish-time helpers. */
@RunWith(RobolectricTestRunner::class)
class StatusTextTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val res: Resources get() = app.resources

    private fun status(print: Int, machine: Int = 0, file: String = "benchy.gcode", progress: Int = 36) = parseStatus(
        JSONObject().put("CurrentStatus", org.json.JSONArray().put(machine))
            .put("PrintInfo", JSONObject().put("Status", print).put("Filename", file).put("Progress", progress)),
    )

    @Test
    fun theSpeedIsNamedWhenItIsAPreset() {
        assertEquals("Sport · 130%", speedLabel(res, 130))
        assertEquals("Running at 115% speed", speedLabel(res, 115))
    }

    @Test
    fun theConnectionLineUnderThePrinterName() {
        assertEquals("Connecting…", connectionLine(res, connected = true, st = null))
        assertEquals("Connecting…", connectionLine(res, connected = false, st = null))
        assertEquals("Reconnecting…", connectionLine(res, connected = false, st = status(PrintState.PRINTING)))
        assertEquals("Printing · 36%", connectionLine(res, true, status(PrintState.PRINTING)))
        assertEquals("Complete", connectionLine(res, true, status(PrintState.COMPLETE)))
        assertEquals("Ready to print", connectionLine(res, true, status(PrintState.IDLE, file = "")))
        assertEquals("Auto leveling", connectionLine(res, true, status(PrintState.IDLE, machine = 5, file = "")))
    }

    @Test
    fun startUpStepsAndWhatToDo() {
        assertEquals(0, printStep(PrintState.PREHEATING))
        assertEquals(0, printStep(PrintState.PREHEATING_DONE))
        assertEquals(1, printStep(PrintState.AUTO_LEVELING))
        assertEquals(1, printStep(PrintState.LEVELING_DONE))
        assertNull(printStep(PrintState.PRINTING))
        assertEquals(R.string.todo_runout, whatToDo(3))
        assertEquals(R.string.todo_runout, whatToDo(45))
        assertEquals(R.string.todo_jam, whatToDo(6))
        assertEquals(R.string.todo_detached, whatToDo(18))
        listOf(1, 33, 34).forEach { assertEquals(R.string.todo_heat, whatToDo(it)) }
        assertEquals(R.string.todo_generic, whatToDo(null))
        assertEquals(R.string.todo_generic, whatToDo(99))
    }

    private val hhmm: (ZonedDateTime) -> String = { it.format(DateTimeFormatter.ofPattern("HH:mm")) }

    // A Monday.
    private fun at(hour: Int, minute: Int = 0) = ZonedDateTime.of(2026, 10, 19, hour, minute, 0, 0, ZoneOffset.UTC)

    @Test
    fun finishTimeIsRelativeWhenCloseAndNamesTheDayPastMidnight() {
        assertEquals("Finishes in 42m", finishWhen(res, at(10), 42 * 60 + 5, hhmm))
        assertEquals("Finishes in 1m", finishWhen(res, at(10), 20, hhmm))
        assertEquals("Finishes in 1m", finishWhen(res, at(10), -5, hhmm))
        assertEquals("Finishes 12:00", finishWhen(res, at(10), RELATIVE_ETA_S * 2, hhmm))
        assertEquals("Finishes 11:00", finishWhen(res, at(10), RELATIVE_ETA_S, hhmm))
        assertEquals("Finishes tomorrow 01:30", finishWhen(res, at(22), 3 * 3600 + 1800, hhmm))
        assertEquals("Finishes Wednesday 04:00", finishWhen(res, at(22), 30 * 3600, hhmm))
    }

    @Test
    fun noFinishTimeWithoutAnEstimateOrPastIt() {
        fun print(elapsed: Int, total: Int) = parseStatus(
            JSONObject().put("PrintInfo", JSONObject().put("Status", PrintState.PREHEATING).put("CurrentTicks", elapsed).put("TotalTicks", total)),
        ).print
        assertEquals(1200, remainingS(print(600, 1800)))
        assertNull(remainingS(print(0, 0))) // no estimate yet: not "Finishes in 1m"
        assertNull(remainingS(print(90, 0)))
        assertNull(remainingS(print(1800, 1800)))
        assertNull(remainingS(print(2000, 1800))) // running past its estimate
    }

    @Test
    fun aKeptCameraFrameSaysWhyItIsNotLive() {
        assertNull(cameraNote(connected = true, paused = false, problem = null, failing = false))
        assertEquals(R.string.camera_stream_failed, cameraNote(connected = true, paused = false, problem = null, failing = true))
        assertEquals(R.string.camera_unavailable, cameraNote(true, false, R.string.camera_unavailable, failing = true))
        assertEquals(R.string.conn_reconnecting, cameraNote(false, false, R.string.camera_unavailable, failing = true))
        // Paused on purpose: the frozen frame is what was asked for.
        assertNull(cameraNote(connected = false, paused = true, problem = null, failing = true))
        assertEquals(R.string.camera_missing, cameraNote(true, true, R.string.camera_missing, failing = false))
    }

    @Test
    fun theStopQuestionNamesTheJobOrJustThePrint() {
        assertEquals(R.string.stop_body, stopBody("benchy"))
        assertEquals(R.string.stop_body_unnamed, stopBody("")) // an error blanked the file name
        assertEquals("The print is cancelled and can't be resumed.", res.getString(stopBody("")))
    }

    @Test
    fun calendarAndAlarmAtTheFinish() {
        val cal = calendarIntent("benchy finishes", 1_000_000L)
        assertEquals(CalendarContract.Events.CONTENT_URI, cal.data)
        assertEquals(1_000_000L, cal.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, 0))
        assertEquals(1_900_000L, cal.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, 0))
        assertEquals("benchy finishes", cal.getStringExtra(CalendarContract.Events.TITLE))
        val alarm = alarmIntent("benchy finishes", at(23, 45))
        assertEquals(AlarmClock.ACTION_SET_ALARM, alarm.action)
        assertEquals(23, alarm.getIntExtra(AlarmClock.EXTRA_HOUR, 0))
        assertEquals(45, alarm.getIntExtra(AlarmClock.EXTRA_MINUTES, 0))
        assertEquals("benchy finishes", alarm.getStringExtra(AlarmClock.EXTRA_MESSAGE))
        // It rings at the next such time: a finish a day or more away would ring early.
        assertTrue(alarmFits(23 * 3600 + 59 * 60))
        assertFalse(alarmFits(24 * 3600))
    }

    private fun entry(path: String, begin: Long, outcome: Outcome = Outcome.DONE, reason: Int = 0) =
        HistoryEntry("t$begin", path, "", begin, begin + 60, outcome, 1, 2, errorReason = reason)

    @Test
    fun recentJobsAndTheLastOutcome() {
        val h = listOf(
            entry("/local/a.gcode", 9), entry("/local/b.gcode", 8), entry("/local/a.gcode", 7),
            entry("/local/c.gcode", 6), entry("/local/d.gcode", 5),
        )
        assertEquals(listOf("/local/a.gcode", "/local/b.gcode", "/local/c.gcode"), recentJobs(h).map { it.path })
        assertEquals(1, recentJobs(h, 1).size)
        assertEquals("Last print: a · Completed", lastOutcome(res, h[0]))
        assertEquals("Last print: a · Stopped", lastOutcome(res, entry("/local/a.gcode", 1, Outcome.STOPPED)))
        // A failure the printer gave no reason for still reads as one, as in History.
        assertEquals("Last print: a · Failed", lastOutcome(res, entry("/local/a.gcode", 1, Outcome.FAILED)))
        assertEquals(
            "Last print: a · The print came loose from the plate", lastOutcome(res, entry("/local/a.gcode", 1, Outcome.FAILED, reason = 18)),
        )
    }

    @Test
    fun theNotificationsStopAsksOnlyWhileTheCardOffersStop() {
        assertFalse(canStop(null))
        assertTrue(canStop(status(PrintState.PRINTING)))
        assertTrue(canStop(status(PrintState.PAUSED)))
        assertTrue(canStop(status(PrintState.ERROR, file = ""))) // the error card has its own Stop
        assertFalse(canStop(status(PrintState.IDLE, file = "")))
        assertFalse(canStop(status(PrintState.COMPLETE)))
        assertFalse(canStop(status(PrintState.STOPPED)))
        assertFalse(canStop(status(PrintState.STOPPING)))
    }

    @Test
    fun theFinishFrameShowsForItsJobAlsoOnceTheIdIsBlanked() {
        val frame = Bitmap.createBitmap(2, 2, Bitmap.Config.RGB_565)
        assertTrue(frame === finishFrameFor("t9" to frame, "t9"))
        assertTrue(frame === finishFrameFor("t9" to frame, ""))
        assertNull(finishFrameFor("t9" to frame, "t10"))
        assertNull(finishFrameFor(null, ""))
    }

    @Test
    fun zoomedPanStaysInsideThePicture() {
        assertEquals(0f, clampPan(30f, 1f, 200f))
        assertEquals(0f, clampPan(30f, 0.5f, 200f))
        assertEquals(50f, clampPan(80f, 1.5f, 200f))
        assertEquals(-50f, clampPan(-80f, 1.5f, 200f))
        assertEquals(20f, clampPan(20f, 1.5f, 200f))
    }

    @Test
    fun theStatusFileLivesUnderLocal() {
        assertEquals("/local/benchy.gcode", localPath("benchy.gcode"))
        assertEquals("/local/benchy.gcode", localPath("/local/benchy.gcode"))
        val demo = DemoPrinter(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        assertEquals("/local/benchy.gcode", demo.jobPath("benchy.gcode")) // stock firmware; Moonraker's is in MoonrakerClientTest
    }

    @Test
    fun aSavedFrameGoesToPicturesAndAFailedOneLeavesNothing() = runBlocking {
        val media = Robolectric.setupContentProvider(FakeMedia::class.java, MediaStore.AUTHORITY)
        val frame = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        assertTrue(saveFrame(app, frame, "centauri-1"))
        val (uri, insert) = media.inserts.single()
        assertEquals(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, uri)
        assertEquals("centauri-1.jpg", insert.getAsString(MediaStore.Images.Media.DISPLAY_NAME))
        assertEquals("Pictures/Centauri", insert.getAsString(MediaStore.Images.Media.RELATIVE_PATH))
        assertTrue(media.file!!.length() > 0)
        // Shown in the gallery only once written.
        assertEquals(0, media.updates.single().getAsInteger(MediaStore.Images.Media.IS_PENDING))
        assertEquals(0, media.deletes)

        // A storage error while writing: writing to whichever row the next insert gets fails.
        val full = object : java.io.OutputStream() { override fun write(b: Int) = throw java.io.IOException("full") }
        shadowOf(app.contentResolver).registerOutputStream(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, 2), full)
        assertFalse(saveFrame(app, frame, "centauri-2"))
        assertEquals(1, media.deletes)
        assertEquals(1, media.updates.size)
    }
}

/** MediaStore as far as [saveFrame] uses it: rows it was given, and the bytes written to them. */
class FakeMedia : ContentProvider() {
    val inserts = mutableListOf<Pair<Uri, ContentValues>>()
    val updates = mutableListOf<ContentValues>()
    var deletes = 0
    var file: File? = null

    override fun onCreate() = true
    override fun insert(uri: Uri, values: ContentValues?): Uri {
        inserts += uri to ContentValues(values)
        return ContentUris.withAppendedId(uri, inserts.size.toLong())
    }
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
        updates += ContentValues(values)
        return 1
    }
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 1.also { deletes++ }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(File.createTempFile("frame", ".jpg").also { it.deleteOnExit(); file = it }, ParcelFileDescriptor.MODE_WRITE_ONLY)
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
}
