package dev.zunvein.pocketglm

import android.content.Context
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
 * Native HTTP gets 409 LEGACY_TOKEN_INVALID; the fetch inside the real page
 * gets 200. This runs that fetch in a hidden WebView, seeded with the saved
 * token and the captured cookies, and saves the new token. Runs from the
 * foreground service so it works while the app UI is closed.
 */
object AccountRefresher {
    private val main = Handler(Looper.getMainLooper())
    private var busy = false

    fun busy(): Boolean = busy

    /** Must be called on the main thread. [onDone] runs on the main thread. */
    fun refresh(ctx: Context, acc: AccountStore.Account, onDone: (Boolean) -> Unit) {
        if (busy) return
        busy = true
        val app = ctx.applicationContext
        seedCookies(acc.cookie)
        val web = WebView(app).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = UA
        }
        var attempts = 0
        var finished = false
        fun finish(ok: Boolean, why: String) {
            if (finished) return
            finished = true
            busy = false
            if (!ok) AppLog.log(app, "account", "web refresh failed", mapOf("why" to why))
            try { web.destroy() } catch (e: Exception) { }
            onDone(ok)
        }
        fun poll() {
            if (finished) return
            attempts++
            if (attempts > 40) { finish(false, "timeout"); return }
            main.postDelayed({
                if (finished) return@postDelayed
                web.evaluateJavascript("JSON.stringify(window.__pglRefresh||{})") { raw ->
                    val obj = try {
                        JSONObject(JSONTokener(raw ?: "").nextValue() as? String ?: "")
                    } catch (e: Exception) { null }
                    val state = obj?.optString("state").orEmpty()
                    if (state == "done" || state == "error") {
                        val code = obj?.optInt("code", 0) ?: 0
                        val hasToken = obj?.optBoolean("hasToken", false) ?: false
                        val expiresIn = obj?.optLong("expiresIn", 0) ?: 0L
                        AppLog.log(app, "account", "web refresh", mapOf(
                            "fp" to acc.id, "state" to state, "code" to code,
                            "hasToken" to hasToken, "expiresIn" to expiresIn,
                            "beforeHead" to obj?.optString("beforeHead").orEmpty(),
                            "beforeLen" to (obj?.optInt("beforeLen", 0) ?: 0),
                            "usedPage" to (obj?.optBoolean("usedPage", false) ?: false),
                            "curLen" to (obj?.optInt("curLen", 0) ?: 0),
                            "useLen" to (obj?.optInt("useLen", 0) ?: 0),
                            "err" to obj?.optString("err").orEmpty().take(200),
                            "error" to obj?.optString("error").orEmpty().take(200),
                        ))
                        if (code == 200 && hasToken) {
                            val fresh = obj?.optString("token").orEmpty()
                            val cookieHeader = CookieManager.getInstance().getCookie("https://chat.z.ai") ?: ""
                            val updated = AccountStore.replace(
                                app, acc.id, fresh, acc.mode,
                                if (expiresIn > 0) expiresIn else null, cookieHeader,
                            )
                            finish(updated != null, if (updated != null) "refreshed" else "save failed")
                        } else {
                            finish(false, "code $code")
                        }
                    } else {
                        poll()
                    }
                }
            }, 400)
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                val js = "(function(){try{" +
                    "var saved=" + JSONObject.quote(acc.token) + ";" +
                    "function isAcct(t){try{var p=(t||'').split('.')[1];if(!p)return false;p=p.replace(/-/g,'+').replace(/_/g,'/');while(p.length%4)p+='=';var j=JSON.parse(atob(p));return !!j.exp&&(j.email||'').indexOf('@guest.com')<0}catch(e){return false}}" +
                    "window.__pglRefresh={state:'pending',tries:0};" +
                    "function step(){var w=window.__pglRefresh;var cur=localStorage.getItem('token')||'';" +
                    "if(!isAcct(cur)&&w.tries<20){w.tries++;setTimeout(step,250);return}" +
                    "var use=isAcct(cur)?cur:saved;if(use!==cur)localStorage.setItem('token',use);" +
                    "w.usedPage=isAcct(cur);w.curLen=cur.length;w.useLen=use.length;" +
                    "fetch('/api/v1/auths/refresh',{method:'POST',credentials:'include',headers:{'Content-Type':'application/json','X-WebUI-CSRF':'1',Authorization:'Bearer '+use},body:'{}'})" +
                    ".then(function(r){return r.text().then(function(b){var o=null;try{o=JSON.parse(b)}catch(e){}var d=o&&o.data;var ok=d&&typeof d.token==='string'&&d.token;w.state='done';w.code=r.status;w.hasToken=!!ok;w.expiresIn=(d&&d.expires_in)||0;w.token=ok?d.token:'';w.err=(o&&o.detail&&(o.detail.code||o.detail))||''})})" +
                    ".catch(function(e){w.state='error';w.error=String(e)})}" +
                    "step();return 'started'}catch(e){return 'err:'+e}})()"
                web.evaluateJavascript(js) { }
                poll()
            }
        }
        main.postDelayed({ finish(false, "timeout") }, 30_000)
        AppLog.log(app, "account", "web refresh started", mapOf(
            "fp" to acc.id, "exp" to acc.expiresAtSec, "hasCookie" to acc.cookie.isNotEmpty(), "src" to "service",
        ))
        web.loadUrl("https://chat.z.ai/")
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

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"
}
