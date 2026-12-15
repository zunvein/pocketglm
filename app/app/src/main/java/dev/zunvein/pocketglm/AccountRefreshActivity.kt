package dev.zunvein.pocketglm

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Refreshes the saved account token from inside a chat.z.ai page.
 *
 * Native HTTP calls to /auths/refresh always get 409 LEGACY_TOKEN_INVALID;
 * the same fetch inside the signed-in page returns 200 with a new token.
 * So this invisible activity loads chat.z.ai with the captured cookies and
 * the saved token in localStorage, runs that exact fetch, saves the new
 * token, and finishes. No UI, no input.
 */
class AccountRefreshActivity : Activity() {

    private lateinit var webView: WebView
    private var account: AccountStore.Account? = null
    private var finished = false
    private val main = Handler(Looper.getMainLooper())
    private var attempts = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val acc = try { AccountStore.list(applicationContext).lastOrNull() } catch (e: Exception) { null }
        if (acc == null) {
            finish()
            return
        }
        account = acc
        seedCookies(acc.cookie)
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = MOBILE_UA
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    seedStorage(acc)
                    runRefreshFetch(acc)
                }
            }
        }
        setContentView(webView)
        AppLog.log(applicationContext, "account", "web refresh started", mapOf(
            "fp" to acc.id,
            "exp" to acc.expiresAtSec,
        ))
        Bypass.prepare(this) {
            if (!isDestroyed) webView.loadUrl("https://chat.z.ai/auth")
        }
        // Hard deadline: never leave a headless WebView spinning.
        main.postDelayed({ finishOnce(RESULT_CANCELED, "timeout") }, 30_000)
    }

    private fun seedCookies(header: String) {
        if (header.isEmpty()) return
        val cm = CookieManager.getInstance()
        for (part in header.split(';')) {
            val p = part.trim()
            if (p.isNotEmpty()) cm.setCookie("https://chat.z.ai", p)
        }
        cm.flush()
    }

    private fun seedStorage(acc: AccountStore.Account) {
        val js = "localStorage.setItem('token', " + JSONObject.quote(acc.token) + ");" +
            "localStorage.setItem('web_session_mode','token_v2');'seeded'"
        webView.evaluateJavascript(js) { }
    }

    private fun runRefreshFetch(acc: AccountStore.Account) {
        webView.evaluateJavascript(REFRESH_JS) { }
        poll(acc)
    }

    private fun poll(acc: AccountStore.Account) {
        if (finished) return
        attempts++
        if (attempts > 40) {
            finishOnce(RESULT_CANCELED, "timeout")
            return
        }
        main.postDelayed({
            if (finished || isDestroyed) return@postDelayed
            webView.evaluateJavascript("JSON.stringify(window.__pglRefresh||{})") { raw ->
                val obj = try {
                    JSONObject(JSONTokener(raw ?: "").nextValue() as? String ?: "")
                } catch (e: Exception) {
                    null
                }
                val state = obj?.optString("state").orEmpty()
                if (state == "done" || state == "error") {
                    val code = obj?.optInt("code", 0) ?: 0
                    val hasToken = obj?.optBoolean("hasToken", false) ?: false
                    val expiresIn = obj?.optLong("expiresIn", 0) ?: 0L
                    AppLog.log(applicationContext, "account", "web refresh", mapOf(
                        "fp" to acc.id,
                        "state" to state,
                        "code" to code,
                        "hasToken" to hasToken,
                        "expiresIn" to expiresIn,
                        "err" to obj?.optString("err").orEmpty().take(200),
                        "error" to obj?.optString("error").orEmpty().take(200),
                    ))
                    if (code == 200 && hasToken) {
                        val fresh = obj?.optString("token").orEmpty()
                        val cookieHeader = CookieManager.getInstance().getCookie("https://chat.z.ai") ?: ""
                        val updated = AccountStore.replace(
                            applicationContext, acc.id, fresh, acc.mode,
                            if (expiresIn > 0) expiresIn else null,
                            cookieHeader,
                        )
                        if (updated != null) {
                            finishOnce(RESULT_OK, "refreshed")
                        } else {
                            finishOnce(RESULT_CANCELED, "save failed")
                        }
                    } else {
                        finishOnce(RESULT_CANCELED, "code $code")
                    }
                } else {
                    poll(acc)
                }
            }
        }, 400)
    }

    private fun finishOnce(code: Int, why: String) {
        if (finished) return
        finished = true
        if (code != RESULT_OK) {
            AppLog.log(applicationContext, "account", "web refresh failed", mapOf("why" to why))
        }
        setResult(code)
        finish()
    }

    override fun onDestroy() {
        try {
            (webView.parent as? android.view.ViewGroup)?.removeView(webView)
            webView.destroy()
        } catch (e: Exception) {
            // nothing sensitive to leak
        }
        super.onDestroy()
    }

    companion object {
        // The web client's refresh call; result lands in window.__pglRefresh.
        private const val REFRESH_JS = """(function(){try{var t=localStorage.getItem('token')||'';window.__pglRefresh={state:'pending'};fetch('/api/v1/auths/refresh',{method:'POST',credentials:'include',headers:{'Content-Type':'application/json','X-WebUI-CSRF':'1',Authorization:'Bearer '+t},body:'{}'}).then(function(r){return r.text().then(function(b){var o=null;try{o=JSON.parse(b)}catch(e){}var d=o&&o.data;var ok=d&&typeof d.token==='string'&&d.token;window.__pglRefresh={state:'done',code:r.status,hasToken:!!ok,expiresIn:(d&&d.expires_in)||0,token:ok?d.token:'',err:(o&&o.detail&&(o.detail.code||o.detail))||''}})}).catch(function(e){window.__pglRefresh={state:'error',error:String(e)}});return 'started'}catch(e){return 'err:'+e}})()"""

        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"
    }
}
