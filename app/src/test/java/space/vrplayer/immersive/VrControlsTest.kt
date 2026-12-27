package space.vrplayer.immersive

import org.junit.Assert.*
import org.junit.Test

class VrControlsTest {
    private var toggles = 0
    private var exits = 0
    private val skips = mutableListOf<Boolean>()
    private val seeks = mutableListOf<Long>()
    private val volumes = mutableListOf<Int>()
    private val ui = VrControls(object : VrControls.Actions {
        override fun toggle() { toggles++ }
        override fun exit() { exits++ }
        override fun seek(ms: Long, skip: Boolean) { seeks += ms; skips += skip }
        override fun volume(percent: Int) { volumes += percent }
    })
    private val right = ui.hands[1]
    private val left = ui.hands[0]
    private val movie = Playback(true, false, 100_000, 7_200_000, 120_000, true)

    private fun frame(ms: Long, state: Playback = movie, a: Boolean = false, b: Boolean = false, focus: Boolean = true) {
        ui.update(ms, focus, a, b, state)
    }

    @Test fun hiddenShortcutsAreNotConsumed() {
        frame(0)
        frame(3001)
        assertFalse(ui.visible)
        frame(3010, a = true)
        frame(3020, a = true)
        assertEquals(1, toggles)
        assertEquals(VrControls.Hud.PAUSE, ui.hud)
        frame(3030, b = true)
        assertEquals(1, exits)
    }

    @Test fun firstTriggerWakesWithoutClicking() {
        frame(0)
        frame(3001)
        right.x = PanelLayout.CENTER
        right.y = PanelLayout.TRANSPORT
        right.trigger = true
        frame(3100)
        assertTrue(ui.visible && ui.recenter)
        frame(3110)
        assertEquals(0, toggles)
        right.trigger = false
        frame(3200)
        frame(7200)
        assertTrue(ui.visible)
        right.trigger = true
        frame(7300)
        assertEquals(1, toggles)
        assertTrue(ui.pulse)
    }

    @Test fun capturesHandAndCommitsOnlyAtRelease() {
        left.x = PanelLayout.EDGE
        left.y = PanelLayout.TRACK_Y
        frame(0)
        left.trigger = true
        frame(100)
        right.trigger = true
        right.x = PanelLayout.CENTER
        right.y = PanelLayout.TRANSPORT
        left.x = PanelLayout.CENTER
        left.y = 10f
        frame(4000)
        assertEquals(0, ui.active)
        assertEquals(3600000L, ui.preview)
        assertEquals(3500000L, ui.delta)
        assertTrue(ui.visible)
        assertTrue(seeks.isEmpty())
        left.x = PanelLayout.WIDTH + 20f
        left.trigger = false
        frame(4200)
        frame(4300)
        assertEquals(listOf(movie.duration), seeks)
        assertEquals(listOf(false), skips)
        assertEquals(0, toggles)
    }

    @Test fun cancelledAndUnknownDurationDoNotSeek() {
        right.x = 400f
        right.y = PanelLayout.TRACK_Y
        right.trigger = true
        frame(0)
        right.x = Float.NaN
        frame(10)
        right.trigger = false
        frame(20)
        right.horizontal = 1f
        frame(30)
        frame(40, focus = false)
        right.horizontal = 0f
        frame(50)
        right.horizontal = -1f
        frame(60, movie.copy(duration = 0))
        right.horizontal = 0f
        frame(70)
        assertTrue(seeks.isEmpty())
    }

    @Test fun stickTapAndAccelerationUseOneSeekPerGesture() {
        frame(0)
        left.horizontal = -1f
        frame(20)
        left.horizontal = 0f
        frame(120)
        assertEquals(listOf(85000L), seeks)
        right.horizontal = 1f
        frame(200)
        frame(1200)
        assertEquals(130000L, ui.preview)
        frame(3200)
        assertEquals(280000L, ui.preview)
        frame(5200)
        assertEquals(700000L, ui.preview)
        assertEquals(1, seeks.size)
        right.horizontal = 0f
        frame(5201)
        frame(5300)
        assertEquals(listOf(85000L, 700300L), seeks)
    }

    @Test fun shortClickTogglesAndLongRightClickOnlyRecenters() {
        frame(0)
        right.click = true
        frame(20)
        frame(700)
        assertTrue(ui.recenter)
        right.click = false
        frame(800)
        assertEquals(0, toggles)
        left.click = true
        frame(900)
        left.click = false
        frame(950)
        assertEquals(1, toggles)
    }

    @Test fun volumeIsBoundedAndAxisLocked() {
        right.vertical = -1f
        right.horizontal = .7f
        frame(0)
        frame(200)
        frame(410)
        assertEquals(listOf(95, 90), volumes)
        right.vertical = 0f
        right.horizontal = 0f
        frame(600)
        right.x = PanelLayout.MUTE
        right.y = PanelLayout.TOP
        right.trigger = true
        frame(700)
        right.trigger = false
        frame(710)
        right.trigger = true
        frame(720)
        assertEquals(listOf(95, 90, 0, 90), volumes)
        assertTrue(seeks.isEmpty())
    }

    @Test fun pauseStaysVisibleAndBufferingIsDelayed() {
        frame(0)
        frame(3500, movie.copy(playing = false))
        assertTrue(ui.visible)
        val loading = movie.copy(loading = true)
        frame(3600, loading)
        frame(4099, loading)
        assertEquals(VrControls.Hud.NONE, ui.hud)
        frame(4100, loading)
        assertEquals(VrControls.Hud.LOADING, ui.hud)
        frame(4120)
        assertEquals(VrControls.Hud.NONE, ui.hud)
    }

    @Test fun skipButtonsAllowKeyframeSeek() {
        right.x = PanelLayout.CENTER + PanelLayout.SKIP
        right.y = PanelLayout.TRANSPORT
        frame(0)
        right.trigger = true
        frame(100)
        assertEquals(listOf(115000L), seeks)
        assertEquals(listOf(true), skips)
    }
}
