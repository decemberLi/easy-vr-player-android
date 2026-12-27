package space.vrplayer.emby

import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import space.vrplayer.VrPlayerApp
import java.util.UUID

sealed interface ServerPlayback {
    val url: okhttp3.HttpUrl
}

class EmbyPlayback(val stream: EmbyStream, val startMs: Long) : ServerPlayback {
    override val url get() = stream.url
}

class DavPlayback(val dav: DrivembyDav, override val url: okhttp3.HttpUrl) : ServerPlayback

/** One active server. If the keystore is unavailable the session stays in memory. */
object EmbyStore {
    private val prefs = runCatching {
        val context = VrPlayerApp.instance
        EncryptedSharedPreferences.create(
            context,
            "vrp.emby",
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }.getOrNull()

    val deviceId = prefs?.getString("device", null) ?: UUID.randomUUID().toString().also {
        prefs?.edit()?.putString("device", it)?.apply()
    }

    var session: EmbySession? = runCatching {
        prefs?.getString("session", null)?.let { Json.decodeFromString<EmbySession>(it) }
    }.getOrNull()
        private set

    // The exported VR Activity must only report playback initiated by our own media browser.
    var playback: ServerPlayback? = null

    var davPassword: String? = runCatching { prefs?.getString("dav_password", null) }.getOrNull()
        private set

    fun setDavPassword(account: EmbySession, password: String?, persist: Boolean) {
        if (session !== account || account.davRoot() == null) return
        if (password == null && playback is DavPlayback) playback = null
        davPassword = password
        prefs?.edit()?.putString("dav_password", password?.takeIf { persist })?.apply()
    }

    fun save(value: EmbySession?) {
        playback = null
        davPassword = null
        prefs?.edit()?.remove("dav_password")?.putString("session", value?.let { Json.encodeToString(it) })?.apply()
        session = value
    }
}
