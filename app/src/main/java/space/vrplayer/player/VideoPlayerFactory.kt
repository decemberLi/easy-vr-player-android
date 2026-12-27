package space.vrplayer.player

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
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import space.vrplayer.cloud115.TokenManager115
import space.vrplayer.emby.DavPlayback
import space.vrplayer.emby.EmbyApi
import space.vrplayer.emby.EmbyPlayback
import space.vrplayer.emby.EmbyStore
import space.vrplayer.net.HttpClient

const val EXTRA_EMBY = "emby"

/** Both playback surfaces must select the same credentials, including on Range requests. */
fun ComponentActivity.createVideoPlayer(uri: Uri): ExoPlayer? {
    val playback = if (intent.getBooleanExtra(EXTRA_EMBY, false)) {
        EmbyStore.playback?.takeIf { it.url.toString() == uri.toString() } ?: return null
    } else null
    val session = EmbyStore.session
    val source = when (playback) {
        is EmbyPlayback -> OkHttpDataSource.Factory(EmbyApi.mediaClient(session ?: return null))
        is DavPlayback -> OkHttpDataSource.Factory(playback.dav.mediaClient)
        null -> defaultDataSource(applicationContext)
    }
    val player = ExoPlayer.Builder(applicationContext)
        .setMediaSourceFactory(DefaultMediaSourceFactory(source))
        .build()
    val item = MediaItem.Builder().setUri(uri).apply {
        if (playback == null && uri.toString().contains("m3u8", ignoreCase = true)) {
            setMimeType(MimeTypes.APPLICATION_M3U8)
        }
    }.build()
    if (playback is EmbyPlayback && session != null) {
        player.setMediaItem(item, playback.startMs)
        EmbyProgressListener(this, player, session, playback.stream)
    } else {
        player.setMediaItem(item)
    }
    if (playback != null) {
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val service = if (playback is DavPlayback) "Drivemby 网盘" else "Emby"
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

private fun defaultDataSource(context: Context): DataSource.Factory {
    val headers = buildMap {
        TokenManager115.webCookieHeader?.let { put("Cookie", it) }
        TokenManager115.userAgent?.takeIf { it.isNotBlank() }?.let { put("User-Agent", it) }
        put("Referer", "https://115.com/")
    }
    return DefaultDataSource.Factory(
        context,
        OkHttpDataSource.Factory(HttpClient.client).setDefaultRequestProperties(headers),
    )
}
