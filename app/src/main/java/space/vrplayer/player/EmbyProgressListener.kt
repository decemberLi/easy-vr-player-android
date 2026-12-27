package space.vrplayer.player

import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import space.vrplayer.BuildConfig
import space.vrplayer.emby.EmbyApi
import space.vrplayer.emby.EmbyEvent
import space.vrplayer.emby.EmbySession
import space.vrplayer.emby.EmbyStream

/** Read Media3 state on its application thread, then queue immutable snapshots for Emby. */
internal class EmbyProgressListener(
    private val activity: ComponentActivity,
    private val player: Player,
    private val session: EmbySession,
    private val stream: EmbyStream,
) : Player.Listener, DefaultLifecycleObserver {

    private var ticker: Job? = null

    init {
        player.addListener(this)
        activity.lifecycle.addObserver(this)
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        // Avoid overwriting a valid resume point when opening the file fails.
        if (!isPlaying || ticker != null) return
        send(EmbyEvent.Start)
        ticker = activity.lifecycleScope.launch {
            while (true) {
                delay(10_000)
                send(EmbyEvent.TimeUpdate)
            }
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (ticker != null) send(if (playWhenReady) EmbyEvent.Unpause else EmbyEvent.Pause)
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        if (ticker != null && reason == Player.DISCONTINUITY_REASON_SEEK) {
            send(EmbyEvent.TimeUpdate, newPosition.positionMs)
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (BuildConfig.DEBUG) {
            val state = when (playbackState) {
                Player.STATE_BUFFERING -> "buffering"
                Player.STATE_READY -> "ready"
                Player.STATE_ENDED -> "ended"
                else -> "idle"
            }
            Log.d("EmbyPlayback", "$state positionMs=${player.currentPosition} bufferedMs=${player.totalBufferedDuration}")
        }
        if (playbackState == Player.STATE_ENDED) stop(ended = true)
    }

    override fun onPlayerError(error: PlaybackException) = stop(failed = true)

    override fun onPause(owner: LifecycleOwner) {
        // The browser resumes before Android calls onStop on the outgoing Activity.
        if (activity.isFinishing) stop()
    }

    override fun onStop(owner: LifecycleOwner) {
        stop()
        player.pause()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        stop()
        player.removeListener(this)
    }

    private fun stop(ended: Boolean = false, failed: Boolean = false) {
        val job = ticker ?: return
        ticker = null
        job.cancel()
        val position = if (ended && player.duration > 0) player.duration else player.currentPosition
        send(if (failed) EmbyEvent.Failed else EmbyEvent.Stop, position)
    }

    private fun send(event: EmbyEvent, positionMs: Long = player.currentPosition) {
        EmbyApi.report(session, stream, event, positionMs, !player.playWhenReady, player.isCurrentMediaItemSeekable)
    }
}
