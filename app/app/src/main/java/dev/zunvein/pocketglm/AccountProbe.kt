package dev.zunvein.pocketglm

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

/**
 * Asks chat.z.ai about the saved account itself, not about the guest identity.
 *
 *  - check:   GET  /api/v1/auths/        -> 200 accepted, 401 rejected
 *  - refresh: POST /api/v1/auths/refresh -> what the web client calls ~120 s
 *              before expires_in runs out (X-WebUI-CSRF: 1, body {})
 *
 * A 200 can carry a rotated token. It is saved before this returns; when the
 * save fails the detail says so, because the old token is already gone.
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
        call(ctx, account, refresh = false)

    fun refresh(ctx: Context, account: AccountStore.Account): Result =
        call(ctx, account, refresh = true)

    private fun call(ctx: Context, account: AccountStore.Account, refresh: Boolean): Result {
        val kind = if (refresh) "refresh" else "check"
        val started = System.currentTimeMillis()
        val conn = try {
            (URL(BASE + if (refresh) "/api/v1/auths/refresh" else "/api/v1/auths/")
                .openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                requestMethod = if (refresh) "POST" else "GET"
                connectTimeout = 5_000
                readTimeout = 15_000
                setRequestProperty("Authorization", "Bearer " + account.token)
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Origin", BASE)
                setRequestProperty("Referer", BASE + "/")
                setRequestProperty("Content-Type", "application/json")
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
        try {
            code = conn.responseCode
            body = (if (code >= 400) conn.errorStream else conn.inputStream)
                ?.bufferedReader()?.readText().orEmpty().take(4096)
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
        if (guest && fresh.isNotEmpty() && fresh != account.token) {
            detail += " | guest token ignored, nothing saved"
        } else if (fresh.isNotEmpty() && fresh != account.token) {
            val updated = AccountStore.replace(
                ctx, account.id, fresh, account.mode,
                if (expiresIn > 0) expiresIn else null,
            )
            if (updated != null) {
                saved = updated.id
                detail += " | token rotated, saved fp " + updated.id
            } else {
                detail += " | TOKEN ROTATED BUT NOT SAVED - sign in again"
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

    private fun describe(json: JSONObject?, body: String): String {
        val d = json?.opt("detail")
        if (d is JSONObject) {
            val code = d.optString("code")
            if (code.isNotEmpty()) return code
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
