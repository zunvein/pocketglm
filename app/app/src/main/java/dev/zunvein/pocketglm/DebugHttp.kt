package dev.zunvein.pocketglm

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Loopback console for the bridge's MCP tools.
 *
 * The Go bridge cannot open a WebView, so `pocketglm_refresh` and
 * `pocketglm_eval` (internal/zbridge/mcp.go) are forwarded here over
 * 127.0.0.1:3002. Loopback only, and the MCP handler that calls it already
 * sits behind the owner key, so nothing new is reachable from the LAN.
 */
object DebugHttp {
    private const val PORT = 3002
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var started = false

    fun start(ctx: Context) {
        if (started) return
        started = true
        val app = ctx.applicationContext
        Thread {
            try {
                val server = ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))
                AppLog.log(app, "debug", "console listening", mapOf("port" to PORT))
                while (true) {
                    val sock = server.accept()
                    Thread { serve(app, sock) }.apply { isDaemon = true }.start()
                }
            } catch (e: Exception) {
                started = false
                AppLog.log(app, "debug", "console stopped", mapOf("error" to "${e.javaClass.simpleName}: ${e.message}"))
            }
        }.apply { isDaemon = true; name = "pglm-debug-console" }.start()
    }

    private fun serve(app: Context, sock: Socket) {
        try {
            sock.soTimeout = 90_000
            val inp = sock.getInputStream()
            val head = readHead(inp) ?: return
            val lines = head.split("\r\n")
            val first = lines[0].split(" ")
            val method = first.getOrNull(0).orEmpty()
            val path = first.getOrNull(1).orEmpty().substringBefore("?")
            var contentLength = 0
            for (l in lines.drop(1)) {
                val i = l.indexOf(':')
                if (i > 0 && l.substring(0, i).trim().equals("content-length", ignoreCase = true)) {
                    contentLength = l.substring(i + 1).trim().toIntOrNull() ?: 0
                }
            }
            val body = readBody(inp, contentLength)
            val resp = when {
                method == "GET" && path == "/ping" ->
                    JSONObject().put("ok", true).put("version", BuildConfig.VERSION_NAME).toString()
                method == "POST" && path == "/refresh" -> onRefresh(app)
                method == "POST" && path == "/eval" -> onEval(app, body)
                else -> JSONObject().put("ok", false).put("error", "no such route").toString()
            }
            respond(sock.getOutputStream(), resp)
        } catch (e: Exception) {
            try {
                respond(sock.getOutputStream(), JSONObject().put("ok", false)
                    .put("error", "${e.javaClass.simpleName}: ${e.message}").toString())
            } catch (ignored: Exception) { }
        } finally {
            try { sock.close() } catch (ignored: Exception) { }
        }
    }

    private fun onRefresh(app: Context): String {
        val acc = AccountStore.list(app).lastOrNull()
            ?: return JSONObject().put("ok", false).put("error", "no account").toString()
        if (AccountRefresher.busy()) return JSONObject().put("ok", false).put("error", "busy").toString()
        val latch = CountDownLatch(1)
        var ok = false
        var why = ""
        main.post {
            AccountRefresher.refresh(app, acc) { ok2, why2 -> ok = ok2; why = why2; latch.countDown() }
        }
        if (!latch.await(45, TimeUnit.SECONDS)) {
            return JSONObject().put("ok", false).put("error", "timeout").toString()
        }
        val out = JSONObject().put("ok", ok).put("why", why).put("fp", acc.id)
        try {
            out.put("detail", JSONObject(AccountRefresher.lastSummary.ifEmpty { "{}" }))
        } catch (e: Exception) { }
        return out.toString()
    }

    private fun onEval(app: Context, body: String): String {
        val req = try { JSONObject(body) } catch (e: Exception) {
            return JSONObject().put("ok", false).put("error", "bad json").toString()
        }
        val js = req.optString("js")
        if (js.isEmpty()) return JSONObject().put("ok", false).put("error", "js required").toString()
        val url = req.optString("url").ifEmpty { "https://chat.z.ai/" }
        val waitMs = req.optLong("waitMs", 15_000L)
        val clear = req.optBoolean("clear", false)
        val latch = CountDownLatch(1)
        var result = ""
        main.post { WebLab.eval(app, js, url, waitMs, clear) { r -> result = r; latch.countDown() } }
        if (!latch.await(waitMs + 20_000, TimeUnit.MILLISECONDS)) {
            return JSONObject().put("ok", false).put("error", "timeout").toString()
        }
        return result
    }

    private fun readHead(inp: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var state = 0
        while (buf.size() < 16 * 1024) {
            val b = inp.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            buf.write(b)
            state = when {
                b == '\r'.code && (state == 0 || state == 2) -> state + 1
                b == '\n'.code && (state == 1 || state == 3) -> state + 1
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) break
        }
        return buf.toString("UTF-8")
    }

    private fun readBody(inp: InputStream, n: Int): String {
        if (n <= 0) return ""
        val buf = ByteArray(n)
        var read = 0
        while (read < n) {
            val r = inp.read(buf, read, n - read)
            if (r < 0) break
            read += r
        }
        return String(buf, 0, read, Charsets.UTF_8)
    }

    private fun respond(out: OutputStream, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }
}
