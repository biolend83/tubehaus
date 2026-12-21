package app.tubehaus.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** A live stream that just ended, played through the server (#454): the server's answer can't play, this device's can. */
class ServerPostLiveTest {
    private val id = "0_gdlBGOgUQ"

    /** the server's /api/v1/videos answer as engine_tv.py builds it; [ranges] gives the formats their init and index */
    private fun answer(postLive: Boolean, ranges: Boolean): String {
        val idx = if (ranges) """"init":"0-740","index":"741-1500",""" else ""
        val q = "expire=1798000000&id=o-abc&itag"
        return """{"type":"video","title":"Ended stream","videoId":"$id","author":"Some channel","authorId":"UC${"c".repeat(22)}",
            "lengthSeconds":375,"viewCount":1200,"liveNow":false,"isPostLiveDvr":$postLive,"latencyClass":null,
            "adaptiveFormats":[
              {"url":"https://rr1---sn-x.googlevideo.com/videoplayback?$q=136","itag":"136",
               "type":"video/mp4; codecs=\"avc1.4d401f\"","bitrate":"1500000","clen":"",$idx"fps":30,"size":"1280x720","qualityLabel":"720p"},
              {"url":"https://rr1---sn-x.googlevideo.com/videoplayback?$q=140","itag":"140",
               "type":"audio/mp4; codecs=\"mp4a.40.2\"","bitrate":"128000","clen":"",$idx"audioSampleRate":44100,"audioChannels":2}
            ],"formatStreams":[],"captions":[]}"""
    }

    /** a server that answers /api/v1/videos/<id> with [body] and anything else with 404 */
    private fun <T> withServer(body: String, block: suspend () -> T): T {
        val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!socket.isClosed) runCatching { socket.accept().use { s ->
                val inp = s.getInputStream().bufferedReader()
                val path = inp.readLine().split(' ')[1]
                while (!inp.readLine().isNullOrEmpty()) Unit
                val (code, text) = if (path == "/api/v1/videos/$id") 200 to body else 404 to "{}"
                val bytes = text.toByteArray()
                s.getOutputStream().apply {
                    write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    write(bytes); flush()
                }
            } }
        }
        ServerVideo.set("http://127.0.0.1:${socket.localPort}", "", "")
        try { return runBlocking { block() } } finally { ServerVideo.set("", "", ""); socket.close() }
    }

    private val device = Stream(id, "Ended stream", "", "", 375, 0, "", emptyList(), false,
        "https://manifest.googlevideo.com/api/manifest/hls_playlist/id/$id", emptyList(), emptyList(), emptyList(), 0, "IOS")

    private fun played(body: String) = withServer(body) { Play.serverFirst({ ServerVideo.stream(id) }, { device }) }

    @Test
    fun endedLiveStreamWithoutIndexPlaysFromTheDevice() {
        assertEquals("IOS", played(answer(postLive = true, ranges = false)).client)
    }

    @Test
    fun endedLiveStreamYouTubeHasProcessedStillPlaysFromTheServer() {
        val s = played(answer(postLive = true, ranges = true))
        assertEquals("server", s.client)
        assertTrue(s.video.all { it.indexRange != null })
    }

    @Test
    fun ordinaryVideoStillPlaysFromTheServer() {
        val s = played(answer(postLive = false, ranges = true))
        assertEquals("server", s.client)
        assertEquals(1, s.video.size)
        assertEquals(1, s.audio.size)
    }
}
