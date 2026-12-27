package space.vrplayer.immersive

import kotlin.math.abs
import kotlin.math.roundToInt

/** Coordinates in the Canvas texture. Buttons and ray hits share this layout. */
internal object PanelLayout {
    const val WIDTH = 1280
    const val HEIGHT = 384
    const val EDGE = 56f
    const val TRACK_END = WIDTH - EDGE
    const val TRACK_Y = 319f
    const val TOP = 57f
    const val TRANSPORT = 162f
    const val CENTER = WIDTH / 2f
    const val SKIP = 178f
    const val MUTE = 827f
    const val VOLUME_START = 880f
    const val VOLUME_END = 1050f

    enum class Target { NONE, BACK, HIDE, PREVIOUS, TOGGLE, NEXT, SEEK, MUTE, VOLUME }

    fun hit(x: Float, y: Float, seekable: Boolean): Target {
        if (x !in 0f..WIDTH.toFloat() || y !in 0f..HEIGHT.toFloat()) return Target.NONE
        if (abs(y - TOP) <= 45f) {
            if (abs(x - EDGE) <= 46f) return Target.BACK
            if (abs(x - TRACK_END) <= 46f) return Target.HIDE
            if (abs(x - MUTE) <= 38f) return Target.MUTE
            if (x in (VOLUME_START - 14)..(VOLUME_END + 14)) return Target.VOLUME
        }
        if (abs(y - TRANSPORT) <= 67) {
            if (abs(x - CENTER) <= 74) return Target.TOGGLE
            if (seekable && abs(x - (CENTER - SKIP)) <= 68) return Target.PREVIOUS
            if (seekable && abs(x - (CENTER + SKIP)) <= 68) return Target.NEXT
        }
        if (seekable && abs(y - TRACK_Y) <= 42 && x in (EDGE - 28)..(TRACK_END + 28)) return Target.SEEK
        return Target.NONE
    }
}

internal data class Playback(
    val playing: Boolean = false,
    val loading: Boolean = true,
    val position: Long = 0,
    val duration: Long = 0,
    val buffered: Long = 0,
    val seekable: Boolean = false,
    val stats: List<String> = emptyList(),
)

/** One instance per immersive activity, driven exclusively by the render thread. */
internal class VrControls(private val actions: Actions) {
    interface Actions {
        fun toggle()
        fun seek(ms: Long, skip: Boolean)
        fun volume(percent: Int)
        fun exit()
    }

    enum class Hud { NONE, PLAY, PAUSE, SEEK, VOLUME, LOADING, RECENTER }
    private enum class Gesture { IDLE, SCRUB, VOLUME, STICK_SEEK, STICK_VOLUME, CLICK }

    class Hand {
        var x = Float.NaN
        var y = Float.NaN
        var horizontal = 0f
        var vertical = 0f
        var trigger = false
        var click = false
        var priorTrigger = false
        var priorClick = false
        val pressed get() = trigger && !priorTrigger
        val clicked get() = click && !priorClick
    }

    val hands = arrayOf(Hand(), Hand())
    var active = 1
        private set
    var visible = true
        private set
    var recenter = false
        private set
    var pulse = false
        private set
    var hover = PanelLayout.Target.NONE
        private set
    var preview = -1L
        private set
    var delta = 0L
        private set
    var seekNoticeDelta = 0L
        private set
    var seekNoticeTarget = -1L
        private set
    var volume = 100
        private set
    var hud = Hud.NONE
        private set
    private var unmuted = 100
    private var gesture = Gesture.IDLE
    private var baseline = 0L
    private var started = 0L
    private var direction = 0
    private var repeatAt = 0L
    private var longClick = false
    private var previousA = false
    private var previousB = false
    private var focused = false
    private var lastInteraction = 0L
    private var loadingSince = -1L
    private var notice = Hud.NONE
    private var noticeUntil = 0L
    private var awaitingNeutral = false

    fun update(now: Long, focus: Boolean, a: Boolean, b: Boolean, state: Playback) {
        recenter = false
        pulse = false
        preview = -1
        hover = PanelLayout.Target.NONE
        if (!focus) {
            gesture = Gesture.IDLE
            notice = Hud.NONE
            hud = Hud.NONE
            loadingSince = -1
            awaitingNeutral = true
        } else {
            if (!focused) {
                recenter = true
                lastInteraction = now
            }
            if (!state.loading) loadingSince = -1 else if (loadingSince < 0) loadingSince = now
            val neutral = hands.all { !it.trigger && !it.click && abs(it.horizontal) < .4f && abs(it.vertical) < .4f }
            if (neutral) awaitingNeutral = false
            when {
                b && !previousB -> {
                    active = 1
                    actions.exit()
                    gesture = Gesture.IDLE
                }
                a && !previousA -> {
                    active = 1
                    toggle(now, state)
                    gesture = Gesture.IDLE
                    awaitingNeutral = !neutral
                }
                !awaitingNeutral -> handleHands(now, state)
            }
            if ((visible && hover != PanelLayout.Target.NONE) || gesture != Gesture.IDLE || !state.playing) {
                lastInteraction = now
            }
            if (now - lastInteraction >= 3000 && state.playing && !state.loading) visible = false
            hud = when {
                gesture == Gesture.STICK_SEEK -> {
                    seekNoticeTarget = preview / 1000 * 1000
                    seekNoticeDelta = delta / 1000 * 1000
                    Hud.SEEK
                }
                now < noticeUntil -> notice
                loadingSince >= 0 && now - loadingSince >= 500 -> Hud.LOADING
                else -> Hud.NONE
            }
        }
        previousA = a
        previousB = b
        for (h in hands) {
            h.priorTrigger = h.trigger
            h.priorClick = h.click
        }
        focused = focus
    }

    private fun target(hand: Hand, state: Playback) =
        PanelLayout.hit(hand.x, hand.y, state.seekable && state.duration > 0)

    private fun handleHands(now: Long, state: Playback) {
        if (gesture == Gesture.IDLE) {
            val other = 1 - active
            val alt = hands[other]
            val current = hands[active]
            // Keep one pointer while hovering. Explicit input takes priority over passive aim.
            if (!current.pressed && !current.clicked && (alt.pressed || alt.clicked ||
                    abs(alt.horizontal) >= .65f || abs(alt.vertical) >= .65f ||
                    (visible && target(current, state) == PanelLayout.Target.NONE &&
                        target(alt, state) != PanelLayout.Target.NONE))) active = other
        }
        val h = hands[active]
        if (visible) hover = target(h, state)
        if (gesture == Gesture.IDLE) {
            when {
                h.pressed -> {
                    lastInteraction = now
                    pulse = true
                    if (!visible) {
                        visible = true
                        recenter = true
                        return
                    }
                    when (hover) {
                        PanelLayout.Target.BACK -> actions.exit()
                        PanelLayout.Target.NONE, PanelLayout.Target.HIDE -> visible = false
                        PanelLayout.Target.TOGGLE -> toggle(now, state)
                        PanelLayout.Target.PREVIOUS, PanelLayout.Target.NEXT -> {
                            baseline = state.position
                            commit(now, (baseline + if (hover == PanelLayout.Target.NEXT) 15000 else -15000)
                                .coerceIn(0, state.duration))
                        }
                        PanelLayout.Target.SEEK -> {
                            baseline = state.position
                            gesture = Gesture.SCRUB
                        }
                        PanelLayout.Target.VOLUME -> gesture = Gesture.VOLUME
                        PanelLayout.Target.MUTE -> setVolume(now, if (volume == 0) unmuted else 0)
                    }
                }
                h.clicked -> {
                    started = now
                    longClick = false
                    gesture = Gesture.CLICK
                }
                abs(h.horizontal) >= .65f && abs(h.horizontal) >= abs(h.vertical) -> {
                    if (!state.seekable || state.duration <= 0) return
                    gesture = Gesture.STICK_SEEK
                    started = now
                    baseline = state.position
                    direction = if (h.horizontal > 0) 1 else -1
                }
                abs(h.vertical) >= .65f -> {
                    gesture = Gesture.STICK_VOLUME
                    repeatAt = now + 400
                    direction = if (h.vertical > 0) 1 else -1
                    setVolume(now, volume + 5 * direction)
                    pulse = true
                }
                hover == PanelLayout.Target.SEEK -> {
                    baseline = state.position
                    previewAt(h.x, state.duration)
                }
            }
        }

        when (gesture) {
            Gesture.SCRUB, Gesture.VOLUME -> {
                val scrub = gesture == Gesture.SCRUB
                if (!h.x.isFinite() || (scrub && (!state.seekable || state.duration <= 0))) {
                    gesture = Gesture.IDLE
                    awaitingNeutral = true
                    return
                }
                hover = if (scrub) PanelLayout.Target.SEEK else PanelLayout.Target.VOLUME
                if (scrub) previewAt(h.x, state.duration)
                else {
                    val fraction = (h.x - PanelLayout.VOLUME_START) / (PanelLayout.VOLUME_END - PanelLayout.VOLUME_START)
                    val level = (fraction.coerceIn(0f, 1f) * 100).roundToInt()
                    if (volume != level) setVolume(now, level)
                }
                if (!h.trigger) {
                    if (scrub) commit(now, preview)
                    gesture = Gesture.IDLE
                    pulse = true
                }
            }
            Gesture.STICK_SEEK -> {
                if (!state.seekable || state.duration <= 0) {
                    gesture = Gesture.IDLE
                    awaitingNeutral = true
                    return
                }
                val held = now - started
                val shift = 15000L + (held - 500).coerceIn(0, 1500) * 30 +
                    (held - 2000).coerceIn(0, 2000) * 120 + (held - 4000).coerceAtLeast(0) * 300
                preview = (baseline + direction * shift).coerceIn(0, state.duration)
                delta = preview - baseline
                if (h.horizontal * direction < .4f) {
                    commit(now, preview)
                    gesture = Gesture.IDLE
                    pulse = true
                }
            }
            Gesture.STICK_VOLUME -> {
                if (h.vertical * direction < .4f) gesture = Gesture.IDLE
                else if (now >= repeatAt) {
                    setVolume(now, volume + 5 * direction)
                    repeatAt = now + 110
                }
            }
            Gesture.CLICK -> {
                if (!longClick && active == 1 && now - started >= 650) {
                    longClick = true
                    recenter = true
                    visible = true
                    show(now, Hud.RECENTER)
                }
                if (!h.click) {
                    if (!longClick) toggle(now, state)
                    gesture = Gesture.IDLE
                }
            }
            Gesture.IDLE -> Unit
        }
    }

    private fun previewAt(x: Float, duration: Long) {
        val fraction = (x - PanelLayout.EDGE) / (PanelLayout.TRACK_END - PanelLayout.EDGE)
        preview = (fraction.coerceIn(0f, 1f).toDouble() * duration).toLong()
        delta = preview - baseline
    }

    private fun commit(now: Long, target: Long) {
        delta = target - baseline
        seekNoticeDelta = delta
        seekNoticeTarget = -1
        actions.seek(target, skip = gesture != Gesture.SCRUB)
        show(now, Hud.SEEK)
        preview = -1
    }

    private fun toggle(now: Long, state: Playback) {
        actions.toggle()
        show(now, if (state.playing) Hud.PAUSE else Hud.PLAY)
    }

    private fun setVolume(now: Long, percent: Int) {
        volume = percent.coerceIn(0, 100)
        if (volume > 0) unmuted = volume
        actions.volume(volume)
        show(now, Hud.VOLUME)
    }

    private fun show(now: Long, kind: Hud) {
        lastInteraction = now
        if (kind != Hud.VOLUME) pulse = true
        notice = kind
        noticeUntil = now + 850
    }
}
