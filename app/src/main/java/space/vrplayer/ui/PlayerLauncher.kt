package space.vrplayer.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import space.vrplayer.emby.ServerPlayback
import space.vrplayer.emby.EmbyStore
import space.vrplayer.immersive.ImmersiveActivity
import space.vrplayer.player.EXTRA_EMBY
import space.vrplayer.player.EXTRA_ORIGINAL_115
import space.vrplayer.player.PlayerActivity

object PlayerLauncher {
    enum class PlaybackMode {
        Normal,
        Vr,
    }

    /** Start the selected playback surface with a video URI. */
    fun launch(
        context: Context,
        uri: Uri,
        title: String? = null,
        mode: PlaybackMode = PlaybackMode.Vr,
        emby: ServerPlayback? = null,
        original115: Boolean = false,
    ) {
        Log.i(TAG, "launch mode=$mode")
        val target = if (mode == PlaybackMode.Normal) PlayerActivity::class.java else ImmersiveActivity::class.java
        val intent = Intent(context, target).apply {
            if (mode == PlaybackMode.Vr) {
                action = Intent.ACTION_MAIN
                addCategory("com.oculus.intent.category.VR")
            }
            putExtra(EXTRA_EMBY, emby != null)
            putExtra(EXTRA_ORIGINAL_115, original115)
            putExtra(
                if (mode == PlaybackMode.Normal) PlayerActivity.EXTRA_VIDEO_URI else ImmersiveActivity.EXTRA_VIDEO_URI,
                uri.toString(),
            )
            val titleKey = if (mode == PlaybackMode.Normal) PlayerActivity.EXTRA_TITLE else ImmersiveActivity.EXTRA_TITLE
            if (!title.isNullOrEmpty()) putExtra(titleKey, title)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        EmbyStore.playback = emby
        context.startActivity(intent)
    }

    private const val TAG = "PlayerLauncher"
}
