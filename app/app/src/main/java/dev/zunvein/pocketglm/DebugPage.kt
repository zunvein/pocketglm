package dev.zunvein.pocketglm

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The "why did it break?" screen.
 *
 * It reads the bridge's structured state and events over loopback, shows the
 * local account expiry, runs the doctor on demand, and exports one redacted
 * bundle. It works while the bridge is down too: the app log, the last crash
 * and the saved accounts are local.
 */
class DebugPage(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val health: () -> BridgeClient.Health,
) {
    private val statusText: TextView
    private val accountsText: TextView
    private val probeText: TextView
    private val mintText: TextView
    private val computeText: TextView
    private val doctorText: TextView
    private val eventsText: TextView
    private val logText: TextView

    private var deep = false
    private var filterKind = ""
    private var filterLevel = ""
    private var busy = false

    val view: View

    init {
        statusText = codeText(12f)
        accountsText = codeText(11f)
        probeText = codeText(11f).apply { text = "No probe yet." }
        mintText = codeText(11f)
        computeText = codeText(11f)
        doctorText = codeText(11f)
        eventsText = codeText(11f)
        logText = codeText(11f)
        view = build()
    }

    fun onShown() {
        refreshLogOnly()
        refresh()
    }

    /** Cheap update for the main poll: only the local log tail, no network. */
    fun refreshLogOnly() {
        val bridge = LogFile.tail(ctx, 12_000)
        val app = AppLog.tail(ctx, 8_000)
        val text = buildString {
            append("app-events.jsonl\n")
            append(app.ifEmpty { "(no app events yet)" })
            append("\n\nbridge.log\n")
            append(bridge.ifEmpty { "(bridge.log is empty or does not exist yet)" })
        }
        logText.text = Redact.text(ctx, text)
    }

    fun refresh() {
        if (busy) return
        busy = true
        statusText.text = "Reading the bridge..."
        val key = ApiKeyStore.get(ctx)
        scope.launch {
            try {
                val state = withContext(Dispatchers.IO) { DiagClient.state(key) }
                val events = withContext(Dispatchers.IO) {
                    DiagClient.events(key, 200, filterKind, filterLevel)
                }
                renderState(state)
                renderEvents(events)
                refreshLogOnly()
            } catch (e: Exception) {
                statusText.text = "Debug refresh failed: ${e.javaClass.simpleName}: ${e.message}"
            } finally {
                busy = false
            }
        }
    }

    // ── build ────────────────────────────────────────────────────────────

    private fun build(): View {
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.color(ctx, R.color.bg))
            val p = Ui.dp(ctx, 16)
            setPadding(p, p, p, p)
        }

        col.addView(Ui.text(ctx, "Diagnostics", 20f, R.color.text, true))
        col.addView(
            Ui.text(
                ctx,
                "What the bridge saw, without secrets. Run the doctor to check accounts, the token DB and Aliyun.",
                13f,
                R.color.textDim,
            ),
            LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { topMargin = Ui.dp(ctx, 4) },
        )

        val statusCard = card("Status")
        statusCard.addView(statusText)
        statusCard.addView(buttonRow(
            action("Refresh", Ui.Kind.TONAL) { refresh() },
            action("Copy state", Ui.Kind.TONAL) {
                copy("pocketglm-state", statusText.text.toString())
            },
        ))

        val doctorCard = card("Doctor")
        doctorCard.addView(doctorText)
        val (deepRow, _) = Ui.switchRow(
            ctx,
            "Deep check",
            "Spends one device token on a real Aliyun compute",
            false,
        ) { deep = it }
        doctorCard.addView(deepRow)
        doctorCard.addView(buttonRow(
            action("Run doctor", Ui.Kind.PRIMARY) { runDoctor() },
            action("Copy result", Ui.Kind.TONAL) {
                copy("pocketglm-doctor", doctorText.text.toString())
            },
        ))

        val accountsCard = card("Accounts and expiry")
        accountsCard.addView(accountsText)
        accountsCard.addView(buttonRow(
            action("Reload accounts", Ui.Kind.TONAL) { refresh() },
            action("Copy", Ui.Kind.TONAL) {
                copy("pocketglm-accounts", accountsText.text.toString())
            },
        ))

        val probeCard = card("Account probe")
        probeCard.addView(
            Ui.text(
                ctx,
                "Asks chat.z.ai about the saved account with its own token: GET /api/v1/auths/ (accepted or not) and POST /api/v1/auths/refresh (what the web client calls before expires_in). Works on an expired token too.",
                13f,
                R.color.textDim,
            ),
        )
        probeCard.addView(probeText)
        probeCard.addView(buttonRow(
            action("Check account", Ui.Kind.PRIMARY) { probeAccount(0) },
            action("Refresh + cookie", Ui.Kind.PRIMARY) { probeAccount(1) },
            action("Refresh + mode", Ui.Kind.TONAL) { probeAccount(2) },
        ))

        val mintCard = card("Last mint")
        mintCard.addView(mintText)

        val computeCard = card("Last captcha compute")
        computeCard.addView(computeText)

        val eventsCard = card("Events")
        eventsCard.addView(filterBar())
        eventsCard.addView(codeBox(eventsText, 240))
        eventsCard.addView(buttonRow(
            action("Reload events", Ui.Kind.TONAL) { refresh() },
            action("Copy events", Ui.Kind.TONAL) {
                copy("pocketglm-events", eventsText.text.toString())
            },
        ))

        val logCard = card("Logs")
        logCard.addView(codeBox(logText, 260))
        logCard.addView(buttonRow(
            action("Copy logs", Ui.Kind.TONAL) {
                copy("pocketglm-logs", logText.text.toString())
            },
            action("Share logs", Ui.Kind.TONAL) { shareLogs() },
        ))

        val exportCard = card("Export")
        exportCard.addView(
            Ui.text(
                ctx,
                "One redacted JSON bundle: bridge state, events, bridge log, app events and the last crash. Attach it to a bug report.",
                13f,
                R.color.textDim,
            ),
        )
        exportCard.addView(buttonRow(
            action("Export bundle", Ui.Kind.PRIMARY) { exportBundle() },
            action("Clear app log", Ui.Kind.DANGER) { clearAppLog() },
        ))

        listOf(
            statusCard, doctorCard, accountsCard, probeCard, mintCard, computeCard,
            eventsCard, logCard, exportCard,
        ).forEach { c ->
            col.addView(c, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply {
                topMargin = Ui.dp(ctx, 12)
            })
        }

        return ScrollView(ctx).apply { addView(col) }
    }

    private fun card(title: String): LinearLayout {
        val c = Ui.card(ctx)
        c.addView(Ui.text(ctx, title, 16f, R.color.text, true))
        return c
    }

    private fun action(label: String, kind: Ui.Kind, onClick: () -> Unit): android.widget.Button =
        Ui.button(ctx, label, kind).apply { setOnClickListener { onClick() } }

    private fun buttonRow(vararg buttons: View): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val gap = Ui.dp(ctx, 8)
            buttons.forEachIndexed { i, b ->
                addView(b, LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply {
                    if (i > 0) marginStart = gap
                })
            }
            setPadding(0, Ui.dp(ctx, 10), 0, 0)
        }
    }

    private fun codeText(sp: Float): TextView =
        Ui.mono(ctx, sp).apply {
            setTextIsSelectable(true)
            setPadding(0, Ui.dp(ctx, 4), 0, 0)
        }

    private fun codeBox(tv: TextView, heightDp: Int): ScrollView {
        val box = ScrollView(ctx)
        box.addView(tv, android.view.ViewGroup.LayoutParams(Ui.MATCH, Ui.WRAP))
        box.layoutParams = LinearLayout.LayoutParams(Ui.MATCH, Ui.dp(ctx, heightDp))
        box.background = Ui.shape(Ui.color(ctx, R.color.surfaceAlt), Ui.dp(ctx, 10).toFloat())
        val p = Ui.dp(ctx, 10)
        box.setPadding(p, p, p, p)
        return box
    }

    private fun filterBar(): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ui.dp(ctx, 8), 0, 0)
        }
        fun add(label: String, kind: String, level: String) {
            val b = Ui.compact(ctx, label, Ui.Kind.TONAL).apply {
                setOnClickListener {
                    filterKind = kind
                    filterLevel = level
                    refresh()
                }
            }
            row.addView(b, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply {
                marginEnd = Ui.dp(ctx, 6)
            })
        }
        add("All", "", "")
        add("Mint", "mint", "")
        add("Account", "account", "")
        add("Compute", "compute", "")
        add("Errors", "", "error")
        return HorizontalScrollView(ctx).apply { addView(row) }
    }

    // ── rendering ────────────────────────────────────────────────────────

    private fun renderState(result: DiagClient.Result) {
        if (result is DiagClient.Result.Error) {
            statusText.text = "Bridge is not reachable: ${result.reason}\nStart it on the Home tab. Local logs and accounts are below."
            accountsText.text = localAccounts()
            mintText.text = "No bridge state (bridge down)."
            computeText.text = "No bridge state (bridge down)."
            return
        }
        val r = result as DiagClient.Result.Ok
        if (r.code != 200) {
            statusText.text = "Bridge answered HTTP ${r.code}:\n${Redact.text(ctx, r.body.take(1200))}"
            accountsText.text = localAccounts()
            return
        }
        val o = try {
            JSONObject(r.body)
        } catch (e: Exception) {
            statusText.text = "Unreadable state JSON: ${e.javaClass.simpleName}: ${e.message}"
            accountsText.text = localAccounts()
            return
        }

        val b = o.optJSONObject("bridge")
        val p = o.optJSONObject("pool")
        val c = o.optJSONObject("captcha")
        val ev = o.optJSONObject("events")
        val h = health()
        val sb = StringBuilder()
        sb.append("Bridge: ").append(if (h.up) "up" else "down")
        if (h.warming) sb.append(" (warming up)")
        sb.append("   version ").append(o.optString("version", "?"))
        sb.append("\nUptime: ").append(duration(o.optLong("uptimeSec", 0)))
        sb.append("\nPool: ").append(p?.optInt("tokenCount", -1) ?: -1).append(" tokens")
        val age = p?.optLong("poolAgeSec", -1) ?: -1
        if (age >= 0) sb.append(", age ").append(duration(age))
        sb.append("\nChats: ").append(h.computeOk).append(" answered, ").append(h.computeFail).append(" failed")
        sb.append("   breaker: ").append(c?.optString("breaker").orEmpty().ifEmpty { "?" })
        sb.append("\nEvents: ").append(ev?.optInt("count", 0) ?: 0)
        sb.append("   fe: ").append(b?.optString("feVersion").orEmpty().ifEmpty { "?" })
        sb.append("   accounts: ").append(b?.optInt("accountCount", 0) ?: 0)
        sb.append("\nActive account: #").append(b?.optInt("activeAccount", -1) ?: -1)
        sb.append("  fp ").append(b?.optString("activeTokenFp").orEmpty().ifEmpty { "-" })
        statusText.text = sb.toString()

        accountsText.text = bridgeAccounts(o.optJSONArray("accounts")) + "\n\n" + localAccounts()
        mintText.text = lastEvent(o.optJSONObject("lastMint"), "No mint attempt since the bridge started.")
        computeText.text = lastEvent(o.optJSONObject("lastCompute"), "No captcha compute since the bridge started.")
    }

    private fun bridgeAccounts(arr: JSONArray?): String {
        if (arr == null || arr.length() == 0) return "Bridge accounts: none (guest mode)."
        val sb = StringBuilder("Bridge accounts:\n")
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            sb.append("#").append(a.optInt("index", i)).append("  ")
            sb.append(a.optString("fp", "?")).append("  ")
            sb.append(a.optString("state", "unknown"))
            val exp = a.optLong("exp", 0)
            if (exp > 0) {
                sb.append("  ").append(expiry(exp))
            } else {
                sb.append("  exp unknown")
            }
            if (a.optBoolean("active")) sb.append("  [active]")
            val last = a.optJSONObject("last401")
            if (last != null) {
                sb.append("\n    last 401 ").append(last.optString("ts", ""))
                sb.append(" (attempt ").append(last.optInt("attempt", 0)).append("): ")
                sb.append(last.optString("detail", "").take(300))
            }
            sb.append("\n")
        }
        return sb.toString().trimEnd()
    }

    private fun localAccounts(): String {
        val list = try {
            AccountStore.list(ctx)
        } catch (e: Exception) {
            return "Saved accounts: unreadable (${e.javaClass.simpleName})"
        }
        if (list.isEmpty()) return "Saved on this phone: none."
        val expired = list.count { it.isExpired() }
        val sb = StringBuilder("Saved on this phone: ${list.size} (${expired} expired)\n")
        for (a in list) {
            sb.append(a.hint).append("  ").append(expiry(a.expiresAtSec))
            if (a.mode.isNotEmpty()) sb.append("  mode=").append(a.mode)
            if (a.cookie.isNotEmpty()) sb.append("  cookie").append(AccountStore.fp(a.cookie))
            if (a.refreshCookie.isNotEmpty()) sb.append("  refreshCookie").append(AccountStore.fp(a.refreshCookie))
            if (a.savedAtSec > 0) sb.append("  saved ").append(stamp(a.savedAtSec))
            sb.append("\n")
        }
        return sb.toString().trimEnd()
    }

    // ── account probe ────────────────────────────────────────────────────

    private fun probeAccount(kind: Int) {
        if (busy) return
        val account = try { AccountStore.list(ctx).lastOrNull() } catch (e: Exception) { null }
        if (account == null) {
            probeText.text = "No saved account. Sign in first, then run this again."
            return
        }
        busy = true
        probeText.text = when (kind) {
            1 -> "POST /api/v1/auths/refresh (cookie) ..."
            2 -> "POST /api/v1/auths/refresh?session_mode=token_v2 ..."
            else -> "GET /api/v1/auths/ ..."
        }
        var rotated = false
        scope.launch {
            try {
                val r = withContext(Dispatchers.IO) {
                    when (kind) {
                        1 -> AccountProbe.refreshCookie(ctx, account)
                        2 -> AccountProbe.refreshMode(ctx, account)
                        else -> AccountProbe.check(ctx, account)
                    }
                }
                rotated = r.newToken.isNotEmpty()
                probeText.text = Redact.text(ctx, renderProbe(account, r))
            } catch (e: Exception) {
                probeText.text = "Account probe failed: ${e.javaClass.simpleName}: ${e.message}"
            } finally {
                busy = false
            }
            if (rotated) refresh()
        }
    }

    private fun renderProbe(a: AccountStore.Account, r: AccountProbe.Result): String {
        val sb = StringBuilder()
        sb.append(
            when (r.kind) {
                "refresh-cookie" -> "POST /api/v1/auths/refresh (cookie)"
                "refresh-mode" -> "POST /api/v1/auths/refresh?session_mode=token_v2"
                else -> "GET /api/v1/auths/"
            }
        )
        sb.append("  HTTP ").append(r.code).append("  ").append(r.ms).append("ms")
        sb.append(if (r.ok) "  OK" else "  FAILED").append("\n")
        sb.append("account ").append(a.hint).append("  fp ").append(a.id).append("\n")
        sb.append("mode ").append(a.mode.ifEmpty { "(not recorded at login)" })
            .append("  refresh cookie ").append(if (a.refreshCookie.isNotEmpty()) "yes" else "no").append("\n")
        sb.append(expiry(a.expiresAtSec)).append("\n")
        sb.append(r.detail).append("\n")
        if (r.newToken.isNotEmpty()) {
            sb.append("new token fp ").append(AccountStore.fp(r.newToken))
                .append(" saved; restart the bridge to use it")
        }
        return sb.toString().trimEnd()
    }

    private fun stamp(sec: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }.format(Date(sec * 1000))

    private fun lastEvent(ev: JSONObject?, empty: String): String {
        if (ev == null) return empty
        val sb = StringBuilder()
        sb.append(ev.optString("ts", "")).append("  ")
        sb.append(ev.optString("level", "info").uppercase(Locale.US)).append("  ")
        sb.append(ev.optString("msg", "")).append("\n")
        val data = ev.optJSONObject("data")
        if (data != null) {
            val keys = data.keys().asSequence().sorted().toList()
            for (k in keys) {
                sb.append(k).append("=").append(data.opt(k)?.toString()?.take(300)).append("  ")
            }
        }
        return Redact.text(ctx, sb.toString().trimEnd())
    }

    private fun renderEvents(result: DiagClient.Result) {
        if (result is DiagClient.Result.Error) {
            eventsText.text = "Events unavailable: ${result.reason}"
            return
        }
        val r = result as DiagClient.Result.Ok
        if (r.code != 200) {
            eventsText.text = "Events HTTP ${r.code}:\n${Redact.text(ctx, r.body.take(800))}"
            return
        }
        val arr = try {
            JSONObject(r.body).optJSONArray("events")
        } catch (e: Exception) {
            null
        }
        if (arr == null || arr.length() == 0) {
            eventsText.text = "(no events match this filter)"
            return
        }
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val ev = arr.optJSONObject(i) ?: continue
            sb.append(ev.optString("ts", "").substringAfter('T').removeSuffix("Z")).append("  ")
            sb.append(ev.optString("level", "info").uppercase(Locale.US).padEnd(5)).append("  ")
            sb.append(ev.optString("kind", "").padEnd(8)).append("  ")
            sb.append(ev.optString("msg", ""))
            val data = ev.optJSONObject("data")
            if (data != null) {
                val keys = data.keys().asSequence().sorted().toList()
                if (keys.isNotEmpty()) {
                    sb.append("  ")
                    for (k in keys) {
                        sb.append(k).append("=").append(data.opt(k)?.toString()?.take(160)).append(" ")
                    }
                }
            }
            sb.append("\n")
        }
        eventsText.text = Redact.text(ctx, sb.toString())
    }

    // ── doctor / export ──────────────────────────────────────────────────

    private fun runDoctor() {
        if (busy) return
        busy = true
        doctorText.text = "Running doctor${if (deep) " (deep)" else ""}..."
        val key = ApiKeyStore.get(ctx)
        scope.launch {
            try {
                val r = withContext(Dispatchers.IO) { DiagClient.doctor(key, deep) }
                renderDoctor(r)
            } catch (e: Exception) {
                doctorText.text = "Doctor failed: ${e.javaClass.simpleName}: ${e.message}"
            } finally {
                busy = false
            }
        }
    }

    private fun renderDoctor(result: DiagClient.Result) {
        if (result is DiagClient.Result.Error) {
            doctorText.text = "Doctor failed: ${result.reason}"
            return
        }
        val r = result as DiagClient.Result.Ok
        if (r.code != 200) {
            doctorText.text = "Doctor HTTP ${r.code}:\n${Redact.text(ctx, r.body.take(1200))}"
            return
        }
        val o = try {
            JSONObject(r.body)
        } catch (e: Exception) {
            doctorText.text = "Unreadable doctor JSON: ${e.message}"
            return
        }
        val checks = o.optJSONArray("checks")
        val sb = StringBuilder()
        sb.append(if (o.optBoolean("ok")) "Doctor: OK" else "Doctor: FAILED")
        if (o.optBoolean("deep")) sb.append(" (deep)")
        sb.append("\n")
        if (checks != null) {
            for (i in 0 until checks.length()) {
                val c = checks.optJSONObject(i) ?: continue
                sb.append(if (c.optBoolean("ok")) "PASS" else "FAIL").append("  ")
                sb.append(c.optString("id", "").padEnd(14)).append("  ")
                sb.append(c.optLong("ms", 0)).append("ms  ")
                sb.append(c.optString("detail", "")).append("\n")
            }
        }
        doctorText.text = Redact.text(ctx, sb.toString().trimEnd())
    }

    private fun exportBundle() {
        if (busy) return
        busy = true
        val key = ApiKeyStore.get(ctx)
        scope.launch {
            try {
                val r = withContext(Dispatchers.IO) { DiagClient.export(key) }
                val bundle = JSONObject()
                try {
                    bundle.put("generatedAt", isoNow())
                    bundle.put("appVersion", BuildConfig.VERSION_NAME)
                    bundle.put("appEvents", AppLog.tail(ctx, 64 * 1024))
                    bundle.put("crash", CrashLog.last(ctx).orEmpty())
                    bundle.put("bridgeLog", LogFile.tail(ctx, 64 * 1024))
                    if (r is DiagClient.Result.Ok && r.code == 200) {
                        bundle.put("bridgeExport", JSONObject(r.body))
                    } else if (r is DiagClient.Result.Ok) {
                        bundle.put("bridgeExport", JSONObject().put("httpCode", r.code).put("body", r.body.take(4000)))
                    } else if (r is DiagClient.Result.Error) {
                        bundle.put("bridgeExport", JSONObject().put("error", r.reason))
                    }
                } catch (e: Exception) {
                    bundle.put("exportError", "${e.javaClass.simpleName}: ${e.message}")
                }
                val text = Redact.text(ctx, bundle.toString(2))
                shareFile("pocketglm-diagnostics.json", text)
            } catch (e: Exception) {
                toast("Export failed: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                busy = false
            }
        }
    }

    private fun shareLogs() {
        val text = buildString {
            append("app-events.jsonl\n")
            append(AppLog.tail(ctx, 64 * 1024))
            append("\n\nbridge.log\n")
            append(LogFile.tail(ctx, 64 * 1024))
            val crash = CrashLog.last(ctx)
            if (!crash.isNullOrEmpty()) {
                append("\n\ncrash-last.log\n")
                append(crash)
            }
        }
        shareFile("pocketglm-logs.txt", Redact.text(ctx, text))
    }

    private fun clearAppLog() {
        val f = AppLog.file(ctx)
        if (f.exists() && !f.delete()) {
            toast("Could not clear the app log")
            return
        }
        toast("App log cleared")
        refreshLogOnly()
    }

    private fun shareFile(name: String, text: String) {
        try {
            val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
            val out = File(dir, name)
            out.writeText(text)
            val uri = FileProvider.getUriForFile(ctx, MainActivity.LOG_AUTHORITY, out)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(Intent.createChooser(send, "Share diagnostics").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            toast("Share failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun copy(label: String, text: String) {
        try {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(label, Redact.text(ctx, text)))
            toast("Copied")
        } catch (e: Exception) {
            toast("Copy failed: ${e.javaClass.simpleName}")
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
    }

    // ── formatting ───────────────────────────────────────────────────────

    private fun expiry(sec: Long?): String {
        if (sec == null || sec <= 0) return "exp unknown"
        val now = System.currentTimeMillis() / 1000
        val left = sec - now
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }.format(Date(sec * 1000))
        return if (left <= 0) "expired $stamp" else "expires $stamp (in ${duration(left)})"
    }

    private fun duration(sec: Long): String {
        if (sec < 0) return "?"
        if (sec < 60) return "${sec}s"
        val m = sec / 60
        if (m < 60) return "${m}m"
        val h = m / 60
        val rm = m % 60
        if (h < 24) return "${h}h ${rm}m"
        val d = h / 24
        return "${d}d ${h % 24}h"
    }

    private fun isoNow(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
}
