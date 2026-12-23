package app.centauri.remote

import android.graphics.Bitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Runs [SdcpClient] against a real local WebSocket server playing the printer. */
@RunWith(RobolectricTestRunner::class) // for decoding the job thumbnail
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SdcpClientTest {
    private val server = MockWebServer()
    private val executor = Executors.newSingleThreadExecutor()
    private val main = executor.asCoroutineDispatcher() // stands in for the app's main thread
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val received = CopyOnWriteArrayList<JSONObject>()
    private val sockets = CopyOnWriteArrayList<WebSocket>()

    /** What the fake printer does with each request; default: ignore it. */
    private var printer: (WebSocket, JSONObject) -> Unit = { _, _ -> }

    private lateinit var client: SdcpClient

    private fun upgrade(handshakeDelayS: Long = 0) = MockResponse.Builder().headersDelay(handshakeDelayS, TimeUnit.SECONDS)
        .webSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) { sockets += webSocket }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = JSONObject(text)
                received += frame
                printer(webSocket, frame)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null) // answer the close handshake so the server can stop
            }
        }).build()

    private fun newClient(
        ip: String = server.hostName, timeoutMs: Long = 300, pollMs: Long = 10_000, retryMs: Long = 1_000,
        http: OkHttpClient = OkHttpClient(),
    ) = SdcpClient(
        http, Printer("test", ip, "m1", ""), scope,
        wsPort = server.port, requestTimeoutMs = timeoutMs, statusPollMs = pollMs, videoOffGraceMs = 200, minRetryMs = retryMs,
    ).also { client = it }

    @Before
    fun setUp() {
        server.enqueue(upgrade())
        server.start()
        newClient()
    }

    @After
    fun tearDown() {
        runBlocking { withContext(main) { client.shutdown() } }
        scope.cancel()
        executor.shutdown()
        server.close()
    }

    private fun onMain(block: () -> Unit) = runBlocking { withContext(main) { block() } }

    private fun connect() = runBlocking {
        withContext(main) { client.start() }
        withTimeout(5_000) { client.connected.first { it } }
        waitFor("the server side") { sockets.size == server.requestCount }
    }

    /** Drops the printer's side of the current connection, like a network failure. */
    private fun drop() {
        waitFor("the server side") { sockets.size == server.requestCount }
        sockets.last().close(1001, "going away")
        waitFor("disconnect") { !client.connected.value }
    }

    private fun waitFor(what: String, check: () -> Boolean) = runBlocking {
        try {
            withTimeout(5_000) { while (!check()) delay(20) }
        } catch (_: Exception) {
            fail("timed out waiting for $what")
        }
    }

    private fun reply(ws: WebSocket, req: JSONObject, data: JSONObject) {
        val d = req.getJSONObject("Data")
        ws.send(JSONObject().put("Topic", "sdcp/response/m1").put("Data", JSONObject()
            .put("Cmd", d.getInt("Cmd")).put("RequestID", d.getString("RequestID")).put("Data", data)).toString())
    }

    private fun push(topic: String, body: JSONObject) = sockets.last().send(body.put("Topic", "sdcp/$topic/m1").toString())

    private var marks = 0

    /**
     * Waits until the client has handled everything pushed so far, by pushing a marker (a printer name)
     * after it: "nothing happened" is then checked after the message, not after a sleep it may outlast.
     */
    private fun settle() {
        val mark = "mark ${marks++}"
        push("attributes", JSONObject().put("Attributes", JSONObject().put("Name", mark)))
        waitFor("the marker") { client.name.value == mark }
    }

    private fun JSONObject.cmd() = getJSONObject("Data").getInt("Cmd")
    private fun JSONObject.payload() = getJSONObject("Data").getJSONObject("Data")
    private fun sent(cmd: Int) = received.filter { it.cmd() == cmd }.map { it.payload() }
    private fun videoCommands() = sent(CMD_VIDEO).map { it.getInt("Enable") }

    /** A printer that answers [cmd] with [data] and ignores everything else. */
    private fun answering(vararg replies: Pair<Int, String>) {
        val map = replies.toMap()
        printer = { ws, req -> map[req.cmd()]?.let { reply(ws, req, JSONObject(it)) } }
    }

    @Test
    fun repliesAreMatchedByRequestId() {
        answering(CMD_FILE_LIST to """{"Ack":0,"FileList":[{"name":"/local/a.gcode","type":1,"CreateTime":1,"FileSize":1,"TotalLayers":3}]}""")
        connect()
        val files = runBlocking { client.files() }
        assertEquals(listOf("/local/a.gcode"), files.map { it.path })
        runBlocking { client.files(STORAGE_USB) }
        assertEquals(listOf(STORAGE_LOCAL, STORAGE_USB), sent(CMD_FILE_LIST).map { it.getString("Url") })
        // The first things a fresh connection asks for.
        assertEquals(listOf(CMD_ATTRIBUTES, CMD_STATUS), received.take(2).map { it.cmd() })
    }

    @Test
    fun repliesArrivingOutOfOrderReachTheirOwnRequests() {
        val waiting = CopyOnWriteArrayList<JSONObject>()
        printer = { ws, req ->
            if (req.cmd() == CMD_FILE_LIST) {
                waiting += req
                // A reply to a request nobody here made answers neither of them.
                ws.send(JSONObject().put("Topic", "sdcp/response/m1").put("Data", JSONObject()
                    .put("Cmd", CMD_FILE_LIST).put("RequestID", "not ours")
                    .put("Data", JSONObject().put("FileList", JSONArray().put(JSONObject().put("name", "/stray.gcode").put("type", 1))))).toString())
                // Both lists are asked for before either is answered, the second one first.
                if (waiting.size == 2) waiting.reversed().forEach { r ->
                    reply(ws, r, JSONObject().put("Ack", 0).put("FileList", JSONArray().put(
                        JSONObject().put("name", r.payload().getString("Url") + "/a.gcode").put("type", 1))))
                }
            }
        }
        connect()
        val (local, usb) = runBlocking {
            val first = async { client.files(STORAGE_LOCAL) }
            val second = async { client.files(STORAGE_USB) }
            first.await() to second.await()
        }
        assertEquals(listOf("$STORAGE_LOCAL/a.gcode"), local.map { it.path })
        assertEquals(listOf("$STORAGE_USB/a.gcode"), usb.map { it.path })
    }

    @Test
    fun aSilentPrinterIsAnErrorNotACancellation() {
        connect()
        runBlocking {
            try {
                client.files()
                fail("expected a timeout")
            } catch (e: PrinterException) {
                assertEquals(R.string.err_timeout, e.messageRes)
            }
        }
    }

    @Test
    fun requestsWithoutAConnectionFailAtOnce() {
        newClient(ip = "not a host") // unusable address: never connects, never crashes
        onMain { client.start() }
        runBlocking {
            try {
                client.history()
                fail("expected not connected")
            } catch (e: PrinterException) {
                assertEquals(R.string.err_not_connected, e.messageRes)
            }
        }
        onMain { client.reconnect() }
        assertFalse(client.connected.value)
    }

    @Test
    fun nothingIsSentWhileTheConnectionIsStillOpening() {
        // OkHttp would queue frames on a socket mid-handshake and call them sent; a tap then does
        // nothing, or lands seconds later, with no "not sent" for the user.
        val slow = MockWebServer().apply { enqueue(upgrade(handshakeDelayS = 2)); start() }
        client = SdcpClient(OkHttpClient(), Printer("test", slow.hostName, "m1", ""), scope, wsPort = slow.port, requestTimeoutMs = 5_000)
        onMain { client.start() }
        onMain { assertFalse(client.pause()) }
        runBlocking {
            val started = System.nanoTime()
            try {
                client.files()
                fail("expected not connected")
            } catch (e: PrinterException) {
                assertEquals(R.string.err_not_connected, e.messageRes)
            }
            assertTrue("failed fast", System.nanoTime() - started < 1_000_000_000L)
        }
        onMain { client.shutdown() }
        slow.close()
    }

    @Test
    fun aReplyWithoutDataFailsItsRequestAtOnce() {
        printer = { ws, req ->
            val d = req.getJSONObject("Data")
            ws.send(JSONObject().put("Topic", "sdcp/response/m1").put("Data", JSONObject()
                .put("Cmd", d.getInt("Cmd")).put("RequestID", d.getString("RequestID")).put("Data", JSONObject.NULL)).toString())
        }
        newClient(timeoutMs = 30_000)
        connect()
        runBlocking {
            val started = System.nanoTime()
            try {
                client.files()
                fail("expected a bad reply")
            } catch (e: PrinterException) {
                assertEquals(R.string.err_bad_reply, e.messageRes)
            }
            assertTrue("failed fast", System.nanoTime() - started < 5_000_000_000L)
        }
    }

    @Test
    fun reconnectBackoffDoublesUpToThirtySeconds() {
        assertEquals(2_000L, nextRetryMs(1_000))
        assertEquals(30_000L, nextRetryMs(16_000))
        assertEquals(30_000L, nextRetryMs(30_000))
    }

    @Test
    fun aDroppedConnectionFailsPendingRequestsAtOnce() {
        printer = { ws, req -> if (req.cmd() == CMD_HISTORY) ws.close(1001, "going away") }
        newClient(timeoutMs = 30_000)
        connect()
        runBlocking {
            val started = System.nanoTime()
            try {
                client.history()
                fail("expected the request to fail")
            } catch (e: PrinterException) {
                assertEquals(R.string.err_lost, e.messageRes)
            }
            assertTrue("failed fast", System.nanoTime() - started < 5_000_000_000L)
        }
    }

    /** Like the app's Main.immediate: a failed waiter resumes inline and removes itself from the pending map. */
    @Test
    fun shutdownFailsEveryWaitingRequestWhenWaitersResumeInline() {
        val inline = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        client = SdcpClient(OkHttpClient(), Printer("test", server.hostName, "m1", ""), inline, wsPort = server.port, requestTimeoutMs = 30_000)
        client.start()
        runBlocking { withTimeout(5_000) { client.connected.first { it } } } // requests need a connection to wait on
        val waiting = List(3) { inline.async { runCatching { client.files() } } }
        client.shutdown()
        val errors = runBlocking { waiting.awaitAll() }.map { (it.exceptionOrNull() as PrinterException).messageRes }
        assertEquals(List(3) { R.string.err_lost }, errors)
        inline.cancel()
    }

    @Test
    fun reconnectsAfterADropAndOnRequest() {
        server.enqueue(upgrade())
        server.enqueue(upgrade())
        connect()
        onMain { client.reconnect() } // already connected: nothing to do
        assertEquals(1, server.requestCount)
        drop()
        onMain { client.reconnect() } // skip the backoff
        waitFor("reconnect") { client.connected.value }
        drop()
        waitFor("backoff retry") { client.connected.value } // connecting reset the backoff: 1 s
        assertEquals(3, server.requestCount)
    }

    @Test
    fun theBackoffGrowsWithEachFailedRetryAndStartsOverOnceConnected() {
        newClient(retryMs = 100)
        connect()
        // The printer refuses three reconnects, then is back.
        repeat(3) { server.enqueue(MockResponse.Builder().code(503).build()) }
        server.enqueue(upgrade())
        server.enqueue(upgrade())
        fun attempt(n: Int): Long {
            waitFor("connection attempt $n") { server.requestCount >= n }
            return System.nanoTime() / 1_000_000
        }
        drop()
        val firstRetry = attempt(2)
        val connectedAgain = attempt(5)
        // Retries wait 100, 200, 400 and 800 ms: 1.4 s between the first and the fourth. Without the doubling it's 0.3 s.
        assertTrue("backed off for ${connectedAgain - firstRetry} ms", connectedAgain - firstRetry >= 1_000)
        waitFor("reconnect") { client.connected.value && sockets.size == 2 }

        // Connected again: the next drop starts over at 100 ms instead of carrying on at 1.6 s.
        val dropped = System.nanoTime() / 1_000_000
        sockets.last().close(1001, "going away")
        val retry = attempt(6)
        assertTrue("retried after ${retry - dropped} ms", retry - dropped < 1_000)
        waitFor("the last reconnect") { client.connected.value && sockets.size == 3 }
    }

    @Test
    fun startAndStopAreRefCountedAndThePollerAsksForStatus() {
        newClient(pollMs = 50)
        connect()
        onMain { client.start() }
        waitFor("a status poll") { sent(CMD_STATUS).size >= 3 }
        onMain { client.stop() }
        assertTrue(client.connected.value)
        onMain { client.stop() }
        assertFalse(client.connected.value)
        onMain { client.stop(); client.reconnect() } // extra stop, and reconnect while not running
        assertFalse(client.connected.value)
    }

    @Test
    fun controlCommandsCarryClampedValues() {
        connect()
        onMain {
            assertTrue(client.pause() && client.resume() && client.stopPrint() && client.home("XYZ"))
            client.setSpeed(500); client.setNozzle(-1); client.setBed(200); client.setFans(150, 50, -5); client.setLight(true)
            client.setSpeed(10); client.setNozzle(999); client.setBed(-5) // the other end of each range
        }
        waitFor("all commands") { sent(CMD_CONTROL).size == 8 }
        assertEquals(1, sent(CMD_PAUSE).size)
        assertEquals(1, sent(CMD_RESUME).size)
        assertEquals(1, sent(CMD_STOP).size)
        assertEquals("XYZ", sent(CMD_HOME)[0].getString("Axis"))
        val control = sent(CMD_CONTROL)
        assertEquals(160, control[0].getInt("PrintSpeedPct"))
        assertEquals(0, control[1].getInt("TempTargetNozzle"))
        assertEquals(110, control[2].getInt("TempTargetHotbed"))
        assertEquals("""{"ModelFan":100,"AuxiliaryFan":50,"BoxFan":0}""", control[3].getJSONObject("TargetFanSpeed").toString())
        assertEquals(1, control[4].getJSONObject("LightStatus").getInt("SecondLight"))
        assertEquals("[0,0,0]", control[4].getJSONObject("LightStatus").getJSONArray("RgbLight").toString())
        assertEquals(50, control[5].getInt("PrintSpeedPct"))
        assertEquals(320, control[6].getInt("TempTargetNozzle"))
        assertEquals(0, control[7].getInt("TempTargetHotbed"))
    }

    @Test
    fun theHeadIsNotHomedOrMovedUnderARunningPrint() {
        connect()
        push("status", JSONObject().put("Status", JSONObject().put("PrintInfo", JSONObject().put("Status", PrintState.PRINTING))))
        waitFor("the status") { client.status.value?.idle == false }
        onMain { assertFalse(client.home("XYZ") || client.jog("Z", -10.0)) }
    }

    @Test
    fun jogIsCappedAndPreheatAndFeedCommandsGoOut() {
        connect()
        onMain { assertTrue(client.jog("Z", -50.0) && client.jog("X", 0.1) && client.skipPreheat() && client.stopFeed()) }
        waitFor("all commands") { sent(CMD_MOVE).size == 2 && sent(CMD_STOP_FEED).size == 1 }
        val moves = sent(CMD_MOVE)
        assertEquals("Z", moves[0].getString("Axis"))
        assertEquals(-10.0, moves[0].getDouble("Step"), 0.0)
        assertEquals(0.1, moves[1].getDouble("Step"), 0.0)
        assertEquals(1, sent(CMD_SKIP_PREHEAT).size)
    }

    @Test
    fun managementCallsReportWhatThePrinterAccepted() {
        val thumb = "http://${server.hostName}/t.png"
        answering(
            CMD_RENAME_PRINTER to """{"Ack":0}""",
            CMD_DELETE_FILES to """{"Ack":0,"ErrData":["/local/a.gcode"]}""",
            CMD_DELETE_HISTORY to """{"Ack":0}""",
            CMD_FILE_INFO to """{"FileInfo":{"Thumbnail":"$thumb","EstTime":60,"EstWeight":1.5,"TotalLayers":9}}""",
            CMD_START to """{"Ack":0}""",
            CMD_HISTORY to """{"Ack":0,"HistoryData":["t1"]}""",
            CMD_TASK_DETAILS to """{"HistoryDetailList":[{"TaskId":"t1","TaskName":"/local/a.gcode","TaskStatus":2,"ErrorStatusReason":6,"Thumbnail":"http://elsewhere.example/t.png",
                "TimeLapseVideoStatus":1,"TimeLapseVideoUrl":"http://elsewhere.example/t.mp4"}]}""",
        )
        connect()
        runBlocking {
            assertTrue(client.renamePrinter("Shop"))
            assertEquals("Shop", client.name.value)
            assertFalse(client.deleteFiles(listOf("/local/a.gcode")))
            assertTrue(client.deleteHistory(listOf("t1")))
            assertEquals(FileInfo(thumb, 60, 1.5, 9), client.fileInfo("/local/a.gcode"))
            assertEquals(0, client.startPrint("/local/a.gcode", true, false, 1))
            assertEquals(listOf("t1"), client.history().map { it.taskId })
            assertEquals("", client.history()[0].thumbnail) // another host: not fetched
            assertEquals("", client.history()[0].timelapseUrl) // nor handed to a player
            assertEquals(6, client.taskDetails("t1")!!.errorReason)
            assertNull(client.taskDetails("other"))
        }
        val start = sent(CMD_START)[0]
        assertEquals(1, start.getInt("Calibration_switch"))
        assertEquals(0, start.getInt("Tlp_Switch"))
        assertEquals(1, start.getInt("PrintPlatformType"))

        answering(CMD_RENAME_PRINTER to """{"Ack":1}""", CMD_HISTORY to """{"Ack":0,"HistoryData":[]}""")
        runBlocking {
            assertFalse(client.renamePrinter("Nope"))
            assertEquals("Shop", client.name.value)
            assertEquals(emptyList<HistoryEntry>(), client.history())
        }
        answering(CMD_HISTORY to """{"Ack":0}""")
        runBlocking { assertEquals(emptyList<HistoryEntry>(), client.history()) }
    }

    @Test
    fun theStatusCardsHistoryAsksForDetailsOnlyWhenTheJobsChanged() {
        var ids = """["t1"]"""
        printer = { ws, req ->
            when (req.cmd()) {
                CMD_HISTORY -> reply(ws, req, JSONObject("""{"Ack":0,"HistoryData":$ids}"""))
                CMD_TASK_DETAILS -> reply(ws, req, JSONObject().put("HistoryDetailList", JSONArray(
                    req.payload().getJSONArray("Id").let { a -> (0 until a.length()).map { JSONObject().put("TaskId", a.getString(it)) } },
                )))
            }
        }
        connect()
        runBlocking {
            assertEquals(listOf("t1"), client.history(cached = true).map { it.taskId })
            assertEquals(listOf("t1"), client.history(cached = true).map { it.taskId })
            assertEquals(1, sent(CMD_TASK_DETAILS).size)
            client.history() // History itself always asks
            assertEquals(2, sent(CMD_TASK_DETAILS).size)
            ids = """["t2","t1"]"""
            assertEquals(setOf("t1", "t2"), client.history(cached = true).map { it.taskId }.toSet())
            assertEquals(3, sent(CMD_TASK_DETAILS).size)
        }
    }

    @Test
    fun videoUrlFollowsThePrintersReplyAndALateOffIsIgnored() {
        var url = ""
        val fallback = "http://${server.hostName}:$VIDEO_PORT/video"
        printer = { ws, req -> if (req.cmd() == CMD_VIDEO) reply(ws, req, JSONObject().put("Ack", 0).put("VideoUrl", url)) }
        connect()
        for ((given, expected) in listOf(
            "${server.hostName}:3032/video" to "http://${server.hostName}:3032/video",
            "https://${server.hostName}/cam" to "https://${server.hostName}/cam",
            "http://elsewhere.example/video" to fallback, // only the printer itself
            "" to fallback,
        )) {
            url = given
            onMain { client.video(true) }
            waitFor("video url $expected") { client.videoUrl.value == expected }
            onMain { client.video(false) }
            waitFor("video off") { client.videoUrl.value == null && videoCommands().last() == 0 }
        }
        onMain { client.video(false) } // no viewers left: nothing to release
        assertNull(client.videoUrl.value)
    }

    @Test
    fun videoHandOverDoesNotToggleTheStreamAndShutdownReleasesIt() {
        connect()
        runBlocking {
            // A view handing the stream to another (entering fullscreen) within the grace period.
            withContext(main) { client.video(true); client.video(false); client.video(true) }
            delay(500)
            assertEquals(listOf(1), videoCommands())
            withContext(main) { client.shutdown() }
            withTimeout(5_000) { while (videoCommands() != listOf(1, 0)) delay(20) }
        }
    }

    @Test
    fun aRefusedVideoRequestSaysSoAndOtherPrintersAreIgnored() {
        printer = { ws, req -> if (req.cmd() == CMD_VIDEO) reply(ws, req, JSONObject().put("Ack", 1)) }
        connect()
        onMain { client.video(true) }
        waitFor("refusal") { client.videoProblem.value == R.string.camera_unavailable }
        // Another printer now on this address (another mainboard id): its messages don't count.
        sockets.last().send(JSONObject().put("Topic", "sdcp/status/other")
            .put("Status", JSONObject().put("PrintInfo", JSONObject().put("Status", 13))).toString())
        settle()
        assertNull(client.status.value)
        push("status", JSONObject().put("Status", JSONObject().put("PrintInfo", JSONObject().put("Status", 13))))
        waitFor("status") { client.status.value != null }
        // Letting go forgets it: a later start mustn't show the old job.
        onMain { client.shutdown() }
        assertNull(client.status.value)
    }

    @Test
    fun videoStaysOnWhileAnyViewerIsLeft() {
        connect()
        runBlocking {
            withContext(main) { client.video(true); client.video(true) } // two views (status and fullscreen)
            withContext(main) { client.video(false) }
            delay(500) // past the grace period
            assertEquals(listOf(1), videoCommands())
            withContext(main) { client.video(false) }
            withTimeout(5_000) { while (videoCommands() != listOf(1, 0)) delay(20) }
            withContext(main) { client.video(false) } // an extra release changes nothing
            delay(500)
            assertEquals(listOf(1, 0), videoCommands())
        }
    }

    @Test
    fun aVideoRefusalClearsOnceARequestSucceedsAndNoCameraIsWordedApart() {
        var ack = 1
        printer = { ws, req ->
            if (req.cmd() == CMD_VIDEO && req.payload().getInt("Enable") == 1) reply(ws, req, JSONObject().put("Ack", ack))
        }
        connect()
        onMain { client.video(true) }
        waitFor("no free slot") { client.videoProblem.value == R.string.camera_unavailable }
        assertNull(client.videoUrl.value)
        ack = 0
        onMain { client.video(false) } // pause, then play again
        waitFor("video off") { videoCommands().lastOrNull() == 0 }
        onMain { client.video(true) }
        waitFor("video on") { client.videoUrl.value != null }
        assertNull(client.videoProblem.value)
        ack = 2
        onMain { client.video(false) }
        waitFor("video off again") { videoCommands().count { it == 0 } == 2 }
        onMain { client.video(true) }
        waitFor("no camera") { client.videoProblem.value == R.string.camera_missing }
        assertNull(client.videoUrl.value)
        onMain { client.shutdown() }
        assertNull(client.videoProblem.value)
    }

    @Test
    fun onlyAnotherMainboardsIdIsIgnored() {
        connect()
        fun status(topic: String, layer: Int) = sockets.last().send(JSONObject().put("Topic", topic)
            .put("Status", JSONObject().put("PrintInfo", JSONObject().put("CurrentLayer", layer))).toString())
        status("sdcp/status", 1) // no id
        waitFor("a topic without an id") { client.status.value?.print?.layer == 1 }
        status("sdcp/status/", 2) // empty id
        waitFor("an empty id") { client.status.value?.print?.layer == 2 }
        status("sdcp/status/other", 3)
        settle()
        assertEquals(2, client.status.value?.print?.layer)
    }

    @Test
    fun videoAskedForBeforeConnectingIsRequestedOnConnect() {
        onMain { client.video(true) }
        connect()
        // The first "on" had no socket to go out on; the fresh connection sends it.
        waitFor("video on") { videoCommands() == listOf(1) }
    }

    @Test
    fun statusNameAndTheCurrentJobsThumbnail() {
        val png = Buffer().write(image(64, 64))
        server.enqueue(MockResponse.Builder().body(png).build())
        server.enqueue(MockResponse.Builder().code(404).build())
        val thumb = server.url("/thumb.png").toString()
        printer = { ws, req ->
            if (req.cmd() == CMD_TASK_DETAILS) reply(ws, req, JSONObject().put("HistoryDetailList", JSONArray()
                .put(JSONObject().put("TaskId", "other").put("Thumbnail", "x"))
                .put(JSONObject().put("TaskId", req.payload().getJSONArray("Id").getString(0)).put("Thumbnail", thumb))))
        }
        connect()
        push("attributes", JSONObject().put("Attributes", JSONObject().put("Name", "Shop")))
        waitFor("name") { client.name.value == "Shop" }
        push("attributes", JSONObject().put("Name", " ")) // blank names don't overwrite
        sockets.last().send("not json")
        push("unknown", JSONObject())
        push("response", JSONObject()) // no Data
        push("response", JSONObject().put("Data", JSONObject())) // no inner Data

        push("status", JSONObject().put("Status", JSONObject().put("PrintInfo", JSONObject().put("TaskId", "t1").put("Status", 13))))
        waitFor("thumbnail") { client.thumbnail.value != null }
        assertEquals(PrintState.PRINTING, client.status.value!!.print.status)
        assertEquals(64, client.thumbnail.value!!.width)

        // A new job drops the old picture; this one's thumbnail fails to load and stays empty.
        push("status", JSONObject().put("Status", JSONObject().put("PrintInfo", JSONObject().put("TaskId", "t2"))))
        waitFor("second thumbnail request") { server.requestCount == 3 }
        assertNull(client.thumbnail.value)
        push("status", JSONObject().put("Status", JSONObject())) // no job: no details request
        assertEquals("Shop", client.name.value)
        assertEquals(2, sent(CMD_TASK_DETAILS).size)
    }

    @Test
    fun aFailedThumbnailIsRetriedOnTheNextPoll() {
        server.enqueue(MockResponse.Builder().code(503).build())
        server.enqueue(MockResponse.Builder().body(Buffer().write(image(16, 16))).build())
        val thumb = server.url("/thumb.png").toString()
        printer = { ws, req ->
            if (req.cmd() == CMD_TASK_DETAILS) reply(ws, req, JSONObject().put("HistoryDetailList", JSONArray()
                .put(JSONObject().put("TaskId", req.payload().getJSONArray("Id").getString(0)).put("Thumbnail", thumb))))
        }
        newClient(pollMs = 100)
        connect()
        push("status", JSONObject().put("Status", JSONObject().put("PrintInfo", JSONObject().put("TaskId", "t1"))))
        waitFor("the retried thumbnail") { client.thumbnail.value != null }
        assertEquals(3, server.requestCount) // socket, failed download, retry
        runBlocking { delay(300) }
        assertEquals(2, sent(CMD_TASK_DETAILS).size) // loaded: no more lookups
    }

    @Test
    fun aJobWithoutAThumbnailIsAskedAboutOncePerConnection() {
        printer = { ws, req -> if (req.cmd() == CMD_TASK_DETAILS) reply(ws, req, JSONObject().put("Ack", 0).put("HistoryDetailList", JSONArray())) }
        server.enqueue(upgrade())
        newClient(pollMs = 50)
        connect()
        push("status", JSONObject().put("Status", JSONObject().put("PrintInfo", JSONObject().put("TaskId", "t1"))))
        runBlocking { delay(500) } // ten polls
        assertEquals(1, sent(CMD_TASK_DETAILS).size)
        drop()
        onMain { client.reconnect() }
        waitFor("a fresh lookup after the reconnect") { sent(CMD_TASK_DETAILS).size == 2 }
    }

    @Test
    fun historyRepliesDontTouchTheJobThumbnail() {
        server.enqueue(MockResponse.Builder().body(Buffer().write(image(8, 8))).build())
        var lookups = 0
        printer = { ws, req ->
            when (req.cmd()) {
                CMD_HISTORY -> reply(ws, req, JSONObject("""{"Ack":0,"HistoryData":["t1"]}"""))
                // The job's own lookup (the first) goes unanswered; the history fetch is answered.
                CMD_TASK_DETAILS -> if (lookups++ > 0) reply(ws, req, JSONObject(
                    """{"HistoryDetailList":[{"TaskId":"t1","Thumbnail":"${server.url("/never.png")}"}]}"""))
            }
        }
        connect()
        push("status", JSONObject().put("Status", JSONObject().put("PrintInfo", JSONObject().put("TaskId", "t1"))))
        waitFor("the job's lookup") { lookups == 1 }
        runBlocking { assertEquals(1, client.history().size) }
        runBlocking { delay(300) }
        assertNull(client.thumbnail.value) // the history reply didn't start a download
    }

    @Test
    fun aNewJobCancelsTheOldThumbnailDownload() {
        server.enqueue(MockResponse.Builder().body(Buffer().write(image(8, 8))).headersDelay(1, TimeUnit.SECONDS).build())
        val thumb = server.url("/slow.png").toString()
        printer = { ws, req ->
            if (req.cmd() == CMD_TASK_DETAILS) reply(ws, req, JSONObject().put("HistoryDetailList", JSONArray()
                .put(JSONObject().put("TaskId", req.payload().getJSONArray("Id").getString(0)).put("Thumbnail", thumb))))
        }
        val cancelled = CopyOnWriteArrayList<String>()
        newClient(http = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun canceled(call: Call) { cancelled += call.request().url.toString() }
        }).build())
        connect()
        push("status", JSONObject().put("Status", JSONObject().put("PrintInfo", JSONObject().put("TaskId", "t1"))))
        waitFor("the slow download") { server.requestCount == 2 }
        push("status", JSONObject().put("Status", JSONObject()))
        waitFor("the job to clear") { client.status.value?.print?.taskId == "" }
        // Dropped, not just kept off the screen by the newer job.
        waitFor("the old download to be cancelled") { thumb in cancelled }
        runBlocking { delay(1_500) } // the old download would have landed by now
        assertNull(client.thumbnail.value)
    }

    @Test
    fun canvasTraysFollowTheStatusAndAChosenTrayGoesIntoTheSlotMap() {
        var active = 0
        printer = { ws, req ->
            when (req.cmd()) {
                CMD_CANVAS -> reply(ws, req, JSONObject("""{"Ack":0,"active_canvas_id":0,"active_tray_id":$active,"canvas_list":[
                    {"canvas_id":0,"connected":1,"tray_list":[{"tray_id":0,"status":1},{"tray_id":1,"status":1}]}]}"""))
                CMD_START -> reply(ws, req, JSONObject("""{"Ack":0}"""))
            }
        }
        newClient(pollMs = 50)
        connect()
        push("status", JSONObject().put("Status", JSONObject()))
        settle() // the status was handled…
        onMain { client.pause() }
        waitFor("a later command") { sent(CMD_PAUSE).isNotEmpty() } // …and anything it sent would have arrived first
        assertEquals(0, sent(CMD_CANVAS).size) // no Canvas, never asked
        assertNull(client.canvas.value)

        push("status", JSONObject().put("Status", JSONObject().put("AmsConnectStatus", 1)))
        waitFor("trays") { client.canvas.value?.trays?.size == 2 }
        active = 1 // the poll picks up the tray change
        waitFor("tray change") { client.canvas.value?.activeTray == 1 }

        val tray = client.canvas.value!!.trays[1]
        runBlocking { assertEquals(0, client.startPrint("/local/a.gcode", false, false, 0, mapOf(0 to tray))) }
        assertEquals("""[{"t":0,"canvas_id":0,"tray_id":1}]""", sent(CMD_START)[0].getJSONArray("slot_map").toString())

        // A reconnect asks again straight away; detaching clears the trays.
        server.enqueue(upgrade())
        drop()
        val asked = sent(CMD_CANVAS).size
        onMain { client.reconnect() }
        waitFor("a canvas request on the new connection") { client.connected.value && sent(CMD_CANVAS).size > asked }
        push("status", JSONObject().put("Status", JSONObject().put("AmsConnectStatus", 0)))
        waitFor("detach") { client.canvas.value == null }
    }

    @Test
    fun aRefusedOrLateCanvasReplyIsIgnored() {
        var refused = false
        printer = { ws, req -> if (req.cmd() == CMD_CANVAS) { reply(ws, req, JSONObject("""{"Ack":1}""")); refused = true } }
        connect()
        push("status", JSONObject().put("Status", JSONObject().put("AmsConnectStatus", 1)))
        waitFor("the refusal") { refused }
        settle()
        assertNull(client.canvas.value)
        // A reply that lands after the Canvas was unplugged doesn't bring it back.
        push("status", JSONObject().put("Status", JSONObject()))
        waitFor("detach") { client.status.value?.canvas == false }
        push("response", JSONObject().put("Data", JSONObject().put("Cmd", CMD_CANVAS).put("Data", JSONObject("""{"Ack":0}"""))))
        settle()
        assertNull(client.canvas.value)
    }

    @Test
    fun theCachedHistoryIsDroppedWhenThePrintChangesState() {
        printer = { ws, req ->
            when (req.cmd()) {
                CMD_HISTORY -> reply(ws, req, JSONObject("""{"Ack":0,"HistoryData":["t1"]}"""))
                CMD_TASK_DETAILS -> reply(ws, req, JSONObject("""{"HistoryDetailList":[{"TaskId":"t1"}]}"""))
            }
        }
        // No TaskId in the status, so no thumbnail lookup adds to the details requests counted here.
        fun printStatus(code: Int) = push("status", JSONObject().put("Status", JSONObject().put("PrintInfo", JSONObject().put("Status", code))))
        connect()
        printStatus(PrintState.PRINTING)
        waitFor("printing") { client.status.value?.print?.status == PrintState.PRINTING }
        runBlocking {
            client.history() // the History tab, mid-print
            client.history(cached = true)
            assertEquals(1, sent(CMD_TASK_DETAILS).size)
        }
        // Same job id, but it has ended since: the status card must not show it as it was mid-print.
        printStatus(PrintState.COMPLETE)
        waitFor("complete") { client.status.value?.print?.status == PrintState.COMPLETE }
        runBlocking {
            client.history(cached = true)
            assertEquals(2, sent(CMD_TASK_DETAILS).size)
            client.history(cached = true)
            assertEquals(2, sent(CMD_TASK_DETAILS).size)
        }
    }

    @Test
    fun aLateReplyToVideoOffDoesNotAnswerTheVideoOnSentAfterIt() {
        val asked = CopyOnWriteArrayList<JSONObject>()
        val on = JSONObject().put("Ack", 0).put("VideoUrl", "${server.hostName}:3032/video")
        // Answers the first request only; the test answers the rest itself, late.
        printer = { ws, req -> if (req.cmd() == CMD_VIDEO) { asked += req; if (asked.size == 1) reply(ws, req, on) } }
        connect()
        onMain { client.video(true) }
        waitFor("video on") { client.videoUrl.value != null }
        onMain { client.video(false) }
        waitFor("video off") { asked.size == 2 }
        onMain { client.video(true) }
        waitFor("video asked for again") { asked.size == 3 }
        assertEquals(listOf(1, 0, 1), videoCommands())
        // The "off" is acknowledged only now: no stream yet, so no URL for the view to open.
        reply(sockets.last(), asked[1], JSONObject().put("Ack", 0))
        runBlocking { delay(200) }
        assertNull(client.videoUrl.value)
        reply(sockets.last(), asked[2], on)
        waitFor("the answer to the last request") { client.videoUrl.value == "http://${server.hostName}:3032/video" }
    }

    @Test
    fun aThumbnailThatKeepsFailingIsGivenUpOn() {
        repeat(6) { server.enqueue(MockResponse.Builder().code(404).build()) }
        val thumb = server.url("/thumb.png").toString()
        printer = { ws, req ->
            if (req.cmd() == CMD_TASK_DETAILS) reply(ws, req, JSONObject().put("HistoryDetailList", JSONArray()
                .put(JSONObject().put("TaskId", req.payload().getJSONArray("Id").getString(0)).put("Thumbnail", thumb))))
        }
        newClient(pollMs = 50)
        connect()
        push("status", JSONObject().put("Status", JSONObject().put("PrintInfo", JSONObject().put("TaskId", "t1"))))
        waitFor("three tries") { server.requestCount == 4 } // socket, then three downloads
        runBlocking { delay(500) } // ten more polls
        assertEquals(4, server.requestCount)
        assertEquals(3, sent(CMD_TASK_DETAILS).size)
        assertNull(client.thumbnail.value)
    }

    @Test
    fun lettingGoForgetsTheReconnectBackoff() {
        val backoff = SdcpClient::class.java.getDeclaredField("retryDelayMs").apply { isAccessible = true }
        connect()
        drop() // a retry is now a second away, the one after it two
        waitFor("backoff") { backoff.getLong(client) == 2_000L }
        onMain { client.shutdown() }
        assertEquals(1_000L, backoff.getLong(client)) // a later start() doesn't inherit the wait
    }

    @Test
    fun theClientKnowsOnceThePrinterHasIdentifiedItself() {
        connect()
        assertFalse(client.identified.value)
        sockets.last().send(JSONObject().put("Topic", "sdcp/status/other").toString())
        sockets.last().send(JSONObject().put("Topic", "sdcp/status").toString()) // no id: listened to, but proves nothing
        runBlocking { delay(200) }
        assertFalse(client.identified.value)
        push("attributes", JSONObject())
        waitFor("identified") { client.identified.value }
    }

    private fun image(w: Int, h: Int) =image(w, h, Bitmap.CompressFormat.PNG)
}
