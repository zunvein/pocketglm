package dev.zunvein.pocketglm

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Renews the saved account token with the session's refresh cookie.
 *
 * chat.z.ai keeps the session in `__Secure-owui_refresh` (HttpOnly, path
 * /api/v1/auths, 30 days). POST /api/v1/auths/refresh carrying that cookie
 * and `X-WebUI-CSRF: 1` returns a fresh token (expires_in 3600, same sid, new
 * jti). Without the cookie the server answers 409 LEGACY_TOKEN_INVALID no
 * matter which bearer or headers are sent, which is why the bearer probes and
 * the seeded WebView never got 200. The cookie is captured at login; a read of
 * the root URL never lists it because of its path.
 */
object AccountRefresher {
    private const val BASE = "https://chat.z.ai"
    private const val UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"

    private val main = Handler(Looper.getMainLooper())
    private val busyFlag = AtomicBoolean(false)

    /** Last refresh outcome as JSON, without the token. Read by DebugHttp. */
    @Volatile var lastSummary: String = ""

    fun busy(): Boolean = busyFlag.get()

    /** Safe from any thread; [onDone] runs on the main thread. */
    fun refresh(ctx: Context, acc: AccountStore.Account, onDone: (Boolean, String) -> Unit) {
        if (!busyFlag.compareAndSet(false, true)) return
        val app = ctx.applicationContext
        Thread {
            val outcome = try {
                attempt(app, acc)
            } catch (e: Exception) {
                lastSummary = JSONObject().apply {
                    put("state", "error")
                    put("code", 0)
                    put("error", "${e.javaClass.simpleName}: ${e.message}".take(200))
                }.toString()
                false to "error"
            }
            busyFlag.set(false)
            main.post { onDone(outcome.first, outcome.second) }
        }.start()
    }

    private fun attempt(app: Context, acc: AccountStore.Account): Pair<Boolean, String> {
        if (acc.refreshCookie.isEmpty()) {
            lastSummary = JSONObject().apply {
                put("state", "error")
                put("code", 0)
                put("err", "no refresh cookie")
            }.toString()
            AppLog.log(app, "account", "refresh failed", mapOf("fp" to acc.id, "why" to "no refresh cookie"))
            return false to "no refresh cookie"
        }
        val conn = (URL("$BASE/api/v1/auths/refresh").openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = 20_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("X-WebUI-CSRF", "1")
            setRequestProperty("Origin", BASE)
            setRequestProperty("Referer", "$BASE/")
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "*/*")
            setRequestProperty("Cookie", "__Secure-owui_refresh=" + acc.refreshCookie)
            doOutput = true
            val bytes = "{}".toByteArray(Charsets.UTF_8)
            setFixedLengthStreamingMode(bytes.size)
            outputStream.use { it.write(bytes) }
        }
        val code: Int
        val body: String
        val setCookies: List<String>
        try {
            code = conn.responseCode
            body = (if (code >= 400) conn.errorStream else conn.inputStream)
                ?.bufferedReader()?.readText().orEmpty().take(4096)
            setCookies = conn.headerFields.entries
                .filter { it.key.equals("Set-Cookie", true) }
                .flatMap { it.value }
        } finally {
            conn.disconnect()
        }

        val json = try { JSONObject(body) } catch (e: Exception) { null }
        val data = json?.optJSONObject("data")
        val fresh = data?.optString("token").orEmpty()
        val expiresIn = data?.optLong("expires_in", 0) ?: 0L
        if (code == 200 && fresh.startsWith("eyJ")) {
            val (newIat, newExp) = claims(fresh)
            if (fresh == acc.token) {
                lastSummary = JSONObject().apply {
                    put("state", "done"); put("code", 200); put("hasToken", true)
                    put("expiresIn", expiresIn); put("how", "cookie")
                    put("iat", newIat); put("oldIat", newIat); put("exp", newExp)
                }.toString()
                return false to "unchanged"
            }
            val newTokenCookie = cookieValue(setCookies, "token=")
            val newRefresh = cookieValue(setCookies, "__Secure-owui_refresh=")
            val updated = AccountStore.replace(
                app, acc.id, fresh, acc.mode,
                if (expiresIn > 0) expiresIn else null,
                newTokenCookie.ifEmpty { null },
                newRefresh.ifEmpty { null },
            )
            val ok = updated != null
            lastSummary = JSONObject().apply {
                put("state", if (ok) "done" else "error"); put("code", 200)
                put("hasToken", ok); put("expiresIn", expiresIn); put("how", "cookie")
                put("iat", newIat); put("oldIat", claims(acc.token).first); put("exp", newExp)
                put("err", if (ok) "" else "save failed")
            }.toString()
            AppLog.log(app, "account", "refresh done", mapOf(
                "fp" to acc.id, "code" to 200, "hasToken" to ok,
                "expiresIn" to expiresIn, "how" to "cookie",
                "iat" to newIat, "oldIat" to claims(acc.token).first, "exp" to newExp,
                "why" to if (ok) "refreshed" else "save failed",
            ))
            return ok to if (ok) "refreshed" else "save failed"
        }
        val err = detailCode(json, body)
        lastSummary = JSONObject().apply {
            put("state", "done"); put("code", code); put("hasToken", false)
            put("how", "cookie"); put("err", err.take(200))
        }.toString()
        AppLog.log(app, "account", "refresh failed", mapOf(
            "fp" to acc.id, "code" to code, "err" to err.take(200), "why" to "code $code",
        ))
        return false to "code $code"
    }

    private fun detailCode(json: JSONObject?, body: String): String {
        val d = json?.opt("detail")
        if (d is JSONObject) {
            val c = d.optString("code")
            if (c.isNotEmpty()) return c
            val t = d.optString("detail")
            if (t.isNotEmpty()) return t.take(160)
        }
        if (d is String && d.isNotEmpty()) return d.take(160)
        return body.trim().take(160).ifEmpty { "(empty body)" }
    }

    /** Value of a Set-Cookie entry starting with [name], or "". */
    private fun cookieValue(setCookies: List<String>, name: String): String {
        for (v in setCookies) {
            val first = v.substringBefore(';').trim()
            if (first.startsWith(name)) return first.substring(name.length).trim()
        }
        return ""
    }

    /** (iat, exp) in seconds from a JWT payload; (0, 0) when unreadable. */
    private fun claims(token: String): Pair<Long, Long> {
        val parts = token.split('.')
        if (parts.size != 3) return 0L to 0L
        return try {
            val json = JSONObject(String(
                Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP),
                Charsets.UTF_8,
            ))
            json.optLong("iat", 0) to json.optLong("exp", 0)
        } catch (e: Exception) {
            0L to 0L
        }
    }
}
