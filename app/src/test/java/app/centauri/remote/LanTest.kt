package app.centauri.remote

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_ETHERNET
import android.net.NetworkCapabilities.TRANSPORT_VPN
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.net.InetAddress
import java.net.ServerSocket

/** Which network LAN traffic goes out on, and the sockets opened there. */
@RunWith(RobolectricTestRunner::class)
class LanTest {
    private fun pick(active: String?, vararg networks: Pair<String, Int>) =
        pickLan(active, networks.map { it.first }) { n, t -> networks.any { it.first == n && it.second == t } }

    @Test
    fun wifiIsUsedOnlyWhenTheDefaultRouteWouldMissTheLan() {
        assertEquals("wifi", pick("mobile", "mobile" to TRANSPORT_CELLULAR, "wifi" to TRANSPORT_WIFI))
        assertEquals("eth", pick("mobile", "mobile" to TRANSPORT_CELLULAR, "eth" to TRANSPORT_ETHERNET))
        assertEquals("wifi", pick(null, "wifi" to TRANSPORT_WIFI)) // no default network at all
        assertNull(pick("wifi", "wifi" to TRANSPORT_WIFI)) // the default already is the LAN
        assertNull(pick("eth", "eth" to TRANSPORT_ETHERNET))
        // A VPN is the user's route to the printer (away from home): leave it alone.
        assertNull(pick("vpn", "vpn" to TRANSPORT_VPN, "wifi" to TRANSPORT_WIFI))
        assertNull(pick("mobile", "mobile" to TRANSPORT_CELLULAR)) // nothing better to offer
    }

    private fun caps(transport: Int): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().also { shadowOf(it).addTransportType(transport) }

    @Test
    fun theTrackerFollowsTheSystemsNetworks() {
        val cm = RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java)
        val mobile = cm.activeNetwork!!
        @Suppress("DEPRECATION")
        val wifi = cm.allNetworks.first { it != mobile }
        val t = LanTracker()
        t.defaultNetwork.onAvailable(mobile)
        t.everyNetwork.onCapabilitiesChanged(mobile, caps(TRANSPORT_CELLULAR))
        assertNull(t.network) // nothing better than mobile data yet
        t.everyNetwork.onCapabilitiesChanged(wifi, caps(TRANSPORT_WIFI))
        assertEquals(wifi, t.network)
        // The Wi-Fi becomes the default route, then goes away: back to the default.
        t.defaultNetwork.onAvailable(wifi)
        assertNull(t.network)
        t.defaultNetwork.onLost(mobile) // not the default: changes nothing
        assertNull(t.network)
        t.defaultNetwork.onLost(wifi)
        assertEquals(wifi, t.network)
        t.everyNetwork.onLost(wifi)
        assertNull(t.network)
        // Hub.init registered its own with the system.
        assertTrue(shadowOf(cm).networkCallbacks.isNotEmpty())
    }

    @Test
    fun withoutALanNetworkSocketsUseTheDefaultRoute() {
        val factory = LanSocketFactory { null }
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            val host = server.inetAddress
            val port = server.localPort
            val local = InetAddress.getLoopbackAddress()
            listOf(
                factory.createSocket().apply { connect(java.net.InetSocketAddress(host, port)) },
                factory.createSocket(host.hostAddress!!, port),
                factory.createSocket(host.hostAddress!!, port, local, 0),
                factory.createSocket(host, port),
                factory.createSocket(host, port, local, 0),
            ).forEach { it.use { s -> assertTrue(s.isConnected) } }
        }
        // Discovery's UDP socket too (the real scan isn't run in tests: it would broadcast on the host's network).
        lanDatagramSocket(null).use { assertTrue(it.isBound) }
    }

    @Test
    fun onlyDottedIpv4AddressesAreTried() {
        assertTrue(isIpv4("192.168.1.40"))
        assertTrue(isIpv4("10.0.0.255"))
        assertTrue(isIpv4("0.0.0.0"))
        listOf("", "192.168.1", "192.168.1.256", "192.168.1.40.1", "printer.local", "192.168..40", "1234.1.1.1", "-1.2.3.4")
            .forEach { assertFalse(it, isIpv4(it)) }
        // Digits of another script would be looked up as a host name; a leading zero can read as octal.
        listOf("\u0661\u0669\u0662.168.1.40", "010.001.001.001", "192.168.01.40").forEach { assertFalse(it, isIpv4(it)) }
    }
}
