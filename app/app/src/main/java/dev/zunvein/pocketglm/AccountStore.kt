package dev.zunvein.pocketglm

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Z.AI account tokens (JWTs) the bridge may use instead of the guest
 * identity. Signed-in accounts can reach models that guests cannot.
 *
 * Each token is encrypted with an AES-256-GCM key that lives in the Android
 * Keystore (the key material never leaves secure hardware / the system
 * process) and only the ciphertext is written to app-private preferences.
 * If the Keystore is unusable the token is NOT stored: there is no plaintext
 * fallback.
 */
object AccountStore {

    data class Account(
        val id: String,
        val token: String,
        val expiresAtSec: Long?,
        val hint: String,
        private val guest: Boolean = false,
        /** The full address from the token; empty when the token carries none. */
        val email: String = "",
        /** Session protocol the WebView reported at login: token_v2, cookie_v2 or legacy. */
        val mode: String = "",
        /** Login time in seconds, so the UI can show how long a token lived. */
        val savedAtSec: Long = 0,
        /** JWT iat when present; diagnostics only, never persisted. */
        val iatSec: Long? = null,
        /** The `token` cookie captured at login; encrypted, never logged. */
        val cookie: String = "",
        /** The `__Secure-owui_refresh` session cookie (path /api/v1/auths); encrypted, never logged. */
        val refreshCookie: String = "",
    ) {
        val isGuest: Boolean get() = guest

        fun isExpired(nowSec: Long = System.currentTimeMillis() / 1000): Boolean =
            expiresAtSec != null && expiresAtSec <= nowSec

        /** Never the whole token: first 6 and last 4 characters only. */
        fun masked(): String = mask(token)
    }

    sealed class AddResult {
        data class Added(val account: Account) : AddResult()
        object Duplicate : AddResult()
        data class Invalid(val reason: String) : AddResult()
        /** chat.z.ai hands every visitor an anonymous token; it is not an account. */
        object Guest : AddResult()
        data class StorageError(val reason: String) : AddResult()
    }

    private const val PREFS = "pocketglm_accounts"
    private const val LIST = "accounts"
    private const val KEY_ALIAS = "pocketglm_accounts_v1"
    private val JWT_SHAPE = Regex("^eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+$")

    fun mask(token: String): String =
        if (token.length <= 14) "****" else token.take(6) + "..." + token.takeLast(4)

    @Synchronized
    fun list(ctx: Context): List<Account> {
        val raw = prefs(ctx).getString(LIST, null) ?: return emptyList()
        val arr = try { JSONArray(raw) } catch (e: Exception) { return emptyList() }
        val out = ArrayList<Account>()
        for (i in 0 until arr.length()) {
            val el = arr.opt(i)
            val obj = el as? JSONObject
            val blob = obj?.optString("t").orEmpty().ifEmpty { el as? String ?: "" }
            if (blob.isEmpty()) continue
            val token = try { decrypt(blob) } catch (e: Exception) { null } ?: continue
            val acc = parse(token) ?: continue
            val storedCookie = obj?.optString("ck").orEmpty()
            val cookie = if (storedCookie.isEmpty()) "" else try { decrypt(storedCookie) } catch (e: Exception) { null } ?: ""
            val storedRefresh = obj?.optString("rc").orEmpty()
            val refreshCookie = if (storedRefresh.isEmpty()) "" else try { decrypt(storedRefresh) } catch (e: Exception) { null } ?: ""
            out.add(
                if (obj == null) acc
                else acc.copy(
                    mode = obj.optString("mode"),
                    savedAtSec = obj.optLong("savedAt", 0),
                    cookie = cookie,
                    refreshCookie = refreshCookie,
                )
            )
        }
        // Earlier builds could save the anonymous guest token as an account.
        // Guests add nothing the bridge does not already have, so drop them.
        if (out.any { it.isGuest }) {
            val real = out.filter { !it.isGuest }
            try { save(ctx, real) } catch (e: Exception) { /* retried on next list() */ }
            return real
        }
        return out
    }

    @Synchronized
    fun add(
        ctx: Context,
        input: String,
        mode: String = "",
        pendingMode: String = "",
        cookie: String = "",
        refreshCookie: String = "",
    ): AddResult {
        val token = clean(input)
        if (!JWT_SHAPE.matches(token)) {
            AppLog.log(ctx, "account", "add rejected", mapOf("reason" to "not a JWT"))
            return AddResult.Invalid("That does not look like a Z.AI token (it should start with eyJ and have three parts).")
        }
        val account = parse(token)
            ?: return AddResult.Invalid("The token payload could not be read.")
        if (account.isGuest) {
            AppLog.log(ctx, "account", "add rejected", mapOf("reason" to "guest token"))
            return AddResult.Guest
        }
        if (account.isExpired()) {
            AppLog.log(ctx, "account", "add rejected", mapOf("reason" to "expired", "exp" to account.expiresAtSec))
            return AddResult.Invalid("This token has already expired.")
        }
        val current = list(ctx)
        if (current.any { it.id == account.id }) {
            AppLog.log(ctx, "account", "add duplicate", mapOf("hint" to account.hint))
            return AddResult.Duplicate
        }
        val saved = account.copy(
            savedAtSec = System.currentTimeMillis() / 1000,
            mode = mode.trim(),
            cookie = cookie.trim(),
            refreshCookie = refreshCookie.trim(),
        )
        return try {
            save(ctx, current + saved)
            AppLog.log(ctx, "account", "saved", mapOf(
                "hint" to saved.hint,
                "fp" to saved.id,
                "exp" to saved.expiresAtSec,
                "iat" to saved.iatSec,
                "ttlSec" to ttlSec(saved),
                "mode" to saved.mode,
                "pending" to pendingMode.trim(),
                "claims" to claimsOf(token),
                "authVersion" to claimStr(token, "auth_version"),
                "sessionVersion" to claimStr(token, "session_version"),
                "hasCookie" to saved.cookie.isNotEmpty(),
                "cookieFp" to if (saved.cookie.isEmpty()) "" else fp(saved.cookie),
                "hasRefreshCookie" to saved.refreshCookie.isNotEmpty(),
            ))
            AddResult.Added(saved)
        } catch (e: Exception) {
            AppLog.log(ctx, "account", "save failed", mapOf("error" to "${e.javaClass.simpleName}: ${e.message}"))
            AddResult.StorageError("${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * Stores a token the server rotated (check or refresh), keeping the login
     * time and mode. Returns null when the old record is gone or the write
     * fails; the caller must treat that as "sign in again".
     */
    @Synchronized
    fun replace(
        ctx: Context,
        oldId: String,
        newToken: String,
        mode: String = "",
        expiresInSec: Long? = null,
        newCookie: String? = null,
        newRefreshCookie: String? = null,
    ): Account? {
        val current = list(ctx)
        val idx = current.indexOfFirst { it.id == oldId }
        if (idx < 0) return null
        val old = current[idx]
        val fresh = parse(newToken) ?: return null
        val updated = fresh.copy(
            expiresAtSec = fresh.expiresAtSec
                ?: expiresInSec?.let { System.currentTimeMillis() / 1000 + it },
            mode = mode.ifEmpty { old.mode },
            savedAtSec = old.savedAtSec,
            cookie = newCookie ?: old.cookie,
            refreshCookie = newRefreshCookie ?: old.refreshCookie,
        )
        return try {
            save(ctx, current.toMutableList().also { it[idx] = updated })
            AppLog.log(ctx, "account", "token rotated", mapOf(
                "hint" to updated.hint,
                "oldFp" to oldId,
                "fp" to updated.id,
                "exp" to updated.expiresAtSec,
                "mode" to updated.mode,
                "hasCookie" to updated.cookie.isNotEmpty(),
                "hasRefreshCookie" to updated.refreshCookie.isNotEmpty(),
            ))
            updated
        } catch (e: Exception) {
            AppLog.log(ctx, "account", "rotate save failed", mapOf("error" to "${e.javaClass.simpleName}: ${e.message}"))
            null
        }
    }

    /** Updates only the captured `token` cookie (e.g. after a refresh that rotates it). */
    @Synchronized
    fun setCookie(ctx: Context, id: String, newCookie: String): Boolean {
        val current = list(ctx)
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return false
        return try {
            save(ctx, current.toMutableList().also { it[idx] = current[idx].copy(cookie = newCookie) })
            AppLog.log(ctx, "account", "cookie rotated", mapOf(
                "fp" to id,
                "cookieFp" to fp(newCookie),
            ))
            true
        } catch (e: Exception) {
            AppLog.log(ctx, "account", "cookie save failed", mapOf("error" to "${e.javaClass.simpleName}: ${e.message}"))
            false
        }
    }

    @Synchronized
    fun remove(ctx: Context, id: String) {
        val remaining = list(ctx).filter { it.id != id }
        try {
            save(ctx, remaining)
            AppLog.log(ctx, "account", "removed", mapOf("id" to id))
        } catch (e: Exception) { /* nothing sensitive to leak */ }
    }

    /** Comma-joined, unexpired tokens in the form the bridge reads (ZAI_TOKENS). */
    fun tokensForBridge(ctx: Context): String {
        val all = list(ctx)
        val live = all.filter { !it.isExpired() }
        val dropped = all.filter { it.isExpired() }
        if (dropped.isNotEmpty()) {
            AppLog.log(ctx, "account", "expired tokens skipped", mapOf(
                "dropped" to dropped.size,
                "fps" to dropped.joinToString(",") { it.id },
                "exp" to dropped.joinToString(",") { it.expiresAtSec?.toString() ?: "-" },
            ))
        }
        return live.joinToString(",") { it.token }
    }

    // ── parsing ──────────────────────────────────────────────────────────

    /** Accepts a pasted token even when it still carries quotes or "Bearer ". */
    private fun clean(input: String): String =
        input.trim().removePrefix("Bearer ").removePrefix("bearer ").trim().trim('"', '\'').trim()

    private fun parse(token: String): Account? {
        val parts = token.split('.')
        if (parts.size != 3) return null
        return try {
            val json = JSONObject(String(Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP), Charsets.UTF_8))
            val exp = if (json.has("exp")) json.optLong("exp") else null
            val iat = if (json.has("iat")) json.optLong("iat") else null
            val hint = json.optString("email").takeIf { it.isNotEmpty() }?.let(::maskEmail)
                ?: json.optString("id").takeIf { it.isNotEmpty() }?.let { "id ..." + it.takeLast(4) }
                ?: "account"
            val email = json.optString("email")
            val isGuest = email.endsWith("@guest.com", ignoreCase = true) ||
                json.optString("name").startsWith("guest", ignoreCase = true) ||
                json.optString("username").startsWith("guest", ignoreCase = true)
            Account(fingerprint(token), token, exp, hint, isGuest, email, iatSec = iat)
        } catch (e: Exception) {
            null
        }
    }

    private fun maskEmail(e: String): String {
        val at = e.indexOf('@')
        return if (at <= 1) "***" + e.substring(maxOf(at, 0)) else e.take(2) + "***" + e.substring(at)
    }

    private fun claimsOf(token: String): String {
        val parts = token.split('.')
        if (parts.size != 3) return ""
        return try {
            val json = JSONObject(String(Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP), Charsets.UTF_8))
            json.keys().asSequence().sorted().joinToString(",")
        } catch (e: Exception) {
            ""
        }
    }

    private fun ttlSec(a: Account): Long? {
        val exp = a.expiresAtSec ?: return null
        val iat = a.iatSec ?: return null
        return if (exp > iat) exp - iat else null
    }

    /** Scalar JWT claim (protocol versions only; never a credential). */
    private fun claimStr(token: String, name: String): String {
        val parts = token.split('.')
        if (parts.size != 3) return ""
        return try {
            val json = JSONObject(String(Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP), Charsets.UTF_8))
            val v = json.opt(name) ?: return ""
            if (v == JSONObject.NULL) "" else v.toString()
        } catch (e: Exception) {
            ""
        }
    }

    /** Short public fingerprint for diagnostics (never the token). */
    fun fp(token: String): String = fingerprint(token)

    private fun fingerprint(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).take(6)
            .joinToString("") { "%02x".format(it) }

    // ── storage ──────────────────────────────────────────────────────────

    private fun save(ctx: Context, accounts: List<Account>) {
        val arr = JSONArray()
        accounts.forEach { a ->
            arr.put(JSONObject().apply {
                put("t", encrypt(a.token))
                if (a.mode.isNotEmpty()) put("mode", a.mode)
                if (a.savedAtSec > 0) put("savedAt", a.savedAtSec)
                if (a.cookie.isNotEmpty()) put("ck", encrypt(a.cookie))
                if (a.refreshCookie.isNotEmpty()) put("rc", encrypt(a.refreshCookie))
            })
        }
        if (!prefs(ctx).edit().putString(LIST, arr.toString()).commit()) {
            throw IllegalStateException("preferences write failed")
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** iv(12) || ciphertext+tag, base64. */
    private fun encrypt(plain: String): String = SecretBox.encrypt(KEY_ALIAS, plain)

    private fun decrypt(blob: String): String = SecretBox.decrypt(KEY_ALIAS, blob)
}
