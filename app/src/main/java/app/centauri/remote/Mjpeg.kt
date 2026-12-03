package app.centauri.remote

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Cuts a byte stream into JPEG frames on the SOI (FF D8) / EOI (FF D9) markers, so the
 * multipart boundary format of the printer's MJPEG stream doesn't matter.
 */
// ponytail: a JPEG with an embedded EXIF thumbnail would be cut at the inner EOI; the
// printer's camera frames carry none. Parse multipart Content-Length if that changes.
class JpegSplitter(private val maxFrame: Int = 4 shl 20) {
    private var buf = ByteArrayOutputStream()
    private var inFrame = false
    private var prev = -1

    fun feed(bytes: ByteArray, n: Int): List<ByteArray> {
        val frames = mutableListOf<ByteArray>()
        // Frame bytes are copied a run at a time, not one by one: [from] is where the uncopied run starts.
        var from = 0
        for (i in 0 until n) {
            val b = bytes[i].toInt() and 0xFF
            if (!inFrame) {
                if (prev == 0xFF && b == 0xD8) {
                    inFrame = true
                    buf.reset(); buf.write(0xFF) // the FF may have ended the last chunk; the D8 starts the run
                    from = i
                }
            } else if (prev == 0xFF && b == 0xD9) {
                buf.write(bytes, from, i + 1 - from)
                frames += buf.toByteArray()
                inFrame = false
            } else if (buf.size() + (i + 1 - from) > maxFrame) {
                inFrame = false // no EOI in sight: resync on the next SOI
                buf = ByteArrayOutputStream() // and don't keep megabytes of capacity for the rest of the stream
            }
            prev = b
        }
        if (inFrame) buf.write(bytes, from, n - from)
        return frames
    }
}

/** Camera frames are decoded no larger than about this on the longer side (see [decodeScaled]); the printer's are 1080p at most. */
private const val MAX_FRAME_PX = 1920

fun mjpegFrames(http: OkHttpClient, url: String): Flow<Bitmap> = callbackFlow<ByteArray> {
    val call = http.newCall(Request.Builder().url(url).build())
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { close(e) }
        override fun onResponse(call: Call, response: Response) {
            response.use {
                // An error page holds no frames; failing lets the view report it instead of spinning.
                if (!it.isSuccessful) { close(IOException("HTTP ${it.code} for $url")); return }
                val input = it.body.byteStream()
                val splitter = JpegSplitter()
                val chunk = ByteArray(16 * 1024)
                try {
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        for (jpeg in splitter.feed(chunk, n)) trySend(jpeg)
                    }
                    close()
                } catch (e: IOException) { close(e) }
            }
        }
    })
    awaitClose { call.cancel() }
}
    // A slow collector only ever sees the newest frame: frames it would drop are skipped as bytes,
    // before decoding, and decoding happens off the main thread.
    .conflate()
    // RGB_565 halves each frame's memory (a camera JPEG has no alpha).
    // ponytail: still a new Bitmap per frame; reusing one (inBitmap) needs the view to hand frames
    // back, or it draws a frame while the next is decoded into it.
    // Bounded: the stream is cleartext, and a small JPEG can claim 65535 x 65535 px.
    .mapNotNull { jpeg -> decodeBounded(jpeg, MAX_FRAME_PX, Bitmap.Config.RGB_565) }
    .flowOn(Dispatchers.Default)
    .conflate()
