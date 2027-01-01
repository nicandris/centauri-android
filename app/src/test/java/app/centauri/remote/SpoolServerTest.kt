package app.centauri.remote

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The spool managers against a local HTTP server; the JSON is what Spoolman 0.27.1 and FilaMan 3.17.1 answer, trimmed. */
class SpoolServerTest {
    private val server = MockWebServer().apply { start() }
    private val api = Spoolman(OkHttpClient.Builder().followRedirects(false).build(), serverUrl("${server.hostName}:${server.port}/")!!)

    @After
    fun tearDown() = server.close()

    private fun answer(body: String = "{}", code: Int = 200) = server.enqueue(MockResponse.Builder().code(code).body(body).build())

    /** The next request as "METHOD path body". */
    private fun sent() = server.takeRequest().let { "${it.method} ${it.url.encodedPath} ${it.body?.utf8().orEmpty()}".trim() }

    private fun spool(id: Int, location: String = "", tags: String = "", filamentTags: String = "", filament: String = """"material":"PLA+"""") =
        """{"id":$id,"filament":{"id":7,$filament,"weight":1000.0,"tags":[$filamentTags]},"remaining_weight":709.7,
            "location":"$location","archived":false,"tags":[$tags]}"""

    private fun read(vararg json: String): List<StockSpool> {
        answer(json.joinToString(",", "[", "]"))
        return runBlocking { api.spools() }.also { sent() }
    }

    private fun parsed(filament: String) = read(spool(1, filament = filament)).single()
    private fun tray(unit: Int, n: Int) = Tray(unit, n, true, "", "", "", null)

    @Test
    fun aSpoolIsReadWithItsFilament() {
        val filament = """"name":"Black","material":"PLA+","vendor":{"id":1,"name":"Elegoo"},"color_hex":"1E1E1EFF","settings_extruder_temp":215"""
        answer("[" + spool(5, "Canvas 2", """{"uid":"04AA"}""", """{"uid":"CB68"}""", filament) + "]")
        val s = runBlocking { api.spools() }.single()
        assertEquals("GET /api/v1/spool", sent())
        assertEquals(StockSpool(5, 7, "Elegoo", "Black", "PLA+", 0x1E1E1E, 215..215, 1000.0, 709.7, "Canvas 2", setOf("04AA"), setOf("CB68")), s)
        assertEquals("Elegoo PLA+ Black", s.title)
    }

    @Test
    fun aSpoolWithAlmostNothingFilledInStillLoads() {
        val s = read("""{"id":1,"filament":{"id":2,"name":null}}""").single()
        assertEquals(StockSpool(1, 2, "", "", "", null, null, null, null, "", emptySet(), emptySet()), s)
        assertNull(s.toTag())
    }

    @Test
    fun filamentsBecomeCanvasTags() {
        fun name(material: String, name: String) = parsed(""""name":"$name","material":"$material"""").toTag()?.name
        assertEquals("PLA+", name("PLA+", "Black"))
        assertEquals("PLA Matte", name("PLA", "Matte Teal Green"))
        assertEquals("PLA", name("PLA", "Mini Dark Blue"))
        assertEquals("RAPID PETG", name("PETG", "Rapid White"))
        assertEquals("RAPID PLA+", name("PLA+", "Rapid Red"))
        assertEquals("PLA-CF", name("PLA-CF", "Black"))
        assertEquals("PPA", name("PPA-CF", "Black"))
        assertEquals("TPU 95A", name("TPU", "95A Clear"))
        assertNull(name("Wax", "White"))
    }

    @Test
    fun aTagTakesTheSpoolsColourSizeAndTemperature() {
        val multi = parsed(""""material":"PLA","multi_color_hexes":"FF0000,00FF00","settings_extruder_temp":240""").copy(size = 260.0)
        assertEquals(SpoolTag(0, 0, 0xFF0000, 190, 240, 250), multi.toTag())
        assertEquals(SpoolTag.of(0), parsed(""""material":"PLA","settings_extruder_temp":20""").copy(size = null).toTag())
        assertEquals(180, parsed(""""material":"PLA","settings_extruder_temp":180""").toTag()!!.minTemp)
    }

    @Test
    fun aStickerFindsItsSpoolOrEverySpoolOfItsFilament() {
        val all = read(
            spool(1, tags = """{"uid":"AA"}""", filamentTags = """{"uid":"FF"}"""), spool(2, filamentTags = """{"uid":"FF"}"""),
        )
        assertEquals(listOf(1), all.withTag("AA").map { it.id })
        assertEquals(listOf(1, 2), all.withTag("FF").map { it.id })
        assertTrue(all.withTag("00").isEmpty())
    }

    @Test
    fun stickerIdsAreHexAndRandomOnesAreRefused() {
        assertEquals("04A2FF", tagUid(byteArrayOf(4, 0xA2.toByte(), -1)))
        assertEquals("CB68A796", tagUid(byteArrayOf(0xCB.toByte(), 0x68, 0xA7.toByte(), 0x96.toByte())))
        assertNull(tagUid(byteArrayOf(8, 1, 2, 3)))
        assertNull(tagUid(byteArrayOf()))
    }

    @Test
    fun addressesAreAcceptedTheWayPeopleTypeThem() {
        assertEquals("http://192.168.1.5:8000", serverUrl(" 192.168.1.5:8000/ "))
        assertEquals("https://spool.example", serverUrl("https://spool.example/api/v1/"))
        assertNull(serverUrl(""))
        assertNull(serverUrl("ftp://x"))
    }

    @Test
    fun aSpoolPutInATrayReplacesTheOneThere() {
        val shelf = read(spool(2, "Shelf")).single()
        answer("[${spool(1, "canvas 2")},${spool(2, "Shelf")},${spool(3, "Canvas 20")}]")
        answer()
        answer()
        val out = runBlocking { api.place(shelf, tray(0, 1), "Storage") }
        assertEquals(listOf(1), out.map { it.id })
        assertEquals("GET /api/v1/spool", sent())
        assertEquals("""PATCH /api/v1/spool/1 {"location":"Storage"}""", sent())
        assertEquals("""PATCH /api/v1/spool/2 {"location":"Canvas 2"}""", sent())
        assertEquals("Canvas 5", tray(1, 0).location)
    }

    @Test
    fun aStickerIsLinkedToASpoolOrAFilament() {
        answer(code = 201)
        answer(code = 201)
        runBlocking { api.link("04AA", TagTarget(false, 5)); api.link("04AA", TagTarget(true, 7)) }
        assertEquals("""POST /api/v1/spool/5/tag {"uid":"04AA"}""", sent())
        assertEquals("""POST /api/v1/filament/7/tag {"uid":"04AA"}""", sent())
    }

    @Test
    fun aTakenStickerNamesItsHolder() {
        fun holder(json: String): TagTarget? {
            answer(json, 409)
            return assertThrows(TagTakenException::class.java) { runBlocking { api.link("04AA", TagTarget(false, 5)) } }.holder
        }
        assertEquals(TagTarget(false, 3), holder("""{"message":"taken","spool_id":3,"filament_id":null}"""))
        assertEquals(TagTarget(true, 7), holder("""{"message":"taken","spool_id":null,"filament_id":7}"""))
        assertNull(holder("""{"message":"taken"}"""))
    }

    @Test
    fun aMovedStickerLeavesItsOldHolderFirst() {
        answer(code = 204, body = "")
        answer(code = 201)
        runBlocking { api.link("04AA", TagTarget(false, 5), from = TagTarget(false, 3)) }
        assertEquals("DELETE /api/v1/spool/3/tag/04AA", sent())
        assertEquals("""POST /api/v1/spool/5/tag {"uid":"04AA"}""", sent())
    }

    @Test
    fun aMoveThatFailsPutsTheStickerBack() {
        answer(code = 204, body = "")
        answer(code = 404)
        answer(code = 201)
        val e = assertThrows(SpoolServerException::class.java) { runBlocking { api.link("04AA", TagTarget(false, 5), TagTarget(true, 7)) } }
        assertEquals(404, e.code)
        assertFalse(e.blocked)
        repeat(2) { sent() }
        assertEquals("""POST /api/v1/filament/7/tag {"uid":"04AA"}""", sent())
    }

    @Test
    fun aLoginPageOrARefusalIsToldFromAServerError() {
        fun failure() = assertThrows(SpoolServerException::class.java) { runBlocking { api.spools() } }
        answer("<html>Log in</html>")
        assertTrue(failure().blocked)
        answer(code = 302)
        assertTrue(failure().blocked)
        for (code in listOf(401, 403)) {
            answer(code = code)
            assertTrue(failure().run { denied && !blocked })
        }
        answer(code = 500)
        assertTrue(failure().run { !denied && !blocked })
    }

    @Test
    fun theSettingsPickTheServer() {
        val http = OkHttpClient()
        val s = SpoolServerSettings(spoolmanUrl = "http://a", filamanUrl = "http://b", linkFilament = true)
        assertNull(SpoolServerSettings().server(http))
        assertEquals(SpoolProvider.SPOOLMAN, s.server(http)!!.provider)
        assertTrue(s.linksFilament)
        val f = s.copy(provider = SpoolProvider.FILAMAN)
        assertEquals("http://b", f.url)
        assertNull(f.server(http)) // no API key yet
        assertEquals(SpoolProvider.FILAMAN, f.copy(filamanKey = "uak.1.x").server(http)!!.provider)
        assertFalse(f.linksFilament)
    }

    private val filaman = FilaMan(OkHttpClient(), serverUrl("${server.hostName}:${server.port}")!!, "uak.1.x")

    private fun page(vararg items: String, total: Int = items.size) = answer("""{"items":[${items.joinToString(",")}],"page":1,"page_size":200,"total":$total}""")
    private fun places() = page("""{"id":1,"name":"Storage"}""", """{"id":2,"name":"canvas 2"}""")
    private fun fm(id: Int, location: Int? = null, uid: String? = null, uid2: String? = null, filament: String = """{"material_type":"PLA+"}""") =
        """{"id":$id,"filament_id":7,"location_id":$location,"rfid_uid":${uid?.let { "\"$it\"" }},"rfid_uid_2":${uid2?.let { "\"$it\"" }},
            "remaining_weight_g":709.7,"filament":$filament}"""

    @Test
    fun filaManSpoolsAreReadOverEveryPage() {
        places()
        page(
            fm(
                5, 2, "04:aa:BB", "04CC", """{"designation":"Teal","material_type":"PLA","material_subgroup":"Matte","raw_material_weight_g":1000.0,
                "extruder_temp_range_c":{"min":200,"max":220},"manufacturer":{"name":"Elegoo"},
                "colors":[{"position":2,"color":{"hex_code":"#FFFFFF"}},{"position":1,"color":{"hex_code":"#1F8A8A"}}]}""",
            ),
            total = 2,
        )
        page("""{"id":6,"filament_id":8}""", total = 2)
        val (full, bare) = runBlocking { filaman.spools() }
        assertEquals("ApiKey uak.1.x", server.takeRequest().headers["Authorization"])
        assertEquals("page=1&page_size=200", server.takeRequest().url.query)
        assertEquals("page=2&page_size=200", server.takeRequest().url.query)
        assertEquals(StockSpool(5, 7, "Elegoo", "Teal", "PLA Matte", 0x1F8A8A, 200..220, 1000.0, 709.7, "canvas 2", setOf("04AABB", "04CC"), emptySet()), full)
        assertEquals(SpoolTag(0, 6, 0x1F8A8A, 200, 220, 1000), full.toTag())
        assertEquals(StockSpool(6, 8, "", "", "", null, null, null, null, "", emptySet(), emptySet()), bare)
    }

    @Test
    fun aHalfOpenFilaManTemperatureRangeCountsAsOneTemperature() {
        fun nozzle(range: String): IntRange? {
            places()
            page(fm(1, filament = """{"extruder_temp_range_c":$range}"""))
            return runBlocking { filaman.spools() }.single().nozzle
        }
        assertEquals(210..210, nozzle("""{"min":210,"max":null}"""))
        assertEquals(230..230, nozzle("""{"min":null,"max":230}"""))
        assertNull(nozzle("""{"min":null,"max":null}"""))
    }

    @Test
    fun aFilaManStickerTakesAFreeSlot() {
        fun link(spool: String, uid: String = "04AA"): String {
            places()
            page(spool)
            answer()
            runBlocking { filaman.link(uid, TagTarget(false, 1)) }
            repeat(2) { sent() }
            return sent()
        }
        assertEquals("""PATCH /api/v1/spools/1 {"rfid_uid":"04AA"}""", link(fm(1)))
        assertEquals("""PATCH /api/v1/spools/1 {"rfid_uid_2":"04AA"}""", link(fm(1, uid = "04:BB")))
        // Already there: nothing to send.
        places()
        page(fm(1, uid = "04:AA"))
        runBlocking { filaman.link("04AA", TagTarget(false, 1)) }
        assertEquals("GET /api/v1/locations", sent())
        assertEquals("include_archived=true&page=1&page_size=200", server.takeRequest().url.query)
    }

    @Test
    fun aFilaManStickerIsOnlyMovedWhenAsked() {
        val target = TagTarget(false, 1)
        fun both(first: String = fm(1)) { places(); page(first, fm(2, uid = "04:AA")) }
        both()
        val held = assertThrows(TagTakenException::class.java) { runBlocking { filaman.link("04AA", target) } }.holder
        assertEquals(TagTarget(false, 2), held)
        both()
        answer()
        runBlocking { filaman.link("04AA", target, from = held) }
        repeat(4) { sent() }
        assertEquals("""PATCH /api/v1/spools/1 {"rfid_uid":"04AA"}""", sent())
        both(fm(1, uid = "01", uid2 = "02"))
        assertThrows(TagsFullException::class.java) { runBlocking { filaman.link("04AA", target, from = held) } }
        places()
        page()
        assertEquals(404, assertThrows(SpoolServerException::class.java) { runBlocking { filaman.link("04AA", target) } }.code)
    }

    @Test
    fun aFilaManSpoolPutInATrayReplacesTheOneThere() {
        val spool = StockSpool(2, 7, "", "", "PLA", null, null, null, null, "", emptySet(), emptySet())
        fun listed() { page(); places(); page(fm(1, 2), fm(2)) }
        listed()
        places()
        answer()
        places()
        answer()
        assertEquals(listOf(1), runBlocking { filaman.place(spool, tray(0, 1), "Storage") }.map { it.id })
        val sent = List(7) { sent() }
        assertEquals("""POST /api/v1/spools/1/move {"location_id":1}""", sent[4])
        assertEquals("""POST /api/v1/spools/2/move {"location_id":2}""", sent[6])
        // An empty tray whose location FilaMan doesn't know yet, and no storage location for the next one.
        listed()
        places()
        answer("""{"id":9}""", 201)
        answer()
        assertTrue(runBlocking { filaman.place(spool, tray(0, 3), "") }.isEmpty())
        val made = List(6) { sent() }
        assertEquals("""POST /api/v1/locations {"name":"Canvas 4"}""", made[4])
        assertEquals("""POST /api/v1/spools/2/move {"location_id":9}""", made[5])
        listed()
        answer()
        places()
        answer()
        runBlocking { filaman.place(spool, tray(0, 1), "") }
        assertEquals("""POST /api/v1/spools/1/move {"location_id":null}""", List(6) { sent() }[3])
    }

    private fun printers(vararg slots: String) {
        page("""{"id":4,"driver_key":"bambuddy","is_active":true}""", """{"id":3,"driver_key":"centauri_cc1","is_active":true}""")
        answer(slots.joinToString(",", "[", "]"))
    }
    private fun slot(index: String, spool: Int?) =
        """{"is_active":true,"custom_fields":{"slot_index":"$index","cc1_canvas":true},"assignment":{"spool_id":$spool}}"""
    private val holder = """{"is_active":true,"custom_fields":{"slot_index":"0-0"},"assignment":{"spool_id":9}}"""
    private fun stock(id: Int) = StockSpool(id, 7, "", "", "PLA", null, null, null, null, "", emptySet(), emptySet())

    @Test
    fun withTheCentauriPluginATrayIsItsSlot() {
        printers(holder, slot("1-0", null), slot("1-1", 2))
        places()
        page(fm(1, 2), fm(2))
        assertEquals(listOf(2), runBlocking { filaman.inTray(tray(0, 1)) }.map { it.id })
        printers(holder, slot("1-0", null))
        assertTrue(runBlocking { filaman.inTray(tray(0, 0)) }.isEmpty())
        // No Canvas seen yet, or no plugin: the tray is a location.
        printers(holder)
        places()
        page(fm(1, 2), fm(2))
        assertEquals(listOf(1), runBlocking { filaman.inTray(tray(0, 1)) }.map { it.id })
        answer("[${spool(1, "Canvas 2")}]")
        assertEquals(listOf(1), runBlocking { api.inTray(tray(0, 1)) }.map { it.id })
    }

    @Test
    fun aSpoolMovesBetweenSlotsThroughThePlugin() {
        printers(holder, slot("1-0", 1), slot("1-1", 2))
        answer()
        answer()
        places()
        page(fm(1), fm(2))
        places()
        answer()
        assertEquals(listOf(2), runBlocking { filaman.place(stock(1), tray(0, 1), "Storage") }.map { it.id })
        val sent = List(8) { server.takeRequest() }
        fun body(i: Int) = JSONObject(sent[i].body!!.utf8())
        assertEquals("/api/v1/printers/3/driver/action", sent[2].url.encodedPath)
        assertEquals("remove_spool 1 1 0", body(2).run { getString("action") + getJSONObject("params").run { " ${getInt("spool_id")} ${getInt("ams_id")} ${getInt("tray_id")}" } })
        assertEquals("send_filament_to_tray 1 1 1", body(3).run { getString("action") + getJSONObject("params").run { " ${getInt("spool_id")} ${getInt("ams_id")} ${getInt("tray_id")}" } })
        assertEquals("/api/v1/spools/2/move", sent[7].url.encodedPath)
    }

    @Test
    fun anEmptySlotJustTakesTheSpoolAndTheSameSpoolChangesNothing() {
        printers(slot("1-0", 1), slot("1-1", null))
        assertTrue(runBlocking { filaman.place(stock(1), tray(0, 0), "Storage") }.isEmpty())
        printers(slot("1-0", 1), slot("1-1", null))
        answer()
        places()
        page(fm(1), fm(2))
        assertTrue(runBlocking { filaman.place(stock(2), tray(0, 1), "Storage") }.isEmpty())
        // The one taken out stays without a location when none is set for that.
        printers(slot("1-0", 1))
        answer()
        places()
        page(fm(1), fm(2))
        assertEquals(listOf(1), runBlocking { filaman.place(stock(2), tray(0, 0), "") }.map { it.id })
    }

    @Test
    fun aRefusedSlotSaysWhy() {
        printers(slot("1-0", null))
        answer("""{"detail":{"code":"action_failed","message":"Wait until the print has ended"}}""", 500)
        val e = assertThrows(SpoolServerException::class.java) { runBlocking { filaman.place(stock(1), tray(0, 0), "Storage") } }
        assertEquals("Wait until the print has ended", e.reason)
        assertNull(SpoolServerException(500, "oops").reason)
        assertNull(SpoolServerException(500, """{"detail":{"message":" "}}""").reason)
    }
}
