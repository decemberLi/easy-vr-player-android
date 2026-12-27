package space.vrplayer.immersive

import android.graphics.SurfaceTexture
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.annotation.Keep
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import space.vrplayer.MainActivity
import space.vrplayer.player.PlaybackSettings
import space.vrplayer.player.VideoMetrics
import space.vrplayer.player.PlayerSession
import space.vrplayer.player.createVideoPlayer

/**
 * Immersive (OpenXR) host activity.
 *
 * The native renderer owns the OpenXR session, GL context and the VR180 mesh /
 * SBS shader. Java owns ExoPlayer and the SurfaceTexture; the two sides meet in
 * the GL thread where native attaches the SurfaceTexture to the OES texture it
 * created.
 */
class ImmersiveActivity : ComponentActivity(), VrControls.Actions {

    private var player: PlayerSession? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var videoSurface: Surface? = null
    private var listenerThread: HandlerThread? = null
    private var listenerHandler: Handler? = null
    private var nativeReady = false
    private var startPending = false
    private val controls = VrControls(this)
    private lateinit var overlay: VrOverlay
    @Volatile private var playback = Playback()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "onCreate")

        val uriString = intent.getStringExtra(EXTRA_VIDEO_URI)
        if (uriString.isNullOrEmpty()) {
            Log.w(TAG, "missing $EXTRA_VIDEO_URI; finishing")
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }

        overlay = VrOverlay(intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "VR Player")
        val settings = PlaybackSettings(this)
        val preset = settings.preset
        val stats = settings.stats
        NativeBridge.create(this, preset.scale, preset.samples, settings.matchRate, stats)
        nativeReady = true

        // acquireVideoTextureId blocks until the native render thread finishes
        // GL init; run it on a background thread so we don't ANR the main thread.
        lifecycleScope.launch(Dispatchers.Default) {
            val texId = NativeBridge.acquireVideoTextureId()
            Log.i(TAG, "OES texId=$texId")
            if (texId == 0) {
                Log.e(TAG, "native renderer failed to create the video texture")
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) finish()
                }
                return@launch
            }

            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                // SurfaceTexture is created without a GL texture name; native attaches it
                // on its own GL thread.
                val st = SurfaceTexture(false)
                surfaceTexture = st

                val ht = HandlerThread("vrp-frame-cb").also { it.start() }
                listenerThread = ht
                val h = Handler(ht.looper)
                listenerHandler = h
                st.setOnFrameAvailableListener({ _ ->
                    NativeBridge.postFrameAvailable()
                }, h)

                NativeBridge.bindVideoSurfaceTexture(st)
                NativeBridge.setStereoMode(NativeBridge.StereoMode.SbsLeftRight.raw)

                val surface = Surface(st)
                videoSurface = surface

                val metrics = VideoMetrics { if (nativeReady) NativeBridge.setVideoFps(it) }
                val exoPlayer = createVideoPlayer(Uri.parse(uriString), metrics) ?: return@withContext finish()
                val session = PlayerSession(exoPlayer, metrics.takeIf { stats }, settings.fastSeek) { playback = it }
                player = session
                session.setSurface(surface)
                session.prepare()
                // OpenXR may finish creating the surface after Android has paused the activity.
                if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) session.play()
                else startPending = true
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Log.i(TAG, "onResume")
        if (nativeReady) NativeBridge.resume()
        if (startPending) {
            startPending = false
            player?.play()
        }
    }

    override fun onPause() {
        Log.i(TAG, "onPause")
        if (nativeReady) NativeBridge.pause()
        player?.pause()
        super.onPause()
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        runCatching { player?.release() }
        player = null
        runCatching { videoSurface?.release() }
        videoSurface = null
        runCatching { surfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { listenerThread?.quitSafely() }
        listenerThread = null
        listenerHandler = null
        if (nativeReady) {
            // Destroy joins the render thread before dropping its JNI callbacks.
            NativeBridge.destroy()
            nativeReady = false
        }
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
        super.onDestroy()
    }

    // Called synchronously on the GL thread. Input and result bits match OpenXRApp::RenderFrame.
    @Keep
    private fun onVrFrame(
        panelTexture: Int, hudTexture: Int, statsTexture: Int, buttons: Int,
        displayHz: Float, renderFps: Float, gpuMs: Float,
        lx: Float, ly: Float, lu: Float, lv: Float,
        rx: Float, ry: Float, ru: Float, rv: Float,
    ): Int {
        val now = SystemClock.elapsedRealtime()
        val snapshot = playback
        for (index in 0..1) {
            val hand = controls.hands[index]
            hand.horizontal = if (index == 0) lx else rx
            hand.vertical = if (index == 0) ly else ry
            hand.x = (if (index == 0) lu else ru) * PanelLayout.WIDTH
            hand.y = (if (index == 0) lv else rv) * PanelLayout.HEIGHT
            hand.trigger = buttons and (1 shl index) != 0
            hand.click = buttons and (4 shl index) != 0
        }
        controls.update(now, buttons and 64 != 0, buttons and 16 != 0, buttons and 32 != 0, snapshot)
        overlay.update(now, controls, snapshot, panelTexture, hudTexture)
        var flags = controls.active
        if (snapshot.stats.isNotEmpty()) {
            overlay.updateStats(now, snapshot.stats, statsTexture, displayHz, renderFps, gpuMs)
            flags = flags or 64
        }
        if (controls.visible) flags = flags or 2
        if (controls.hud != VrControls.Hud.NONE) flags = flags or 4
        if (controls.recenter) flags = flags or 8
        if (controls.pulse) flags = flags or 16
        if (controls.hover != PanelLayout.Target.NONE) flags = flags or 32
        return flags
    }

    override fun toggle() = runOnUiThread { player?.togglePlay() }
    override fun seek(ms: Long, skip: Boolean) = runOnUiThread { player?.seekTo(ms, skip) }
    override fun volume(percent: Int) = runOnUiThread { player?.setVolume(percent) }
    override fun exit() = runOnUiThread { finish() }

    companion object {
        private const val TAG = "ImmersiveActivity"
        const val EXTRA_VIDEO_URI = "video_uri"
        const val EXTRA_TITLE = "video_title"
    }
}
