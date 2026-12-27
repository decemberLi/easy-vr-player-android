package space.vrplayer.player

import android.util.Log
import android.view.Surface
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.*
import space.vrplayer.immersive.Playback

/** Media3 stays on the main thread. Publish one consistent snapshot for both eyes. */
internal class PlayerSession(
    private val player: ExoPlayer,
    private val publish: (Playback) -> Unit,
) : Player.Listener {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())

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
        publish(Playback(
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

    fun seekTo(ms: Long) {
        if (!player.isCurrentMediaItemSeekable || player.duration <= 0) return
        val target = ms.coerceIn(0L, player.duration)
        Log.i("PlayerSession", "seekTo $target")
        player.seekTo(target)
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
