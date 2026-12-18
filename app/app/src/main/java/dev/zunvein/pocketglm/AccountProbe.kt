package dev.zunvein.pocketglm

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

/**
 * Asks chat.z.ai about the saved account itself, not about the guest identity.
 *
 *  - check:          GET  /api/v1/auths/        -> 200 accepted, 401 rejected
 *  - refresh-cookie: POST /api/v1/auths/refresh with the captured
 *                    `__Secure-owui_refresh` session cookie (+ bearer).
 *                    Without that cookie the server answers 409
 *                    LEGACY_TOKEN_INVALID.
 *  - refresh-mode:   same plus ?session_mode=token_v2 (the web client appends
 *                    it for non-legacy modes).
 *
 * A 200 can rotate the JWT and/or the `token` cookie. Rotated values are
 * saved before this returns; a guest identity is never saved.
 */
object AccountProbe {
    private const val BASE = "https://chat.z.ai"
    private const val UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"

    data class Result(
        val kind: String,
        val code: Int,
        val ms: Long,
        val detail: String,
        val role: String = "",
        val expiresAt: String = "",
        val expiresInSec: Long = 0,
        val newToken: String = "",
        val guest: Boolean = false,
    ) {
        val ok: Boolean get() = code in 200..299 && !guest
    }

    fun check(ctx: Context, account: AccountStore.Account): Result =
        call(ctx, account, "check", refresh = false, bearer = true, cookie = false, modeQuery = false)

    fun refreshCookie(ctx: Context, account: AccountStore.Account): Result =
        call(ctx, account, "refresh-cookie", refresh = true, bearer = true, cookie = true, modeQuery = false)

    fun refreshMode(ctx: Context, account: AccountStore.Account): Result =
        call(ctx, account, "refresh-mode", refresh = true, bearer = true, cookie = true, modeQuery = true)

    private fun call(
        ctx: Context,
        account: AccountStore.Account,
        kind: String,
        refresh: Boolean,
        bearer: Boolean,
        cookie: Boolean,
        modeQuery: Boolean,
    ): Result {
        val started = System.currentTimeMillis()
        if (cookie && account.refreshCookie.isEmpty()) {
            return logged(ctx, account, Result(
                kind, 0, 0,
                "no refresh cookie captured at login - sign in again",
            ))
        }
        val path = if (refresh) "/api/v1/auths/refresh" else "/api/v1/auths/"
        val query = if (modeQuery) "?session_mode=token_v2" else ""
        val conn = try {
            (URL(BASE + path + query)
                .openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                requestMethod = if (refresh) "POST" else "GET"
                connectTimeout = 5_000
                readTimeout = 15_000
                if (bearer) setRequestProperty("Authorization", "Bearer " + account.token)
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Origin", BASE)
                setRequestProperty("Referer", BASE + "/")
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                setRequestProperty("Sec-Fetch-Site", "same-origin")
                setRequestProperty("Sec-Fetch-Mode", "cors")
                setRequestProperty("Sec-Fetch-Dest", "empty")
                if (cookie) setRequestProperty("Cookie", "__Secure-owui_refresh=" + account.refreshCookie)
                if (refresh) {
                    setRequestProperty("X-WebUI-CSRF", "1")
                    doOutput = true
                    val bytes = "{}".toByteArray(Charsets.UTF_8)
                    setFixedLengthStreamingMode(bytes.size)
                    outputStream.use { it.write(bytes) }
                }
            }
        } catch (e: Exception) {
            return logged(ctx, account, Result(
                kind, 0, System.currentTimeMillis() - started,
                "request failed: ${e.javaClass.simpleName}: ${e.message}",
            ))
        }

        val code: Int
        val body: String
        val setCookie: String
        try {
            code = conn.responseCode
            body = (if (code >= 400) conn.errorStream else conn.inputStream)
                ?.bufferedReader()?.readText().orEmpty().take(4096)
            setCookie = tokenCookie(conn.headerFields)
        } catch (e: Exception) {
            return logged(ctx, account, Result(
                kind, 0, System.currentTimeMillis() - started,
                "read failed: ${e.javaClass.simpleName}: ${e.message}",
            ))
        } finally {
            conn.disconnect()
        }
        val ms = System.currentTimeMillis() - started
        val json = try { JSONObject(body) } catch (e: Exception) { null }
        val holder = json?.optJSONObject("data") ?: json
        val role = str(json, "role")
        val email = str(json, "email")
        val guest = role.equals("guest", true) || email.endsWith("@guest.com", true)
        val expiresAt = str(holder, "expires_at")
        val expiresIn = holder?.optLong("expires_in", 0) ?: 0L
        val fresh = str(holder, "token")
        val err = if (code in 200..299) "" else describe(json, body)

        var detail = buildString {
            if (code in 200..299) {
                append(if (refresh) "refreshed" else "accepted")
                if (guest) append(" AS GUEST (token ignored)")
            } else {
                append("HTTP ").append(code)
            }
            if (role.isNotEmpty()) append(", role=").append(role)
            if (expiresAt.isNotEmpty()) append(", expires_at=").append(expiresAt)
            if (expiresIn > 0) append(", expires_in=").append(expiresIn).append("s")
            if (err.isNotEmpty()) append(": ").append(err)
        }

        var saved = ""
        val tokenRotated = fresh.isNotEmpty() && fresh != account.token
        val cookieRotated = setCookie.isNotEmpty() && setCookie != account.cookie
        if (guest && (tokenRotated || cookieRotated)) {
            detail += " | guest identity ignored, nothing saved"
        } else {
            if (tokenRotated) {
                val updated = AccountStore.replace(
                    ctx, account.id, fresh, account.mode,
                    if (expiresIn > 0) expiresIn else null,
                    if (cookieRotated) setCookie else null,
                )
                if (updated != null) {
                    saved = updated.id
                    detail += " | token rotated, saved fp " + updated.id
                } else {
                    detail += " | TOKEN ROTATED BUT NOT SAVED - sign in again"
                }
            }
            if (cookieRotated && saved.isEmpty()) {
                if (AccountStore.setCookie(ctx, account.id, setCookie)) {
                    detail += " | cookie rotated, saved fp " + AccountStore.fp(setCookie)
                } else {
                    detail += " | COOKIE ROTATED BUT NOT SAVED - sign in again"
                }
            }
        }

        return logged(ctx, account, Result(
            kind = kind,
            code = code,
            ms = ms,
            detail = detail,
            role = role,
            expiresAt = expiresAt,
            expiresInSec = expiresIn,
            newToken = if (saved.isNotEmpty()) fresh else "",
            guest = guest,
        ))
    }

    /** Android's optString turns JSON null into the word "null"; this does not. */
    private fun str(o: JSONObject?, name: String): String {
        val v = o?.opt(name) ?: return ""
        if (v == JSONObject.NULL) return ""
        return v.toString().trim()
    }

    /** The value of the `token` cookie in a Set-Cookie header, or "". */
    private fun tokenCookie(fields: Map<String, List<String>>?): String {
        if (fields == null) return ""
        for ((k, values) in fields) {
            if (!k.equals("Set-Cookie", true)) continue
            for (v in values) {
                val first = v.substringBefore(';').trim()
                if (first.startsWith("token=")) return first.substring(6).trim()
            }
        }
        return ""
    }

    private fun describe(json: JSONObject?, body: String): String {
        val d = json?.opt("detail")
        if (d is JSONObject) {
            val code = d.optString("code")
            if (code.isNotEmpty()) return (code + " | " + body.trim()).take(260)
            val text = d.optString("detail")
            if (text.isNotEmpty()) return text.take(240)
        }
        if (d is String && d.isNotEmpty()) return d.take(240)
        return body.trim().take(240).ifEmpty { "(empty body)" }
    }

    private fun logged(ctx: Context, account: AccountStore.Account, r: Result): Result {
        AppLog.log(ctx, "account", "probe " + r.kind, mapOf(
            "fp" to account.id,
            "mode" to account.mode,
            "exp" to account.expiresAtSec,
            "hasCookie" to account.cookie.isNotEmpty(),
            "hasRefreshCookie" to account.refreshCookie.isNotEmpty(),
            "code" to r.code,
            "ms" to r.ms,
            "guest" to r.guest,
            "expiresIn" to r.expiresInSec,
            "newFp" to if (r.newToken.isEmpty()) "" else AccountStore.fp(r.newToken),
            "detail" to r.detail.take(300),
        ))
        return r
    }
}
