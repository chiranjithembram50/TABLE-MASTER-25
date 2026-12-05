package com.tablemaster25.app.ui.screens

import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tablemaster25.app.data.remote.AdminDailySeriesPoint
import com.tablemaster25.app.data.remote.AdminDashboardMetricsDto
import com.tablemaster25.app.data.remote.BackendUsageSnapshot
import com.tablemaster25.app.data.remote.SupabaseClient
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.MainUiState
import com.tablemaster25.app.ui.components.GameTopBar
import com.tablemaster25.app.ui.components.MathyBanner
import com.tablemaster25.app.ui.components.MathyMood
import kotlinx.coroutines.launch
import java.time.Instant

/** Admin Portal sub-pages: Admin Portal -> Admin Dashboard | Admin Settings. */
private const val TAB_DASHBOARD = "DASHBOARD"
private const val TAB_SETTINGS = "SETTINGS"

/**
 * Admin Portal.
 *
 * SECURITY MODEL (unchanged from migration 005, now also enforced in the UI flow):
 *  - Nothing on this screen is rendered until the Supabase backend confirms the signed-in user has
 *    `public.users.role = 'admin'` via the `is_current_user_admin()` RPC.
 *  - The metrics themselves come from `get_admin_dashboard_metrics()`, which RAISES an exception
 *    server-side for non-admins, so a modified client cannot read them either.
 *  - A role stored only on the device is never trusted; the check runs on every entry/refresh.
 *  - Only the public anon key is ever used. No service_role key exists in this app.
 */
@Composable
fun AdminMonitoringScreen(
    state: MainUiState,
    vm: AppViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val backend = vm.repo.backend
    val usageTracker = (backend as? SupabaseClient)?.usageTracker
    val clientUsage by (usageTracker?.snapshot ?: kotlinx.coroutines.flow.MutableStateFlow(BackendUsageSnapshot())).collectAsState()
    val rtActive by backend.isRealtimeConnected.collectAsState()

    var selectedDays by remember { mutableIntStateOf(30) }
    var adminTab by remember { mutableStateOf(TAB_DASHBOARD) }
    var isAdmin by remember { mutableStateOf<Boolean?>(null) }
    var serverMetrics by remember { mutableStateOf<AdminDashboardMetricsDto?>(null) }
    var backendStatus by remember { mutableStateOf("CHECKING") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var lastSyncLabel by remember { mutableStateOf("Not yet synced") }
    var loading by remember { mutableStateOf(false) }
    var settingsMessage by remember { mutableStateOf<String?>(null) }

    // Emergency backend configuration (administrator only). Normal players never see this: the
    // app is configured at build time from the SUPABASE_URL / SUPABASE_ANON_KEY build values.
    val auth by vm.cloudAuth.collectAsState()
    var customUrl by remember(state.settings.customSupabaseUrl) { mutableStateOf(state.settings.customSupabaseUrl) }
    var customKey by remember(state.settings.customSupabaseAnonKey) { mutableStateOf(state.settings.customSupabaseAnonKey) }

    // Free-plan warning thresholds (Admin Settings). These are app-side alert levels only.
    var egressWarnMb by remember(state.settings.egressWarningMb) { mutableStateOf(state.settings.egressWarningMb.toString()) }
    var apiBudgetWarn by remember(state.settings.apiBudgetWarningCount) { mutableStateOf(state.settings.apiBudgetWarningCount.toString()) }

    fun refreshAll() {
        scope.launch {
            loading = true
            errorMessage = null
            if (!backend.isConfigured || !backend.isSignedIn()) {
                backendStatus = "OFFLINE / NOT CONFIGURED"
                isAdmin = false
                serverMetrics = null
                lastSyncLabel = Instant.now().toString()
                loading = false
                vm.onAdminRoleVerified(false)
                return@launch
            }
            val adminCheck = backend.isCurrentUserAdmin()
            if (adminCheck.getOrDefault(false)) {
                isAdmin = true
                vm.onAdminRoleVerified(true)
                backend.fetchAdminDashboardMetrics(selectedDays)
                    .onSuccess { dto ->
                        serverMetrics = dto
                        val dbMb = (dto.databaseStorageBytes ?: 0L) / (1024.0 * 1024.0)
                        val peak = dto.peakSimultaneousConnections ?: 0
                        backendStatus = when {
                            dbMb >= 400.0 || peak >= 160 || clientUsage.warningMessage != null -> "WARNING (NEAR FREE LIMIT)"
                            else -> "HEALTHY"
                        }
                        lastSyncLabel = dto.syncedAt.ifBlank { Instant.now().toString() }
                    }
                    .onFailure { err ->
                        backendStatus = "ERROR"
                        errorMessage = err.message ?: "Failed to load admin metrics"
                    }
            } else {
                isAdmin = false
                serverMetrics = null
                vm.onAdminRoleVerified(false)
                backendStatus = "FORBIDDEN (ADMIN ROLE REQUIRED)"
                errorMessage = adminCheck.exceptionOrNull()?.message
                    ?: "Signed-in user does not have 'admin' role in public.users."
            }
            loading = false
        }
    }

    LaunchedEffect(selectedDays) { refreshAll() }

    val cacheDenom = clientUsage.cacheHitsCount + clientUsage.apiCallsCount
    val cacheHitPercent = if (cacheDenom == 0L) "Unavailable (0 requests)" else "${(clientUsage.cacheHitsCount * 100 / cacheDenom)}%"
    val deviceEgressMb = clientUsage.egressBytes / (1024.0 * 1024.0)

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        GameTopBar(
            title = "Admin Portal",
            onBack = onBack,
            trailing = {
                IconButton(onClick = { refreshAll() }) {
                    Icon(Icons.Default.Refresh, contentDescription = "Live Refresh")
                }
                IconButton(onClick = {
                    val report = buildExportReport(
                        backendStatus = backendStatus,
                        selectedDays = selectedDays,
                        lastSync = lastSyncLabel,
                        server = serverMetrics,
                        client = clientUsage,
                        cacheHitPercent = cacheHitPercent
                    )
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "TABLE MASTER 25 Admin Backend Report")
                        putExtra(Intent.EXTRA_TEXT, report)
                    }
                    context.startActivity(Intent.createChooser(shareIntent, "Export Admin Report"))
                }) {
                    Icon(Icons.Default.Share, contentDescription = "Export Report")
                }
            }
        )

        // Admin Portal navigation: Admin Dashboard | Admin Settings
        if (isAdmin == true) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                AdminPortalTab("Admin Dashboard", adminTab == TAB_DASHBOARD, Modifier.weight(1f)) { adminTab = TAB_DASHBOARD }
                AdminPortalTab("Admin Settings", adminTab == TAB_SETTINGS, Modifier.weight(1f)) { adminTab = TAB_SETTINGS }
            }
        }

        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Backend Status & Last Sync Banner
            item {
                val statusColor = when {
                    backendStatus.startsWith("HEALTHY") -> Color(0xFF06D6A0)
                    backendStatus.startsWith("WARNING") -> Color(0xFFFF9F1C)
                    else -> Color(0xFFFF6B6B)
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(statusColor.copy(alpha = 0.14f))
                        .border(1.dp, statusColor.copy(alpha = 0.5f), RoundedCornerShape(18.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("Backend Status: $backendStatus", fontWeight = FontWeight.ExtraBold, color = statusColor, fontSize = 15.sp)
                    Text("Last Sync: $lastSyncLabel", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                    errorMessage?.let { Text(it, fontSize = 12.sp, color = Color(0xFFFF6B6B)) }
                }
            }

            // ---- Access denied: NOTHING below is rendered for a non-admin ----
            if (isAdmin != true) {
                item {
                    MathyBanner(
                        message = "Admin metrics require connecting Supabase, running migration 005_admin_monitoring.sql, and signing in with an account promoted to role = 'admin'. Unavailable provider metrics are marked honestly below.",
                        mood = MathyMood.THINKING,
                        skinId = state.profile.robotSkinId
                    )
                }
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color(0xFFFF6B6B).copy(alpha = 0.12f))
                            .border(1.dp, Color(0xFFFF6B6B).copy(alpha = 0.5f), RoundedCornerShape(18.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            "ACCESS DENIED — Administrator role not verified",
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFFFF6B6B),
                            fontSize = 14.sp
                        )
                        Text(
                            "The Supabase backend did not confirm an admin role for the signed-in account, so no " +
                                "backend usage counters, free-plan alerts or admin settings are shown. This check is " +
                                "enforced by Postgres (`is_current_user_admin()` and `get_admin_dashboard_metrics()`), " +
                                "not by hiding UI elements.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            if (loading) "Verifying administrator role with the Supabase backend…"
                            else "Sign in with your admin account in Profile & Settings → Cloud Account & Sync, then refresh.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // =====================================================================
            // ADMIN DASHBOARD (backend-verified administrators only)
            // =====================================================================
            if (isAdmin == true && adminTab == TAB_DASHBOARD) {
                // Date Filters
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        listOf(1 to "Today (1d)", 7 to "7 Days", 30 to "30 Days").forEach { (days, label) ->
                            FilterChip(
                                selected = selectedDays == days,
                                onClick = { selectedDays = days },
                                label = { Text(label) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }

                // Warning Indicators & Free-Plan Limit Gauges
                item {
                    Card(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Warning, contentDescription = null, tint = Color(0xFFFFD166), modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Supabase Free-Plan Limit Monitor", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                            }
                            val dbBytes = serverMetrics?.databaseStorageBytes
                            val dbMbText = if (dbBytes != null) "${"%.2f".format(dbBytes / (1024.0 * 1024.0))} / 500 MB" else "Unavailable (offline / not admin)"
                            val dbFrac = if (dbBytes != null) (dbBytes / (500.0 * 1024.0 * 1024.0)).toFloat().coerceIn(0f, 1f) else 0f
                            FreePlanBar("Database Storage (500 MB limit)", dbMbText, dbFrac)

                            val peakConn = serverMetrics?.peakSimultaneousConnections
                            val peakText = if (peakConn != null) "$peakConn / 200 concurrent" else "Unavailable (offline / not admin)"
                            val peakFrac = if (peakConn != null) (peakConn / 200f).coerceIn(0f, 1f) else 0f
                            FreePlanBar("Peak Simultaneous Connections (200 limit)", peakText, peakFrac)

                            val mau = serverMetrics?.monthlyActiveUsers
                            val mauText = if (mau != null) "$mau / 50,000 MAU" else "Unavailable (offline / not admin)"
                            val mauFrac = if (mau != null) (mau / 50_000f).coerceIn(0f, 1f) else 0f
                            FreePlanBar("Monthly Active Users (50k limit)", mauText, mauFrac)

                            FreePlanBar(
                                "This Device Egress vs 5 GB Monthly Plan",
                                "${"%.3f".format(deviceEgressMb)} MB (Project total: Unavailable via SQL)",
                                (deviceEgressMb / 5120.0).toFloat().coerceIn(0f, 1f)
                            )
                        }
                    }
                }

                // Usage Charts (Canvas DAU & Matches bar chart)
                item {
                    Card(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Usage Chart (DAU & Matches — Last $selectedDays d)", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                            val series = serverMetrics?.dailySeries.orEmpty()
                            if (series.isEmpty()) {
                                Text(
                                    "Usage time-series unavailable (connect Supabase as admin to inspect historical daily DAU & match counts).",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                AdminUsageBarChart(series)
                            }
                        }
                    }
                }

                // All 15 Required Admin Metrics
                item {
                    Text("All Backend & Provider Metrics (15 Indicators)", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                }

                val rows = listOf(
                    "1. Total Registered Users" to (serverMetrics?.totalRegisteredUsers?.toString() ?: "Unavailable"),
                    "2. Daily Active Users (DAU)" to (serverMetrics?.dailyActiveUsers?.toString() ?: "Unavailable"),
                    "3. Monthly Active Users (MAU)" to (serverMetrics?.monthlyActiveUsers?.toString() ?: "Unavailable"),
                    "4. Currently Online Users" to (serverMetrics?.currentlyOnlineUsers?.toString() ?: "Unavailable"),
                    "5. Active Multiplayer Matches" to (serverMetrics?.activeMultiplayerMatches?.toString() ?: "Unavailable"),
                    "6. Peak Simultaneous Connections" to (serverMetrics?.peakSimultaneousConnections?.toString() ?: "Unavailable"),
                    "7. Database Storage Usage" to (serverMetrics?.databaseStorageBytes?.let { "${"%.2f".format(it / (1024.0 * 1024.0))} MB" } ?: "Unavailable"),
                    "8. Monthly Bandwidth Usage" to "Project: Unavailable via SQL | This Device: ${"%.3f".format(deviceEgressMb)} MB",
                    "9. Realtime Message Usage" to "Project: Unavailable via SQL | This Device: ${clientUsage.realtimeMessagesCount} msgs (WS: ${if (rtActive) "ON" else "IDLE"})",
                    "10. API Request Count" to "Project: Unavailable via SQL | This Device: ${clientUsage.apiCallsCount} calls",
                    "11. Cache Hit Percentage" to "This Device: $cacheHitPercent (${clientUsage.cacheHitsCount} hits)",
                    "12. Failed Matchmaking Requests" to (serverMetrics?.failedMatchmakingRequests?.toString() ?: "Unavailable"),
                    "13. Authentication Failures" to (serverMetrics?.authenticationFailures?.let { "$it (client telemetry; GoTrue logs on Dashboard)" } ?: "Unavailable"),
                    "14. Database Errors / Rate Limits" to (serverMetrics?.databaseErrors?.toString() ?: "Unavailable"),
                    "15. Current Backend Status" to backendStatus
                )

                items(rows.size) { i ->
                    val (label, value) = rows[i]
                    val isUnavailable = value.startsWith("Unavailable")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(label, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.weight(0.52f))
                        Text(
                            text = value,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (isUnavailable) Color(0xFFFF9F1C) else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(0.48f)
                        )
                    }
                }
            }

            // =====================================================================
            // ADMIN SETTINGS (backend-verified administrators only)
            // "Backend Usage & Free-Plan Monitor" was moved here from the normal
            // player's Profile & Settings screen.
            // =====================================================================
            if (isAdmin == true && adminTab == TAB_SETTINGS) {
                item {
                    Text("Admin Settings", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                }

                item {
                    Card(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Backend Usage & Free-Plan Monitor", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                            Text(
                                "This Device — locally tracked counters (NOT official Supabase billing usage)",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFFFF9F1C)
                            )
                            Text(
                                "Month: ${clientUsage.monthKey} • Realtime WS: ${if (rtActive) "ACTIVE (${clientUsage.activeRealtimeConnections} conn)" else "IDLE (0 conn)"}",
                                fontSize = 12.sp,
                                color = if (rtActive) Color(0xFF06D6A0) else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                "Egress: ${"%.3f".format(deviceEgressMb)} MB • API Calls: ${clientUsage.apiCallsCount} • " +
                                    "Auth Calls: ${clientUsage.authCallsCount} • Cache Hits Saved: ${clientUsage.cacheHitsCount}",
                                fontSize = 12.sp
                            )
                            Text(
                                "Realtime: ${clientUsage.realtimeMessagesCount} msgs • " +
                                    "${clientUsage.realtimeConnectionsOpened} WS connections opened this month • " +
                                    "${clientUsage.activeRealtimeConnections} active now",
                                fontSize = 12.sp
                            )
                            Text(
                                "Cache Hit Ratio: $cacheHitPercent (reads avoided on this device)",
                                fontSize = 12.sp
                            )
                            clientUsage.warningMessage?.let { warn ->
                                Text(
                                    text = "⚠ $warn",
                                    color = Color(0xFFFF9F1C),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp
                                )
                            }

                            HorizontalDivider()
                            Text("Warning Thresholds (app-side alerts)", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedTextField(
                                    value = egressWarnMb,
                                    onValueChange = { egressWarnMb = it.filter { c -> c.isDigit() } },
                                    label = { Text("Egress Warn (MB)") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = apiBudgetWarn,
                                    onValueChange = { apiBudgetWarn = it.filter { c -> c.isDigit() } },
                                    label = { Text("API Warn Count") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(onClick = {
                                    scope.launch {
                                        vm.repo.updateSettings {
                                            it.copy(
                                                egressWarningMb = egressWarnMb.toIntOrNull()?.coerceIn(100, 5120) ?: 4096,
                                                apiBudgetWarningCount = apiBudgetWarn.toIntOrNull()?.coerceIn(50, 50_000) ?: 500
                                            )
                                        }
                                        settingsMessage = "Free-plan alert thresholds saved (device: " +
                                            "${egressWarnMb.toIntOrNull()?.coerceIn(100, 5120) ?: 4096} MB egress, " +
                                            "${apiBudgetWarn.toIntOrNull()?.coerceIn(50, 50_000) ?: 500} API calls)."
                                    }
                                }, modifier = Modifier.weight(1f)) { Text("Save Alerts") }
                                OutlinedButton(onClick = {
                                    usageTracker?.resetMonthlyCounters()
                                    settingsMessage = "Locally tracked counters for ${clientUsage.monthKey} were reset on this device. " +
                                        "No player data, XP, coins or Supabase records were touched."
                                }, modifier = Modifier.weight(1f)) {
                                    Text("Reset Counters")
                                }
                            }
                            settingsMessage?.let { msg ->
                                Text(msg, fontSize = 12.sp, color = Color(0xFF06D6A0), fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }

                item {
                    Card(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Where each number comes from", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                            Text(
                                "OFFICIAL SUPABASE (backend-verified, read via the admin-only RPC " +
                                    "`get_admin_dashboard_metrics`):",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF4CC9F0)
                            )
                            Text(
                                "• Total registered users, DAU, MAU, currently online users\n" +
                                    "• Active multiplayer matches\n" +
                                    "• Peak simultaneous connections (public.backend_connection_peaks)\n" +
                                    "• Database storage (pg_database_size)\n" +
                                    "• Auth failures, matchmaking failures, DB errors / rate limits " +
                                    "(public.backend_telemetry_events)",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                "LOCALLY TRACKED ON THIS DEVICE ONLY (counted by the app, never presented as billing usage):",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFFFF9F1C)
                            )
                            Text(
                                "• Egress bytes sent/received by this install\n" +
                                    "• API + auth request counts made by this install\n" +
                                    "• Realtime WebSocket connections opened / active and messages exchanged\n" +
                                    "• Cache hits (Supabase reads avoided by the TTL cache)",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                "NOT AVAILABLE FROM THE ANDROID APP AT ALL:",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFFFF6B6B)
                            )
                            Text(
                                "Project-wide bandwidth/egress, total API request counts, Realtime message totals and " +
                                    "billing usage are only published by the Supabase Dashboard (Reports and " +
                                    "Settings → Usage & Billing) and the Supabase Management API, which needs a personal " +
                                    "access token. Such a token — and the service_role key — must never be shipped " +
                                    "inside an Android app, so those values are shown as \"Unavailable\" rather than " +
                                    "estimated.",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                item {
                    Card(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Emergency Backend Configuration", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                            Text(
                                "Administrator only. The app normally uses the Supabase project URL and anon public " +
                                    "key compiled in from the build secrets, so players are never asked for backend " +
                                    "configuration. Use this only to point a test build at another project.",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            val urlFieldError = auth.urlError
                            val keyFieldError = auth.keyError
                            OutlinedTextField(
                                value = customUrl,
                                onValueChange = { customUrl = it },
                                label = { Text("Supabase Project URL") },
                                singleLine = true,
                                isError = urlFieldError != null,
                                supportingText = if (urlFieldError != null) {
                                    { Text(urlFieldError, color = Color(0xFFFF6B6B), fontSize = 11.sp) }
                                } else {
                                    { Text("Format: https://PROJECT_REF.supabase.co — never append /rest/v1 or /auth/v1.", fontSize = 11.sp) }
                                },
                                enabled = !auth.busy,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = customKey,
                                onValueChange = { customKey = it },
                                label = { Text("Supabase Anon Public Key") },
                                singleLine = true,
                                isError = keyFieldError != null,
                                supportingText = if (keyFieldError != null) {
                                    { Text(keyFieldError, color = Color(0xFFFF6B6B), fontSize = 11.sp) }
                                } else {
                                    null
                                },
                                enabled = !auth.busy,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                "A service_role / secret key must never be entered here or shipped in the APK.",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFFFF9F1C)
                            )
                            Button(
                                onClick = {
                                    vm.applyBackendConfig(customUrl, customKey)
                                    settingsMessage = null
                                },
                                enabled = !auth.busy,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (auth.busy && auth.busyLabel == "Apply Backend Config") {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(15.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.onPrimary
                                        )
                                        Text("Applying…")
                                    }
                                } else {
                                    Text("Apply Backend Config")
                                }
                            }
                            auth.error?.let { err ->
                                Text(err, fontSize = 12.sp, color = Color(0xFFFF6B6B), fontWeight = FontWeight.SemiBold)
                            }
                            if (auth.busy && auth.busyLabel == "Apply Backend Config") {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }

                item {
                    Card(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Official Supabase usage (admin RPC)", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                            AdminSettingRow(
                                "Database storage",
                                serverMetrics?.databaseStorageBytes?.let { "${"%.2f".format(it / (1024.0 * 1024.0))} MB of 500 MB" }
                                    ?: "Unavailable"
                            )
                            AdminSettingRow(
                                "Monthly active users",
                                serverMetrics?.monthlyActiveUsers?.let { "$it of 50,000" } ?: "Unavailable"
                            )
                            AdminSettingRow(
                                "Peak simultaneous connections",
                                serverMetrics?.peakSimultaneousConnections?.let { "$it of 200" } ?: "Unavailable"
                            )
                            AdminSettingRow("Total registered users", serverMetrics?.totalRegisteredUsers?.toString() ?: "Unavailable")
                            AdminSettingRow("Currently online", serverMetrics?.currentlyOnlineUsers?.toString() ?: "Unavailable")
                            AdminSettingRow("Auth failures (window)", serverMetrics?.authenticationFailures?.toString() ?: "Unavailable")
                            AdminSettingRow("DB errors / rate limits", serverMetrics?.databaseErrors?.toString() ?: "Unavailable")
                            AdminSettingRow("Project-wide bandwidth", "Unavailable (Supabase Dashboard only)")
                            AdminSettingRow("Project-wide API requests", "Unavailable (Supabase Dashboard only)")
                            AdminSettingRow("Last server sync", lastSyncLabel)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AdminPortalTab(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, fontWeight = FontWeight.Bold) },
        modifier = modifier
    )
}

@Composable
private fun AdminSettingRow(label: String, value: String) {
    val unavailable = value.startsWith("Unavailable")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            .padding(horizontal = 12.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(0.55f))
        Text(
            text = value,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            color = if (unavailable) Color(0xFFFF9F1C) else MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(0.45f)
        )
    }
}

@Composable
private fun FreePlanBar(title: String, subtitle: String, progress: Float) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(4.dp)),
            color = if (progress >= 0.8f) Color(0xFFFF6B6B) else Color(0xFF06D6A0)
        )
    }
}

@Composable
private fun AdminUsageBarChart(series: List<AdminDailySeriesPoint>) {
    val maxVal = (series.maxOfOrNull { maxOf(it.dau, it.matches) } ?: 1).coerceAtLeast(1)
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(140.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF0E1633))
            .padding(12.dp)
    ) {
        val count = series.size.coerceAtLeast(1)
        val groupW = size.width / count
        val barW = (groupW * 0.34f).coerceAtLeast(4f)
        series.forEachIndexed { idx, pt ->
            val x = idx * groupW + groupW * 0.14f
            val dauH = (pt.dau.toFloat() / maxVal) * size.height
            val matchH = (pt.matches.toFloat() / maxVal) * size.height
            drawRect(
                color = Color(0xFF4CC9F0),
                topLeft = Offset(x, size.height - dauH),
                size = Size(barW, dauH)
            )
            drawRect(
                color = Color(0xFF06D6A0),
                topLeft = Offset(x + barW + 3f, size.height - matchH),
                size = Size(barW, matchH)
            )
        }
    }
    Text("Cyan: DAU • Emerald: Active/Started Matches", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun buildExportReport(
    backendStatus: String,
    selectedDays: Int,
    lastSync: String,
    server: AdminDashboardMetricsDto?,
    client: BackendUsageSnapshot,
    cacheHitPercent: String
): String {
    val egressMb = "%.3f".format(client.egressBytes / (1024.0 * 1024.0))
    return buildString {
        appendLine("# TABLE MASTER 25 — Admin Backend Monitoring Report")
        appendLine("Window: Last $selectedDays day(s)")
        appendLine("Status: $backendStatus")
        appendLine("Last Sync: $lastSync")
        appendLine()
        appendLine("## Server Metrics (Supabase PostgreSQL, admin-only RPC)")
        appendLine("- Total Registered Users: ${server?.totalRegisteredUsers ?: "Unavailable"}")
        appendLine("- Daily Active Users: ${server?.dailyActiveUsers ?: "Unavailable"}")
        appendLine("- Monthly Active Users: ${server?.monthlyActiveUsers ?: "Unavailable"}")
        appendLine("- Currently Online Users: ${server?.currentlyOnlineUsers ?: "Unavailable"}")
        appendLine("- Active Multiplayer Matches: ${server?.activeMultiplayerMatches ?: "Unavailable"}")
        appendLine("- Peak Simultaneous Connections: ${server?.peakSimultaneousConnections ?: "Unavailable"}")
        appendLine("- Database Storage Bytes: ${server?.databaseStorageBytes ?: "Unavailable"}")
        appendLine("- Failed Matchmaking Requests: ${server?.failedMatchmakingRequests ?: "Unavailable"}")
        appendLine("- Authentication Failures: ${server?.authenticationFailures ?: "Unavailable"}")
        appendLine("- Database Errors: ${server?.databaseErrors ?: "Unavailable"}")
        appendLine()
        appendLine("## Client Device Telemetry — locally tracked, NOT official Supabase billing (${client.monthKey})")
        appendLine("- Device Egress: $egressMb MB (Project-wide total: Unavailable via SQL)")
        appendLine("- API Request Count: ${client.apiCallsCount}")
        appendLine("- Auth Request Count: ${client.authCallsCount}")
        appendLine("- Cache Hit Percentage: $cacheHitPercent (${client.cacheHitsCount} hits)")
        appendLine("- Realtime Messages: ${client.realtimeMessagesCount}")
        appendLine("- Realtime WS Connections Opened: ${client.realtimeConnectionsOpened}")
        appendLine("- Realtime WS Connections Active: ${client.activeRealtimeConnections}")
    }
}
