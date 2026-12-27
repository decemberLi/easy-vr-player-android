package space.vrplayer.player

import android.util.Log
import android.view.Surface
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import kotlinx.coroutines.*
import space.vrplayer.immersive.Playback

/** Media3 stays on the main thread. Publish one consistent snapshot for both eyes. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerSession(
    private val player: ExoPlayer,
    private val metrics: VideoMetrics?,
    private val fastSeek: Boolean,
    private val publish: (Playback) -> Unit,
) : Player.Listener {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())

    private var lastSample = -1000L
    private var stats: List<String> = emptyList()
    // Limit snapping on long GOPs. An exact seek is preferable to jumping many seconds away.
    private val nearbySync = SeekParameters(1_000_000L, 1_000_000L)

    init {
        player.addListener(this)
        scope.launch {
            while (isActive) {
                update()
                delay(100)
            }
        }
    }

    private fun update() {
        val duration = player.duration.coerceAtLeast(0L)
        val state = player.playbackState
        val now = android.os.SystemClock.elapsedRealtime()
        if (metrics != null && now - lastSample >= 1000) {
            stats = metrics.snapshot(player)
            lastSample = now
        }
        publish(Playback(
            stats = stats,
            playing = player.playWhenReady && state != Player.STATE_ENDED,
            loading = state == Player.STATE_BUFFERING || state == Player.STATE_IDLE,
            position = player.currentPosition.coerceAtLeast(0L),
            duration = duration,
            buffered = player.bufferedPosition.coerceAtLeast(0L),
            seekable = duration > 0 && player.isCurrentMediaItemSeekable,
        ))
    }

    fun prepare() = player.prepare()
    fun play() = player.play()
    fun pause() = player.pause()

    fun togglePlay() {
        when {
            player.playbackState == Player.STATE_ENDED -> { player.seekTo(0); play() }
            player.playWhenReady -> pause()
            else -> play()
        }
    }

    fun seekTo(ms: Long, skip: Boolean) {
        if (!player.isCurrentMediaItemSeekable || player.duration <= 0) return
        val target = ms.coerceIn(0L, player.duration)
        Log.i("PlayerSession", "seekTo $target")
        val snap = fastSeek && skip && target > 0 && target < player.duration
        player.setSeekParameters(if (snap) nearbySync else SeekParameters.EXACT)
        player.seekTo(target)
        if (snap) player.setSeekParameters(SeekParameters.EXACT)
    }

    fun setVolume(percent: Int) { player.volume = percent.coerceIn(0, 100) / 100f }
    fun setSurface(surface: Surface?) = player.setVideoSurface(surface)

    fun release() {
        scope.cancel()
        player.removeListener(this)
        player.setVideoSurface(null)
        player.release()
    }

    override fun onEvents(player: Player, events: Player.Events) = update()

    override fun onPlayerError(error: PlaybackException) {
        Log.w("PlayerSession", "player error", error)
    }
}
