package dev.zunvein.pocketglm

import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

/** Owner-key calls to the bridge's /admin/debug/* endpoints over loopback. */
object DiagClient {
    private const val BASE = "http://127.0.0.1:3001"

    sealed class Result {
        data class Ok(val code: Int, val body: String) : Result()
        data class Error(val reason: String) : Result()
    }

    fun state(key: String): Result =
        request("/admin/debug/state", key, "GET", null, 5_000)

    fun events(key: String, limit: Int = 200, kind: String = "", level: String = ""): Result {
        val query = StringBuilder("?limit=").append(limit)
        if (kind.isNotEmpty()) query.append("&kind=").append(kind)
        if (level.isNotEmpty()) query.append("&level=").append(level)
        return request("/admin/debug/events$query", key, "GET", null, 8_000)
    }

    fun doctor(key: String, deep: Boolean): Result =
        request("/admin/debug/doctor", key, "POST", "{\"deep\":$deep}", 60_000)

    fun export(key: String): Result =
        request("/admin/debug/export", key, "GET", null, 20_000)

    private fun request(
        path: String,
        key: String,
        method: String,
        body: String?,
        readTimeoutMs: Int,
    ): Result {
        return try {
            val conn = (URL(BASE + path).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 4_000
                this.readTimeout = readTimeoutMs
                setRequestProperty("Authorization", "Bearer $key")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    setFixedLengthStreamingMode(bytes.size)
                    outputStream.use { it.write(bytes) }
                }
            }
            val code = conn.responseCode
            val text = try {
                (if (code >= 400) conn.errorStream else conn.inputStream)
                    ?.bufferedReader()?.readText().orEmpty()
            } catch (e: Exception) {
                ""
            }
            conn.disconnect()
            Result.Ok(code, text)
        } catch (e: Exception) {
            Result.Error("${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
