package app.tubehaus.data

import org.junit.Test
import org.junit.Assert.assertEquals

class ServerLogoTest {
    @Test fun whereTheLogoIs() {
        val base = "https://tube.example.org"
        assertEquals("https://cdn.example.org/a.png", ServerSync.logoUrl(base, "https://cdn.example.org/a.png"))
        assertEquals("$base/own/logo.png", ServerSync.logoUrl(base, "/own/logo.png"))
        for (bad in listOf("", "//other.example.org/a.png", "javascript:alert(1)", "logo.png")) assertEquals("", ServerSync.logoUrl(base, bad))
    }
}
