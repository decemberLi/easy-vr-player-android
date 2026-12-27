package space.vrplayer.player

import android.media.MediaCodecList
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import java.util.Locale

/** All callbacks and counter snapshots run on the player's application thread. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class VideoMetrics(
    private val onRate: (Float) -> Unit,
) : AnalyticsListener {
    private var decoder = "等待解码器"
    private val started = SystemClock.elapsedRealtime()
    private var firstFrameMs = -1L

    override fun onVideoInputFormatChanged(
        eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?,
    ) {
        onRate(format.frameRate)
        Log.i(TAG, "${format.sampleMimeType} ${format.width}x${format.height} fps=${format.frameRate} bitrate=${format.bitrate}")
    }

    override fun onVideoDecoderInitialized(
        eventTime: AnalyticsListener.EventTime, decoderName: String,
        initializedTimestampMs: Long, initializationDurationMs: Long,
    ) {
        val info = runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull { it.name == decoderName }
        }.getOrNull()
        val type = when {
            info == null -> ""
            info.isHardwareAccelerated -> "硬解"
            info.isSoftwareOnly -> "软解"
            else -> ""
        }
        decoder = "$type $decoderName"
        Log.i(TAG, "$decoder init=${initializationDurationMs}ms")
    }

    override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
        if (firstFrameMs < 0) {
            firstFrameMs = renderTimeMs - started
            Log.i(TAG, "first frame ${firstFrameMs}ms")
        }
    }

    override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
        if (state == androidx.media3.common.Player.STATE_ENDED) {
            Log.i(TAG, "ended at ${eventTime.currentPlaybackPositionMs}ms")
        }
    }

    override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
        Log.i(TAG, "dropped=$droppedFrames over ${elapsedMs}ms")
    }

    fun snapshot(player: ExoPlayer): List<String> {
        val format = player.videoFormat
        val counters = player.videoDecoderCounters
        counters?.ensureUpdated()
        val resolution = if (format != null && format.width > 0) "${format.width}×${format.height}" else "—"
        val fps = format?.frameRate?.takeIf { it > 0 }?.let { "%.2f".format(Locale.US, it) } ?: "—"
        val bitrate = format?.bitrate?.takeIf { it > 0 }?.let { "%.1f".format(Locale.US, it / 1e6) } ?: "—"
        return listOf(
            "$resolution   $fps fps   ${format?.sampleMimeType?.removePrefix("video/") ?: "—"}",
            decoder,
            "码率 $bitrate Mbps   缓冲 ${player.totalBufferedDuration / 100 / 10.0}s",
            "丢帧 ${counters?.droppedBufferCount ?: 0}   已渲染 ${counters?.renderedOutputBufferCount ?: 0}",
        )
    }

    private companion object { const val TAG = "VideoMetrics" }
}
