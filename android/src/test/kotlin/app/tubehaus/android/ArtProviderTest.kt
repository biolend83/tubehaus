package app.tubehaus.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtProviderTest {
    @Test
    fun allowsExpectedYoutubeImageHostsOverHttps() {
        val valid = listOf(
            "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg",
            "https://i9.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
            "https://lh3.googleusercontent.com/abc123=w544-h544-l90-rj",
            "https://yt3.googleusercontent.com/xyz=s544-c-k-c0x00ffffff-no-rj",
            "https://yt3.ggpht.com/ytc/abc=s544-c-k-c0x00ffffff-no-rj",
            "https://LH3.GOOGLEUSERCONTENT.COM/MixedCase=w544-h544",
        )
        for (url in valid) {
            assertTrue("Expected allowed: $url", ArtProvider.isAllowedArtUrl(url))
        }
    }

    @Test
    fun rejectsDisallowedSchemesHostsPortsAndUserinfo() {
        val invalid = listOf(
            "",
            "http://lh3.googleusercontent.com/abc=w544-h544",
            "https://evil.example/cover.jpg",
            "https://lh3.googleusercontent.com.evil.example/cover.jpg",
            "https://lh3.googleusercontent.com:8443/abc=w544-h544",
            "https://user:pass@lh3.googleusercontent.com/abc=w544-h544",
            "file:///etc/passwd",
            "content://io.github.biolend83.tubehaus.art/dQw4w9WgXcQ.jpg",
            "not-a-url",
        )
        for (url in invalid) {
            assertFalse("Expected rejected: $url", ArtProvider.isAllowedArtUrl(url))
            assertNull("Expected null registration: $url", ArtProvider.register(url))
        }
    }

    @Test
    fun registersDeterministicKeyAndResolvesTargetUrl() {
        val url = "https://lh3.googleusercontent.com/sample-album-art=w544-h544-l90-rj"
        val key1 = ArtProvider.register(url)
        val key2 = ArtProvider.register(url)
        assertNotNull(key1)
        assertEquals(key1, key2)
        assertTrue(key1!!.matches(Regex("u_[0-9a-f]{24}")))
        assertTrue(ArtProvider.isValidSegment(key1))
        assertEquals(url, ArtProvider.resolveTargetUrl(key1))
    }

    @Test
    fun resolvesVideoIdsAndRejectsInvalidOrUnregisteredSegments() {
        val videoId = "dQw4w9WgXcQ"
        assertTrue(ArtProvider.isValidSegment(videoId))
        assertEquals("https://i.ytimg.com/vi/$videoId/mqdefault.jpg", ArtProvider.resolveTargetUrl(videoId))

        assertNull(ArtProvider.resolveTargetUrl("u_000000000000000000000000"))

        val invalidSegments = listOf("", "short", "../secret", "u_xyz", "u_0123456789abcdef0123456g", "bad/id12345")
        for (seg in invalidSegments) {
            assertFalse("Expected invalid segment: $seg", ArtProvider.isValidSegment(seg))
            assertNull("Expected null target for: $seg", ArtProvider.resolveTargetUrl(seg))
        }
    }
}
