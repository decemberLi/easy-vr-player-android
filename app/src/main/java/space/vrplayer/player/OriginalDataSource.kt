package space.vrplayer.player

import android.net.Uri
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import okhttp3.Call
import okhttp3.Request
import java.io.IOException

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class OriginalDataSource(private val client: Call.Factory) : BaseDataSource(true) {
    private var uri: Uri? = null
    private var stream: RangeStream? = null

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val request = try {
            Request.Builder().url(dataSpec.uri.toString()).build()
        } catch (e: IllegalArgumentException) {
            throw IOException("Invalid original video URL")
        }
        val reader = RangeStream(client, request)
        val length = reader.open(dataSpec.position, dataSpec.length)
        stream = reader
        uri = dataSpec.uri
        transferStarted(dataSpec)
        return length
    }

    override fun getUri() = uri

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        checkNotNull(stream).read(buffer, offset, length).also { if (it > 0) bytesTransferred(it) }

    override fun close() {
        val reader = stream ?: return
        stream = null
        uri = null
        reader.close()
        transferEnded()
    }
}
