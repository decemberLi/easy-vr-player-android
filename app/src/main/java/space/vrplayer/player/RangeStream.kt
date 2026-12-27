package space.vrplayer.player

import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.Pipe
import okio.buffer
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

/**
 * One Media3 open can span many signed 115 requests. The loader owns the cursor.
 * Each network callback fills a bounded, interruptible pipe so seek/release can
 * cancel both downloads even when the server is stalled or the player is paused.
 */
internal class RangeStream(
    private val client: Call.Factory,
    private val request: Request,
    private val chunkBytes: Long = 8L * 1024 * 1024,
) : Closeable {
    private var position = 0L
    private var limit = Long.MAX_VALUE
    private var total: Long? = null
    private var active: Part? = null
    private var next: Part? = null
    private var partEnd = 0L
    private var fullResponse = false

    fun open(start: Long, length: Long): Long {
        require(start >= 0 && (length == -1L || length in 1..Long.MAX_VALUE - start))
        position = start
        limit = if (length < 0) Long.MAX_VALUE else start + length
        total = null
        try {
            advance()
            return if (length >= 0) length else total?.minus(start) ?: -1
        } catch (e: IOException) {
            close()
            throw e
        }
    }

    private fun advance() {
        active?.close()
        val part = next ?: Part(position)
        active = part
        next = null
        val info = part.awaitHeaders()
        if (total != null && total != info.total) throw IOException("File length changed during playback")
        total = info.total
        limit = minOf(limit, total ?: Long.MAX_VALUE)
        partEnd = minOf(info.end, limit)
        fullResponse = info.full
    }

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position >= limit) return -1
        if (position == partEnd) advance()
        if (position >= limit) return -1
        val part = checkNotNull(active)
        val count = part.input.read(buffer, offset, minOf(length.toLong(), partEnd - position).toInt())
        if (count < 0) {
            part.failure?.let { throw it }
            if (fullResponse && total == null) return -1
            throw EOFException("Short video range at $position")
        }
        position += count
        if (next == null && partEnd < limit && partEnd - position <= chunkBytes / 4) {
            next = Part(partEnd)
        }
        return count
    }

    override fun close() {
        next?.close()
        active?.close()
        next = null
        active = null
    }

    private data class Info(val end: Long, val total: Long?, val full: Boolean = false)

    private inner class Part(private val start: Long) : Callback, Closeable {
        private val requestLimit = limit
        private val end = start + minOf(requestLimit - start, chunkBytes)
        private val pipe = Pipe(512L * 1024)
        val input = pipe.source.buffer()
        private val headers = CompletableFuture<Info>()
        @Volatile var failure: IOException? = null
        private val call = client.newCall(request.newBuilder()
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=$start-${end - 1}").build())

        init { call.enqueue(this) }

        fun awaitHeaders(): Info = try {
            headers.get()
        } catch (_: InterruptedException) {
            throw InterruptedIOException()
        } catch (e: ExecutionException) {
            throw IOException("Cannot open video range", e.cause)
        }

        override fun onFailure(call: Call, e: IOException) {
            failure = e
            headers.completeExceptionally(e)
            runCatching { pipe.sink.close() }
        }

        override fun onResponse(call: Call, response: Response) {
            try {
                response.use {
                    val info = parse(it)
                    headers.complete(info)
                    val src = it.body!!.source()
                    if (info.full && start > 0) src.skip(start)
                    val buffer = Buffer()
                    var left = info.end - start
                    while (left > 0) {
                        val n = src.read(buffer, minOf(left, 64L * 1024))
                        if (n < 0) break
                        pipe.sink.write(buffer, n)
                        left -= n
                    }
                }
                pipe.sink.close()
            } catch (e: IOException) {
                onFailure(call, e)
            }
        }

        private fun parse(response: Response): Info {
            val range = response.header("Content-Range")
            val size = response.body!!.contentLength()
            when (response.code) {
                200 -> {
                    // Some CDNs ignore Range. Consume a single stream in that case.
                    if (size >= 0 && start > size) throw IOException("Position beyond file")
                    val total = size.takeIf { it >= 0 }
                    return Info(minOf(requestLimit, total ?: Long.MAX_VALUE), total, true)
                }
                416 -> if (range == "bytes */$start") return Info(start, start)
                206 -> {
                    val fields = CONTENT_RANGE.matchEntire(range.orEmpty())?.groupValues
                    val first = fields?.get(1)?.toLongOrNull()
                    val last = fields?.get(2)?.toLongOrNull()
                    val total = fields?.get(3)?.toLongOrNull()
                    if (first == start && last != null && last in start until end &&
                        (total != null && total > last || fields[3] == "*") &&
                        (size < 0 || size == last - start + 1)) {
                        return Info(last + 1, total)
                    }
                }
            }
            throw IOException("Invalid video range response (HTTP ${response.code})")
        }

        override fun close() {
            call.cancel()
            pipe.cancel()
            input.close()
        }
    }

    private companion object {
        val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
    }
}
