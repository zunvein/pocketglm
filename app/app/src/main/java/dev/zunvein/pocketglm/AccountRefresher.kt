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
 * Native HTTP gets 409 LEGACY_TOKEN_INVALID, and so does the in-page fetch
 * when it carries an Authorization header. The one call the server accepts is
 * the one the site itself makes on a fresh browser: with no token in
 * localStorage the SPA posts /api/v1/auths/refresh with the cookies alone.
 * With a token there the SPA skips that call, so this clears the page's token,
 * reloads once, and takes the account token the page writes back. Runs from
 * the foreground service so it works while the app UI is closed.
 */
object AccountRefresher {
    private val main = Handler(Looper.getMainLooper())
    private var busy = false

    /** Last refresh outcome as JSON, without the token. Read by DebugHttp. */
    @Volatile var lastSummary: String = ""

    fun busy(): Boolean = busy

    /** Must be called on the main thread. [onDone] runs on the main thread. */
    fun refresh(ctx: Context, acc: AccountStore.Account, onDone: (Boolean, String) -> Unit) {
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
        var cleared = false
        var gen = 0
        fun finish(ok: Boolean, why: String) {
            if (finished) return
            finished = true
            busy = false
            when {
                ok -> { }
                why == "unchanged" -> AppLog.log(app, "account", "web refresh unchanged", mapOf("fp" to acc.id))
                else -> AppLog.log(app, "account", "web refresh failed", mapOf("why" to why))
            }
            try { web.destroy() } catch (e: Exception) { }
            onDone(ok, why)
        }
        fun poll(g: Int) {
            if (finished || g != gen) return
            attempts++
            if (attempts > 600) { finish(false, "timeout"); return }
            main.postDelayed({
                if (finished || g != gen) return@postDelayed
                web.evaluateJavascript("JSON.stringify(window.__pglRefresh||{})") { raw ->
                    val obj = try {
                        JSONObject(JSONTokener(raw ?: "").nextValue() as? String ?: "")
                    } catch (e: Exception) { null }
                    val state = obj?.optString("state").orEmpty()
                    if (state == "done" || state == "error") {
                        val code = obj?.optInt("code", 0) ?: 0
                        val hasToken = obj?.optBoolean("hasToken", false) ?: false
                        val expiresIn = obj?.optLong("expiresIn", 0) ?: 0L
                        lastSummary = JSONObject().apply {
                            put("state", state); put("code", code); put("hasToken", hasToken)
                            put("expiresIn", expiresIn)
                            put("how", obj?.optString("how").orEmpty())
                            put("iat", obj?.optLong("iat", 0) ?: 0L)
                            put("oldIat", obj?.optLong("oldIat", 0) ?: 0L)
                            put("exp", obj?.optLong("exp", 0) ?: 0L)
                            put("usedPage", obj?.optBoolean("usedPage", false) ?: false)
                            put("curLen", obj?.optInt("curLen", 0) ?: 0)
                            put("useLen", obj?.optInt("useLen", 0) ?: 0)
                            put("bearerCode", obj?.optInt("bearerCode", 0) ?: 0)
                            put("bearerErr", obj?.optString("bearerErr").orEmpty().take(200))
                            put("cookieCode", obj?.optInt("cookieCode", 0) ?: 0)
                            put("cookieErr", obj?.optString("cookieErr").orEmpty().take(200))
                            put("err", obj?.optString("err").orEmpty().take(200))
                            put("error", obj?.optString("error").orEmpty().take(200))
                        }.toString()
                        AppLog.log(app, "account", "web refresh", mapOf(
                            "fp" to acc.id, "state" to state, "code" to code,
                            "hasToken" to hasToken, "expiresIn" to expiresIn,
                            "how" to obj?.optString("how").orEmpty(),
                            "iat" to (obj?.optLong("iat", 0) ?: 0L),
                            "oldIat" to (obj?.optLong("oldIat", 0) ?: 0L),
                            "exp" to (obj?.optLong("exp", 0) ?: 0L),
                            "usedPage" to (obj?.optBoolean("usedPage", false) ?: false),
                            "curLen" to (obj?.optInt("curLen", 0) ?: 0),
                            "useLen" to (obj?.optInt("useLen", 0) ?: 0),
                            "bearerCode" to (obj?.optInt("bearerCode", 0) ?: 0),
                            "bearerErr" to obj?.optString("bearerErr").orEmpty().take(200),
                            "cookieCode" to (obj?.optInt("cookieCode", 0) ?: 0),
                            "cookieErr" to obj?.optString("cookieErr").orEmpty().take(200),
                            "err" to obj?.optString("err").orEmpty().take(200),
                            "error" to obj?.optString("error").orEmpty().take(200),
                        ))
                        if (code == 200 && hasToken) {
                            val fresh = obj?.optString("token").orEmpty()
                            if (fresh == acc.token) {
                                // The server hands back the same token while it is
                                // still valid; the tick will try again closer to exp.
                                finish(false, "unchanged")
                            } else {
                                val cookieHeader = (CookieManager.getInstance().getCookie("https://chat.z.ai") ?: "").ifEmpty { null }
                                val updated = AccountStore.replace(
                                    app, acc.id, fresh, acc.mode,
                                    if (expiresIn > 0) expiresIn else null, cookieHeader,
                                )
                                finish(updated != null, if (updated != null) "refreshed" else "save failed")
                            }
                        } else {
                            finish(false, "code $code")
                        }
                    } else {
                        poll(g)
                    }
                }
            }, 400)
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                if (!cleared) {
                    cleared = true
                    // Boot the page like a fresh browser: no token in localStorage
                    // makes the SPA run its own cookie-only /auths/refresh.
                    web.evaluateJavascript(CLEAR_JS) { web.loadUrl("https://chat.z.ai/") }
                    return
                }
                // A redirect (login page after expiry) fires onPageFinished again:
                // bump the generation so only the newest page's poll loop runs.
                gen++
                web.evaluateJavascript(JS_REFRESH.replace("__SAVED__", JSONObject.quote(acc.token))) { }
                poll(gen)
            }
        }
        main.postDelayed({ finish(false, "timeout") }, 260_000)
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

    private const val CLEAR_JS =
        "(function(){try{localStorage.removeItem('token');localStorage.removeItem('web_session_mode');" +
            "localStorage.removeItem('web_session_cookie_login');localStorage.removeItem('web_session_upgrade_declined');" +
            "sessionStorage.removeItem('web_session_pending_mode');return 'cleared'}catch(e){return 'err:'+e}})()"

    // Polls localStorage for the account token the SPA writes after its own
    // cookie-only refresh; if the page stays empty, falls back to the same call
    // without the bearer, then to the old bearer call for comparison.
    private const val JS_REFRESH = """(function(){try{var saved=__SAVED__;var w=window.__pglRefresh={state:'pending',tries:0};function claims(t){try{var p=(t||'').split('.')[1];if(!p)return null;p=p.replace(/-/g,'+').replace(/_/g,'/');while(p.length%4)p+='=';return JSON.parse(atob(p))}catch(e){return null}}var oldIat=((claims(saved)||{}).iat)||0;w.oldIat=oldIat;function acct(c){return !!(c&&c.exp&&c.exp>Math.floor(Date.now()/1000)+60&&(c.email||'').indexOf('@guest.com')<0)}function got(t,how){var c=claims(t)||{};var cur=localStorage.getItem('token')||'';w.state='done';w.code=200;w.hasToken=true;w.token=t;w.how=how;w.usedPage=(how==='boot');w.curLen=cur.length;w.useLen=t.length;w.iat=(c.iat||0);w.exp=(c.exp||0);w.expiresIn=Math.max(0,(c.exp||0)-Math.floor(Date.now()/1000));w.err='';w.error=''}function fail(code,err){w.state='done';w.code=code;w.hasToken=false;w.err=err||'';w.error=''}function parse(r,b){var o=null;try{o=JSON.parse(b)}catch(e){}return {status:r.status,tok:(o&&o.data&&typeof o.data.token==='string'&&o.data.token)||'',err:(o&&o.detail&&(o.detail.code||o.detail))||''}}function bearer(){fetch('/api/v1/auths/refresh',{method:'POST',credentials:'include',headers:{'Content-Type':'application/json','X-WebUI-CSRF':'1',Authorization:'Bearer '+saved},body:'{}'}).then(function(r){return r.text().then(function(b){var p=parse(r,b);if(p.status===200&&p.tok){if(p.tok!==saved){got(p.tok,'bearer');return}w.bearerCode=200;w.bearerSame=true}else{w.bearerCode=p.status;w.bearerErr=p.err}if(leftSec()>-60&&(w.retries||0)<60){w.retries=(w.retries||0)+1;setTimeout(bearer,5000);return}cookie()})}).catch(function(e){w.state='error';w.error=String(e)})}function cookie(){fetch('/api/v1/auths/refresh',{method:'POST',credentials:'include',headers:{'Content-Type':'application/json','X-WebUI-CSRF':'1'},body:'{}'}).then(function(r){return r.text().then(function(b){var p=parse(r,b);if(p.status===200&&p.tok){got(p.tok,'cookie')}else{w.cookieCode=p.status;w.cookieErr=p.err;fail(p.status,p.err)}})}).catch(function(e){w.state='error';w.error=String(e)})}function leftSec(){var c=claims(saved)||{};return (c.exp||0)-Math.floor(Date.now()/1000)}function step(){if(!w.triedBearer&&leftSec()<=180){w.triedBearer=true;bearer();return}var cur=localStorage.getItem('token')||'';var c=claims(cur);if(acct(c)){got(cur,'boot');return}if(w.tries<10){w.tries++;setTimeout(step,400);return}cookie()}step();return 'started'}catch(e){return 'err:'+e}})()"""

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"
}
