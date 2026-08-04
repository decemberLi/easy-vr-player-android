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
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContract
import org.json.JSONObject
import org.json.JSONTokener
import space.vrplayer.cloud115.TokenManager115

/**
 * Hosts the real 115 web login page.  Once the page reports a logged-in user,
 * the activity captures the web session through JS and Android's CookieManager
 * and stores it without passing the credential through an Activity Intent.
 */
class AuthWebViewActivity : ComponentActivity() {
    private lateinit var webView: WebView
    private var sessionCaptured = false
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
                userAgentString = WebSettings.getDefaultUserAgent(this@AuthWebViewActivity)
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

            runCatching {
                TokenManager115.persistWebSession(
                    jsCookieHeader = cookieHeader,
                    jsToken = snapshot.token,
                    userId = snapshot.userId,
                    userAgent = view.settings.userAgentString,
                )
            }.onSuccess {
                sessionCaptured = true
                Log.i(TAG, "captured 115 web session")
                setResult(RESULT_OK)
                finish()
            }.onFailure {
                Log.w(TAG, "failed to persist 115 web session", it)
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
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            // Keep all 115 redirects inside the same WebView.  Returning false
            // is important for the QR/SMS/login flows which cross 115 hosts.
            return false
        }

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
