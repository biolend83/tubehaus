package app.tubehaus.data

import app.tubehaus.engine.Net
import app.tubehaus.engine.ServerVideo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetAddress
import java.net.Proxy
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException

class ServerAddressTest {
    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val localDns = object : Dns {
        override fun lookup(hostname: String) = listOf(loopback)
    }
    private val wireHosts = mapOf(
        "bücher.example" to "xn--bcher-kva.example",
        "xn--bcher-kva.example" to "xn--bcher-kva.example",
        "straße.example" to "xn--strae-oqa.example",
        "xn--strae-oqa.example" to "xn--strae-oqa.example",
        "strasse.example" to "strasse.example",
    )

    @After fun disconnect() {
        scope.cancel()
        ServerVideo.set("", "", "")
        Net.setCustomCerts(emptyList(), "")
    }

    @Test fun restoredLoginOnlyGoesToItsOwnWireHost() {
        MockWebServer().use { server ->
            server.start(loopback, 0)
            val client = Net.client.newBuilder().dns(localDns).proxy(Proxy.NO_PROXY).build()
            for ((host, savedHost) in wireHosts) {
                val base = "HtTp://$host:${server.port}/Tube"
                val dir = temp.newFolder()
                dir.resolve("settings.json").writeText("""{"server":"$base","serverToken":"fixture"}""")
                val store = Store(dir.toOkioPath())
                ServerSync(store, scope)

                for ((requested, wireHost) in wireHosts) {
                    server.enqueue(MockResponse().setBody("media"))
                    val url = "http://$requested:${server.port}/Tube/companion/videoplayback"
                    val request = Request.Builder().url(url).build()
                    client.newCall(request).execute().close()
                    val received = server.takeRequest()
                    assertEquals(requested, "$wireHost:${server.port}", received.getHeader("Host"))
                    assertEquals("/Tube/companion/videoplayback", received.path)
                    val expected = if (savedHost == wireHost) "Bearer fixture" else null
                    assertEquals("saved $host, requested $requested", expected, received.getHeader("Authorization"))
                    assertEquals(expected, Net.serverAuth(url))
                }
                assertEquals(base, store.settings.value.server)
            }
        }
    }

    @Test fun customCaRecognizesBothHostSpellings() {
        val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("Fixture CA").build()
        for ((host, wireHost) in wireHosts) {
            val leaf = HeldCertificate.Builder().addSubjectAlternativeName(wireHost).signedBy(ca).build()
            val tls = HandshakeCertificates.Builder().heldCertificate(leaf, ca.certificate).build()
            MockWebServer().use { server ->
                server.useHttps(tls.sslSocketFactory(), false)
                server.start(loopback, 0)
                val base = ServerSync.normalize("https://$host:${server.port}/Tube/")!!
                Net.setCustomCerts(listOf(ca.certificatePem()), base)
                server.enqueue(MockResponse().setBody("ok"))
                val client = Net.client.newBuilder().dns(localDns).proxy(Proxy.NO_PROXY).build()
                client.newCall(Request.Builder().url("$base/api/p/health").build()).execute().use {
                    assertEquals("ok", it.body?.string())
                }
                assertEquals("/Tube/api/p/health", server.takeRequest().path)
                val otherHost = if (wireHost == "strasse.example") "xn--strae-oqa.example" else "strasse.example"
                val other = HeldCertificate.Builder().addSubjectAlternativeName(otherHost).signedBy(ca).build()
                assertThrows(CertificateException::class.java) {
                    client.x509TrustManager!!.checkServerTrusted(arrayOf(other.certificate, ca.certificate), "ECDHE_ECDSA")
                }
            }
        }
    }

    @Test fun customCaRecognizesTheIpv6AddressInTheCertificate() {
        val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("Fixture CA").build()
        val leaf = HeldCertificate.Builder().addSubjectAlternativeName("2001:db8::1").signedBy(ca).build()
        val chain = arrayOf(leaf.certificate, ca.certificate)
        val trust = Net.client.x509TrustManager!!
        Net.setCustomCerts(listOf(ca.certificatePem()), "https://[2001:db8::1]:8443/Tube")
        trust.checkServerTrusted(chain, "ECDHE_ECDSA")
        Net.setCustomCerts(listOf(ca.certificatePem()), "https://[2001:db8::2]:8443/Tube")
        assertThrows(CertificateException::class.java) { trust.checkServerTrusted(chain, "ECDHE_ECDSA") }
    }

    @Test fun privateCaStaysWithTheConfiguredPeerEvenWhenTheCertificateNamesBoth() {
        val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("Fixture CA").build()
        val sharpS = "xn--strae-oqa.example"
        val doubleS = "strasse.example"
        val leaf = HeldCertificate.Builder().addSubjectAlternativeName(sharpS).addSubjectAlternativeName(doubleS).signedBy(ca).build()
        val tls = HandshakeCertificates.Builder().heldCertificate(leaf, ca.certificate).build()
        for ((saved, other) in listOf("straße.example" to doubleS, doubleS to sharpS)) {
            MockWebServer().use { server ->
                server.useHttps(tls.sslSocketFactory(), false)
                server.start(loopback, 0)
                Net.setCustomCerts(listOf(ca.certificatePem()), "https://$saved:${server.port}")
                val client = Net.client.newBuilder().dns(localDns).proxy(Proxy.NO_PROXY).build()
                server.enqueue(MockResponse().setBody("unexpected"))
                assertThrows(SSLHandshakeException::class.java) {
                    client.newCall(Request.Builder().url("https://$other:${server.port}/").build()).execute().close()
                }
                assertEquals(0, server.requestCount)
            }
        }
    }

    @Test fun mediaLoginStaysOnTheConfiguredOriginAndPath() {
        val client = Net.client.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).code(200).message("OK").protocol(Protocol.HTTP_1_1)
                .body(request.header("Authorization").orEmpty().toResponseBody()).build()
        }.build()
        val host = "xn--bcher-kva.example"
        val urls = mapOf(
            "https://$host/Tube%2FHaus/media" to "Bearer fixture",
            "https://$host/Tube%2fHaus/media" to "Bearer fixture",
            "https://$host/Tube%2FHaus?video=1" to "Bearer fixture",
            "https://$host.example.org/Tube%2FHaus/media" to "",
            "https://$host:8443/Tube%2FHaus/media" to "",
            "http://$host/Tube%2FHaus/media" to "",
            "https://$host/Tube%2FHaus2/media" to "",
            "https://$host/tube%2FHaus/media" to "",
            "https://$host/Tube/Haus/media" to "",
            "https://$host/Tube%252FHaus/media" to "",
            "https://$host/Tube%2Fhaus/media" to "",
            "https://$host/Tube%2FHaus%2Fmedia" to "",
            "https://$host/Tube%2FHaus%3Fvideo=1" to "",
        )
        for (path in listOf("Tube%2FHaus", "Tube%2fHaus")) {
            ServerVideo.set("https://bücher.example:443/$path", "", "", "fixture")
            for ((url, login) in urls) client.newCall(Request.Builder().url(url).build()).execute().use {
                assertEquals("$path, $url", login, it.body?.string())
            }
        }
    }

    @Test fun bothSignInActionsRejectMalformedIpv6BeforeConnecting() = runBlocking {
        MockWebServer().use { server ->
            server.start(loopback, 0)
            val sync = ServerSync(Store(temp.newFolder().toOkioPath()), scope)
            val address = "http://[::1::1]:${server.port}/Tube"
            assertEquals("address", sync.connect(address, "reader", "fixture"))
            assertEquals("address", sync.connectInBrowser(address, "fixture") { _, _ -> error("Unexpected browser sign-in") })
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun serverInputPreservesPortsAndBasePaths() {
        val paths = listOf(
            " bücher.example/ " to "https://bücher.example",
            "xn--bcher-kva.example" to "https://xn--bcher-kva.example",
            "straße.example" to "https://straße.example",
            "xn--strae-oqa.example" to "https://xn--strae-oqa.example",
            "hTTps://Bücher.example/Tube/" to "https://Bücher.example/Tube",
            "tube.example:8443/Tube%2FHaus/" to "https://tube.example:8443/Tube%2FHaus",
            "http://192.0.2.1:8080/tube/" to "http://192.0.2.1:8080/tube",
            "http://[::1]/" to "http://[::1]",
            "[::1]:65535/Tube" to "https://[::1]:65535/Tube",
            "[2001:db8::1]:8443/Tube/" to "https://[2001:db8::1]:8443/Tube",
            "[2001:db8:0:1:2:3:4:5]" to "https://[2001:db8:0:1:2:3:4:5]",
            "[::ffff:192.0.2.1]" to "https://[::ffff:192.0.2.1]",
        )
        for ((address, expected) in paths) assertEquals(expected, ServerSync.normalize(address))
        assertNull(ServerSync.normalize(""))
        assertNull(ServerSync.normalize("tube.example:invalid"))
        assertNull(ServerSync.normalize("[::1]:0"))
        assertNull(ServerSync.normalize("[::1]:65536"))
        for (literal in listOf("1", ":", ":::", "2001:db8::1::2", "1:2:3:4:5:6:7",
            "1:2:3:4:5:6:7:8:9", "12345::", "::ffff:192.0.2.256", "192.0.2.1::", "::ffff:01.2.3.4")) {
            assertNull(literal, ServerSync.normalize("https://[$literal]:8443/Tube"))
        }
    }

    @Test fun ipv6CompressionOccupiesAtLeastOneGroupAtEveryPosition() {
        for (leftCount in 0..8) for (rightCount in 0..8) {
            val left = List(leftCount) { "abcd" }.joinToString(":")
            val right = List(rightCount) { "1234" }
            for (tail in listOf(right, right + "192.0.2.1")) {
                val address = "http://[$left::${tail.joinToString(":")}]:8443/Tube"
                val groups = leftCount + rightCount + if (tail == right) 0 else 2
                assertEquals(address, groups < 8, ServerSync.normalize(address) != null)
                if (groups < 8) assertNotNull(address, address.toHttpUrlOrNull())
            }
        }
    }

    @Test fun invalidSavedAddressCanBeEditedWithoutUsingIt() = runBlocking {
        MockWebServer().use { endpoint ->
            endpoint.start(loopback, 0)
            val address = "http://[::1::1]:${endpoint.port}/Tube"
            val dir = temp.newFolder()
            dir.resolve("settings.json").writeText("""{"server":"$address","serverToken":"fixture"}""")
            val store = Store(dir.toOkioPath())
            val sync = ServerSync(store, scope)
            sync.personChanged()
            sync.sync()
            assertEquals("address", sync.problem.value)
            assertFalse(sync.connected)
            assertFalse(ServerVideo.on)
            assertEquals(address, store.settings.value.server)
            assertEquals(0, endpoint.requestCount)
        }
    }
}
