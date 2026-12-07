package app.centauri.remote

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure Moonraker mappings. Fixtures are trimmed replies of a real Klipper + Moonraker with COSMOS's object names. */
class MoonrakerProtocolTest {
    /** printer.objects.subscribe's status on an idle printer without a Canvas. */
    private fun snapshot() = JSONObject(
        """{"print_stats":{"filename":"","total_duration":0.0,"print_duration":0.0,"filament_used":0.0,"state":"standby","message":"",
            "info":{"total_layer":null,"current_layer":null}},
          "virtual_sdcard":{"file_path":null,"progress":0.0,"is_active":false,"file_position":0,"file_size":0},
          "display_status":{"progress":0.0,"message":null},
          "gcode_move":{"speed_factor":1.0,"speed":1500.0,"extrude_factor":1.0,"absolute_coordinates":true},
          "extruder":{"temperature":103.26,"target":0.0,"power":0.0,"can_extrude":true},
          "heater_bed":{"temperature":61.5,"target":60.0,"power":0.0},
          "temperature_sensor chamber":{"temperature":31.0,"measured_min_temp":30.0,"measured_max_temp":32.0},
          "fan":{"speed":0.0,"rpm":null},"fan_generic aux_fan":{"speed":0.0,"rpm":null},"fan_generic case_fan":{"speed":0.0,"rpm":null},
          "led case":{"color_data":[[0.0,0.0,0.0,0.0]]},
          "webhooks":{"state":"ready","state_message":"Printer is ready"}}""",
    )

    private fun delta(json: String) = snapshot().also { mergeStatus(it, JSONObject(json)) }

    @Test
    fun anIdlePrinterReadsAsIdle() {
        val st = parseMoonrakerStatus(snapshot())
        assertEquals(PrintState.IDLE, st.print.status)
        assertEquals(0, st.machine)
        assertTrue(st.idle)
        assertEquals(103.26, st.nozzle, 0.0)
        assertEquals(0.0, st.nozzleTarget, 0.0)
        assertEquals(61.5, st.bed, 0.0)
        assertEquals(60.0, st.bedTarget, 0.0)
        assertEquals(31.0, st.chamber, 0.0)
        assertEquals(listOf(0, 0, 0), listOf(st.modelFan, st.auxFan, st.boxFan))
        assertFalse(st.light)
        assertFalse(st.canvas)
        assertEquals(emptyList<Int>(), st.rgb)
        assertEquals(PrintInfo(PrintState.IDLE, 0, 0, 0, 0, 0, "", "", 100), st.print)
    }

    @Test
    fun deltasAreMergedFieldByField() {
        val st = parseMoonrakerStatus(
            delta(
                """{"extruder":{"target":215.0},"fan":{"speed":0.5},"fan_generic aux_fan":{"speed":0.25},"fan_generic case_fan":{"speed":1.0},
                    "led case":{"color_data":[[0.0,0.0,0.0,1.0]]},"gcode_move":{"speed_factor":1.3},"new_object":{"a":1}}""",
            ),
        )
        assertEquals(215.0, st.nozzleTarget, 0.0)
        assertEquals(103.26, st.nozzle, 0.0) // untouched by the delta
        assertEquals(listOf(50, 25, 100), listOf(st.modelFan, st.auxFan, st.boxFan))
        assertTrue(st.light)
        assertEquals(130, st.print.speedPct)
    }

    @Test
    fun everyKlipperPrintStateHasItsSdcpCode() {
        fun state(name: String) = parseMoonrakerStatus(delta("""{"print_stats":{"state":"$name","filename":"cube.gcode"}}"""))
        assertEquals(
            listOf(PrintState.IDLE, PrintState.PRINTING, PrintState.PAUSED, PrintState.COMPLETE, PrintState.STOPPED, PrintState.ERROR),
            listOf("standby", "printing", "paused", "complete", "cancelled", "error").map { state(it).print.status },
        )
        assertEquals(listOf(1, 1, 0), listOf("printing", "paused", "complete").map { state(it).machine })
        // The same transitions alert as on stock firmware.
        assertEquals(R.string.alert_finished, alertFor(state("printing").print.status, state("complete").print.status))
        assertEquals(R.string.alert_paused, alertFor(state("printing").print.status, state("paused").print.status))
        assertEquals(R.string.alert_stopped, alertFor(state("printing").print.status, state("cancelled").print.status))
        assertEquals(R.string.alert_error, alertFor(state("printing").print.status, state("error").print.status))
    }

    @Test
    fun aRunningJobShowsProgressLayersAndTheFilesEstimate() {
        val printing = delta(
            """{"print_stats":{"state":"printing","filename":"dir/cube.gcode","print_duration":61.9,"info":{"total_layer":3,"current_layer":2}},
                "display_status":{"progress":0.426},"virtual_sdcard":{"progress":0.9}}""",
        )
        assertEquals(
            PrintInfo(PrintState.PRINTING, 2, 3, 61, 900, 42, "dir/cube.gcode", "dir/cube.gcode", 100),
            parseMoonrakerStatus(printing, FileInfo("", 900, 1.0, 40)).print,
        )
        // No SET_PRINT_STATS_INFO in the file: the slicer's layer count; no display_status: the file position.
        printing.getJSONObject("print_stats").put("info", JSONObject("""{"total_layer":null,"current_layer":null}"""))
        printing.put("display_status", JSONObject()) // how Moonraker answers for an object the printer lacks
        val st = parseMoonrakerStatus(printing, FileInfo("", 900, 1.0, 40))
        assertEquals(listOf(0, 40, 90), listOf(st.print.layer, st.print.totalLayers, st.print.progress))
        assertEquals(0, parseMoonrakerStatus(printing).print.totalS)
    }

    @Test
    fun missingObjectsReadAsZero() {
        val st = parseMoonrakerStatus(JSONObject())
        assertEquals(PrintState.IDLE, st.print.status)
        assertEquals(0.0, st.nozzle + st.bed + st.chamber, 0.0)
        assertFalse(st.light)
        assertEquals(100, st.print.speedPct)
        assertNull(parseLanes(JSONObject()))
        // Moonraker answers an object the printer doesn't have with {}.
        assertNull(parseLanes(JSONObject("""{"AFC_canvas_lane CANVAS_1":{}}""")))
    }

    @Test
    fun canvasLanesBecomeTrays() {
        val s = JSONObject(
            """{"AFC_canvas_lane CANVAS_1":{"name":"CANVAS_1","lane":1,"map":"T0","prep":true,"load":true,"tool_loaded":false,"material":"PLA","color":"#FF8800"},
                "AFC_canvas_lane CANVAS_2":{"name":"CANVAS_2","lane":2,"map":"T1","prep":true,"load":false,"tool_loaded":true,"material":"PETG","color":"00ff00"},
                "AFC_canvas_lane CANVAS_4":{"name":"CANVAS_4","lane":4,"map":"T3","prep":false,"load":false,"tool_loaded":false,"material":null,"color":""}}""",
        )
        val canvas = parseLanes(s)!!
        assertEquals(
            listOf(
                Tray(0, 0, true, "PLA", "", "", 0xFF8800), Tray(0, 1, true, "PETG", "", "", 0x00FF00), Tray(0, 3, false, "", "", "", null),
            ),
            canvas.trays,
        )
        assertEquals(listOf("A1", "A2", "A4"), canvas.trays.map { it.label })
        assertTrue(canvas.isActive(canvas.trays[1]))
        assertTrue(parseMoonrakerStatus(s).canvas)
        s.getJSONObject("AFC_canvas_lane CANVAS_2").put("tool_loaded", false)
        assertEquals(-1, parseLanes(s)!!.activeTray)
    }

    @Test
    fun coloursAreSixHexDigits() {
        assertEquals(0x1234AB, hexColor("#1234ab"))
        assertEquals(0x1234AB, hexColor("1234AB"))
        assertNull(hexColor("-1234f"))
        assertNull(hexColor(""))
        assertNull(hexColor("#12345"))
    }

    @Test
    fun historyJobsBecomeEntries() {
        val jobs = parseJobs(
            JSONObject(
                """{"count":4,"jobs":[
                  {"job_id":"000004","filename":"cube.gcode","status":"in_progress","start_time":1796660000.5,"end_time":null,"metadata":{}},
                  {"job_id":"000003","filename":"dir/cube.gcode","status":"completed","start_time":1796656800.9,"end_time":1796656815.2,
                   "print_duration":14.1,"total_duration":14.3,"exists":true,
                   "metadata":{"layer_count":3,"thumbnails":[{"width":32,"height":32,"size":90,"relative_path":".thumbs/cube-32x32.png"},
                     {"width":300,"height":300,"size":900,"relative_path":".thumbs/cube 300.png"}]}},
                  {"job_id":"000002","filename":"cube.gcode","status":"cancelled","start_time":1796656700.0,"end_time":1796656705.0,"metadata":{"layer_count":3}},
                  {"job_id":"000001","filename":"cube.gcode","status":"klippy_shutdown","start_time":1796656600.0,"end_time":1796656601.0}]}""",
            ),
        )
        assertEquals(listOf("000003", "000002", "000001"), jobs.map { it.taskId })
        assertEquals(listOf(Outcome.DONE, Outcome.STOPPED, Outcome.FAILED), jobs.map { it.outcome })
        assertEquals(
            HistoryEntry("000003", "dir/cube.gcode", "dir/.thumbs/cube 300.png", 1796656800, 1796656815, Outcome.DONE, 3, 3),
            jobs[0],
        )
        assertEquals(listOf(0, 3), listOf(jobs[1].layers, jobs[1].totalLayers))
        assertEquals("", jobs[1].thumbnail)
        assertEquals(0, jobs[2].errorReason)
        assertEquals(emptyList<HistoryEntry>(), parseJobs(JSONObject()))
        assertEquals(Outcome.FAILED, outcomeFor("error"))
    }

    @Test
    fun filesAndTheirMetadata() {
        // server.files.list as the virtual printer answers it.
        val files = parseMoonrakerFiles(JSONArray("""[{"path":"cube.gcode","modified":1796656715.4235692,"size":332,"permissions":"rw"}]"""))
        assertEquals(listOf(PrinterFile("cube.gcode", 332, 1796656715)), files)
        assertEquals(emptyList<PrinterFile>(), parseMoonrakerFiles(null))
        // A hand-written file: the slicer fields are simply absent.
        val bare = JSONObject("""{"size":332,"modified":1796656715.4,"slicer":"Unknown","object_height":0.2,"filename":"cube.gcode"}""")
        assertEquals(FileInfo("", 0, 0.0, 0), parseMetadata("cube.gcode", bare))
        val sliced = JSONObject(
            """{"estimated_time":5400.7,"filament_weight_total":12.5,"layer_count":120,
                "thumbnails":[{"width":48,"height":48,"size":1,"relative_path":".thumbs/a-48x48.png"}]}""",
        )
        assertEquals(FileInfo(".thumbs/a-48x48.png", 5400, 12.5, 120), parseMetadata("a.gcode", sliced))
        // The virtual printer's PrusaSlicer file: weights per filament, no total.
        val prusa = JSONObject("""{"slicer":"PrusaSlicer","layer_count":3,"estimated_time":15,"filament_weights":[1.23,0.5]}""")
        assertEquals(FileInfo("", 15, 1.73, 3), parseMetadata("cube.gcode", prusa))
    }

    @Test
    fun webcamUrlsAreResolvedAgainstThePrinter() {
        assertEquals("http://10.0.0.5:8080/stream", webcamUrl("10.0.0.5", 80, ":8080/stream")) // COSMOS
        assertEquals("http://10.0.0.5/stream", webcamUrl("10.0.0.5", 80, "http://10.0.0.5/stream"))
        // Anywhere but the printer is no camera of ours.
        assertNull(webcamUrl("10.0.0.5", 80, "http://cam.local/stream"))
        assertNull(webcamUrl("10.0.0.5", 80, ":8080@other.host/stream"))
        assertNull(webcamUrl("10.0.0.5", 80, ":not a port"))
        assertEquals("http://10.0.0.5:80/webcam/?action=stream", webcamUrl("10.0.0.5", 80, "/webcam/?action=stream"))
        assertEquals("http://10.0.0.5:7125/webcam/stream", webcamUrl("10.0.0.5", 7125, "webcam/stream"))
    }

    @Test
    fun onlyAMoonrakerReplyMakesAPrinter() {
        // /server/info as the virtual printer answers it.
        val body = """{"result":{"klippy_connected":true,"klippy_state":"shutdown","components":["klippy_apis","history"],
            "failed_components":[],"registered_directories":["config","logs","gcodes"],"warnings":[],"websocket_count":0,
            "moonraker_version":"?","missing_klippy_requirements":[],"api_version":[1,5,0],"api_version_string":"1.5.0"}}"""
        assertEquals(Printer("", "10.0.0.5", "moonraker:10.0.0.5", "", Backend.MOONRAKER), moonrakerPrinter("10.0.0.5", body))
        assertNull(moonrakerPrinter("10.0.0.5", "<html>a web server</html>"))
        assertNull(moonrakerPrinter("10.0.0.5", """{"error":"nope"}"""))
        assertNull(moonrakerPrinter("10.0.0.5", """{"result":{"something":"else"}}"""))
    }

    @Test
    fun detailsComeFromKlipperAndTheHost() {
        val klippy = JSONObject("""{"state":"ready","hostname":"centauri","software_version":"v0.13.0-1","cpu_info":"4 core ?"}""")
        val system = JSONObject(
            """{"system_info":{"network":{"lo":{"mac_address":"","ip_addresses":[]},
                "eth0":{"mac_address":"fe:7a:93:2d:aa:1d","ip_addresses":[{"family":"ipv4","address":"172.23.0.2","is_link_local":false}]}}}}""",
        )
        val a = moonrakerAttributes("10.0.0.5", klippy, system)
        assertEquals(listOf("Klipper v0.13.0-1", "10.0.0.5", "fe:7a:93:2d:aa:1d"), listOf("FirmwareVersion", "MainboardIP", "MainboardMAC").map(a::getString))
        val empty = moonrakerAttributes("10.0.0.5", JSONObject(), JSONObject())
        assertEquals(listOf("", ""), listOf("FirmwareVersion", "MainboardMAC").map(empty::getString))
    }
}
