package app.centauri.remote

import android.os.Looper
import androidx.activity.compose.setContent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class CameraViewTest {
    private val looper get() = shadowOf(Looper.getMainLooper())

    /** The stream requests run on OkHttp's threads, the retry delay on the (hand-driven) main looper. */
    private fun run(seconds: Int, until: () -> Boolean = { false }) {
        repeat(seconds) {
            if (until()) return
            looper.idleFor(Duration.ofSeconds(1))
            Thread.sleep(50)
            looper.idle()
        }
    }

    @Test
    fun theStreamIsLeftAloneWhileTheAppIsInTheBackground() {
        val server = MockWebServer()
        repeat(100) { server.enqueue(MockResponse(code = 503)) }
        server.start()
        // A camera with a stream URL, as a real printer has (the demo only shows a still).
        val link = object : PrinterLink by DemoPrinter(Hub.scope) {
            override val stillFrame: Int? = null
            override val videoUrl: StateFlow<String?> = MutableStateFlow(server.url("/video").toString())
        }
        val activity = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup()
        activity.get().setContent { CameraView(link, OkHttpClient(), false, false, {}, {}) }
        run(200) { server.requestCount > 0 }
        assert(server.requestCount > 0) { "the stream was never asked for" }
        activity.pause().stop()
        run(1) // a request already on its way
        val stopped = server.requestCount
        run(60)
        assertEquals(stopped, server.requestCount)
        activity.restart().start().resume()
        run(200) { server.requestCount > stopped }
        assert(server.requestCount > stopped) { "the stream did not come back" }
        activity.pause().stop().destroy()
        server.close()
    }
}
