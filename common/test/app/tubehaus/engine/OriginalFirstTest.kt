package app.tubehaus.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** which of a video's audio tracks it starts in ([originalFirst]) */
class OriginalFirstTest {
    /** a track in AAC (as big in every language) and in Opus, [mb] big; [kind]: YouTube's tag, null for none */
    private fun track(id: String, mb: Double, kind: String?) = listOf(140 to "mp4a.40.2", 251 to "opus").map { (itag, codec) ->
        Format(itag, "https://r1---sn-a.googlevideo.com/videoplayback?itag=$itag" + (if (kind != null) "&xtags=acont%3D$kind%3Alang%3D${id.substringBefore('.')}" else ""),
            if (itag == 140) "audio/mp4" else "audio/webm", codec, bitrate = 130_000,
            contentLength = ((if (itag == 140) 84.4 else mb) * 1e6).toLong(), initRange = 0L..700L, indexRange = 701L..7000L, audioTrack = id, audioDefault = false)
    }
    private fun start(audio: List<Format>, lang: String = "en") = originalFirst(audio, lang).filter { it.audioDefault }.map { it.audioTrack }.distinct()

    /** 3cG5wEghxn4: 8 s of silence, 2 s of music, over and over, in its "original"; the sizes are YouTube's */
    private val hollow = track("de.3", 84.505, "dubbed") + track("en-GB.3", 84.505, "dubbed") + track("en-US.3", 84.505, "dubbed") +
        track("fr.3", 84.505, "dubbed") + track("vro.4", 21.079, "original")

    @Test fun aVideoStartsInItsOriginalLanguage() {
        // a made-up Korean one with an automatic dub, and a real one's sizes: the smallest original of those measured (0.85)
        assertEquals(listOf("ko.4"), start(track("en-US.10", 13.5, "dubbed-auto") + track("ko.4", 18.0, "original")))
        assertEquals(listOf("en.4"), start(track("de.3", 76.7, "dubbed") + track("en.4", 65.6, "original") + track("es.3", 77.2, "dubbed"), "de"))
    }

    @Test fun anOriginalOfMostlySilenceIsLeftForTheDubInTheAppsLanguage() {
        assertEquals(listOf("de.3"), start(hollow, "de"))
        assertEquals(listOf("en-US.3"), start(hollow, "en-US"))
        assertEquals("any English", listOf("en-GB.3"), start(hollow, "en"))
        assertEquals("a regional one", listOf("fr.3"), start(hollow, "fr-CA"))
        assertEquals("not in Lithuanian: English", listOf("en-GB.3"), start(hollow, "lt"))
        assertEquals("nor in English: the first", listOf("de.3"), start(hollow.filter { it.audioLang?.startsWith("en") != true }, "lt"))
        assertTrue("both its files, AAC and Opus", originalFirst(hollow, "de").count { it.audioDefault } == 2)
    }

    @Test fun anAutomaticDubIsNeverTheWayOut() {
        // it's made from the original: as silent, or a machine's voice over nothing
        assertEquals(listOf("ja.4"), start(track("en-US.10", 40.0, "dubbed-auto") + track("ja.4", 10.0, "original")))
        assertEquals(listOf("es.3"), start(track("en-US.10", 20.0, "dubbed-auto") + track("es.3", 84.5, "dubbed") + track("aa.4", 24.8, "original")))
    }

    @Test fun withoutTagsTheTracksIdSaysIt() {
        assertEquals(listOf("ko.4"), start(track("en.3", 17.0, null) + track("ko.4", 18.0, null)))
        assertEquals(listOf("en.3"), start(track("en.3", 84.5, null) + track("vro.4", 21.0, null)))
        val one = track("en.4", 18.0, null).map { it.copy(audioTrack = null, audioDefault = true) }
        assertEquals("one track: as it came", one, originalFirst(one))
    }

    @Test fun withAacAloneThereIsNothingToGoBy() =
        assertEquals(listOf("vro.4"), start(hollow.filter { it.codecFamily == "aac" }))

    @Test fun theIPadsListStartsInTheSameOne() {
        val s = Stream("v", "t", "a", "", 5214, 0, "", emptyList(), false, null,
            listOf(Format(136, "u", "video/mp4", "avc1.4d401f", 1280, 720, 30, 1_000_000, initRange = 0L..700L, indexRange = 701L..7000L)),
            originalFirst(hollow, "de"), emptyList(), 0, "test")
        val on = Hls.master(s) { "list" }.lines().filter { "TYPE=AUDIO" in it && "DEFAULT=YES" in it }
        assertEquals(1, on.size)
        assertTrue(on[0], "LANGUAGE=\"de\"" in on[0])
    }
}
