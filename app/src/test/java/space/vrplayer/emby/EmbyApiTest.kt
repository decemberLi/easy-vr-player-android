package space.vrplayer.emby

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class EmbyApiTest {
    private val server = MockWebServer()
    private val account = EmbySession(server.url("/media/emby/").toString(), "test", "user", "phone", "secret")

    @After fun tearDown() = server.shutdown()

    @Test fun normalizeServer() {
        assertEquals("https://host/emby/", EmbyApi.serverUrl(" https://host/ ").toString())
        assertEquals("http://host:8096/a/emby/", EmbyApi.serverUrl("http://host:8096/a/emby").toString())
        assertEquals("https://host/a/emby/", EmbyApi.serverUrl("https://host/a/").toString())
        for (input in listOf("bad", "ftp://host", "https://name:pw@host", "https://host?api_key=x")) {
            assertThrows(EmbyError::class.java) { EmbyApi.serverUrl(input) }
        }
    }

    @Test fun loginViewsAndLogout() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"User":{"Id":"u1"},"AccessToken":"abc","ServerId":"s1"}"""))
        server.enqueue(MockResponse().setBody("""{"Items":[{"Id":"7","Name":"电影","Type":"CollectionFolder"}]}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        val session = EmbyApi.login(server.url("/media").toString(), "user", " p w ", "android")
        assertTrue(EmbyApi.browse(session, null).items.single().folder)
        EmbyApi.logout(session)
        val login = server.takeRequest()
        assertEquals("POST", login.method)
        assertEquals("/media/emby/Users/AuthenticateByName", login.path)
        assertEquals("""{"Username":"user","Pw":" p w "}""", login.body.readUtf8())
        assertNull(login.getHeader("X-Emby-Token"))
        assertTrue(login.getHeader("X-Emby-Authorization")!!.contains("DeviceId=\"android\""))
        val views = server.takeRequest()
        assertEquals("/media/emby/Users/u1/Views", views.path)
        assertEquals("abc", views.getHeader("X-Emby-Token"))
        assertEquals("/media/emby/Sessions/Logout", server.takeRequest().path)
    }

    @Test fun paginationCountsFilteredItems() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"Items":[
            {"Name":"Season 1","Id":"1","IsFolder":true},
            {"Name":"Music","Id":"2","MediaType":"Audio"},
            {"Name":"Test","Id":"3","Type":"Episode","IndexNumber":2}
        ],"TotalRecordCount":12}"""))
        val page = EmbyApi.browse(account, "tv + shows", 6)
        assertEquals(9, page.next)
        assertEquals(listOf("Season 1", "第 2 集 · Test"), page.items.map { it.title })
        val url = server.takeRequest().requestUrl!!
        assertEquals("6", url.queryParameter("StartIndex"))
        assertEquals("tv + shows", url.queryParameter("ParentId"))
    }

    @Test fun playbackUsesSourceIdAndIsolatesRedirects() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"PlaySessionId":"play","MediaSources":[
            {"Id":"1","Name":"1080p"},{"Id":"2+HD","Name":"4K"}]}"""))
        val streams = EmbyApi.streams(account, "movie")
        assertEquals("4K", streams.last().name)
        assertEquals("/media/emby/Items/movie/PlaybackInfo?UserId=user", server.takeRequest().path)
        val url = streams.last().url
        assertEquals("/media/emby/Videos/movie/stream", url.encodedPath)
        assertEquals("2+HD", url.queryParameter("MediaSourceId"))
        assertEquals("play", url.queryParameter("PlaySessionId"))
        assertEquals("true", url.queryParameter("Static"))
        assertFalse(url.toString().contains("secret"))
        MockWebServer().use { cdn ->
            cdn.enqueue(MockResponse().setBody("video"))
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", cdn.url(url.encodedPath)))
            val request = Request.Builder().url(url).header("Range", "bytes=0-").build()
            EmbyApi.mediaClient(account).newCall(request).execute().use { assertEquals("video", it.body!!.string()) }
            val stream = server.takeRequest()
            assertEquals("secret", stream.getHeader("X-Emby-Token"))
            assertEquals("bytes=0-", stream.getHeader("Range"))
            assertNull(stream.getHeader("Cookie"))
            val redirected = cdn.takeRequest()
            assertNull(redirected.getHeader("X-Emby-Token"))
            assertNull(redirected.getHeader("X-Emby-Authorization"))
        }
    }

    @Test fun missingSourcesAndExpiredSession() {
        server.enqueue(MockResponse().setBody("""{"MediaSources":[]}"""))
        assertThrows(EmbyError::class.java) { runBlocking { EmbyApi.streams(account, "movie") } }
        server.enqueue(MockResponse().setResponseCode(401))
        val error = assertThrows(EmbyError::class.java) { runBlocking { EmbyApi.browse(account, null) } }
        assertTrue(error.expired)
        server.enqueue(MockResponse().setResponseCode(401))
        val denied = assertThrows(EmbyError::class.java) {
            runBlocking { EmbyApi.login(account.server, "user", "wrong", account.deviceId) }
        }
        assertFalse(denied.expired)
    }

    @Test fun resumeUsesLatestServerPositionAndHonorsVersionLength() = runBlocking {
        val old = EmbyItem("movie", "Film", userData = EmbyUserData(5_000_000))
        server.enqueue(MockResponse().setBody("""{"Id":"movie","Name":"Film","RunTimeTicks":90000000000,
            "UserData":{"PlaybackPositionTicks":72001234567}}"""))
        val latest = EmbyApi.latestItem(account, old)
        assertEquals("/media/emby/Users/user/Items/movie", server.takeRequest().path)
        assertEquals(7_200_123L, latest.resumeMs(null))
        assertEquals(0L, latest.resumeMs(72_001_234_567L))
        assertEquals(0L, latest.copy(runtime = 40_000_000).resumeMs(null))
        assertEquals(0L, latest.copy(userData = EmbyUserData(-1)).resumeMs(null))
        server.enqueue(MockResponse().setBody("""{"Id":"movie","Name":"Film","UserData":{"Played":true}}"""))
        assertEquals(0L, EmbyApi.latestItem(account, latest).resumeMs(null))
    }

    @Test fun reportsAreOrderedAndUseSelectedSourceBeforeResumeRead() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"PlaySessionId":"p","MediaSources":[{"Id":"sd"},{"Id":"hd"}]}"""))
        val stream = EmbyApi.streams(account, "movie").last()
        server.takeRequest()
        val events = listOf(EmbyEvent.Start, EmbyEvent.Pause, EmbyEvent.Unpause, EmbyEvent.TimeUpdate, EmbyEvent.Stop)
        for ((index, event) in events.withIndex()) {
            server.enqueue(MockResponse().setResponseCode(if (event == EmbyEvent.Pause) 503 else 204))
            EmbyApi.report(account, stream, event, 7_200_000L + index, event == EmbyEvent.Pause, true)
        }
        server.enqueue(MockResponse().setBody("""{"Id":"movie","Name":"Film","UserData":{"PlaybackPositionTicks":72000040000}}"""))
        val latest = EmbyApi.latestItem(account, EmbyItem("movie", "Film"))
        assertEquals(7_200_004L, latest.resumeMs(null))
        for ((index, event) in events.withIndex()) {
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("secret", request.getHeader("X-Emby-Token"))
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            assertEquals("movie", body["ItemId"]!!.jsonPrimitive.content)
            assertEquals("hd", body["MediaSourceId"]!!.jsonPrimitive.content)
            assertEquals("p", body["PlaySessionId"]!!.jsonPrimitive.content)
            assertEquals(((7_200_000L + index) * 10_000).toString(), body["PositionTicks"].toString())
            assertEquals((event == EmbyEvent.Pause).toString(), body["IsPaused"].toString())
            when (event) {
                EmbyEvent.Start -> assertEquals("/media/emby/Sessions/Playing", request.path)
                EmbyEvent.Stop -> assertEquals("/media/emby/Sessions/Playing/Stopped", request.path)
                else -> {
                    assertEquals("/media/emby/Sessions/Playing/Progress", request.path)
                    assertEquals(event.name, body["EventName"]!!.jsonPrimitive.content)
                }
            }
        }
        assertEquals("/media/emby/Users/user/Items/movie", server.takeRequest().path)
    }
}
