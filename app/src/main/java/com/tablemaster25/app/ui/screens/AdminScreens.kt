package com.tablemaster25.app.ui.screens

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tablemaster25.app.data.remote.AdminDashboardMetricsDto
import com.tablemaster25.app.data.remote.AdminMatchDto
import com.tablemaster25.app.data.remote.AdminTableStatDto
import com.tablemaster25.app.data.remote.AdminUserDto
import com.tablemaster25.app.data.remote.BackendUsageSnapshot
import com.tablemaster25.app.data.remote.SupabaseClient
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.AuthState
import com.tablemaster25.app.ui.MainUiState
import com.tablemaster25.app.ui.NavigationPolicy
import com.tablemaster25.app.ui.components.GameTopBar
import com.tablemaster25.app.ui.components.GradientActionCard
import com.tablemaster25.app.ui.components.MathyBanner
import com.tablemaster25.app.ui.components.MathyMood
import kotlinx.coroutines.launch

/**
 * Wraps every admin screen: the content is only composed for accounts whose admin role was
 * verified against the backend in this session. The database independently re-checks the role
 * on every admin RPC, so this is defence in depth rather than the only barrier.
 */
@Composable
fun AdminGate(
    auth: AuthState,
    onBack: () -> Unit,
    content: @Composable () -> Unit
) {
    if (NavigationPolicy.canAccessAdmin(auth)) {
        content()
    } else {
        AccessDeniedScreen(reason = NavigationPolicy.adminDenialReason(auth), onBack = onBack)
    }
}

@Composable
fun AdminDashboardScreen(
    state: MainUiState,
    auth: AuthState,
    vm: AppViewModel,
    onNavigate: (String) -> Unit,
    onBack: () -> Unit
) {
    AdminGate(auth = auth, onBack = onBack) {
        val backend = vm.repo.backend
        var roleCheckMessage by remember { mutableStateOf("Verifying admin role with backend…") }
        // Re-verify the role every time the panel is opened — a revoked role is caught immediately.
        LaunchedEffect(Unit) { vm.refreshRole() }
        LaunchedEffect(auth.userId, auth.isAdmin, auth.roleVerified) {
            roleCheckMessage = if (auth.roleVerified && auth.isAdmin) {
                "Admin role verified by backend for ${auth.email.ifBlank { "this account" }}."
            } else {
                "Verifying admin role with backend…"
            }
        }

        Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            GameTopBar(title = "Admin Panel", onBack = onBack)
            LazyColumn(
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                item {
                    MathyBanner(
                        message = roleCheckMessage,
                        mood = MathyMood.CELEBRATE,
                        skinId = state.profile.robotSkinId
                    )
                }
                item {
                    Card(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Signed in as admin", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                            Text(auth.email, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                            Text(
                                text = buildString {
                                    append("Backend: ")
                                    append(if (backend.isConfigured) "connected" else "NOT CONFIGURED for this build")
                                    if (backend.usesAdminBackendOverride) append(" (admin emergency override active)")
                                },
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                item {
                    Text(
                        "ADMIN TOOLS",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                val tiles = listOf(
                    AdminTile("Database Monitoring", "15 live backend & provider metrics", Icons.Default.Dns, listOf(Color(0xFF0E7490), Color(0xFF22D3EE)), AppRoute.AdminMonitoring.route),
                    AdminTile("User Management", "Accounts: search, grant or revoke admin", Icons.Default.People, listOf(Color(0xFF9F1239), Color(0xFFFB7185)), AppRoute.AdminUsers.route),
                    AdminTile("Player Management", "Player profiles: level, XP, activity", Icons.Default.Face, listOf(Color(0xFF0F766E), Color(0xFF34D399)), AppRoute.AdminPlayers.route),
                    AdminTile("Game Management", "Per-table accuracy & recent matches", Icons.Default.SportsEsports, listOf(Color(0xFF7C3AED), Color(0xFFA78BFA)), AppRoute.AdminGames.route),
                    AdminTile("Admin Reports", "Generate & share backend report", Icons.Default.Assessment, listOf(Color(0xFFB45309), Color(0xFFFBBF24)), AppRoute.AdminReports.route),
                    AdminTile("Admin Settings", "Backend status & emergency override", Icons.Default.AdminPanelSettings, listOf(Color(0xFF334155), Color(0xFF64748B)), AppRoute.AdminSettings.route)
                )
                items(tiles.chunked(2)) { pair ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        pair.forEach { tile ->
                            GradientActionCard(
                                title = tile.title,
                                subtitle = tile.subtitle,
                                icon = tile.icon,
                                colors = tile.colors,
                                onClick = { onNavigate(tile.route) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

private data class AdminTile(
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val colors: List<Color>,
    val route: String
)

@Composable
fun AdminUsersScreen(
    state: MainUiState,
    auth: AuthState,
    vm: AppViewModel,
    onBack: () -> Unit
) {
    AdminGate(auth = auth, onBack = onBack) {
        val scope = rememberCoroutineScope()
        val backend = vm.repo.backend
        var search by remember { mutableStateOf("") }
        var users by remember { mutableStateOf<List<AdminUserDto>>(emptyList()) }
        var loading by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf<String?>(null) }

        suspend fun load() {
            loading = true
            message = null
            backend.adminListUsers(limit = 100, offset = 0, search = search)
                .onSuccess { users = it }
                .onFailure { message = it.message ?: "Failed to load users" }
            loading = false
        }

        LaunchedEffect(Unit) { load() }

        Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            GameTopBar(
                title = "User Management",
                onBack = onBack,
                trailing = {
                    IconButton(onClick = { scope.launch { load() } }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                    }
                }
            )
            Column(modifier = Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    label = { Text("Search email or player code") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { scope.launch { load() } }, enabled = !loading) { Text("Search") }
                    TextButton(onClick = { search = ""; scope.launch { load() } }) { Text("Show all") }
                }
                if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                message?.let {
                    Text(it, color = Color(0xFFFF6B6B), fontSize = 12.sp)
                }
                Text("${users.size} account(s) • roles are changed server-side and re-checked", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(8.dp))
            LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(users, key = { it.id }) { u ->
                    val isSelf = u.id == auth.userId
                    Card(shape = RoundedCornerShape(16.dp)) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(u.displayName, fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(u.email.ifBlank { "—" }, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text("${u.playerCode} • Lv ${u.level} • ${u.totalQuestions} Qs", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                val adminBadge = u.role == "admin"
                                Text(
                                    text = u.role.uppercase(),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Color.White,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (adminBadge) Color(0xFFE11D48) else Color(0xFF475569))
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                            if (isSelf) {
                                Text("This is your own admin account — role changes are blocked for safety.", fontSize = 11.sp, color = Color(0xFFFF9F1C))
                            } else {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (u.role != "admin") {
                                        Button(
                                            enabled = !loading,
                                            onClick = {
                                                scope.launch {
                                                    loading = true
                                                    backend.adminSetUserRole(u.id, "admin")
                                                        .onSuccess { load() }
                                                        .onFailure { message = it.message; loading = false }
                                                }
                                            }
                                        ) { Text("Grant admin") }
                                    } else {
                                        OutlinedButton(
                                            enabled = !loading,
                                            onClick = {
                                                scope.launch {
                                                    loading = true
                                                    backend.adminSetUserRole(u.id, "player")
                                                        .onSuccess { load() }
                                                        .onFailure { message = it.message; loading = false }
                                                }
                                            }
                                        ) { Text("Revoke admin") }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * PLAYER MANAGEMENT — read-only view of the player dimension (profile + progress) of the same
 * audited admin RPC `admin_list_users` (migration 006; admin-only via is_current_user_admin()).
 * Account/role changes live in User Management; nothing here writes to the backend.
 */
@Composable
fun AdminPlayersScreen(
    state: MainUiState,
    auth: AuthState,
    vm: AppViewModel,
    onBack: () -> Unit
) {
    AdminGate(auth = auth, onBack = onBack) {
        val scope = rememberCoroutineScope()
        val backend = vm.repo.backend
        var search by remember { mutableStateOf("") }
        var users by remember { mutableStateOf<List<AdminUserDto>>(emptyList()) }
        var loading by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf<String?>(null) }
        var sortByXp by remember { mutableStateOf(true) }

        suspend fun load() {
            loading = true
            message = null
            backend.adminListUsers(limit = 200, offset = 0, search = search)
                .onSuccess { users = it }
                .onFailure { message = it.message ?: "Failed to load players" }
            loading = false
        }

        LaunchedEffect(Unit) { load() }

        val sorted = remember(users, sortByXp) {
            if (sortByXp) users.sortedByDescending { it.totalXp } else users.sortedByDescending { it.level }
        }
        val totalXp = users.sumOf { it.totalXp }
        val totalQuestions = users.sumOf { it.totalQuestions }

        Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            GameTopBar(
                title = "Player Management",
                onBack = onBack,
                trailing = {
                    IconButton(onClick = { scope.launch { load() } }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                    }
                }
            )
            Column(modifier = Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    label = { Text("Search player name or code") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { scope.launch { load() } }, enabled = !loading) { Text("Search") }
                    TextButton(onClick = { search = ""; scope.launch { load() } }) { Text("Show all") }
                    TextButton(onClick = { sortByXp = !sortByXp }) { Text(if (sortByXp) "Sort: XP" else "Sort: Level") }
                }
                if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                message?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 12.sp) }
                Text(
                    "${users.size} player(s) • $totalXp XP • $totalQuestions questions answered (read-only)",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(8.dp))
            LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(sorted, key = { it.id }) { u ->
                    Card(shape = RoundedCornerShape(16.dp)) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(u.displayName, fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${u.playerCode}${if (u.email.isNotBlank()) " • ${u.email}" else ""}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text(
                                    text = "Lv ${u.level}",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Color.White,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color(0xFF0F766E))
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                            Text("${u.totalXp} XP • ${u.totalQuestions} questions", fontSize = 12.sp, color = Color(0xFF06D6A0), fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "Last seen " + u.lastSeenAt.take(16).replace('T', ' ') + " • Joined " + u.createdAt.take(10),
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun AdminGamesScreen(
    state: MainUiState,
    auth: AuthState,
    vm: AppViewModel,
    onBack: () -> Unit
) {
    AdminGate(auth = auth, onBack = onBack) {
        val scope = rememberCoroutineScope()
        val backend = vm.repo.backend
        var stats by remember { mutableStateOf<List<AdminTableStatDto>>(emptyList()) }
        var matches by remember { mutableStateOf<List<AdminMatchDto>>(emptyList()) }
        var loading by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf<String?>(null) }

        suspend fun load() {
            loading = true
            message = null
            backend.adminGameStats()
                .onSuccess { stats = it }
                .onFailure { message = it.message ?: "Failed to load game statistics" }
            backend.adminListRecentMatches(limit = 30)
                .onSuccess { matches = it }
                .onFailure { message = it.message ?: "Failed to load recent matches" }
            loading = false
        }

        LaunchedEffect(Unit) { load() }

        Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            GameTopBar(
                title = "Game Management",
                onBack = onBack,
                trailing = {
                    IconButton(onClick = { scope.launch { load() } }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                    }
                }
            )
            if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            message?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp)) }
            LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    Text("Per-Table Accuracy (all players)", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                }
                items(stats, key = { it.tableNumber }) { s ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Table ${s.tableNumber}", fontWeight = FontWeight.Bold, modifier = Modifier.weight(0.3f))
                        LinearProgressIndicator(
                            progress = { s.accuracyPercent / 100f },
                            modifier = Modifier.weight(0.4f).height(8.dp).clip(RoundedCornerShape(4.dp)),
                            color = if (s.accuracyPercent < 80) Color(0xFFFF9F1C) else Color(0xFF06D6A0)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text("${s.accuracyPercent}% • ${s.correct}/${s.attempts}", fontSize = 11.sp, modifier = Modifier.weight(0.3f))
                    }
                }
                item {
                    Text("Recent Multiplayer Matches", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                }
                if (matches.isEmpty()) {
                    item { Text("No multiplayer matches recorded yet.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                items(matches, key = { it.id }) { m ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${m.mode} • ${m.playerCount} players • ${m.answersSubmitted} answers", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                            Text("started ${m.startedAt.take(19).replace('T', ' ')}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            m.status,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (m.status == "ACTIVE") Color(0xFF059669) else Color(0xFF475569))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun AdminReportsScreen(
    state: MainUiState,
    auth: AuthState,
    vm: AppViewModel,
    onBack: () -> Unit
) {
    AdminGate(auth = auth, onBack = onBack) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val backend = vm.repo.backend
        val usageTracker = (backend as? SupabaseClient)?.usageTracker
        val clientUsage by (usageTracker?.snapshot ?: kotlinx.coroutines.flow.MutableStateFlow(BackendUsageSnapshot())).collectAsState()
        var days by remember { mutableIntStateOf(30) }
        var metrics by remember { mutableStateOf<AdminDashboardMetricsDto?>(null) }
        var loading by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var syncedAt by remember { mutableStateOf("Not yet synced") }

        suspend fun load() {
            loading = true
            error = null
            backend.fetchAdminDashboardMetrics(days)
                .onSuccess { metrics = it; syncedAt = it.syncedAt.ifBlank { "now" } }
                .onFailure { error = it.message ?: "Failed to load admin metrics" }
            loading = false
        }

        LaunchedEffect(days) { load() }

        val cacheDenom = clientUsage.cacheHitsCount + clientUsage.apiCallsCount
        val cacheHitPercent = if (cacheDenom == 0L) "Unavailable (0 requests)" else "${(clientUsage.cacheHitsCount * 100 / cacheDenom)}%"
        val report = buildAdminExportReport(
            backendStatus = if (metrics != null) "HEALTHY" else "UNAVAILABLE",
            selectedDays = days,
            lastSync = syncedAt,
            server = metrics,
            client = clientUsage,
            cacheHitPercent = cacheHitPercent
        )

        Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            GameTopBar(
                title = "Admin Reports",
                onBack = onBack,
                trailing = {
                    IconButton(onClick = { scope.launch { load() } }) { Icon(Icons.Default.Refresh, contentDescription = "Refresh") }
                    IconButton(onClick = {
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "TABLE MASTER 25 Admin Backend Report")
                            putExtra(Intent.EXTRA_TEXT, report)
                        }
                        context.startActivity(Intent.createChooser(shareIntent, "Export Admin Report"))
                    }) { Icon(Icons.Default.Share, contentDescription = "Export Report") }
                }
            )
            if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Column(modifier = Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    listOf(1 to "Today", 7 to "7 Days", 30 to "30 Days").forEach { (d, label) ->
                        FilterChip(
                            selected = days == d,
                            onClick = { days = d },
                            label = { Text(label) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                error?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 12.sp) }
                Text("Last sync: $syncedAt", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(8.dp))
            LazyColumn(contentPadding = PaddingValues(16.dp)) {
                item {
                    Card(shape = RoundedCornerShape(16.dp)) {
                        Text(
                            text = report,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun AdminSettingsScreen(
    state: MainUiState,
    auth: AuthState,
    vm: AppViewModel,
    onOpenMonitoring: () -> Unit,
    onBack: () -> Unit
) {
    AdminGate(auth = auth, onBack = onBack) {
        val backend = vm.repo.backend
        val supabase = backend as? SupabaseClient
        var overrideUrl by remember { mutableStateOf(if (backend.usesAdminBackendOverride) (supabase?.activeUrl ?: "") else "") }
        var overrideKey by remember { mutableStateOf("") }
        var message by remember { mutableStateOf<String?>(null) }
        var isError by remember { mutableStateOf(false) }

        val buildUrl = com.tablemaster25.app.BuildConfig.SUPABASE_URL
        val anonPreview = (supabase?.activeAnonKey ?: "").let { key ->
            when {
                key.isBlank() -> "NOT SET"
                key.length <= 12 -> "${key.take(4)}…"
                else -> "${key.take(8)}…${key.takeLast(4)}"
            }
        }

        Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            GameTopBar(title = "Admin Settings", onBack = onBack)
            LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    MathyBanner(
                        message = "Visible to backend-verified admins only. Normal players never see backend configuration.",
                        mood = MathyMood.THINKING,
                        skinId = state.profile.robotSkinId
                    )
                }
                item {
                    Card(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Backend Status", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                            Text("Build-time project URL: ${buildUrl.ifBlank { "NOT SET (rebuild via GitHub Actions with SUPABASE_URL secret)" }}", fontSize = 12.sp)
                            Text("Build-time anon key: $anonPreview", fontSize = 12.sp)
                            Text("Active URL: ${supabase?.activeUrl ?: buildUrl}", fontSize = 12.sp)
                            Text(
                                text = if (backend.usesAdminBackendOverride) "Emergency override: ACTIVE" else "Emergency override: not active",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (backend.usesAdminBackendOverride) Color(0xFFFF9F1C) else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text("Session: ${if (backend.isSignedIn()) "signed in as ${auth.email}" else "not signed in"}", fontSize = 12.sp)
                        }
                    }
                }
                item {
                    Card(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Emergency Backend Configuration (admin only)", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                            Text(
                                "Only for maintenance on THIS device. Overrides the build-time endpoint after the backend verified your admin role. Never enter the service_role / secret key.",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedTextField(
                                value = overrideUrl,
                                onValueChange = { overrideUrl = it },
                                label = { Text("Supabase Project URL") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = overrideKey,
                                onValueChange = { overrideKey = it },
                                label = { Text("Supabase Anon Public Key (optional, keeps current)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    try {
                                        val key = overrideKey.trim().ifBlank { supabase?.activeAnonKey ?: "" }
                                        backend.storeAdminBackendOverride(overrideUrl, key)
                                        message = "Override applied on this device."
                                        isError = false
                                        overrideKey = ""
                                    } catch (e: Exception) {
                                        message = e.message ?: "Invalid override"
                                        isError = true
                                    }
                                }) { Text("Apply Override") }
                                OutlinedButton(onClick = {
                                    backend.clearAdminBackendOverride()
                                    overrideUrl = ""
                                    overrideKey = ""
                                    message = "Override cleared — using build-time backend."
                                    isError = false
                                }) { Text("Clear Override") }
                            }
                            message?.let {
                                Text(it, fontSize = 12.sp, color = if (isError) Color(0xFFFF6B6B) else Color(0xFF06D6A0), fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
                item {
                    OutlinedButton(onClick = onOpenMonitoring, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Storage, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Open Database Monitoring (15 Metrics)")
                    }
                }
            }
        }
    }
}

/** Plain-text admin report shared by the Reports screen and the Monitoring screen. */
fun buildAdminExportReport(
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
        appendLine("## Server Metrics (Supabase PostgreSQL)")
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
        appendLine("## Client Device Telemetry (${client.monthKey})")
        appendLine("- Device Egress: $egressMb MB (Project-wide total: Unavailable via SQL)")
        appendLine("- API Request Count: ${client.apiCallsCount}")
        appendLine("- Cache Hit Percentage: $cacheHitPercent (${client.cacheHitsCount} hits)")
        appendLine("- Realtime Messages: ${client.realtimeMessagesCount}")
    }
}
