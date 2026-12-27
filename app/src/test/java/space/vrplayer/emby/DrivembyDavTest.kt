package space.vrplayer.emby

import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class DrivembyDavTest {
    private val server = MockWebServer()
    private val root = server.url("/dav/")
    private val dav = DrivembyDav(root, "demo", "test")

    @After fun tearDown() = server.shutdown()

    @Test fun supportedServers() {
        fun rootFor(url: String) =
            EmbySession(EmbyApi.serverUrl(url).toString(), "name", "id", "device", "token").davRoot()
        assertEquals("https://drivemby.com/dav/", rootFor("https://drivemby.com")?.toString())
        assertEquals("https://a.drivemby.com/p/dav/", rootFor("https://a.drivemby.com/p/emby")?.toString())
        assertEquals("https://drivemby.inch.red/dav/", rootFor("https://drivemby.inch.red/")?.toString())
        assertNull(rootFor("https://drivemby.com.example.org"))
        assertNull(rootFor("https://otherdrivemby.com"))
        assertNull(rootFor("http://drivemby.com"))
    }

    private fun respond(vararg rows: String) {
        val xml = """<multistatus xmlns="DAV:">${rows.joinToString("") { "<response>$it</response>" }}</multistatus>"""
        server.enqueue(MockResponse().setResponseCode(207).setBody(xml))
    }

    @Test fun listOnlyDirectChildrenAndDecodePaths() = runBlocking {
        respond(
            "<href>/dav/</href>",
            "<href>/dav/drive</href><propstat><prop><displayname>115 网盘 · demo</displayname>" +
                "<resourcetype><collection/></resourcetype></prop></propstat>",
            "<href>/dav/drive/subfolder</href>",
            "<href>outside.srt</href>",
            "<href>/dav/../other/</href>",
            "<href>https://example.org/dav/unrelated/</href>",
        )
        val files = dav.list(root)
        assertEquals(listOf("115 网盘 · demo", "outside.srt"), files.map { it.name })
        assertTrue(files.first().folder)
        assertFalse(files.last().video)
        assertEquals("/dav/drive/", files.first().url.encodedPath)
        val req = server.takeRequest()
        assertEquals("PROPFIND", req.method)
        assertEquals("1", req.getHeader("Depth"))
        assertEquals(Credentials.basic("demo", "test"), req.getHeader("Authorization"))
        assertNull(req.getHeader("X-Emby-Token"))
        respond(
            "<href>/dav/drive</href>",
            "<href>%E7%89%87%20+%23%25&amp;.MKV</href>",
            "<href>${server.url("/dav/drive/other")}</href><propstat><prop><getcontenttype>video/mp4</getcontenttype></prop></propstat>",
        )
        val videos = dav.list(files.first().url)
        assertEquals(setOf("片 +#%&.MKV", "other"), videos.map { it.name }.toSet())
        assertTrue(videos.all { it.video && !it.folder })
        assertEquals("/dav/drive/", server.takeRequest().path)
    }

    @Test fun largeDirectory() = runBlocking {
        respond(*(1..321).map { "<href>/dav/$it.mp4</href>" }.toTypedArray())
        assertEquals(321, dav.list(root).size)
    }

    @Test fun authenticationAndInvalidResponse() {
        server.enqueue(MockResponse().setResponseCode(401))
        assertThrows(DrivembyDav.PasswordRequired::class.java) { runBlocking { dav.list(root) } }
        server.enqueue(MockResponse().setBody("<!DOCTYPE multistatus><multistatus/>"))
        assertThrows(IllegalArgumentException::class.java) { runBlocking { dav.list(root) } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { dav.list(server.url("/other/")) } }
        assertEquals(2, server.requestCount)
    }

    @Test fun rangeWithoutCredentialsOnRedirects() {
        MockWebServer().use { cdn ->
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/other"))
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", cdn.url("/video")))
            cdn.enqueue(MockResponse().setResponseCode(206).setBody("data"))
            val req = Request.Builder().url(server.url("/dav/drive/v.mp4")).header("Range", "bytes=42-").build()
            dav.mediaClient.newCall(req).execute().use { assertEquals(206, it.code) }
            assertEquals(Credentials.basic("demo", "test"), server.takeRequest().getHeader("Authorization"))
            for (hop in listOf(server.takeRequest(), cdn.takeRequest())) {
                assertNull(hop.getHeader("Authorization"))
                assertNull(hop.getHeader("X-Emby-Token"))
                assertEquals("bytes=42-", hop.getHeader("Range"))
            }
        }
    }
}
