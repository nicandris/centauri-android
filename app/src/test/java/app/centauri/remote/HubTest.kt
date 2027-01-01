package app.centauri.remote

import android.os.Looper
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog

/** What the app remembers between launches. Robolectric starts [CentauriApp], which runs [Hub.init]. */
@RunWith(RobolectricTestRunner::class)
class HubTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val saved get() = app.getSharedPreferences("printer", 0)

    @Before
    fun reset() { // Hub is a process-wide object; tests share it
        Hub.forget()
        Hub.setMoonraker(false)
    }

    @Test
    fun theNotificationChannelsExistBeforeAnyPrintIsMonitored() {
        // The system's "Alert types and sounds" page lists only existing channels.
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        assertEquals(Notice.entries.map { it.channel }.toSet(), nm.notificationChannels.map { it.id }.toSet())
    }

    @Test
    fun aPickedPrinterIsRestoredOnTheNextLaunch() {
        assertNull(Hub.client.value)
        val p = Printer("Shop", "192.168.1.20", "m1", "c1")
        Hub.pick(p)
        Hub.rememberName("Garage")
        Hub.init(app) // next launch
        assertEquals(p.copy(name = "Garage"), Hub.client.value!!.printer)

        Hub.forget()
        assertNull(Hub.client.value)
        Hub.init(app)
        assertNull(Hub.client.value)
    }

    @Test
    fun aRenameOnThePrintersScreenIsSaved() {
        Hub.pick(Printer("Shop", "192.168.1.20", "m1", "c1"))
        @Suppress("UNCHECKED_CAST")
        val name = SdcpClient::class.java.getDeclaredField("_name").apply { isAccessible = true }
            .get(Hub.client.value) as MutableStateFlow<String>
        name.value = "Workshop" // what an attributes push from the printer does
        shadowOf(Looper.getMainLooper()).idle()
        Hub.init(app)
        assertEquals("Workshop", Hub.client.value!!.printer.name)
    }

    @Test
    fun theDemoIsNeverSaved() {
        Hub.startDemo()
        assertTrue(Hub.client.value is DemoPrinter)
        Hub.rememberName("Not saved")
        assertFalse(saved.contains("ip"))
        assertFalse(saved.contains("name"))
        Hub.startDemo() // replacing the demo shuts the old one down
        assertTrue(Hub.client.value is DemoPrinter)
    }

    @Test
    fun sortOrderPersistsAndFallsBackToNewest() {
        Hub.init(app)
        Hub.setOrder(ListOrder(SortBy.NAME, unknownFirst = false))
        Hub.init(app)
        assertEquals(ListOrder(SortBy.NAME, unknownFirst = false), Hub.order.value)
        saved.edit().putString("sort", "GONE").commit()
        Hub.init(app)
        assertEquals(ListOrder(unknownFirst = false), Hub.order.value)
        Hub.setOrder(ListOrder())
    }

    @Test
    fun timeChipIsOnUntilSwitchedOff() {
        saved.edit().remove("timeChip").commit()
        Hub.init(app)
        assertEquals(true, Hub.timeChip.value)
        Hub.setTimeChip(false)
        Hub.init(app)
        assertEquals(false, Hub.timeChip.value)
        Hub.setTimeChip(true)
    }

    @Test
    fun clockWarningIsOnUntilSwitchedOff() {
        saved.edit().remove("clockWarning").commit()
        Hub.init(app)
        assertEquals(true, Hub.clockWarning.value)
        Hub.setClockWarning(false)
        Hub.init(app)
        assertEquals(false, Hub.clockWarning.value)
        Hub.setClockWarning(true)
    }

    @Test
    fun notificationKindsAndTheReminderPersist() {
        saved.edit().remove("remindBefore").remove("notices").commit()
        Hub.init(app)
        assertEquals(10, Hub.remindBefore.value)
        assertEquals(Notice.defaults, Hub.notices.value)
        Hub.setRemindBefore(15)
        Hub.setNotice(Notice.TIME_LEFT, true)
        Hub.setNotice(Notice.PAUSED, false)
        saved.edit().putInt("remindBefore", 5).commit() // read back from storage, not memory
        Hub.init(app)
        assertEquals(5, Hub.remindBefore.value)
        assertEquals(Notice.defaults + Notice.TIME_LEFT - Notice.PAUSED, Hub.notices.value)
        // A kind that no longer exists in this version is dropped quietly.
        saved.edit().putStringSet("notices", setOf("COMPLETED", "GONE")).commit()
        Hub.init(app)
        assertEquals(setOf(Notice.COMPLETED), Hub.notices.value)
        // A kind added by a later version (as if ERROR and TIME_LEFT were new) starts at its default, not off…
        val knownThen = (Notice.entries - Notice.ERROR - Notice.TIME_LEFT).map { it.name }.toSet()
        saved.edit().putStringSet("notices", setOf("COMPLETED")).putStringSet("noticesKnown", knownThen).commit()
        Hub.init(app)
        assertEquals(setOf(Notice.COMPLETED, Notice.ERROR), Hub.notices.value)
        // …and once the user switches it off, it stays off.
        Hub.setNotice(Notice.ERROR, false)
        Hub.init(app)
        assertEquals(setOf(Notice.COMPLETED), Hub.notices.value)
        saved.edit().remove("remindBefore").remove("notices").remove("noticesKnown").commit()
        Hub.init(app)
    }

    @Test
    fun dynamicColourPersists() {
        saved.edit().remove("dynamicColor").commit()
        Hub.init(app)
        assertFalse(Hub.dynamicColor.value)
        Hub.setDynamicColor(true)
        Hub.init(app)
        assertTrue(Hub.dynamicColor.value)
        Hub.setDynamicColor(false)
    }

    @Test
    fun spoolTabPersists() {
        saved.edit().remove("spoolTab").commit()
        Hub.init(app)
        assertFalse(Hub.spoolTab.value)
        Hub.setSpoolTab(true)
        Hub.init(app)
        assertTrue(Hub.spoolTab.value)
        Hub.setSpoolTab(false)
    }

    @Test
    fun spoolServerSettingsPersist() {
        Hub.init(app)
        assertEquals(SpoolServerSettings(), Hub.spoolServer.value)
        val s = SpoolServerSettings(SpoolProvider.FILAMAN, "http://10.0.0.5:7912", "http://10.0.0.5:8083", "uak.1.x", linkFilament = true, storage = "Shelf")
        Hub.setSpoolServer(s)
        Hub.init(app)
        assertEquals(s, Hub.spoolServer.value)
        Hub.setSpoolServer(SpoolServerSettings())
    }

    @Test
    fun theStartUpCheckRunsOnceAndRemembersADismissal() = kotlinx.coroutines.runBlocking {
        val server = mockwebserver3.MockWebServer().apply { start() }
        val url = server.url("/latest").toString()
        fun release(tag: String) = mockwebserver3.MockResponse(
            body = """{"tag_name":"v$tag","html_url":"https://github.com/nicandris/centauri-android/releases/tag/v$tag"}""",
        )
        saved.edit().remove("updateCheck").remove("updateDismissed").commit()
        Hub.init(app)
        assertTrue(Hub.updateCheck.value)
        Hub.updateChecked = false
        server.enqueue(release("1.0.0"))
        Hub.checkForUpdateAtStart("0.9.13", url)
        assertEquals("1.0.0", Hub.update.value?.version)
        // Once per process: a second start (a rotation) asks nothing.
        Hub.checkForUpdateAtStart("0.9.13", url)
        assertEquals(1, server.requestCount)
        // A dismissed release stays hidden on the next start; a newer one shows.
        Hub.dismissUpdate()
        assertNull(Hub.update.value)
        Hub.dismissUpdate()
        Hub.updateChecked = false
        server.enqueue(release("1.0.0"))
        Hub.checkForUpdateAtStart("0.9.13", url)
        assertNull(Hub.update.value)
        Hub.updateChecked = false
        server.enqueue(release("1.0.1"))
        Hub.checkForUpdateAtStart("0.9.13", url)
        assertEquals("1.0.1", Hub.update.value?.version)
        // Switched off: the banner goes, the choice is kept and GitHub isn't asked.
        Hub.setUpdateCheck(false)
        assertNull(Hub.update.value)
        Hub.init(app)
        assertFalse(Hub.updateCheck.value)
        Hub.updateChecked = false
        Hub.checkForUpdateAtStart("0.9.13", url)
        assertEquals(3, server.requestCount)
        Hub.setUpdateCheck(true)
        server.close()
    }

    @Test
    fun aStartUpCheckThatGotNoAnswerIsTriedAgainOnTheNextStart() = kotlinx.coroutines.runBlocking {
        val server = mockwebserver3.MockWebServer().apply { start() }
        val url = server.url("/latest").toString()
        saved.edit().remove("updateCheck").remove("updateDismissed").commit()
        Hub.init(app)
        Hub.updateChecked = false
        server.enqueue(mockwebserver3.MockResponse(code = 403)) // rate-limited, or no internet yet
        Hub.checkForUpdateAtStart("0.9.13", url)
        assertNull(Hub.update.value)
        assertFalse(Hub.updateChecked)
        server.enqueue(mockwebserver3.MockResponse(
            body = """{"tag_name":"v1.0.0","html_url":"https://github.com/nicandris/centauri-android/releases/tag/v1.0.0"}""",
        ))
        Hub.checkForUpdateAtStart("0.9.13", url) // the next start
        assertEquals("1.0.0", Hub.update.value?.version)
        assertTrue(Hub.updateChecked)
        Hub.setUpdateCheck(false) // clears the banner for the other tests
        Hub.setUpdateCheck(true)
        server.close()
    }

    @Test
    fun labsStartOffPersistAndForgetRetiredOnes() {
        Lab.entries.forEach { Hub.setLab(it, false) }
        Hub.init(app)
        assertEquals(emptySet<Lab>(), Hub.labs.value)
        Hub.setLab(Lab.PRINT_STEPS, true)
        Hub.setLab(Lab.USB_STORAGE, true)
        Hub.setLab(Lab.USB_STORAGE, false)
        Hub.init(app)
        assertEquals(setOf(Lab.PRINT_STEPS), Hub.labs.value)
        // A lab that no longer exists in this version is dropped quietly.
        saved.edit().putStringSet("labs", setOf("PRINT_STEPS", "JOG")).commit()
        Hub.init(app)
        assertEquals(setOf(Lab.PRINT_STEPS), Hub.labs.value)
        Hub.setLab(Lab.PRINT_STEPS, false)
    }

    @Test
    fun startChoicesAreRememberedPerPrinter() {
        assertNull(Hub.startChoices("never-started"))
        Hub.rememberStart("m1", StartChoices(1, autoLevel = true, timelapse = true))
        Hub.rememberStart("m2", StartChoices(0, autoLevel = false, timelapse = false))
        Hub.init(app) // next launch
        assertEquals(StartChoices(1, autoLevel = true, timelapse = true), Hub.startChoices("m1"))
        assertEquals(StartChoices(0, autoLevel = false, timelapse = false), Hub.startChoices("m2"))
    }

    @Test
    fun presetsAndNotificationSettingPersist() {
        val a = Preset("PETG", 245, 75)
        Hub.savePreset(a)
        Hub.savePreset(Preset("petg", 250, 80)) // same name, any case: replaces
        Hub.savePreset(Preset("PLA", 210, 55))
        Hub.setNotifications(false)
        Hub.init(app)
        assertEquals(listOf("petg", "PLA"), Hub.presets.value.map { it.name })
        assertFalse(Hub.notifications.value)
        Hub.deletePreset(Hub.presets.value[0])
        Hub.init(app)
        assertEquals(listOf("PLA"), Hub.presets.value.map { it.name })
    }

    @Test
    fun aPrinterWithANewAddressIsFoundAgainAndSaved() = kotlinx.coroutines.runBlocking {
        val saved = Printer("Shop", "192.168.1.20", "m1", "c1")
        Hub.startDemo()
        assertNull(Hub.relocate { listOf(saved) }) // nothing to look for in the demo
        Hub.pick(saved)
        val first = Hub.client.value
        assertNull(Hub.relocate { emptyList() })
        assertTrue(first === Hub.client.value)
        // Still at its address: same client, it just reconnects.
        assertEquals(saved, Hub.relocate { listOf(saved) })
        assertTrue(first === Hub.client.value)
        // Asked again while looking: one search at a time.
        var inner: Printer? = saved
        Hub.relocate { inner = Hub.relocate { listOf(saved) }; emptyList() }
        assertNull(inner)
        assertFalse(Hub.searching.value)
        val there = saved.copy(ip = "192.168.1.31", connId = "c2")
        val moved = Hub.relocate { listOf(there) }
        assertEquals("192.168.1.31", moved!!.ip)
        assertEquals(saved, Hub.client.value!!.printer) // found, but not used until confirmed
        Hub.moveTo(saved.copy(mainboardId = "other", ip = "192.168.1.99")) // not this printer: ignored
        assertEquals(saved, Hub.client.value!!.printer)
        Hub.moveTo(there)
        assertEquals(there, Hub.client.value!!.printer) // used from now on
        Hub.moveTo(there) // already there: nothing to do
        assertEquals(there, Hub.client.value!!.printer)
        // So far only a discovery reply says so, which anyone on the network can send: not saved yet.
        Hub.init(app) // next launch
        assertEquals(saved, Hub.client.value!!.printer)
        // Saved once the printer at the new address has identified itself over SDCP.
        assertEquals(there, Hub.relocate { listOf(there) })
        Hub.moveTo(there)
        @Suppress("UNCHECKED_CAST")
        val identified = SdcpClient::class.java.getDeclaredField("_identified").apply { isAccessible = true }
            .get(Hub.client.value) as MutableStateFlow<Boolean>
        identified.value = true // what a message on the printer's own topic does
        shadowOf(Looper.getMainLooper()).idle()
        Hub.init(app)
        assertEquals(there, Hub.client.value!!.printer)
        // Switched to another printer while the search ran: that choice wins.
        assertNull(Hub.relocate { Hub.startDemo(); listOf(saved) })
        assertTrue(Hub.client.value is DemoPrinter)
        // The real search is the default; one cancelled before it starts sends nothing on the test host's network.
        Hub.pick(saved)
        val search = async { coroutineContext.job.cancel(); Hub.relocate() }
        search.join()
        assertTrue(search.isCancelled)
        assertFalse(Hub.searching.value)
    }

    @Test
    fun aFailingBackgroundJobIsLoggedNotACrash() {
        ShadowLog.clear()
        Hub.scope.launch { throw IllegalStateException("boom") }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(ShadowLog.getLogsForTag(Hub.TAG).any { it.throwable?.message == "boom" })
    }

    @Test
    fun forgettingAPrinterForgetsItsStartChoices() {
        val choices = StartChoices(1, autoLevel = false, timelapse = true)
        Hub.pick(Printer("Shop", "192.168.1.20", "m1", "c1"))
        Hub.rememberStart("m1", choices)
        Hub.rememberStart("m2", choices) // another printer's stay
        assertEquals(choices, Hub.startChoices("m1"))
        Hub.forget()
        assertNull(Hub.startChoices("m1"))
        assertEquals(choices, Hub.startChoices("m2"))
        Hub.forget() // nothing saved: nothing to remove
    }

    @Test
    fun printersSavedBeforeBackendsAreSdcpAndOnlySdcpHasEveryFeature() {
        Hub.pick(Printer("Shop", "192.168.1.20", "m1", "c1"))
        saved.edit().remove("backend").commit() // as saved by an older version
        Hub.init(app)
        assertEquals(Backend.SDCP, Hub.client.value!!.printer.backend)
        assertTrue(Hub.client.value is SdcpClient)
        assertEquals(Feature.entries.toSet(), Hub.client.value!!.features)
        Hub.startDemo()
        assertEquals(Feature.entries.toSet() - Feature.FIND, Hub.client.value!!.features)
    }

    @Test
    fun aMoonrakerPrinterIsOnlyConnectedWhileItsSwitchIsOn() = kotlinx.coroutines.runBlocking {
        assertFalse(Hub.moonraker.value) // off until switched on
        assertTrue(Hub.moonrakerSwitchAsks(true)) // on is always confirmed; off only when it disconnects the printer in use
        assertFalse(Hub.moonrakerSwitchAsks(false))
        val klipper = Printer("", "192.168.1.30", "moonraker:192.168.1.30", "", Backend.MOONRAKER)
        Hub.setMoonraker(true)
        Hub.pick(klipper)
        assertTrue(Hub.client.value is MoonrakerClient)
        assertTrue(Hub.moonrakerSwitchAsks(false))
        Hub.rememberName("centauri") // its host name is saved like any printer's name
        Hub.init(app) // next launch
        assertTrue(Hub.moonraker.value)
        assertEquals(klipper.copy(name = "centauri"), Hub.client.value!!.printer)
        assertNull(Hub.relocate { listOf(klipper) }) // no discovery to ask

        // Switched off: let go of at once, and not connected on the next launch either.
        Hub.setMoonraker(false)
        assertNull(Hub.client.value)
        Hub.init(app)
        assertFalse(Hub.moonraker.value)
        assertNull(Hub.client.value)
        // It stays saved, for when the switch goes back on: at the next launch, or from the demo (the way back to Settings).
        Hub.setMoonraker(true)
        assertEquals(klipper.copy(name = "centauri"), Hub.client.value!!.printer)
        Hub.init(app)
        assertEquals(klipper.copy(name = "centauri"), Hub.client.value!!.printer)
        Hub.setMoonraker(false)
        Hub.startDemo()
        Hub.setMoonraker(true)
        assertEquals(klipper.copy(name = "centauri"), Hub.client.value!!.printer)

        // The switch leaves other printers alone.
        val stock = Printer("Shop", "192.168.1.20", "m1", "c1")
        Hub.pick(stock)
        Hub.setMoonraker(false)
        assertEquals(stock, Hub.client.value!!.printer)
        Hub.init(app)
        assertEquals(stock, Hub.client.value!!.printer)
    }

    @Test
    fun aTypedInAddressIsAskedForMoonrakerOnlyWhileItsSwitchIsOn() = kotlinx.coroutines.runBlocking {
        val server = mockwebserver3.MockWebServer().apply { start(java.net.InetAddress.getByName("127.0.0.1"), 0) }
        val ip = "127.0.0.1"
        // A UDP port where nothing answers discovery, and a short window to wait for it.
        val silent = java.net.DatagramSocket(0, java.net.InetAddress.getLoopbackAddress())
        suspend fun find() = Hub.findAt(ip, server.port, windowMs = 60, discoveryPort = silent.localPort)
        // Off: SDCP discovery alone, as before.
        assertNull(find())
        assertNull(Hub.findAt(ip, windowMs = 60, discoveryPort = silent.localPort))
        assertEquals(0, server.requestCount)

        Hub.setMoonraker(true)
        server.enqueue(mockwebserver3.MockResponse(body = """{"result":{"klippy_connected":true,"klippy_state":"ready","api_version_string":"1.5.0"}}"""))
        assertEquals(Printer("", ip, "moonraker:$ip", "", Backend.MOONRAKER), find())
        assertEquals("/server/info", server.takeRequest().url.encodedPath)
        // Something else answering there, or nothing at all, is no printer.
        server.enqueue(mockwebserver3.MockResponse(body = "<html>a router</html>"))
        assertNull(find())
        server.enqueue(mockwebserver3.MockResponse(code = 404))
        assertNull(find())
        val requests = server.requestCount

        // A printer that answers SDCP discovery is that: nothing else is asked.
        val stock = java.net.DatagramSocket(0, java.net.InetAddress.getLoopbackAddress())
        kotlin.concurrent.thread {
            val buf = ByteArray(64)
            val probe = java.net.DatagramPacket(buf, buf.size).also(stock::receive)
            val reply = """{"Id":"c1","Data":{"Name":"Shop","MainboardID":"m1"}}""".toByteArray()
            stock.send(java.net.DatagramPacket(reply, reply.size, probe.socketAddress))
        }
        assertEquals(Printer("Shop", ip, "m1", "c1"), Hub.findAt(ip, server.port, windowMs = 5_000, discoveryPort = stock.localPort))
        assertEquals(requests, server.requestCount)
        stock.close()
        server.close()
        assertNull(find())
        silent.close()
        Hub.setMoonraker(false)
    }
}
