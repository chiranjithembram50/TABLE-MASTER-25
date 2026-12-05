package com.tablemaster25.app.data.remote

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Safe diagnostics for backend failures: records METHOD + ENDPOINT PATH + HTTP code + the
 * server's error message. Never records hosts in the UI list, and never passwords, tokens,
 * refresh tokens or the anon key. Logcat gets `SupabaseClient` WARN lines with the host so a
 * failing endpoint can be identified from a bug report.
 */
object BackendDiagnostics {

    data class Entry(
        val timeMillis: Long,
        val method: String,
        val endpoint: String,
        val httpCode: Int,
        val message: String
    )

    private const val TAG = "SupabaseClient"
    private const val MAX_ENTRIES = 20

    private val _recent = MutableStateFlow<List<Entry>>(emptyList())
    val recent: StateFlow<List<Entry>> = _recent.asStateFlow()

    fun record(method: String, url: String, httpCode: Int, message: String) {
        val safeMessage = scrubSecrets(message.take(200))
        val endpoint = SupabaseEndpoints.pathOf(url)
        val host = url.substringAfter("://", "").substringBefore('/', "")
        // android.util.Log is absent in plain JVM unit tests; diagnostics must never crash a request.
        runCatching { Log.w(TAG, "$method https://$host$endpoint -> HTTP $httpCode: $safeMessage") }
        _recent.update { list -> (list + Entry(System.currentTimeMillis(), method, endpoint, httpCode, safeMessage)).takeLast(MAX_ENTRIES) }
    }

    /** For transport-level failures (DNS, timeout, malformed URL) where no HTTP code exists. */
    fun recordTransportFailure(method: String, url: String, error: Throwable) {
        // Exception messages can echo the URL (incl. ?apikey=…) — only keep the exception type.
        record(method, url, 0, error.javaClass.simpleName)
    }

    /** Defence in depth: if a server/exception message ever echoes a credential, drop it. */
    internal fun scrubSecrets(text: String): String {
        var out = text
        out = out.replace(Regex("(?i)(apikey|apikey=|token|access_token|refresh_token|password|secret)[\"']?\\s*[:=]\\s*[\"']?[A-Za-z0-9._\\-]{8,}"), "$1=<redacted>")
        out = out.replace(Regex("eyJ[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9_\\-]{5,}"), "<jwt-redacted>")
        out = out.replace(Regex("sb_(secret|publishable)_[A-Za-z0-9_\\-]{8,}"), "<key-redacted>")
        return out
    }

    fun clear() {
        _recent.value = emptyList()
    }
}
