package space.vrplayer.immersive

import android.graphics.*
import android.opengl.GLES30
import android.opengl.GLUtils
import android.text.TextPaint
import android.text.TextUtils
import space.vrplayer.immersive.PanelLayout.CENTER
import space.vrplayer.immersive.PanelLayout.EDGE
import space.vrplayer.immersive.PanelLayout.HEIGHT
import space.vrplayer.immersive.PanelLayout.MUTE
import space.vrplayer.immersive.PanelLayout.SKIP
import space.vrplayer.immersive.PanelLayout.TOP
import space.vrplayer.immersive.PanelLayout.TRACK_END
import space.vrplayer.immersive.PanelLayout.TRACK_Y
import space.vrplayer.immersive.PanelLayout.TRANSPORT
import space.vrplayer.immersive.PanelLayout.Target
import space.vrplayer.immersive.PanelLayout.VOLUME_END
import space.vrplayer.immersive.PanelLayout.VOLUME_START
import space.vrplayer.immersive.PanelLayout.WIDTH
import space.vrplayer.immersive.VrControls.Hud
import kotlin.math.abs

/** Canvas supplies anti-aliased glyphs including CJK. The render thread reuses both
 * textures. The shader animates opacity and the pointer without re-rasterizing text. */
internal class VrOverlay(title: String) {
    private class Layer(width: Int, height: Int) {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        var uploaded = false
        fun upload(texture: Int) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
            if (uploaded) GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, bitmap)
            else GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
            uploaded = true
        }
    }

    private val panel = Layer(WIDTH, HEIGHT)
    private val timelineTop = 240
    private val timeline = Layer(WIDTH, HEIGHT - timelineTop).apply {
        canvas.translate(0f, -timelineTop.toFloat())
    }
    private val stats by lazy(LazyThreadSafetyMode.NONE) { Layer(640, 240) }
    private var lastStats = -1000L
    private val hud = Layer(512, 112)
    private val white = 0xfff4f8ff.toInt()
    private val faint = 0xffb6c4d5.toInt()
    private val blue = 0xff80dbff.toInt()
    private val ink = 0xff0a263a.toInt()
    private val dim = 0xff708093.toInt()
    private val track = 0xff435264.toInt()
    private val light = 0x25ffffff
    private val highlight = 0xff345b74.toInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textSize = 35f
    }
    private val label = TextUtils.ellipsize(title.replace('\n', ' '), text, 647f, TextUtils.TruncateAt.END).toString()
    private val background = LinearGradient(
        0f, 0f, 160f, HEIGHT.toFloat(), 0xf2273547.toInt(), 0xec0c111b.toInt(), Shader.TileMode.CLAMP,
    )
    private val path = Path()
    private var lastPaint = -100L
    private var lastPanel: PanelState? = null
    private var lastHud: HudState? = null
    private data class PanelState(
        val playing: Boolean, val seekable: Boolean, val position: Long, val duration: Long, val buffered: Long,
        val hover: Target, val preview: Long, val delta: Long, val volume: Int,
    )
    private data class HudState(val type: Hud, val value: Long, val offset: Long, val spin: Int)

    fun updateStats(now: Long, lines: List<String>, texture: Int, hz: Float, fps: Float, gpu: Float) {
        if (now - lastStats < 1000) return
        lastStats = now
        val layer = stats
        layer.bitmap.eraseColor(Color.TRANSPARENT)
        with(layer.canvas) {
            drawRoundRect(0f, 0f, 640f, 240f, 22f, 22f, fill(0xda0c1625.toInt()))
            lines.forEachIndexed { i, line ->
                text.textSize = 30f
                val label = TextUtils.ellipsize(line, text, 590f, TextUtils.TruncateAt.END)
                write(label.toString(), 24f, 33f + i * 43f, 30f, white, Paint.Align.LEFT)
            }
            fun value(n: Float) = if (n > 0) "%.1f".format(java.util.Locale.US, n) else "—"
            val timing = "${value(hz)} Hz   XR ${value(fps)} fps   GPU ${value(gpu)} ms"
            write(timing, 24f, 206f, 30f, blue, Paint.Align.LEFT)
            if (space.vrplayer.BuildConfig.DEBUG) android.util.Log.d("VideoMetrics", "${lines.last()}   $timing")
        }
        layer.upload(texture)
    }

    fun update(now: Long, ui: VrControls, playback: Playback, panelTexture: Int, hudTexture: Int) {
        if (ui.visible && (now - lastPaint >= 33 || lastPanel?.hover != ui.hover)) {
            lastPaint = now
            val state = PanelState(
                playback.playing, playback.seekable && playback.duration > 0,
                playback.position, playback.duration, playback.buffered,
                ui.hover, ui.preview,
                if (ui.preview >= 0) ui.delta else 0, ui.volume,
            )
            val old = lastPanel
            if (old == null || old.playing != state.playing || old.seekable != state.seekable ||
                old.volume != state.volume || old.hover != state.hover || old.duration != state.duration) {
                panel.bitmap.eraseColor(Color.TRANSPARENT)
                panel.canvas.drawPanel(state)
                panel.upload(panelTexture)
                lastPanel = state
            } else if (state != old) {
                // Keep the top controls resident. Ignore subpixel motion until the time label changes.
                val pixelMs = (state.duration / (TRACK_END - EDGE)).toLong().coerceAtLeast(1)
                if (state.position / 1000 != old.position / 1000 ||
                    state.position / pixelMs != old.position / pixelMs ||
                    state.buffered / pixelMs != old.buffered / pixelMs ||
                    state.preview != old.preview || state.delta / 1000 != old.delta / 1000) {
                    timeline.bitmap.eraseColor(Color.TRANSPARENT)
                    timeline.canvas.drawPanel(state, timelineOnly = true)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, panelTexture)
                    GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, timelineTop, timeline.bitmap)
                    lastPanel = state
                }
            }
        }
        if (ui.hud != Hud.NONE) {
            val state = when (ui.hud) {
                Hud.VOLUME -> HudState(ui.hud, ui.volume.toLong(), 0, 0)
                Hud.SEEK -> HudState(ui.hud, ui.seekNoticeTarget, ui.seekNoticeDelta, 0)
                Hud.LOADING -> HudState(ui.hud, 0, 0, (now / 50 % 24).toInt())
                else -> HudState(ui.hud, 0, 0, 0)
            }
            if (state != lastHud) {
                hud.bitmap.eraseColor(Color.TRANSPARENT)
                hud.canvas.drawHud(state)
                hud.upload(hudTexture)
                lastHud = state
            }
        }
    }

    private fun fill(color: Int) = paint.apply {
        shader = null
        style = Paint.Style.FILL
        this.color = color
    }

    private fun stroke(color: Int, width: Float) = fill(color).apply {
        style = Paint.Style.STROKE
        strokeWidth = width
    }

    private fun Canvas.write(value: String, x: Float, y: Float, size: Float, color: Int, align: Paint.Align = Paint.Align.CENTER) {
        text.textAlign = align
        text.textSize = size
        text.color = color
        drawText(value, x, y - (text.ascent() + text.descent()) / 2, text)
    }

    private fun Canvas.drawPanel(s: PanelState, timelineOnly: Boolean = false) {
        val preview = s.preview
        val w = WIDTH.toFloat()
        val h = HEIGHT.toFloat()
        drawRoundRect(2f, 2f, w - 2, h - 2, 50f, 50f, fill(white).apply { shader = background })
        drawRoundRect(2f, 2f, w - 2, h - 2, 50f, 50f, stroke(0x40ffffff, 2f))
        if (!timelineOnly) drawControls(s)

        val hours = s.duration >= 3600000
        write(clock(s.position, hours), EDGE, 261f, 34f, white, Paint.Align.LEFT)
        write(if (s.duration > 0) clock(s.duration, hours) else "--:--", TRACK_END, 261f, 34f, faint, Paint.Align.RIGHT)
        if (preview >= 0) {
            val value = clock(preview, hours) + "    " + signed(s.delta)
            drawRoundRect(421f, 240f, 859f, 295f, 26f, 26f, fill(ink))
            write(value, CENTER, 267f, 34f, blue)
        }
        val thickness = if (s.hover == Target.SEEK) 17f else 12f
        fun trackX(ms: Long) = EDGE + (TRACK_END - EDGE) * (ms.toFloat() / s.duration.coerceAtLeast(1)).coerceIn(0f, 1f)
        drawLine(EDGE, TRACK_Y, TRACK_END, TRACK_Y, stroke(track, thickness))
        if (s.duration > 0) {
            val x = trackX(s.position)
            if (s.buffered > s.position) drawLine(x, TRACK_Y, trackX(s.buffered), TRACK_Y, stroke(dim, thickness))
            drawLine(EDGE, TRACK_Y, x, TRACK_Y, stroke(blue, thickness))
            drawCircle(x, TRACK_Y, 14f, fill(white))
            if (preview >= 0) {
                val target = trackX(preview)
                drawLine(x, TRACK_Y, target, TRACK_Y, stroke(0x90ffffff.toInt(), 6f))
                drawCircle(target, TRACK_Y, 20f, fill(ink))
                drawCircle(target, TRACK_Y, 17f, stroke(blue, 5f))
            }
        }
    }

    private fun Canvas.drawControls(s: PanelState) {
        if (s.hover == Target.BACK) drawCircle(EDGE, TOP, 37f, fill(highlight))
        drawLine(EDGE + 7, TOP - 16, EDGE - 9, TOP, stroke(white, 5f))
        drawLine(EDGE - 9, TOP, EDGE + 7, TOP + 16, paint)
        write(label, 111f, TOP, 35f, white, Paint.Align.LEFT)
        if (s.hover == Target.HIDE) drawCircle(TRACK_END, TOP, 37f, fill(highlight))
        drawLine(TRACK_END - 16, TOP - 7, TRACK_END, TOP + 9, stroke(white, 5f))
        drawLine(TRACK_END, TOP + 9, TRACK_END + 16, TOP - 7, paint)
        if (s.hover == Target.MUTE) drawCircle(MUTE, TOP, 36f, fill(highlight))
        speaker(MUTE, TOP, s.volume)
        volumeTrack(VOLUME_START, VOLUME_END, TOP, s.volume, s.hover == Target.VOLUME)
        write("${s.volume}%", 1116f, TOP, 29f, faint)

        skip(CENTER - SKIP, -1, s.hover == Target.PREVIOUS, s.seekable)
        skip(CENTER + SKIP, 1, s.hover == Target.NEXT, s.seekable)
        val selected = s.hover == Target.TOGGLE
        drawCircle(CENTER, TRANSPORT, if (selected) 78f else 71f, fill(0x2280dbff))
        drawCircle(CENTER, TRANSPORT, if (selected) 69f else 62f, fill(if (selected) white else blue))
        transport(CENTER, TRANSPORT, s.playing, ink)
    }

    private fun Canvas.skip(x: Float, direction: Int, hover: Boolean, enabled: Boolean) {
        val color = if (!enabled) dim else if (hover) blue else white
        val y = TRANSPORT
        drawCircle(x, y, if (hover) 59f else 52f, fill(if (hover) highlight else light))
        save()
        translate(x, y)
        scale(direction.toFloat(), 1f)
        drawArc(-31f, -31f, 31f, 31f, -31f, 304f, false, stroke(color, 4.5f))
        drawLine(-6f, -42f, 7f, -31f, paint)
        drawLine(7f, -31f, -6f, -20f, paint)
        restore()
        write("15", x, y + 1, 26f, color)
    }

    private fun Canvas.transport(x: Float, y: Float, pause: Boolean, color: Int) {
        if (pause) {
            drawRoundRect(x - 20, y - 24, x - 6, y + 24, 4f, 4f, fill(color))
            drawRoundRect(x + 6, y - 24, x + 20, y + 24, 4f, 4f, paint)
        } else {
            path.rewind()
            path.moveTo(x - 14, y - 25)
            path.lineTo(x + 26, y)
            path.lineTo(x - 14, y + 25)
            path.close()
            drawPath(path, fill(color))
            drawPath(path, stroke(color, 5f))
        }
    }

    private fun Canvas.speaker(x: Float, y: Float, level: Int) {
        path.rewind()
        path.moveTo(x - 22, y - 8)
        path.lineTo(x - 12, y - 8)
        path.lineTo(x, y - 19)
        path.lineTo(x, y + 19)
        path.lineTo(x - 12, y + 8)
        path.lineTo(x - 22, y + 8)
        path.close()
        drawPath(path, fill(white))
        if (level > 0) {
            drawArc(x - 12, y - 12, x + 12, y + 12, -47f, 94f, false, stroke(white, 4f))
            if (level > 50) drawArc(x - 22, y - 22, x + 22, y + 22, -47f, 94f, false, paint)
        } else {
            drawLine(x + 8, y - 7, x + 22, y + 7, stroke(white, 4f))
            drawLine(x + 8, y + 7, x + 22, y - 7, paint)
        }
    }

    private fun Canvas.volumeTrack(start: Float, end: Float, y: Float, level: Int, hover: Boolean) {
        val x = start + (end - start) * level / 100
        drawLine(start, y, end, y, stroke(track, 10f))
        if (level > 0) drawLine(start, y, x, y, stroke(blue, 10f))
        drawCircle(x, y, if (hover) 16f else 12f, fill(white))
    }

    private fun Canvas.drawHud(s: HudState) {
        val half = when (s.type) {
            Hud.VOLUME -> 220f
            Hud.SEEK -> if (s.value >= 0) 235f else 122f
            Hud.LOADING, Hud.RECENTER -> 149f
            else -> 54f
        }
        drawRoundRect(256 - half, 3f, 256 + half, 109f, 53f, 53f, fill(0xe4142030.toInt()))
        when (s.type) {
            Hud.VOLUME -> {
                speaker(95f, 56f, s.value.toInt())
                volumeTrack(151f, 321f, 56f, s.value.toInt(), false)
                write("${s.value}%", 399f, 56f, 35f, white)
            }
            Hud.SEEK -> {
                val time = if (s.value >= 0) clock(s.value) + "   " else ""
                write(time + signed(s.offset), 256f, 56f, 39f, blue)
            }
            Hud.PLAY, Hud.PAUSE -> transport(256f, 56f, s.type == Hud.PAUSE, white)
            Hud.LOADING -> {
                drawArc(154f, 34f, 198f, 78f, s.spin * 15f, 250f, false, stroke(blue, 6f))
                write("缓冲中", 287f, 56f, 37f, white)
            }
            Hud.RECENTER -> write("已重新定位", 256f, 56f, 37f, white)
            Hud.NONE -> Unit
        }
    }

    private fun signed(ms: Long) = (if (ms < 0) "−" else "+") + clock(abs(ms))
    private fun clock(ms: Long, hours: Boolean = ms >= 3600000): String {
        val s = ms / 1000
        fun pad(n: Long) = if (n < 10) "0$n" else n.toString()
        return (if (hours) pad(s / 3600) + ":" else "") + pad(s / 60 % 60) + ":" + pad(s % 60)
    }
}
