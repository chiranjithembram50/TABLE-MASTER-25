package com.tablemaster25.app.data.remote

import android.content.Context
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
    val realtimeConnectionsOpened: Long = 0L,
    val activeRealtimeConnections: Long = 0L,
    val cacheHitsCount: Long = 0L,
    val warningMessage: String? = null
)

/**
 * Tracks client-side backend consumption against Supabase Free Plan quotas
 * (5 GB/mo egress, 200 concurrent Realtime connections, 50k MAU) and raises
 * configurable warnings before hitting limits.
 */
class BackendUsageTracker(
    private val store: KeyValueStore
) {
    constructor(context: Context) : this(SharedPreferencesKeyValueStore(context, "backend_usage_metrics"))

    @Volatile var egressWarningLimitMb: Int = 4096 // default 80% of 5 GB (5120 MB)
    @Volatile var dailyApiBudgetWarning: Int = 500

    private val _snapshot = MutableStateFlow(readSnapshot())
    val snapshot: StateFlow<BackendUsageSnapshot> = _snapshot.asStateFlow()

    fun configureThresholds(egressLimitMb: Int, apiBudgetWarning: Int) {
        egressWarningLimitMb = egressLimitMb.coerceIn(100, 5120)
        dailyApiBudgetWarning = apiBudgetWarning.coerceIn(50, 50_000)
        refresh()
    }

    @Synchronized
    fun recordApiCall(responseBytes: Long, isAuth: Boolean = false) {
        ensureCurrentMonth()
        val egress = store.getLong(KEY_EGRESS, 0L) + responseBytes.coerceAtLeast(0L)
        val calls = store.getLong(KEY_API_CALLS, 0L) + 1L
        val auth = store.getLong(KEY_AUTH_CALLS, 0L) + if (isAuth) 1L else 0L
        store.putLong(KEY_EGRESS, egress)
        store.putLong(KEY_API_CALLS, calls)
        store.putLong(KEY_AUTH_CALLS, auth)
        refresh()
    }

    @Synchronized
    fun recordRealtimeMessage(bytes: Long) {
        ensureCurrentMonth()
        val egress = store.getLong(KEY_EGRESS, 0L) + bytes.coerceAtLeast(0L)
        val rt = store.getLong(KEY_RT_MSGS, 0L) + 1L
        store.putLong(KEY_EGRESS, egress)
        store.putLong(KEY_RT_MSGS, rt)
        refresh()
    }

    /** Counts one Realtime WebSocket being opened (Supabase bills concurrent connections). */
    @Synchronized
    fun recordRealtimeConnectionOpened() {
        ensureCurrentMonth()
        store.putLong(KEY_RT_CONNECTIONS, store.getLong(KEY_RT_CONNECTIONS, 0L) + 1L)
        store.putLong(KEY_RT_ACTIVE, store.getLong(KEY_RT_ACTIVE, 0L) + 1L)
        refresh()
    }

    /** Counts one Realtime WebSocket being closed; never goes below zero. */
    @Synchronized
    fun recordRealtimeConnectionClosed() {
        ensureCurrentMonth()
        val active = (store.getLong(KEY_RT_ACTIVE, 0L) - 1L).coerceAtLeast(0L)
        store.putLong(KEY_RT_ACTIVE, active)
        refresh()
    }

    @Synchronized
    fun recordCacheHit() {
        ensureCurrentMonth()
        val hits = store.getLong(KEY_CACHE_HITS, 0L) + 1L
        store.putLong(KEY_CACHE_HITS, hits)
        refresh()
    }

    @Synchronized
    fun resetMonthlyCounters() {
        store.putString(KEY_MONTH, YearMonth.now().toString())
        store.putLong(KEY_EGRESS, 0L)
        store.putLong(KEY_API_CALLS, 0L)
        store.putLong(KEY_AUTH_CALLS, 0L)
        store.putLong(KEY_RT_MSGS, 0L)
        store.putLong(KEY_RT_CONNECTIONS, 0L)
        store.putLong(KEY_RT_ACTIVE, 0L)
        store.putLong(KEY_CACHE_HITS, 0L)
        refresh()
    }

    private fun ensureCurrentMonth() {
        val currentMonth = YearMonth.now().toString()
        if (store.getString(KEY_MONTH, "") != currentMonth) {
            resetMonthlyCounters()
        }
    }

    private fun refresh() {
        _snapshot.value = readSnapshot()
    }

    private fun readSnapshot(): BackendUsageSnapshot {
        val month = store.getString(KEY_MONTH, "").ifBlank { YearMonth.now().toString() }
        val egress = store.getLong(KEY_EGRESS, 0L)
        val apiCalls = store.getLong(KEY_API_CALLS, 0L)
        val authCalls = store.getLong(KEY_AUTH_CALLS, 0L)
        val rtMsgs = store.getLong(KEY_RT_MSGS, 0L)
        val rtConnections = store.getLong(KEY_RT_CONNECTIONS, 0L)
        val rtActive = store.getLong(KEY_RT_ACTIVE, 0L)
        val cacheHits = store.getLong(KEY_CACHE_HITS, 0L)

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
            realtimeConnectionsOpened = rtConnections,
            activeRealtimeConnections = rtActive,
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
        private const val KEY_RT_CONNECTIONS = "rt_connections_opened"
        private const val KEY_RT_ACTIVE = "rt_connections_active"
        private const val KEY_CACHE_HITS = "cache_hits"
    }
}
