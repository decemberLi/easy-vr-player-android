package space.vrplayer.player

import android.content.Context

internal enum class RenderPreset(val label: String, val scale: Float, val samples: Int) {
    Economy("省电", 1f, 1),
    Balanced("均衡", 1.1f, 2),
    High("高清", 1.25f, 4),
}

internal class PlaybackSettings(context: Context) {
    private val prefs = context.getSharedPreferences("playback", Context.MODE_PRIVATE)
    var preset: RenderPreset
        get() = RenderPreset.entries.find { it.name == prefs.getString("preset", null) } ?: RenderPreset.Balanced
        set(value) = prefs.edit().putString("preset", value.name).apply()
    var matchRate: Boolean
        get() = prefs.getBoolean("matchRate", true)
        set(value) = prefs.edit().putBoolean("matchRate", value).apply()
    var stats: Boolean
        get() = prefs.getBoolean("stats", false)
        set(value) = prefs.edit().putBoolean("stats", value).apply()
    var fastSeek: Boolean
        get() = prefs.getBoolean("fastSeek", true)
        set(value) = prefs.edit().putBoolean("fastSeek", value).apply()
}
