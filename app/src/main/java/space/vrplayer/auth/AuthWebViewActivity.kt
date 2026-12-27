package space.vrplayer.auth

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContract
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener
import space.vrplayer.cloud115.DataManager115
import space.vrplayer.cloud115.TokenManager115
import space.vrplayer.net.HttpClient
import java.security.MessageDigest

/**
 * Hosts the real 115 web login page.  Once the page reports a logged-in user,
 * the activity captures the web session through JS and Android's CookieManager
 * and stores it without passing the credential through an Activity Intent.
 */
class AuthWebViewActivity : ComponentActivity() {
    private lateinit var webView: WebView
    private var sessionCaptured = false
    private var sessionValidationInProgress = false
    private var lastValidationFingerprint: String? = null
    private var lastValidationAtMillis = 0L
    private val sessionPollHandler = Handler(Looper.getMainLooper())
    private val sessionPoll = object : Runnable {
        override fun run() {
            if (sessionCaptured || isFinishing || isDestroyed || !::webView.isInitialized) return
            inspectSession(webView)
            sessionPollHandler.postDelayed(this, 800L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "115 登录"
        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                useWideViewPort = true
                loadWithOverviewMode = true
                // 115 hides the desktop login entry on its mobile layout. Use
                // a desktop Chrome identity so the WebView receives the same
                // page and login controls as a desktop browser.
                userAgentString = DESKTOP_USER_AGENT
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
            }
            webViewClient = AuthClient(
                onPageFinished = { view -> inspectSession(view) },
            )
        }
        setContentView(webView)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.loadUrl(TokenManager115.buildWebLoginUrl())
        sessionPollHandler.post(sessionPoll)
    }

    private fun inspectSession(view: WebView) {
        if (sessionCaptured) return
        view.evaluateJavascript(SESSION_SNAPSHOT_SCRIPT) { raw ->
            if (sessionCaptured || isFinishing || isDestroyed) return@evaluateJavascript
            val snapshot = parseSnapshot(raw) ?: return@evaluateJavascript
            val cookieHeader = TokenManager115.mergeCookieHeaders(
                snapshot.cookie,
                CookieManager.getInstance().getCookie("https://115.com"),
                CookieManager.getInstance().getCookie("https://webapi.115.com"),
            )
            if (!TokenManager115.hasAuthCookies(cookieHeader)) return@evaluateJavascript

            val candidate = cookieHeader ?: return@evaluateJavascript
            val fingerprint = fingerprint(candidate)
            val now = System.currentTimeMillis()
            if (sessionValidationInProgress ||
                (fingerprint == lastValidationFingerprint && now - lastValidationAtMillis < SESSION_RETRY_DELAY_MS)
            ) {
                return@evaluateJavascript
            }

            sessionValidationInProgress = true
            lastValidationFingerprint = fingerprint
            lastValidationAtMillis = now
            val userAgent = view.settings.userAgentString
            lifecycleScope.launch(Dispatchers.IO) {
                val validation = runCatching {
                    // Cookie names alone are not proof of a valid login. Verify
                    // the exact cookie header through the same native endpoint
                    // used by the file list before persisting the session.
                    DataManager115.validateWebSession(candidate, userAgent)
                }
                withContext(Dispatchers.Main) {
                    sessionValidationInProgress = false
                    if (validation.isSuccess) {
                        if (isFinishing || isDestroyed) return@withContext
                        runCatching {
                            TokenManager115.persistWebSession(
                                jsCookieHeader = candidate,
                                jsToken = snapshot.token,
                                userId = snapshot.userId,
                                userAgent = userAgent,
                            )
                        }.onSuccess {
                            sessionCaptured = true
                            Log.i(TAG, "validated and captured 115 web session")
                            setResult(RESULT_OK)
                            finish()
                        }.onFailure {
                            Log.w(TAG, "failed to persist validated 115 web session", it)
                        }
                    } else {
                        Log.w(TAG, "115 web session validation failed", validation.exceptionOrNull())
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        sessionPollHandler.removeCallbacks(sessionPoll)
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }

    private class AuthClient(
        private val onPageFinished: (WebView) -> Unit,
    ) : WebViewClient() {
        private fun blocked(request: WebResourceRequest) =
            request.url.scheme == "http" && !HttpClient.allowsHttp(request.url.host)

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = blocked(request)

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            if (blocked(request)) WebResourceResponse("text/plain", "UTF-8", null) else null

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            super.onPageFinished(view, url)
            onPageFinished(view)
        }
    }

    private data class SessionSnapshot(
        val cookie: String,
        val token: String?,
        val userId: String?,
    )

    private fun parseSnapshot(raw: String): SessionSnapshot? {
        return runCatching {
            // evaluateJavascript returns a JSON-encoded JavaScript string.
            val encoded = JSONTokener(raw).nextValue()
            val text = if (encoded is String) encoded else raw
            val json = JSONObject(text)
            SessionSnapshot(
                cookie = json.optString("cookie", ""),
                token = json.optString("token", "").takeIf { it.isNotBlank() },
                userId = json.optString("userId", "").takeIf { it.isNotBlank() },
            )
        }.getOrNull()
    }

    companion object {
        private const val TAG = "AuthWebViewActivity"
        private const val SESSION_RETRY_DELAY_MS = 5_000L
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/150.0.7871.181 Safari/537.36"

        private fun fingerprint(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            return digest.joinToString("") { byte -> "%02x".format(byte) }
        }

        /**
         * Read only token-like values.  We do not export the whole localStorage
         * object because it may contain unrelated account or UI data.
         */
        private const val SESSION_SNAPSHOT_SCRIPT = """
            (function() {
              var token = '';
              try {
                var stores = [window.localStorage, window.sessionStorage];
                for (var s = 0; s < stores.length && !token; s++) {
                  var store = stores[s];
                  for (var i = 0; i < store.length; i++) {
                    var key = store.key(i) || '';
                    if (!/token|session|auth/i.test(key)) continue;
                    var value = store.getItem(key) || '';
                    if (value && value.length < 4096) { token = value; break; }
                  }
                }
              } catch (ignored) {}
              return JSON.stringify({
                userId: String(window.USER_ID || window.CUR_USER_ID || ''),
                cookie: document.cookie || '',
                token: token
              });
            })();
        """

    }

    /** Launch contract: returns true after a web session was captured. */
    class Contract : ActivityResultContract<Unit, Boolean>() {
        override fun createIntent(context: Context, input: Unit): Intent =
            Intent(context, AuthWebViewActivity::class.java)

        override fun parseResult(resultCode: Int, intent: Intent?): Boolean =
            resultCode == Activity.RESULT_OK
    }
}
