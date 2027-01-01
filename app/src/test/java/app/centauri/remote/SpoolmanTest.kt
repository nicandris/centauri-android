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

/** The Spoolman lab against a local HTTP server; the JSON is what Spoolman 0.27.1 answers, trimmed. */
class SpoolmanTest {
    private val server = MockWebServer().apply { start() }
    private val api = Spoolman(OkHttpClient.Builder().followRedirects(false).build(), spoolmanUrl("${server.hostName}:${server.port}/")!!)

    @After
    fun tearDown() = server.close()

    private fun answer(body: String = "{}", code: Int = 200) = server.enqueue(MockResponse.Builder().code(code).body(body).build())

    /** The next request as "METHOD path body". */
    private fun sent() = server.takeRequest().let { "${it.method} ${it.url.encodedPath} ${it.body?.utf8().orEmpty()}".trim() }

    private fun spool(id: Int, location: String = "", tags: String = "", filamentTags: String = "", filament: String = """"material":"PLA+"""") =
        """{"id":$id,"filament":{"id":7,$filament,"weight":1000.0,"tags":[$filamentTags]},"remaining_weight":709.7,
            "location":"$location","archived":false,"tags":[$tags]}"""

    private fun parsed(filament: String) = SpoolmanSpool.parse(JSONObject(spool(1, filament = filament)))
    private fun tray(unit: Int, n: Int) = Tray(unit, n, true, "", "", "", null)

    @Test
    fun aSpoolIsReadWithItsFilament() {
        val filament = """"name":"Black","material":"PLA+","vendor":{"id":1,"name":"Elegoo"},"color_hex":"1E1E1EFF","settings_extruder_temp":215"""
        answer("[" + spool(5, "Canvas 2", """{"uid":"04AA"}""", """{"uid":"CB68"}""", filament) + "]")
        val s = runBlocking { api.spools() }.single()
        assertEquals("GET /api/v1/spool", sent())
        assertEquals(SpoolmanSpool(5, 7, "Elegoo", "Black", "PLA+", 0x1E1E1E, 215, 1000.0, 709.7, "Canvas 2", setOf("04AA"), setOf("CB68")), s)
        assertEquals("Elegoo PLA+ Black", s.title)
    }

    @Test
    fun aSpoolWithAlmostNothingFilledInStillLoads() {
        val s = SpoolmanSpool.parse(JSONObject("""{"id":1,"filament":{"id":2,"name":null}}"""))
        assertEquals(SpoolmanSpool(1, 2, "", "", "", null, null, null, null, "", emptySet(), emptySet()), s)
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
        val all = listOf(
            spool(1, tags = """{"uid":"AA"}""", filamentTags = """{"uid":"FF"}"""), spool(2, filamentTags = """{"uid":"FF"}"""),
        ).map { SpoolmanSpool.parse(JSONObject(it)) }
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
        assertEquals("http://192.168.1.5:8000", spoolmanUrl(" 192.168.1.5:8000/ "))
        assertEquals("https://spool.example", spoolmanUrl("https://spool.example/api/v1/"))
        assertNull(spoolmanUrl(""))
        assertNull(spoolmanUrl("ftp://x"))
    }

    @Test
    fun aSpoolPutInATrayReplacesTheOneThere() {
        answer("[${spool(1, "canvas 2")},${spool(2, "Shelf")},${spool(3, "Canvas 20")}]")
        answer()
        answer()
        val out = runBlocking { api.place(SpoolmanSpool.parse(JSONObject(spool(2, "Shelf"))), tray(0, 1), "Storage") }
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
        val e = assertThrows(SpoolmanException::class.java) { runBlocking { api.link("04AA", TagTarget(false, 5), TagTarget(true, 7)) } }
        assertEquals(404, e.code)
        assertFalse(e.blocked)
        repeat(2) { sent() }
        assertEquals("""POST /api/v1/filament/7/tag {"uid":"04AA"}""", sent())
    }

    @Test
    fun theConnectionTestTellsSpoolmanFromALoginPage() {
        answer("""{"version":"0.27.1"}""")
        assertEquals("0.27.1", runBlocking { api.version() })
        fun blocked() = assertThrows(SpoolmanException::class.java) { runBlocking { api.version() } }.blocked
        answer("<html>Log in</html>")
        assertTrue(blocked())
        for (code in listOf(302, 401, 403)) {
            answer(code = code)
            assertTrue(blocked())
        }
        answer(code = 500)
        assertFalse(blocked())
    }
}
