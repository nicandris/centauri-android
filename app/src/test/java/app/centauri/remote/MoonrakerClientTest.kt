package app.centauri.remote

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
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

/** Runs [MoonrakerClient] against a real local WebSocket server playing Moonraker. */
@RunWith(RobolectricTestRunner::class) // for decoding the job thumbnail
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MoonrakerClientTest {
    private val server = MockWebServer()
    private val executor = Executors.newSingleThreadExecutor()
    private val main = executor.asCoroutineDispatcher() // stands in for the app's main thread
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val received = CopyOnWriteArrayList<JSONObject>()
    private val sockets = CopyOnWriteArrayList<WebSocket>()

    /** Klipper's state in the subscription reply. */
    private var klippy = "ready"
    /** How long the fake Moonraker takes to answer a close handshake. */
    private var closeDelayMs = 0L
    private var webcams = """[{"name":"cam","stream_url":":8080/stream","snapshot_url":":8080/snapshot"}]"""

    /** What the fake Moonraker answers per method: a result, an [error], or null to stay silent. Unlisted methods say "ok". */
    private val answers = HashMap<String, (JSONObject) -> Any?>()

    private fun error(code: Int) = JSONObject().put("error", JSONObject().put("code", code).put("message", "refused"))

    private fun answer(req: JSONObject): Any? = when (val method = req.getString("method")) {
        in answers -> answers.getValue(method)(req.getJSONObject("params"))
        "printer.objects.subscribe" -> JSONObject().put("eventtime", 1.5).put(
            "status",
            JSONObject("""{"print_stats":{"filename":"","state":"standby","print_duration":0.0,"info":{"total_layer":null,"current_layer":null}},
                "extruder":{"temperature":25.5,"target":0.0},"webhooks":{"state":"$klippy"}}"""),
        )
        "server.webcams.list" -> JSONObject().put("webcams", JSONArray(webcams))
        "printer.info" -> JSONObject("""{"hostname":"centauri","software_version":"v0.13.0"}""")
        "machine.system_info" -> JSONObject("""{"system_info":{"network":{"wlan0":{"mac_address":"aa:bb:cc:dd:ee:ff"}}}}""")
        else -> "ok"
    }

    /** The client's clock, ms. */
    @Volatile private var clock = 100_000L

    private lateinit var client: MoonrakerClient

    private fun upgrade() = MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) { sockets += webSocket }
        override fun onMessage(webSocket: WebSocket, text: String) {
            val req = JSONObject(text)
            received += req
            val reply = answer(req) ?: return
            val frame = if (reply is JSONObject && reply.has("error")) reply else JSONObject().put("result", reply)
            webSocket.send(frame.put("jsonrpc", "2.0").put("id", req.getInt("id")).toString())
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            Thread.sleep(closeDelayMs)
            webSocket.close(code, null) // answer the close handshake so the server can stop
        }
    }).build()

    private fun newClient(ip: String = server.hostName, timeoutMs: Long = 300, retryMs: Long = 1_000) =
        MoonrakerClient(OkHttpClient(), Printer("", ip, "moonraker:$ip", "", Backend.MOONRAKER), scope, server.port, timeoutMs, retryMs) { clock }
            .also { client = it }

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
        waitFor("the server side") { sockets.isNotEmpty() }
    }

    /** Drops Moonraker's side of the current connection, like a network failure. */
    private fun drop() {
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

    private fun notify(method: String, vararg params: Any) =
        sockets.last().send(JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", JSONArray(params.toList())).toString())

    private fun update(json: String) = notify("notify_status_update", JSONObject(json), 2.5)

    private var marks = 0

    /** Waits until the client has handled everything pushed so far, by pushing a marker (a chamber temperature) after it. */
    private fun settle() {
        val mark = 1000.0 + marks++
        update("""{"temperature_sensor chamber":{"temperature":$mark}}""")
        waitFor("the marker") { client.status.value?.chamber == mark }
    }

    private fun sent(method: String) = received.filter { it.getString("method") == method }.map { it.getJSONObject("params") }
    private fun scripts() = sent("printer.gcode.script").map { it.getString("script") }

    private fun failsWith(reason: Int, block: suspend () -> Unit) = runBlocking {
        try {
            block()
            fail("expected a PrinterException")
        } catch (e: PrinterException) {
            assertEquals(reason, e.messageRes)
        }
    }

    @Test
    fun connectingSubscribesAndDeltasReachTheStatus() {
        connect()
        val objects = sent("printer.objects.subscribe").single().getJSONObject("objects")
        assertTrue(objects.isNull("print_stats") && objects.has("print_stats")) // null: every field
        assertTrue(objects.has("AFC_canvas_lane CANVAS_4") && objects.has("led case"))
        assertEquals(25.5, client.status.value!!.nozzle, 0.0)
        assertNull(client.canvas.value)
        assertEquals(emptySet<Feature>(), client.features)

        update("""{"extruder":{"target":210.0},"print_stats":{"state":"printing"}}""")
        sockets.last().send("not json")
        notify("notify_gcode_response", "// ignored")
        sockets.last().send("""{"jsonrpc":"2.0","result":"ok","id":99999}""") // an answer nobody waits for
        sockets.last().send("""{"jsonrpc":"2.0","method":"notify_status_update"}""") // no params
        settle()
        val st = client.status.value!!
        assertEquals(210.0, st.nozzleTarget, 0.0)
        assertEquals(25.5, st.nozzle, 0.0) // kept from the snapshot
        assertEquals(PrintState.PRINTING, st.print.status)

        update("""{"AFC_canvas_lane CANVAS_1":{"lane":1,"prep":true,"load":true,"tool_loaded":true,"material":"PLA","color":"#102030"}}""")
        settle()
        assertEquals(Canvas(listOf(Tray(0, 0, true, "PLA", "", "", 0x102030)), 0, 0), client.canvas.value)

        waitFor("the printer's details") { client.attributes.value != null }
        assertEquals("centauri", client.name.value)
        assertEquals("Klipper v0.13.0", client.attributes.value!!.getString("FirmwareVersion"))
        assertEquals("aa:bb:cc:dd:ee:ff", client.attributes.value!!.getString("MainboardMAC"))
        assertNull(client.clock.value)
    }

    @Test
    fun connectedFollowsKlipperNotJustTheSocket() {
        klippy = "startup"
        answers["printer.info"] = { JSONObject() } // no host name yet
        onMain { client.start() }
        waitFor("the subscription") { sent("printer.objects.subscribe").size == 1 }
        waitFor("the details") { client.attributes.value != null }
        assertFalse(client.connected.value)
        assertEquals(25.5, client.status.value!!.nozzle, 0.0) // shown, though nothing can be sent yet
        assertEquals("", client.name.value)
        klippy = "ready"
        notify("notify_klippy_ready")
        waitFor("ready") { client.connected.value }
        assertEquals(2, sent("printer.objects.subscribe").size) // Klipper forgets subscriptions when it restarts

        for (event in listOf("notify_klippy_shutdown", "notify_klippy_disconnected")) {
            notify(event)
            waitFor(event) { !client.connected.value }
            assertEquals(25.5, client.status.value!!.nozzle, 0.0) // the last status stays up
            notify("notify_klippy_ready")
            waitFor("ready again") { client.connected.value }
        }
        // Retry while Klipper is down opens a new socket.
        server.enqueue(upgrade())
        notify("notify_klippy_shutdown")
        waitFor("shutdown") { !client.connected.value }
        onMain { client.reconnect() }
        waitFor("reconnect") { client.connected.value }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aPrintKlipperTakesDownWithItShowsAsFailedOnAPrinterStillInReach() {
        connect()
        val seen = CopyOnWriteArrayList<Boolean>()
        scope.launch { client.connected.collect { seen += it } }
        // Klipper shutting down, and Klipper gone without a word (its process died).
        for ((state, event) in listOf("printing" to "notify_klippy_shutdown", "paused" to "notify_klippy_disconnected")) {
            update("""{"print_stats":{"state":"$state","filename":"cube.gcode"}}""")
            settle()
            notify(event)
            waitFor("the failure") { client.status.value!!.print.status == PrintState.ERROR }
            // The socket is fine and the job shows as failed: not a lost printer, which the monitor would give up on.
            assertTrue(client.connected.value)
            // Nothing can run while Klipper is down, Stop's reset included: said at once rather than sent to be refused.
            onMain { assertFalse(client.stopPrint() || client.pause() || client.setLight(true)) }
            notify("notify_klippy_ready") // restarted: a fresh snapshot
            waitFor("the restart") { client.status.value!!.print.status == PrintState.IDLE }
            assertTrue(client.connected.value)
        }
        settle()
        assertEquals(listOf(true), seen) // never dropped
        assertEquals(emptyList<String>(), scripts())
        assertEquals("cube.gcode", client.jobPath("cube.gcode")) // "Print again" starts the file as Moonraker names it
    }

    @Test
    fun stopLetsGoOfAFailedPrintInsteadOfCancellingIt() {
        connect()
        update("""{"print_stats":{"state":"printing","filename":"cube.gcode"}}""")
        settle()
        onMain { assertTrue(client.stopPrint()) }
        update("""{"print_stats":{"state":"error","filename":"cube.gcode","message":"Move out of range"}}""")
        settle()
        onMain { assertTrue(client.stopPrint()) }
        waitFor("the reset") { scripts().isNotEmpty() }
        assertEquals(listOf("SDCARD_RESET_FILE"), scripts())
        assertEquals(1, received.count { it.getString("method") == "printer.print.cancel" })
    }

    @Test
    fun anUnansweredSubscriptionDropsTheSocketToTryAgain() {
        newClient(retryMs = 50)
        answers["printer.objects.subscribe"] = { null }
        repeat(3) { server.enqueue(upgrade()) }
        onMain { client.start() }
        waitFor("a second connection") { server.requestCount >= 2 }
        assertFalse(client.connected.value)
        answers.clear() // the next one is answered
        waitFor("connected") { client.connected.value }
        // A refusal (Klipper is down) is an answer: the socket stays, and Klipper's "ready" will ask again.
        val before = server.requestCount
        answers["printer.objects.subscribe"] = { error(503) }
        notify("notify_klippy_ready")
        waitFor("the refused subscription") { sent("printer.objects.subscribe").size == before + 1 }
        // So is a silence that a newer subscription has overtaken.
        var silent = true
        answers["printer.objects.subscribe"] = { if (silent) null.also { silent = false } else error(503) }
        notify("notify_klippy_ready")
        notify("notify_klippy_ready")
        runBlocking { delay(800) } // past the request timeout
        assertEquals(before, server.requestCount)
        assertTrue(client.connected.value)
    }

    @Test
    fun retryingWhileKlipperIsDownFailsWhatWaitedOnTheOldSocket() {
        klippy = "shutdown"
        answers["server.files.list"] = { null }
        newClient(timeoutMs = 30_000)
        server.enqueue(upgrade())
        onMain { client.start() }
        waitFor("the subscription") { client.status.value != null }
        val started = System.nanoTime()
        runBlocking {
            val files = async { runCatching { client.files() } }
            waitFor("the request") { sent("server.files.list").size == 1 }
            withContext(main) { client.reconnect(); assertFalse(client.pause()) } // the new socket is still opening
            assertEquals(R.string.err_lost, (files.await().exceptionOrNull() as PrinterException).messageRes)
        }
        assertTrue("failed fast", System.nanoTime() - started < 5_000_000_000L)
    }

    @Test
    fun aSocketLetGoOfEarlierCannotTakeDownItsReplacement() {
        closeDelayMs = 500 // the old socket's close arrives after the new one is up
        server.enqueue(upgrade())
        connect()
        onMain { client.shutdown(); client.start() }
        waitFor("the new connection") { client.connected.value && sockets.size == 2 }
        runBlocking { delay(1_000) }
        assertTrue(client.connected.value)
        onMain { assertTrue(client.pause()) }
        assertEquals(2, server.requestCount)
        closeDelayMs = 0
    }

    @Test
    fun reconnectsAfterADropAndOnRequest() {
        server.enqueue(upgrade())
        server.enqueue(upgrade())
        connect()
        onMain { client.reconnect() } // already connected: nothing to do
        assertEquals(1, server.requestCount)
        drop()
        onMain { assertFalse(client.pause()) }
        onMain { client.reconnect() } // skip the backoff
        waitFor("reconnect") { client.connected.value }
        drop()
        waitFor("backoff retry") { client.connected.value } // connecting reset the backoff: 1 s
        assertEquals(3, server.requestCount)
    }

    @Test
    fun theBackoffGrowsWithEachFailedRetryAndIsForgottenOnShutdown() {
        val backoff = MoonrakerClient::class.java.getDeclaredField("retryDelayMs").apply { isAccessible = true }
        newClient(retryMs = 100)
        connect()
        // Moonraker refuses three reconnects, then is back.
        repeat(3) { server.enqueue(MockResponse.Builder().code(503).build()) }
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
        waitFor("reconnect") { client.connected.value }
        assertEquals(100L, backoff.getLong(client)) // connected: the next drop starts over

        drop() // nothing left to answer the retries
        waitFor("backoff") { backoff.getLong(client) > 100L }
        onMain { client.shutdown() }
        assertEquals(100L, backoff.getLong(client)) // a later start() doesn't inherit the wait
    }

    @Test
    fun startAndStopAreRefCounted() {
        onMain { client.stop() } // never started: nothing to do
        connect()
        onMain { client.start() } // a second holder
        onMain { client.stop() }
        assertTrue(client.connected.value)
        onMain { client.stop() }
        assertFalse(client.connected.value)
        assertNull(client.status.value)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun withoutAConnectionNothingIsSent() {
        newClient(ip = "not a host") // unusable address: never connects, never crashes
        onMain { client.start() }
        onMain { assertFalse(client.setLight(true)) }
        failsWith(R.string.err_not_connected) { client.files() }
        onMain { client.reconnect() }
        assertFalse(client.connected.value)
    }

    @Test
    fun aSilentOrDroppedReplyIsAnError() {
        answers["server.files.list"] = { null }
        answers["server.history.list"] = { sockets.last().close(1001, "going away"); null }
        connect()
        failsWith(R.string.err_timeout) { client.files() }
        newClient(timeoutMs = 30_000)
        server.enqueue(upgrade())
        connect()
        failsWith(R.string.err_lost) { client.history() }
    }

    /** Like the app's Main.immediate: a failed waiter resumes inline and removes itself from the pending map. */
    @Test
    fun shutdownFailsEveryWaitingRequestWhenWaitersResumeInline() {
        answers["server.files.list"] = { null }
        val inline = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        client = MoonrakerClient(OkHttpClient(), Printer("", server.hostName, "m", "", Backend.MOONRAKER), inline, server.port, 30_000)
        client.start()
        runBlocking { withTimeout(5_000) { client.connected.first { it } } }
        val waiting = List(3) { inline.async { runCatching { client.files() } } }
        client.shutdown()
        val errors = runBlocking { waiting.awaitAll() }.map { (it.exceptionOrNull() as PrinterException).messageRes }
        assertEquals(List(3) { R.string.err_lost }, errors)
        inline.cancel()
    }

    @Test
    fun theHeadIsNotHomedOrMovedUnderARunningPrint() {
        connect()
        update("""{"print_stats":{"state":"printing","filename":"cube.gcode"}}""")
        waitFor("the status") { client.status.value?.idle == false }
        // Klipper would run a G28 or a move in the middle of the job.
        onMain { assertFalse(client.home("XYZ") || client.jog("Z", -10.0)) }
    }

    @Test
    fun commandsSendTheirMethodOrGcode() {
        connect()
        onMain {
            assertTrue(client.pause() && client.resume() && client.stopPrint())
            assertTrue(client.setLight(true) && client.setLight(false))
            assertTrue(client.setSpeed(500) && client.setNozzle(999) && client.setBed(-5))
            assertTrue(client.setFans(100, 50, 150))
            assertTrue(client.home("XYZ") && client.home("Z"))
            assertTrue(client.jog("X", 10.0) && client.jog("Z", -50.0))
            assertFalse(client.skipPreheat() || client.stopFeed())
        }
        waitFor("the commands") { scripts().size == 10 }
        assertEquals(
            listOf(
                "SET_LED LED=case WHITE=1", "SET_LED LED=case WHITE=0", "M220 S160", "M104 S320", "M140 S0",
                "M106 S255\nSET_FAN_SPEED FAN=aux_fan SPEED=0.5\nSET_FAN_SPEED FAN=case_fan SPEED=1.0",
                "G28 X Y Z", "G28 Z", "G91\nG1 X10.0 F6000\nG90", "G91\nG1 Z-10.0 F600\nG90",
            ),
            scripts(),
        )
        assertEquals(
            listOf("printer.print.pause", "printer.print.resume", "printer.print.cancel"),
            received.map { it.getString("method") }.filter { it.startsWith("printer.print.") },
        )
    }

    @Test
    fun managementCallsReportWhatMoonrakerAccepted() = runBlocking {
        answers["server.files.list"] = { JSONArray("""[{"path":"dir/a b.gcode","modified":1796656715.4,"size":332,"permissions":"rw"}]""") }
        answers["server.files.metadata"] = {
            JSONObject("""{"estimated_time":120.0,"filament_weight_total":3.5,"layer_count":7,
                "thumbnails":[{"width":32,"height":32,"size":1,"relative_path":".thumbs/a b-32x32.png"}]}""")
        }
        answers["server.files.delete_file"] = { if (it.getString("path") == "gcodes/gone.gcode") error(400) else JSONObject() }
        answers["server.history.delete_job"] = { if (it.getString("uid") == "nope") error(404) else JSONObject() }
        connect()
        assertEquals(listOf(PrinterFile("dir/a b.gcode", 332, 1796656715)), client.files())
        assertEquals("gcodes", sent("server.files.list").single().getString("root"))
        assertEquals(emptyList<PrinterFile>(), client.files(STORAGE_USB)) // no such thing here
        val info = client.fileInfo("dir/a b.gcode")
        assertEquals(FileInfo(server.url("/server/files/gcodes/dir/.thumbs/a%20b-32x32.png").toString(), 120, 3.5, 7), info)
        assertEquals("dir/a b.gcode", sent("server.files.metadata").single().getString("filename"))

        assertTrue(client.deleteFiles(listOf("a.gcode", "dir/b.gcode")))
        assertEquals(listOf("gcodes/a.gcode", "gcodes/dir/b.gcode"), sent("server.files.delete_file").map { it.getString("path") })
        assertFalse(client.deleteFiles(listOf("a.gcode", "gone.gcode")))
        assertTrue(client.deleteHistory(listOf("000001")))
        assertFalse(client.deleteHistory(listOf("nope")))
        assertFalse(client.renamePrinter("Shop"))
        assertEquals("centauri", client.name.first { it.isNotEmpty() })
    }

    @Test
    fun startingAPrintMapsAChosenTrayFirst() = runBlocking {
        connect()
        assertEquals(0, client.startPrint("cube.gcode", autoLevel = true, timelapse = true, plate = 1))
        assertEquals("cube.gcode", sent("printer.print.start").single().getString("filename"))
        assertEquals(emptyList<String>(), scripts())

        fun maps(vararg lanes: Pair<Int, String>) = { _: JSONObject ->
            JSONObject().put("status", JSONObject().apply { lanes.forEach { (n, map) -> put("AFC_canvas_lane CANVAS_$n", JSONObject("""{"map":$map}""")) } })
        }
        fun tray(id: Int) = Tray(0, id, true, "PLA", "", "", null)
        answers["printer.objects.query"] = maps(3 to """["T0"]""")
        assertEquals(0, client.startPrint("cube.gcode", false, false, 0, mapOf(0 to tray(2))))
        val order = received.map { it.getString("method") }.filter { it == "printer.gcode.script" || it == "printer.print.start" }
        assertEquals(listOf("printer.print.start", "printer.gcode.script", "printer.print.start"), order)
        assertEquals(listOf("SET_MAP LANE=CANVAS_3 MAP=T0"), scripts())
        assertEquals("""{"objects":{"AFC_canvas_lane CANVAS_3":["map"]}}""", sent("printer.objects.query").single().toString())

        // Several colors: a lane per tool.
        answers["printer.objects.query"] = maps(1 to """["T3"]""", 4 to "\"T0\"")
        assertEquals(0, client.startPrint("cube.gcode", false, false, 0, mapOf(0 to tray(3), 3 to tray(0))))
        assertEquals(listOf("SET_MAP LANE=CANVAS_4 MAP=T0", "SET_MAP LANE=CANVAS_1 MAP=T3"), scripts().drop(1))
        // AFC says "ok" to a mapping it refuses: only the lanes show it, and nothing starts.
        val before = sent("printer.print.start").size
        failsWith(R.string.err_tray_map) { client.startPrint("cube.gcode", false, false, 0, mapOf(0 to tray(3), 4 to tray(0))) }
        assertEquals(before, sent("printer.print.start").size)

        // Moonraker's own code when it refuses, -1 when the error names none.
        answers["printer.print.start"] = { error(400) }
        assertEquals(400, client.startPrint("cube.gcode", false, false, 0))
        answers["printer.print.start"] = { JSONObject().put("error", JSONObject().put("message", "no code")) }
        assertEquals(-1, client.startPrint("cube.gcode", false, false, 0))
        // A refused tray mapping starts nothing.
        answers["printer.gcode.script"] = { error(-32601) }
        val starts = sent("printer.print.start").size
        assertEquals(-32601, client.startPrint("cube.gcode", false, false, 0, mapOf(0 to tray(0))))
        assertEquals(starts, sent("printer.print.start").size)
    }

    @Test
    fun theHistoryIsCachedUntilMoonrakerSaysItChanged() = runBlocking {
        var jobs = """[{"job_id":"000002","filename":"cube.gcode","status":"completed","start_time":10.0,"end_time":25.0,
            "metadata":{"layer_count":3,"thumbnails":[{"width":32,"relative_path":".thumbs/cube.png"}]}}]"""
        answers["server.history.list"] = { JSONObject().put("count", 1).put("jobs", JSONArray(jobs)) }
        connect()
        val first = client.history()
        assertEquals(
            listOf(HistoryEntry("000002", "cube.gcode", server.url("/server/files/gcodes/.thumbs/cube.png").toString(), 10, 25, Outcome.DONE, 3, 3)),
            first,
        )
        assertEquals("""{"limit":0,"order":"desc"}""", sent("server.history.list").single().toString()) // 0: every job
        assertEquals(first, client.history(cached = true))
        assertNull(client.taskDetails("cube.gcode")) // Moonraker keeps no error reason to look up
        assertEquals(1, sent("server.history.list").size)
        client.history() // not cached: asked again
        assertEquals(2, sent("server.history.list").size)

        jobs = "[]"
        notify("notify_history_changed", JSONObject().put("action", "finished"))
        settle()
        assertEquals(emptyList<HistoryEntry>(), client.history(cached = true))
        assertEquals(3, sent("server.history.list").size)

        answers["server.history.list"] = { error(500) }
        failsWith(R.string.err_bad_reply) { client.history() }
    }

    @Test
    fun theWebcamStreamsOnlyWhileSomeoneWatches() {
        connect()
        waitFor("the webcam list") { sent("server.webcams.list").size == 1 }
        settle()
        assertNull(client.videoUrl.value)
        onMain { client.video(false) } // nobody was watching
        onMain { client.video(true); client.video(true) }
        assertEquals("http://${server.hostName}:8080/stream", client.videoUrl.value)
        assertNull(client.videoProblem.value)
        onMain { client.video(false) }
        assertEquals("http://${server.hostName}:8080/stream", client.videoUrl.value)
        onMain { client.video(false) }
        assertNull(client.videoUrl.value)
    }

    @Test
    fun aPrinterWithoutAWebcamSaysSoAndAVideoAskedForEarlyShowsOnceListed() {
        webcams = """[{"stream_url":"http://elsewhere.example/stream"}]""" // not on the printer: not shown
        connect()
        waitFor("no camera") { client.videoProblem.value == R.string.camera_missing }
        webcams = "[]"
        server.enqueue(upgrade())
        drop()
        onMain { client.reconnect() }
        waitFor("still no camera") { sent("server.webcams.list").size == 2 }
        settle()
        assertEquals(R.string.camera_missing, client.videoProblem.value)
        onMain { client.video(true) }
        assertNull(client.videoUrl.value)
        // The next connection finds one.
        webcams = """[{"stream_url":"/webcam/?action=stream"}]"""
        server.enqueue(upgrade())
        drop()
        onMain { client.reconnect() }
        waitFor("the stream") { client.videoUrl.value == "http://${server.hostName}:${server.port}/webcam/?action=stream" }
        assertNull(client.videoProblem.value)
    }

    @Test
    fun theCurrentJobBringsItsEstimateAndThumbnail() {
        server.enqueue(MockResponse.Builder().body(Buffer().write(image(64, 64))).build())
        server.enqueue(MockResponse.Builder().code(404).build())
        answers["server.files.metadata"] = {
            when (it.getString("filename")) {
                "cube.gcode" -> JSONObject("""{"estimated_time":900.0,"layer_count":40,"thumbnails":[{"width":64,"relative_path":".thumbs/cube.png"}]}""")
                "broken.gcode" -> JSONObject("""{"estimated_time":60.0,"thumbnails":[{"width":64,"relative_path":".thumbs/broken.png"}]}""")
                else -> error(-32601) // Metadata not available
            }
        }
        connect()
        update("""{"print_stats":{"state":"printing","filename":"cube.gcode","print_duration":30.0}}""")
        waitFor("thumbnail") { client.thumbnail.value != null }
        assertEquals(64, client.thumbnail.value!!.width)
        val p = client.status.value!!.print
        assertEquals(listOf(900, 40, 30), listOf(p.totalS, p.totalLayers, p.elapsedS))
        update("""{"print_stats":{"print_duration":31.0}}""") // same file: nothing asked again
        settle()
        assertEquals(1, sent("server.files.metadata").size)

        // A new job drops the old picture; this one's fails to load and stays empty.
        update("""{"print_stats":{"filename":"broken.gcode"}}""")
        waitFor("the second download") { server.requestCount == 3 }
        waitFor("its estimate") { client.status.value!!.print.totalS == 60 }
        assertNull(client.thumbnail.value)
        // A file without metadata prints all the same, with nothing known about it.
        update("""{"print_stats":{"filename":"plain.gcode"}}""")
        waitFor("the third lookup") { sent("server.files.metadata").size == 3 }
        settle()
        assertEquals(listOf("plain.gcode", "0"), client.status.value!!.print.let { listOf(it.file, it.totalS.toString()) })
        update("""{"print_stats":{"filename":"","state":"standby"}}""")
        settle()
        assertEquals(3, sent("server.files.metadata").size) // no file: nothing to look up
    }

    @Test
    fun aRefusedOrLostEstimateIsLookedUpAgainOnTheNextConnection() {
        answers["server.files.metadata"] = { error(-32601) } // not scanned yet; a lost reply fails the same way
        connect()
        failsWith(R.string.err_bad_reply) { client.fileInfo("cube.gcode") }
        onMain { client.shutdown() }
        server.enqueue(upgrade())
        connect()
        update("""{"print_stats":{"state":"printing","filename":"cube.gcode"}}""")
        waitFor("the lookup") { sent("server.files.metadata").size == 2 }
        settle()
        assertEquals(0, client.status.value!!.print.totalS)
        // Reconnected mid-print: Moonraker reports the same file, and this time answers.
        answers["server.files.metadata"] = { JSONObject("""{"estimated_time":900.0}""") }
        answers["printer.objects.subscribe"] = {
            JSONObject().put("status", JSONObject("""{"print_stats":{"state":"printing","filename":"cube.gcode"},"webhooks":{"state":"ready"}}"""))
        }
        server.enqueue(upgrade())
        drop()
        onMain { client.reconnect() }
        waitFor("the estimate") { client.status.value!!.print.totalS == 900 }
    }

    private fun console(line: String) = notify("notify_gcode_response", line)
    private fun state(name: String) = update("""{"print_stats":{"state":"$name","filename":"cube.gcode"}}""")

    @Test
    fun aPauseIsExplainedByWhatTheConsoleSaidAroundIt() {
        connect()
        state("printing")
        console("!! Old trouble")
        settle()
        clock += 60_000
        // By hand: an error from a minute ago has nothing to do with it.
        state("paused")
        settle()
        assertNull(client.pauseReason.value)
        assertEquals(0, sent("server.gcode_store").size) // seen to happen: no need to look back
        // A runout that unloads first is named after the pause.
        console("!! Runout triggered for lane CANVAS_2 and runout lane is not setup to switch to another lane.\nPlease load")
        console("// just talk")
        clock += 1
        console("!! Runout triggered for lane CANVAS_2 again")
        settle()
        assertEquals(PauseReason(R.string.reason_tray_empty, "A2"), client.pauseReason.value)
        state("printing")
        settle()
        assertNull(client.pauseReason.value)

        clock += 60_000
        repeat(25) { console("!! Error $it") } // only the last few are kept
        console("echo: Filament tangle detected!")
        clock += 2_000
        state("paused")
        settle()
        assertEquals(PauseReason(R.string.reason_tangle), client.pauseReason.value)
    }

    @Test
    fun aPrintFoundPausedIsExplainedByTheConsolesHistory() {
        answers["server.gcode_store"] = {
            JSONObject("""{"gcode_store":[{"message":"echo: Front cover has fallen off!","time":1.5,"type":"response"}]}""")
        }
        val subscribed = { stats: String -> JSONObject("""{"status":{"print_stats":{"filename":"cube.gcode","state":"$stats"},"webhooks":{"state":"ready"}}}""") }
        answers["printer.objects.subscribe"] = { subscribed("paused") }
        connect()
        waitFor("the reason") { client.pauseReason.value == PauseReason(R.string.reason_cover) }
        assertEquals(300, sent("server.gcode_store").single().getInt("count"))
        onMain { client.shutdown() }
        assertNull(client.pauseReason.value)
    }

    @Test
    fun anAnswerAboutThePauseThatComesAfterTheResumeIsDropped() {
        answers["server.gcode_store"] = { null } // answered by hand below
        answers["printer.objects.subscribe"] = {
            JSONObject("""{"status":{"print_stats":{"filename":"cube.gcode","state":"paused"},"webhooks":{"state":"ready"}}}""")
        }
        newClient(timeoutMs = 5_000)
        connect()
        waitFor("the question") { sent("server.gcode_store").isNotEmpty() }
        state("printing")
        settle()
        val id = received.first { it.getString("method") == "server.gcode_store" }.getInt("id")
        sockets.last().send("""{"jsonrpc":"2.0","id":$id,"result":{"gcode_store":[{"message":"echo: Front cover has fallen off!","time":1.5,"type":"response"}]}}""")
        settle()
        assertNull(client.pauseReason.value)
    }

    @Test
    fun anObjectOfTheRunningJobCanBeSkippedOnce() {
        connect()
        val objects = """{"objects":[{"name":"A.STL_ID_0_COPY_0"},{"name":"B C"},{"name":"X\\"\\nM112"}],"excluded_objects":["B C"],"current_object":null}"""
            .replace("\\\\", "\\")
        update("""{"exclude_object":$objects}""")
        settle()
        assertEquals(listOf("A.STL_ID_0_COPY_0", "B C", "X\"\nM112"), client.objects.value.map { it.name })
        onMain { assertFalse(client.skipObject("A.STL_ID_0_COPY_0")) } // nothing is printing
        state("printing")
        settle()
        onMain {
            assertFalse(client.skipObject("B C")) // already skipped
            assertFalse(client.skipObject("unknown"))
            assertFalse(client.skipObject("X\"\nM112")) // would run as a command of its own
            assertTrue(client.skipObject("A.STL_ID_0_COPY_0"))
        }
        waitFor("the command") { scripts().isNotEmpty() }
        assertEquals(listOf("EXCLUDE_OBJECT NAME=\"A.STL_ID_0_COPY_0\""), scripts())
        onMain { client.shutdown() }
        assertEquals(emptyList<PrintObject>(), client.objects.value)
    }
}
