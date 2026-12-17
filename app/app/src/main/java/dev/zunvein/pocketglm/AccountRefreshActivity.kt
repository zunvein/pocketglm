package dev.zunvein.pocketglm

import android.app.Activity
import android.os.Bundle

/**
 * Manual "Refresh account now": hands the work to AccountRefresher (the same
 * WebView flow BridgeService uses) and finishes with RESULT_OK on success.
 */
class AccountRefreshActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val acc = try { AccountStore.list(applicationContext).lastOrNull() } catch (e: Exception) { null }
        if (acc == null) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        AccountRefresher.refresh(this, acc) { ok, _ ->
            setResult(if (ok) RESULT_OK else RESULT_CANCELED)
            finish()
        }
    }
}
