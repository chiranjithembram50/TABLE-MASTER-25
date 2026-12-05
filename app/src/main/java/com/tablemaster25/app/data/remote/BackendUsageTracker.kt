package com.tablemaster25.app.data.remote

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.YearMonth

data class BackendUsageSnapshot(
    val monthKey: String = "",
    val egressBytes: Long = 0L,
    val apiCallsCount: Long = 0L,
    val authCallsCount: Long = 0L,
    val realtimeMessagesCount: Long = 0L,
    val cacheHitsCount: Long = 0L,
    val warningMessage: String? = null
)

/**
 * Tracks client-side backend consumption against Supabase Free Plan quotas
 * (5 GB/mo egress, 200 concurrent Realtime connections, 50k MAU) and raises
 * configurable warnings before hitting limits.
 */
class BackendUsageTracker(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("backend_usage_metrics", Context.MODE_PRIVATE)

    @Volatile var egressWarningLimitMb: Int = 4096 // default 80% of 5 GB (5120 MB)
    @Volatile var dailyApiBudgetWarning: Int = 500

    private val _snapshot = MutableStateFlow(readSnapshot())
    val snapshot: StateFlow<BackendUsageSnapshot> = _snapshot.asStateFlow()

    fun configureThresholds(egressLimitMb: Int, apiBudgetWarning: Int) {
        egressWarningLimitMb = egressLimitMb.coerceIn(100, 5120)
        dailyApiBudgetWarning = apiBudgetWarning.coerceIn(50, 50_000)
        refresh()
    }

    fun recordApiCall(responseBytes: Long, isAuth: Boolean = false) {
        ensureCurrentMonth()
        val egress = prefs.getLong(KEY_EGRESS, 0L) + responseBytes.coerceAtLeast(0L)
        val calls = prefs.getLong(KEY_API_CALLS, 0L) + 1L
        val auth = prefs.getLong(KEY_AUTH_CALLS, 0L) + if (isAuth) 1L else 0L
        prefs.edit()
            .putLong(KEY_EGRESS, egress)
            .putLong(KEY_API_CALLS, calls)
            .putLong(KEY_AUTH_CALLS, auth)
            .apply()
        refresh()
    }

    fun recordRealtimeMessage(bytes: Long) {
        ensureCurrentMonth()
        val egress = prefs.getLong(KEY_EGRESS, 0L) + bytes.coerceAtLeast(0L)
        val rt = prefs.getLong(KEY_RT_MSGS, 0L) + 1L
        prefs.edit()
            .putLong(KEY_EGRESS, egress)
            .putLong(KEY_RT_MSGS, rt)
            .apply()
        refresh()
    }

    fun recordCacheHit() {
        ensureCurrentMonth()
        val hits = prefs.getLong(KEY_CACHE_HITS, 0L) + 1L
        prefs.edit().putLong(KEY_CACHE_HITS, hits).apply()
        refresh()
    }

    fun resetMonthlyCounters() {
        prefs.edit()
            .putString(KEY_MONTH, YearMonth.now().toString())
            .putLong(KEY_EGRESS, 0L)
            .putLong(KEY_API_CALLS, 0L)
            .putLong(KEY_AUTH_CALLS, 0L)
            .putLong(KEY_RT_MSGS, 0L)
            .putLong(KEY_CACHE_HITS, 0L)
            .apply()
        refresh()
    }

    private fun ensureCurrentMonth() {
        val currentMonth = YearMonth.now().toString()
        if (prefs.getString(KEY_MONTH, "") != currentMonth) {
            resetMonthlyCounters()
        }
    }

    private fun refresh() {
        _snapshot.value = readSnapshot()
    }

    private fun readSnapshot(): BackendUsageSnapshot {
        val month = prefs.getString(KEY_MONTH, "").orEmpty().ifBlank { YearMonth.now().toString() }
        val egress = prefs.getLong(KEY_EGRESS, 0L)
        val apiCalls = prefs.getLong(KEY_API_CALLS, 0L)
        val authCalls = prefs.getLong(KEY_AUTH_CALLS, 0L)
        val rtMsgs = prefs.getLong(KEY_RT_MSGS, 0L)
        val cacheHits = prefs.getLong(KEY_CACHE_HITS, 0L)

        val egressMb = egress / (1024.0 * 1024.0)
        val warning = when {
            egressMb >= egressWarningLimitMb ->
                "Approaching Free Plan egress threshold (${"%.1f".format(egressMb)} MB / $egressWarningLimitMb MB warning)."
            apiCalls >= dailyApiBudgetWarning ->
                "High API usage detected ($apiCalls calls this month; threshold $dailyApiBudgetWarning). Caching & offline mode active."
            else -> null
        }

        return BackendUsageSnapshot(
            monthKey = month,
            egressBytes = egress,
            apiCallsCount = apiCalls,
            authCallsCount = authCalls,
            realtimeMessagesCount = rtMsgs,
            cacheHitsCount = cacheHits,
            warningMessage = warning
        )
    }

    companion object {
        private const val KEY_MONTH = "usage_month"
        private const val KEY_EGRESS = "egress_bytes"
        private const val KEY_API_CALLS = "api_calls"
        private const val KEY_AUTH_CALLS = "auth_calls"
        private const val KEY_RT_MSGS = "rt_msgs"
        private const val KEY_CACHE_HITS = "cache_hits"
    }
}
