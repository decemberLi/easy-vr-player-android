package space.vrplayer.cloud115

import android.content.Context
import android.content.SharedPreferences
import android.webkit.CookieManager
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Owns the 115 web login session.
 *
 * 115's web APIs authenticate with the web session cookie rather than the
 * OpenAPI Bearer token.  The value is still treated as a token by the app: it
 * is encrypted at rest and copied into the Cookie header for webapi requests.
 */
object TokenManager115 {
    private const val TAG = "TokenManager115"

    private const val WEB_HOME_URL = "https://115.com/?ct=cloud&ac=home"
    private const val PREFS = "vrp.115.web-session"
    private const val K_COOKIE = "cookie_header"
    private const val K_JS_TOKEN = "js_token"
    private const val K_USER_ID = "user_id"
    private const val K_USER_AGENT = "user_agent"

    private lateinit var prefs: SharedPreferences

    /** Combined 115.com/webapi.115.com cookie header captured after login. */
    @Volatile
    var webCookieHeader: String? = null
        private set

    /** Optional token exposed by the current web page's JS storage. */
    @Volatile
    var webJsToken: String? = null
        private set

    @Volatile
    var userId: String? = null
        private set

    @Volatile
    var userAgent: String? = null
        private set

    fun init(context: Context) {
        prefs = createPrefs(context.applicationContext)
        webCookieHeader = prefs.getString(K_COOKIE, null)
        webJsToken = prefs.getString(K_JS_TOKEN, null)
        userId = prefs.getString(K_USER_ID, null)
        userAgent = prefs.getString(K_USER_AGENT, null)
        Log.i(TAG, "init loaded=${isLoggedIn} userId=${userId ?: "-"}")
    }

    val isLoggedIn: Boolean
        get() = hasAuthCookies(webCookieHeader)

    fun buildWebLoginUrl(): String = WEB_HOME_URL

    /**
     * Persists the web session. [jsCookieHeader] is intentionally accepted in
     * addition to CookieManager cookies because the web page can expose a
     * session cookie before Android's cookie store has flushed it.
     */
    fun persistWebSession(
        jsCookieHeader: String?,
        jsToken: String?,
        userId: String?,
        userAgent: String?,
    ) {
        val normalizedCookies = normalizeCookieHeader(jsCookieHeader)
        require(hasAuthCookies(normalizedCookies)) {
            "115 web login did not produce an authenticated session"
        }

        webCookieHeader = normalizedCookies
        webJsToken = jsToken?.takeIf { it.isNotBlank() }
        this.userId = userId?.takeIf { it.isNotBlank() }
        this.userAgent = userAgent?.takeIf { it.isNotBlank() }
        prefs.edit()
            .putString(K_COOKIE, normalizedCookies)
            .putStringOrRemove(K_JS_TOKEN, webJsToken)
            .putStringOrRemove(K_USER_ID, this.userId)
            .putStringOrRemove(K_USER_AGENT, this.userAgent)
            .apply()
        Log.i(TAG, "persisted web session userId=${this.userId ?: "-"}")
    }

    /** Clears both the encrypted session and the WebView cookie store. */
    fun clear(context: Context? = null) {
        webCookieHeader = null
        webJsToken = null
        userId = null
        userAgent = null
        if (::prefs.isInitialized) prefs.edit().clear().apply()

        context?.let {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        }
    }

    /** Returns a safe copy of all cookie pairs from one or more cookie strings. */
    fun mergeCookieHeaders(vararg headers: String?): String? {
        val byName = LinkedHashMap<String, String>()
        headers.asSequence()
            .filterNotNull()
            .flatMap { it.split(';').asSequence() }
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.contains('=') }
            .forEach { pair ->
                val name = pair.substringBefore('=').trim()
                if (name.isNotEmpty()) byName[name] = pair
            }
        return byName.values.joinToString("; ").ifEmpty { null }
    }

    fun hasAuthCookies(cookieHeader: String?): Boolean {
        if (cookieHeader.isNullOrBlank()) return false
        val names = cookieHeader.split(';')
            .asSequence()
            .map { it.substringBefore('=').trim().uppercase() }
            .toSet()
        // UID identifies the logged-in account; the other session cookies are
        // used by different 115 web/API hosts and may not all be visible at
        // the same point in WebView navigation.
        return "UID" in names && names.any { it == "SEID" || it == "CID" || it == "KID" }
    }

    fun is115Host(host: String?): Boolean {
        val normalized = host?.lowercase() ?: return false
        return normalized == "115.com" || normalized.endsWith(".115.com")
    }

    private fun normalizeCookieHeader(vararg headers: String?): String =
        mergeCookieHeaders(*headers).orEmpty()

    private fun SharedPreferences.Editor.putStringOrRemove(key: String, value: String?): SharedPreferences.Editor =
        if (value.isNullOrBlank()) remove(key) else putString(key, value)

    private fun createPrefs(ctx: Context): SharedPreferences {
        return try {
            val key = MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                ctx,
                PREFS,
                key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "EncryptedSharedPreferences unavailable, falling back to plain prefs", t)
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        }
    }
}
