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
 * Runs a JS snippet in a hidden WebView on chat.z.ai with the account's
 * cookies — the same context AccountRefresher uses. Backs the MCP
 * `pocketglm_eval` tool so refresh hypotheses can be tried without a rebuild.
 *
 * The snippet runs on page load. A non-empty return value is the result;
 * otherwise WebLab polls `window.__pglResult` until it is set or waitMs passes.
 */
object WebLab {
    private val main = Handler(Looper.getMainLooper())

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"

    private const val CLEAR_JS =
        "(function(){try{localStorage.removeItem('token');localStorage.removeItem('web_session_mode');" +
            "localStorage.removeItem('web_session_cookie_login');localStorage.removeItem('web_session_upgrade_declined');" +
            "sessionStorage.removeItem('web_session_pending_mode');return 'cleared'}catch(e){return 'err:'+e}})()"

    fun eval(ctx: Context, js: String, url: String, waitMs: Long, clear: Boolean, onDone: (String) -> Unit) {
        val app = ctx.applicationContext
        val acc = try { AccountStore.list(app).lastOrNull() } catch (e: Exception) { null }
        val web = WebView(app).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = UA
        }
        var finished = false
        var cleared = false
        val startedAt = System.currentTimeMillis()
        fun finish(obj: JSONObject) {
            if (finished) return
            finished = true
            try { web.destroy() } catch (e: Exception) { }
            onDone(obj.toString())
        }
        fun wrap(raw: String): Any {
            val t = raw.trim()
            return try {
                val v = JSONTokener(t).nextValue()
                if (v == null) JSONObject.NULL else v
            } catch (e: Exception) { t }
        }
        fun poll() {
            if (finished) return
            if (System.currentTimeMillis() - startedAt > waitMs) {
                finish(JSONObject().put("ok", false).put("error", "no result in ${waitMs}ms"))
                return
            }
            main.postDelayed({
                if (finished) return@postDelayed
                web.evaluateJavascript("JSON.stringify(window.__pglResult===undefined?null:window.__pglResult)") { raw ->
                    val v = raw?.trim().orEmpty()
                    if (!isNullJson(v)) {
                        finish(JSONObject().put("ok", true).put("result", wrap(v)))
                    } else poll()
                }
            }, 300)
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, u: String?) {
                if (clear && !cleared) {
                    cleared = true
                    web.evaluateJavascript(CLEAR_JS) { web.loadUrl(url) }
                    return
                }
                web.evaluateJavascript(js) { raw ->
                    val v = raw?.trim().orEmpty()
                    if (!isNullJson(v)) {
                        finish(JSONObject().put("ok", true).put("result", wrap(v)))
                    } else {
                        poll()
                    }
                }
            }
        }
        if (acc != null && acc.cookie.isNotEmpty()) seedCookies(acc.cookie)
        main.postDelayed({ finish(JSONObject().put("ok", false).put("error", "page load timeout")) }, waitMs + 10_000)
        web.loadUrl(url)
    }

    // evaluateJavascript JSON-encodes its result, so a missing value arrives
    // as the string "null" (quoted) and a real JSON null as null.
    private fun isNullJson(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty() || t == "null") return true
        return try {
            val v = JSONTokener(t).nextValue()
            v == null || v == JSONObject.NULL
        } catch (e: Exception) { false }
    }

    private fun seedCookies(header: String) {
        val cm = CookieManager.getInstance()
        for (part in header.split(';')) {
            val p = part.trim()
            if (p.isNotEmpty()) cm.setCookie("https://chat.z.ai", p)
        }
        cm.flush()
    }
}
