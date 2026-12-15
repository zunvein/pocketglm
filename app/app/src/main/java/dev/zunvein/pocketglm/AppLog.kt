package dev.zunvein.pocketglm

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * App-side event log. The bridge has its own structured log; this one covers
 * what happens while the bridge is down: service start/stop, exec failures,
 * farm runs, account saves and crashes. It is bounded and redacted, and it is
 * safe to call from any thread.
 */
object AppLog {
    private const val MAX_BYTES = 256 * 1024L
    private val lock = Any()

    fun file(ctx: Context): File =
        File(File(ctx.filesDir, "bridge"), "app-events.jsonl")

    fun log(ctx: Context, kind: String, msg: String, data: Map<String, Any?> = emptyMap()) {
        val app = ctx.applicationContext
        val ev = JSONObject()
        ev.put("ts", timestamp())
        ev.put("kind", kind)
        ev.put("msg", Redact.text(app, msg))
        if (data.isNotEmpty()) {
            val obj = JSONObject()
            for ((k, v) in data) {
                obj.put(
                    k,
                    when (v) {
                        null -> JSONObject.NULL
                        is String -> Redact.text(app, v)
                        is Number, is Boolean -> v
                        else -> Redact.text(app, v.toString())
                    }
                )
            }
            ev.put("data", obj)
        }
        synchronized(lock) {
            try {
                val f = file(app)
                f.parentFile?.mkdirs()
                if (f.exists() && f.length() > MAX_BYTES) {
                    val old = File(f.parentFile, "app-events.old.jsonl")
                    if (old.exists()) old.delete()
                    f.renameTo(old)
                }
                f.appendText(ev.toString() + "\n")
            } catch (ignored: Exception) {
            }
        }
    }

    /** The last [maxBytes] of the log, starting on a line boundary. */
    fun tail(ctx: Context, maxBytes: Int): String {
        val f = file(ctx)
        if (!f.exists()) return ""
        return try {
            RandomAccessFile(f, "r").use { raf ->
                val len = raf.length()
                val start = maxOf(0L, len - maxBytes)
                raf.seek(start)
                val buf = ByteArray((len - start).toInt())
                raf.readFully(buf)
                val s = String(buf, Charsets.UTF_8)
                if (start > 0) s.substringAfter('\n', s) else s
            }
        } catch (e: Exception) {
            ""
        }
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
}
