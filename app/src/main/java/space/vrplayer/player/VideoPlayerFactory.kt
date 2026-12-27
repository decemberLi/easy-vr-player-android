package space.vrplayer.player

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import space.vrplayer.cloud115.TokenManager115
import space.vrplayer.emby.DavPlayback
import space.vrplayer.emby.EmbyApi
import space.vrplayer.emby.EmbyPlayback
import space.vrplayer.emby.EmbyStore
import space.vrplayer.net.HttpClient

const val EXTRA_ORIGINAL_115 = "original_115"
const val EXTRA_EMBY = "emby"

/** Both playback surfaces must select the same credentials, including on Range requests. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun ComponentActivity.createVideoPlayer(uri: Uri, metrics: VideoMetrics = VideoMetrics {}): ExoPlayer? {
    val playback = if (intent.getBooleanExtra(EXTRA_EMBY, false)) {
        EmbyStore.playback?.takeIf { it.url.toString() == uri.toString() } ?: return null
    } else null
    val session = EmbyStore.session
    val original = playback == null && intent.getBooleanExtra(EXTRA_ORIGINAL_115, false)
    val network = uri.scheme == "http" || uri.scheme == "https"
    val source = when (playback) {
        is EmbyPlayback -> OkHttpDataSource.Factory(EmbyApi.mediaClient(session ?: return null))
        is DavPlayback -> OkHttpDataSource.Factory(playback.dav.mediaClient)
        null -> if (original) {
            DataSource.Factory { OriginalDataSource(mediaHttp) }
        } else {
            DefaultDataSource.Factory(applicationContext, OkHttpDataSource.Factory(mediaHttp))
        }
    }
    val player = ExoPlayer.Builder(applicationContext)
        .setLoadControl(loadControl(network))
        .setMediaSourceFactory(if (original) ProgressiveMediaSource.Factory(source) else DefaultMediaSourceFactory(source))
        .build()
    player.addAnalyticsListener(metrics)
    val item = MediaItem.Builder().setUri(uri).apply {
        if (!original && playback == null && uri.toString().contains("m3u8", ignoreCase = true)) {
            setMimeType(MimeTypes.APPLICATION_M3U8)
        }
    }.build()
    if (playback is EmbyPlayback && session != null) {
        player.setMediaItem(item, playback.startMs)
        EmbyProgressListener(this, player, session, playback.stream)
    } else {
        player.setMediaItem(item)
    }
    if (playback != null || original) {
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val service = when (playback) {
                    is DavPlayback -> "Drivemby 网盘"
                    is EmbyPlayback -> "Emby"
                    null -> "115 网盘"
                }
                val message = when (error.errorCode) {
                    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "$service 无法提供原画，请检查登录状态和播放权限"
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "$service 连接失败，请检查网络"
                    else -> "$service 原画播放失败，请检查设备是否支持该视频格式"
                }
                Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
                finish()
            }
        })
    }
    return player
}

// Bound compressed samples separately from the decoded pictures and eye buffers.
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun Context.loadControl(network: Boolean): DefaultLoadControl {
    val heapMiB = getSystemService(ActivityManager::class.java).memoryClass
    val budgetMiB = (heapMiB / 3).coerceIn(24, if (network) 256 else 96)
    return DefaultLoadControl.Builder().apply {
        if (network) setBufferDurationsMs(15_000, 30_000, 1_500, 3_000)
        else setBufferDurationsMs(5_000, 10_000, 300, 500)
        setTargetBufferBytes(budgetMiB * 1024 * 1024)
        setPrioritizeTimeOverSizeThresholds(false)
    }.build()
}

// Add session headers per network hop. Redirects to other CDNs must not carry cookies.
private val mediaHttp by lazy {
    HttpClient.client.newBuilder().apply {
        interceptors().removeAll { it is okhttp3.logging.HttpLoggingInterceptor }
        callTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
        addNetworkInterceptor { chain ->
            val request = chain.request()
            if (TokenManager115.is115Host(request.url.host)) {
                chain.proceed(request.newBuilder().apply {
                    TokenManager115.webCookieHeader?.let { header("Cookie", it) }
                    TokenManager115.userAgent?.takeIf { it.isNotBlank() }?.let { header("User-Agent", it) }
                    header("Referer", "https://115.com/")
                }.build())
            } else chain.proceed(request)
        }
    }.build()
}
