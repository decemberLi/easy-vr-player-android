package space.vrplayer.player

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RangeStreamTest {
    private val server = MockWebServer()
    private val client = OkHttpClient()
    private val data = ByteArray(131) { it.toByte() }

    @After fun cleanup() {
        server.shutdown()
        client.connectionPool.evictAll()
    }

    private fun reader() = RangeStream(client, Request.Builder().url(server.url("/movie")).build(), 64)

    private fun serveRanges() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val (start, end) = request.getHeader("Range")!!.removePrefix("bytes=").split("-").map(String::toInt)
                val last = minOf(end, data.lastIndex)
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$last/${data.size}")
                    .setBody(Buffer().write(data, start, last - start + 1))
            }
        }
    }

    private fun RangeStream.drain(): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(13)
        while (true) {
            val n = read(buffer, 2, 11)
            if (n == -1) return out.toByteArray()
            out.write(buffer, 2, n)
        }
    }

    @Test fun multiplePartsExposeOneLengthAndOneEof() {
        serveRanges()
        reader().use {
            assertEquals(131L, it.open(0, -1))
            assertArrayEquals(data, it.drain())
            assertEquals(0, it.read(ByteArray(0), 0, 0))
        }
        assertEquals("bytes=0-63", server.takeRequest().getHeader("Range"))
        assertEquals("bytes=64-127", server.takeRequest().getHeader("Range"))
        assertEquals("bytes=128-130", server.takeRequest().getHeader("Range"))
        assertEquals(3, server.requestCount)
    }

    @Test fun boundedSeekDoesNotReadPastRequest() {
        serveRanges()
        reader().use {
            assertEquals(70L, it.open(17, 70))
            assertArrayEquals(data.copyOfRange(17, 87), it.drain())
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun prefetchStartsBeforeEndAndCancelsOnReopen() {
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-63/131")
            .setBody(Buffer().write(data, 0, 64)))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 130-130/131")
            .setBody(Buffer().write(data, 130, 1)))
        val idle = CountDownLatch(1)
        val stream = reader()
        stream.use {
            it.open(0, -1)
            var read = 0
            while (read < 48) read += it.read(ByteArray(48), 0, 48 - read)
            server.takeRequest()
            assertEquals("bytes=64-127", server.takeRequest(2, TimeUnit.SECONDS)?.getHeader("Range"))
            client.dispatcher.idleCallback = Runnable { idle.countDown() }
        }
        assertTrue("prefetch was not cancelled", idle.await(2, TimeUnit.SECONDS))
        stream.use {
            assertEquals(1L, it.open(130, -1))
            assertArrayEquals(data.copyOfRange(130, 131), it.drain())
        }
    }

    @Test fun ignoredRangeAndEndOfFile() {
        server.enqueue(MockResponse().setBody(Buffer().write(data)))
        server.enqueue(MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */131"))
        reader().use {
            assertEquals(120L, it.open(11, -1))
            assertArrayEquals(data.copyOfRange(11, 131), it.drain())
        }
        reader().use { assertEquals(0L, it.open(131, -1)); assertTrue(it.drain().isEmpty()) }
    }

    @Test fun rejectsMismatchedAndShortRanges() {
        for (header in listOf("bytes 1-2/131", "bytes 0-63/131", "bytes 0-1/1")) {
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", header).setBody("xx"))
            assertThrows(IOException::class.java) { reader().use { it.open(0, -1); it.drain() } }
        }
    }
}
