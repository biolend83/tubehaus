package app.tubehaus.desktop

import androidx.compose.ui.unit.IntSize
import app.tubehaus.data.Settings
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuVideoTest {
    @Test fun existingProfilesKeepTheSoftwareRenderer() {
        val before = Json.decodeFromString<Settings>("""{"lightPicture":true}""")
        assertFalse(before.gpuVideo)
        val optedIn = before.copy(gpuVideo = true)
        assertEquals(optedIn, Json.decodeFromString<Settings>(Json.encodeToString(optedIn)))
    }

    @Test fun requireDesktopGlWithSyncObjects() {
        assertTrue(hardwareGl("4.6.0 NVIDIA 620.85.02", "NVIDIA GeForce RTX 5090"))
        assertTrue(hardwareGl("3.2 (Core Profile) Mesa", "AMD Radeon"))
        assertFalse(hardwareGl("3.1 Mesa", "Intel"))
        assertFalse(hardwareGl("OpenGL ES 3.2", "Mesa"))
        assertFalse(hardwareGl("4.5 Mesa", "llvmpipe (LLVM)"))
        assertFalse(hardwareGl("4.6", ""))
        assertFalse(hardwareGl("", "NVIDIA"))
    }

    @Test fun sizeLimitsFollowTheRendererAndTheUsersPreference() {
        val fourK = IntSize(3840, 2160)
        assertEquals(3840 to 2160, videoTarget(fourK, gpu = true, light = false))
        assertEquals(1920 to 1080, videoTarget(fourK, gpu = false, light = false))
        for (gpu in listOf(false, true)) {
            assertEquals(1280 to 720, videoTarget(fourK, gpu, light = true))
            assertEquals(480 to 270, videoTarget(IntSize(480, 270), gpu, light = false))
            assertNull(videoTarget(IntSize.Zero, gpu, light = false))
            assertNull(videoTarget(IntSize(1, 600), gpu, light = false))
        }
        assertEquals(1215 to 2160, videoTarget(IntSize(2160, 3840), gpu = true, light = false))
        assertEquals(3840 to 1600, videoTarget(IntSize(7680, 3200), gpu = true, light = false))
    }

    @Test fun onlyNormalGpuPlaybackCanRelyOnMpvPacing() {
        assertFalse(limitVideoRate(gpu = true, speed = 1f, hz = 60))
        assertTrue(limitVideoRate(gpu = true, speed = 1f, hz = 30))
        assertTrue(limitVideoRate(gpu = true, speed = 3f, hz = 60))
        assertTrue(limitVideoRate(gpu = false, speed = 1f, hz = 60))
    }
}
