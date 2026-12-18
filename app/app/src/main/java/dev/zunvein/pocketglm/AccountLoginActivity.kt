package dev.zunvein.pocketglm

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Sign in to chat.z.ai inside the app.
 *
 * Two things matter here:
 *  - A WebView with NO WebViewClient hands every navigation to the system,
 *    which is why the Google / GitHub buttons used to jump out to the default
 *    browser. The client below keeps http(s) pages inside this WebView.
 *  - chat.z.ai gives every visitor an anonymous guest token on arrival, so the
 *    token is only read after the user taps "I am signed in", and a guest
 *    token is refused.
 *
 * Google often refuses sign-in from embedded browsers; email and GitHub
 * work. The WebView is wiped before and after, so the farm stays anonymous.
 */
class AccountLoginActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var confirm: android.widget.Button
    private lateinit var status: android.widget.TextView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        wipe()

        status = Ui.text(this, "Sign in below. When the chat page shows your account, tap the button.", 13f, R.color.textDim).apply {
            setPadding(Ui.dp(this@AccountLoginActivity, 16), Ui.dp(this@AccountLoginActivity, 12), Ui.dp(this@AccountLoginActivity, 16), Ui.dp(this@AccountLoginActivity, 8))
        }
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = MOBILE_UA
            // window.open() from the provider buttons loads in this same view.
            settings.javaScriptCanOpenWindowsAutomatically = true
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val scheme = request.url.scheme
                    // Pages stay here; app links (intent:, market:, ...) are ignored.
                    return scheme != "http" && scheme != "https"
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    status.text = url?.substringAfter("://")?.substringBefore('/') ?: ""
                }
            }
        }
        confirm = Ui.button(this, "I am signed in", Ui.Kind.PRIMARY).apply {
            setOnClickListener { readToken() }
        }
        val reloadBtn = Ui.compact(this, "Reload").apply {
            setOnClickListener { webView.loadUrl("https://chat.z.ai/auth") }
        }
        val pad = Ui.dp(this, 12)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(this@AccountLoginActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(status, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
                addView(reloadBtn, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { marginEnd = Ui.dp(this@AccountLoginActivity, 12) })
            })
            addView(webView, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
            addView(confirm, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { setMargins(pad, pad, pad, pad) })
        })
        Bypass.prepare(this) { if (!isDestroyed) webView.loadUrl("https://chat.z.ai/auth") }
    }

    private fun readToken() {
        confirm.isEnabled = false
        webView.evaluateJavascript(READ_SESSION_JS) { raw ->
            val session = try {
                val inner = JSONTokener(raw ?: "").nextValue() as? String ?: ""
                JSONObject(inner)
            } catch (e: Exception) {
                null
            }
            val token = session?.optString("token").orEmpty()
            if (!token.startsWith("eyJ")) {
                confirm.isEnabled = true
                toast("No login found yet. Finish signing in first.")
                return@evaluateJavascript
            }
            val mode = session?.optString("mode").orEmpty()
            val pending = session?.optString("pending").orEmpty()
            val cookieHeader = CookieManager.getInstance().getCookie("https://chat.z.ai") ?: ""
            AppLog.log(applicationContext, "account", "login observed", mapOf(
                "mode" to mode,
                "pending" to pending,
                "cookieNames" to cookieNames(cookieHeader),
                "cookieLen" to cookieHeader.length,
                "hasRefreshCookie" to refreshCookie().isNotEmpty(),
            ))
            // No refresh call here: the refresh grant is single-use, and the
            // login probe used to burn it seconds after signin.
            finishLogin(token, mode, pending)
        }
    }

    /**
     * Runs the web client's own refresh call inside the signed-in WebView, with
     * its cookies and origin. Native calls got 409 LEGACY_TOKEN_INVALID; this
     * says whether the browser context gets a different answer.
     */
    private fun webRefreshProbe(token: String, mode: String, pending: String, attempt: Int) {
        if (attempt == 0) {
            webView.evaluateJavascript(REFRESH_JS) { }
        }
        if (attempt > 20) {
            AppLog.log(applicationContext, "account", "web refresh probe", mapOf("state" to "timeout"))
            finishLogin(token, mode, pending)
            return
        }
        webView.postDelayed({
            webView.evaluateJavascript("JSON.stringify(window.__pglRefresh||{})") { raw ->
                val obj = try {
                    JSONObject(JSONTokener(raw ?: "").nextValue() as? String ?: "")
                } catch (e: Exception) {
                    null
                }
                val state = obj?.optString("state").orEmpty()
                if (state == "done" || state == "error") {
                    val hasToken = obj?.optBoolean("hasToken", false) ?: false
                    AppLog.log(applicationContext, "account", "web refresh probe", mapOf(
                        "state" to state,
                        "code" to (obj?.optInt("code", 0) ?: 0),
                        "hasToken" to hasToken,
                        "expiresIn" to (obj?.optLong("expiresIn", 0) ?: 0L),
                        "err" to obj?.optString("err").orEmpty().take(200),
                        "error" to obj?.optString("error").orEmpty().take(200),
                    ))
                    val fresh = if (hasToken) obj?.optString("token").orEmpty() else ""
                    finishLogin(fresh.ifEmpty { token }, mode, pending)
                } else {
                    webRefreshProbe(token, mode, pending, attempt + 1)
                }
            }
        }, 400)
    }

    private fun finishLogin(token: String, mode: String, pending: String) {
        confirm.isEnabled = true
        val cookieHeader = CookieManager.getInstance().getCookie("https://chat.z.ai") ?: ""
        val refreshCookie = refreshCookie()
        when (val r = AccountStore.add(applicationContext, token, mode, pending, cookieHeader, refreshCookie)) {
            is AccountStore.AddResult.Added -> { toast("Account saved (${r.account.hint})"); wipeAndClose() }
            AccountStore.AddResult.Duplicate -> { toast("That account is already saved"); wipeAndClose() }
            AccountStore.AddResult.Guest ->
                toast("This is still a guest session. Sign in first, then tap again.")
            is AccountStore.AddResult.Invalid -> toast(r.reason)
            is AccountStore.AddResult.StorageError ->
                toast("Could not store the token securely: ${r.reason}")
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    /**
     * The session refresh cookie sits on path /api/v1/auths, so a read of the
     * root URL never lists it. Ask for a URL inside that path instead.
     */
    private fun refreshCookie(): String {
        val header = CookieManager.getInstance().getCookie("https://chat.z.ai/api/v1/auths/refresh") ?: ""
        for (part in header.split(';')) {
            val p = part.trim()
            if (p.startsWith("__Secure-owui_refresh=")) return p.substringAfter('=').trim()
        }
        return ""
    }

    private fun cookieNames(header: String): String =
        header.split(';').map { it.trim().substringBefore('=') }.filter { it.isNotEmpty() }.joinToString(",")

    private fun wipe() {
        CookieManager.getInstance().removeAllCookies(null)
        WebStorage.getInstance().deleteAllData()
    }

    private fun wipeAndClose() {
        wipe()
        setResult(RESULT_OK)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        // The session mode decides whether the token can be renewed: token_v2
        // keeps it in localStorage and refreshes via /auths/refresh; cookie_v2
        // keeps the session in cookies, which this screen wipes on close.
        private const val READ_SESSION_JS =
            "(function(){try{return JSON.stringify({token:localStorage.getItem('token')||''," +
                "mode:localStorage.getItem('web_session_mode')||''," +
                "pending:localStorage.getItem('web_session_pending_mode')||''})}catch(e){return ''}})()"

        // The web client's refresh call, run from the page itself so it carries
        // the real origin and cookies. Result lands in window.__pglRefresh.
        private const val REFRESH_JS = """(function(){try{var t=localStorage.getItem('token')||'';window.__pglRefresh={state:'pending'};fetch('/api/v1/auths/refresh',{method:'POST',credentials:'include',headers:{'Content-Type':'application/json','X-WebUI-CSRF':'1',Authorization:'Bearer '+t},body:'{}'}).then(function(r){return r.text().then(function(b){var o=null;try{o=JSON.parse(b)}catch(e){}var d=o&&o.data;var ok=d&&typeof d.token==='string'&&d.token;window.__pglRefresh={state:'done',code:r.status,hasToken:!!ok,expiresIn:(d&&d.expires_in)||0,token:ok?d.token:'',err:(o&&o.detail&&(o.detail.code||o.detail))||''}})}).catch(function(e){window.__pglRefresh={state:'error',error:String(e)}});return 'started'}catch(e){return 'err:'+e}})()"""

        // Chrome on Android, without the "wv" marker that embedded WebViews carry.
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"
    }
}
