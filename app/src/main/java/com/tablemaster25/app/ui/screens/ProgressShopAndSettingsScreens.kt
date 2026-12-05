package com.tablemaster25.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tablemaster25.app.data.remote.BackendUsageSnapshot
import com.tablemaster25.app.data.remote.SupabaseClient
import com.tablemaster25.app.domain.model.GameCatalog
import com.tablemaster25.app.domain.model.MasteryStatus
import com.tablemaster25.app.domain.model.SpacedRepetitionScheduler
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.MainUiState
import com.tablemaster25.app.ui.components.GameTopBar
import com.tablemaster25.app.ui.components.MathyBanner
import com.tablemaster25.app.ui.components.MathyMood
import kotlinx.coroutines.launch

@Composable
fun MyProgressScreen(
    state: MainUiState,
    onOpenDailyMission: () -> Unit,
    onBack: () -> Unit
) {
    val report = state.smartReport
    var pinInput by remember { mutableStateOf("") }
    var parentUnlocked by remember { mutableStateOf(false) }

    val masteredCount = state.tables.count {
        SpacedRepetitionScheduler.evaluateStatus(
            it.basicPassed, it.randomPassed, it.reversePassed, it.timedPassed,
            it.finalExamAccuracy, it.nextReviewDueMillis, it.accuracyPercent
        ) == MasteryStatus.MASTERED
    }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        GameTopBar(title = "Smart Progress & Parent View", onBack = onBack)

        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                MathyBanner(report.recommendedFocusMessage, MathyMood.THINKING, state.profile.robotSkinId)
            }

            // Smart Learning AI Diagnostics
            item {
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Smart Learning AI Diagnostics", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                        Text("Overall Accuracy: ${report.overallAccuracyPercent}% • Avg Speed: ${report.averageResponseMs} ms")
                        Text("Weak Tables (<80%): ${report.weakTables.joinToString().ifEmpty { "None!" }}")
                        Text("Due for Spaced Revision: ${report.revisionDueTables.joinToString().ifEmpty { "All up to date" }}")
                        Text("Frequent Mistakes: ${report.frequentMistakeFacts.joinToString().ifEmpty { "None yet" }}")
                        Spacer(Modifier.height(6.dp))
                        Button(onClick = onOpenDailyMission, modifier = Modifier.fillMaxWidth()) {
                            Text("Launch Personalized AI Revision")
                        }
                    }
                }
            }

            // 1..25 Heatmap
            item {
                Text("Tables 1–25 Mastery Heatmap", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                Spacer(Modifier.height(6.dp))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.tables.chunked(5).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            row.forEach { t ->
                                val status = SpacedRepetitionScheduler.evaluateStatus(
                                    t.basicPassed, t.randomPassed, t.reversePassed, t.timedPassed,
                                    t.finalExamAccuracy, t.nextReviewDueMillis, t.accuracyPercent
                                )
                                val bg = when (status) {
                                    MasteryStatus.MASTERED -> Color(0xFF06D6A0)
                                    MasteryStatus.NEEDS_REVISION -> Color(0xFFFF9F1C)
                                    MasteryStatus.IN_PROGRESS -> Color(0xFF4CC9F0)
                                    MasteryStatus.NOT_STARTED -> MaterialTheme.colorScheme.surface
                                }
                                Column(
                                    modifier = Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(bg.copy(alpha = 0.22f)).padding(8.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text("${t.tableNumber}", fontWeight = FontWeight.ExtraBold, color = bg)
                                    Text("${t.accuracyPercent}%", fontSize = 10.sp)
                                }
                            }
                        }
                    }
                }
            }

            // Learning Certificate Card
            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.border(2.dp, Color(0xFFFFD166), RoundedCornerShape(20.dp))
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text("🎓 CERTIFICATE OF ACHIEVEMENT", fontWeight = FontWeight.ExtraBold, color = Color(0xFFFFD166))
                        Text("Awarded to ${state.profile.displayName}", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Text("$masteredCount / 25 Tables Mastered • Level ${state.profile.level}", fontSize = 13.sp)
                        Text("Accuracy: ${report.overallAccuracyPercent}% • Longest Streak: ${state.profile.longestStreak} days", fontSize = 12.sp)
                    }
                }
            }

            // Parent Dashboard (PIN protected)
            item {
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Parent Dashboard", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                        if (!parentUnlocked) {
                            Text("Enter Parent PIN (default: 1234) to inspect study analytics.", fontSize = 12.sp)
                            OutlinedTextField(
                                value = pinInput,
                                onValueChange = { pinInput = it },
                                label = { Text("Parent PIN") },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(onClick = {
                                if (pinInput == state.profile.parentPin) parentUnlocked = true
                            }) { Text("Unlock Parent Summary") }
                        } else {
                            Text("• Total Questions Solved: ${state.profile.totalQuestionsAnswered}")
                            Text("• Correct Answers: ${state.profile.totalCorrectAnswers}")
                            Text("• Current Daily Target: ${state.profile.dailyTargetQuestions} questions/day")
                            Text("• Math To Unlock Guard: ${if (state.settings.appLockEnabled) "Enabled" else "Off"}")
                            Text("• Protected Apps Count: ${state.protectedApps.count { it.isProtected }}")
                        }
                    }
                }
            }

            // Recent Practice History
            item {
                Text("Recent Practice History", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
            }
            items(state.history.take(20)) { h ->
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surface).padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("${h.tableNumber} × ${h.multiplier} = ${h.correctAnswer} (${h.modeName})", fontSize = 13.sp)
                    Text(if (h.isCorrect) "✅" else "❌ (${h.userAnswer ?: "-"})", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
fun AchievementsShopScreen(
    state: MainUiState,
    vm: AppViewModel,
    onBack: () -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val inventoryMap = state.inventory.associateBy { it.itemId }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        GameTopBar(title = "Trophies & Skin Shop", onBack = onBack)

        TabRow(selectedTabIndex = selectedTab) {
            Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Achievements (${state.achievements.count { it.unlocked }})") })
            Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Skin Shop 🪙${state.profile.coins}") })
        }

        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (selectedTab == 0) {
                items(state.achievements) { ach ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(if (ach.unlocked) Color(0xFF06D6A0).copy(alpha = 0.16f) else MaterialTheme.colorScheme.surface)
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${if (ach.unlocked) "🏆" else "🔒"} ${ach.title}", fontWeight = FontWeight.Bold)
                            Text(ach.description, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text("+${ach.rewardXp}XP", fontWeight = FontWeight.ExtraBold, color = Color(0xFFFFD166))
                    }
                }
            } else {
                items(GameCatalog.shopItems) { item ->
                    val unlocked = inventoryMap[item.id]?.unlocked == true
                    val equipped = state.profile.avatarId == item.id ||
                        state.profile.robotSkinId == item.id ||
                        state.profile.carSkinId == item.id ||
                        state.profile.themeId == item.id

                    Row(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("[${item.category}] ${item.name}", fontWeight = FontWeight.Bold, color = Color(item.previewHex))
                            Text(item.description, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Button(onClick = { vm.buyOrEquip(item) }) {
                            Text(
                                when {
                                    equipped -> "Equipped"
                                    unlocked -> "Equip"
                                    item.priceDiamonds > 0 && item.priceCoins == 0 -> "💎 ${item.priceDiamonds}"
                                    else -> "🪙 ${item.priceCoins}"
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ProfileSettingsScreen(
    state: MainUiState,
    vm: AppViewModel,
    onOpenAdminMonitor: () -> Unit = {},
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var displayName by remember(state.profile.displayName) { mutableStateOf(state.profile.displayName) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var authStatus by remember {
        mutableStateOf(
            if (vm.repo.supabase.isSignedIn()) "Signed in as ${vm.repo.supabase.getUserEmail()}"
            else if (vm.repo.supabase.isConfigured) "Supabase configured — sign in or create account"
            else "Local Offline Mode (add Supabase URL & Anon Key below for online multiplayer)"
        )
    }
    var customUrl by remember(state.settings.customSupabaseUrl) { mutableStateOf(state.settings.customSupabaseUrl) }
    var customKey by remember(state.settings.customSupabaseAnonKey) { mutableStateOf(state.settings.customSupabaseAnonKey) }
    var egressWarnMb by remember(state.settings.egressWarningMb) { mutableStateOf(state.settings.egressWarningMb.toString()) }
    var apiBudgetWarn by remember(state.settings.apiBudgetWarningCount) { mutableStateOf(state.settings.apiBudgetWarningCount.toString()) }

    val usageTracker = (vm.repo.backend as? SupabaseClient)?.usageTracker
    val usageSnapshot by (usageTracker?.snapshot ?: kotlinx.coroutines.flow.MutableStateFlow(BackendUsageSnapshot())).collectAsState()
    val rtActive by vm.repo.backend.isRealtimeConnected.collectAsState()

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        GameTopBar(title = "Profile & Settings", onBack = onBack)

        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Profile editing
            item {
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Player Profile (${state.profile.playerCode})", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                        OutlinedTextField(
                            value = displayName,
                            onValueChange = { displayName = it },
                            label = { Text("Display Name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(onClick = {
                            scope.launch {
                                vm.repo.updateProfileName(displayName)
                                vm.triggerCelebration("Profile updated!")
                            }
                        }) { Text("Save Name") }
                    }
                }
            }

            // Supabase Account Auth
            item {
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Cloud Account & Sync", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                        Text(authStatus, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                        OutlinedTextField(value = email, onValueChange = { email = it }, label = { Text("Email") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text("Password") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(onClick = {
                                scope.launch {
                                    vm.repo.supabase.signIn(email, password)
                                        .onSuccess {
                                            vm.repo.updateAuthState(email, true)
                                            authStatus = "Signed in as $email"
                                        }
                                        .onFailure { authStatus = it.message ?: "Login failed" }
                                }
                            }, modifier = Modifier.weight(1f)) { Text("Sign In") }

                            OutlinedButton(onClick = {
                                scope.launch {
                                    vm.repo.supabase.signUp(email, password)
                                        .onSuccess {
                                            vm.repo.updateAuthState(email, true)
                                            authStatus = "Account created for $email!"
                                        }
                                        .onFailure { authStatus = it.message ?: "Sign up failed" }
                                }
                            }, modifier = Modifier.weight(1f)) { Text("Sign Up") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            TextButton(onClick = {
                                scope.launch {
                                    vm.repo.supabase.recoverPassword(email)
                                        .onSuccess { authStatus = "Password reset email sent to $email" }
                                        .onFailure { authStatus = it.message ?: "Reset failed" }
                                }
                            }) { Text("Reset Password") }

                            TextButton(onClick = {
                                scope.launch {
                                    vm.repo.syncProgressWithSupabase()
                                        .onSuccess { authStatus = it }
                                        .onFailure { authStatus = it.message ?: "Sync error" }
                                }
                            }) { Text("Sync Now") }

                            if (vm.repo.supabase.isSignedIn()) {
                                TextButton(onClick = {
                                    vm.repo.supabase.clearSession()
                                    scope.launch { vm.repo.updateAuthState("", false) }
                                    authStatus = "Signed out."
                                }) { Text("Logout", color = Color(0xFFFF6B6B)) }
                            }
                        }
                    }
                }
            }

            // Appearance, Language, Audio & Reminders
            item {
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Theme, Language & Audio", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("DARK", "LIGHT", "SYSTEM").forEach { mode ->
                                FilterChip(
                                    selected = state.settings.themeMode == mode,
                                    onClick = { vm.updateThemeMode(mode) },
                                    label = { Text(mode) }
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("en" to "English", "bn" to "বাংলা", "hi" to "हिन्दी").forEach { (code, lbl) ->
                                FilterChip(
                                    selected = state.settings.languageCode == code,
                                    onClick = { vm.changeLanguage(context, code) },
                                    label = { Text(lbl) }
                                )
                            }
                        }
                        SettingSwitch("Sound Effects", state.settings.soundEnabled) { vm.toggleSound(it) }
                        SettingSwitch("Background Music", state.settings.musicEnabled) { vm.toggleMusic(it) }
                        SettingSwitch("Haptic Feedback", state.settings.hapticsEnabled) { vm.toggleHaptics(it) }
                        SettingSwitch("Daily Study Reminders", state.settings.reminderEnabled) { vm.toggleReminders(context, it) }
                    }
                }
            }

            // Runtime Supabase Config (for testing without rebuilding APK)
            item {
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Supabase Backend Configuration (Optional)", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                        OutlinedTextField(value = customUrl, onValueChange = { customUrl = it }, label = { Text("Supabase Project URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = customKey, onValueChange = { customKey = it }, label = { Text("Supabase Anon Public Key") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Button(onClick = {
                            scope.launch {
                                vm.repo.updateSettings { it.copy(customSupabaseUrl = customUrl.trim(), customSupabaseAnonKey = customKey.trim()) }
                                authStatus = "Saved Supabase settings!"
                            }
                        }) { Text("Apply Backend Config") }
                    }
                }
            }

            // Free-Plan Usage Monitor & Configurable Warning Thresholds
            item {
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Backend Usage & Free-Plan Monitor", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                        val egressMb = usageSnapshot.egressBytes / (1024.0 * 1024.0)
                        Text(
                            "Month: ${usageSnapshot.monthKey} • Realtime WS: ${if (rtActive) "ACTIVE" else "IDLE (0 conn)"}",
                            fontSize = 12.sp,
                            color = if (rtActive) Color(0xFF06D6A0) else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "Egress: ${"%.3f".format(egressMb)} MB • API Calls: ${usageSnapshot.apiCallsCount} • Cache Hits Saved: ${usageSnapshot.cacheHitsCount} • RT Msgs: ${usageSnapshot.realtimeMessagesCount}",
                            fontSize = 12.sp
                        )
                        usageSnapshot.warningMessage?.let { warn ->
                            Text(
                                text = "⚠ $warn",
                                color = Color(0xFFFF9F1C),
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp
                            )
                        }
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
                                    authStatus = "Updated Free-Plan monitoring thresholds!"
                                }
                            }, modifier = Modifier.weight(1f)) { Text("Save Alerts") }
                            OutlinedButton(onClick = { usageTracker?.resetMonthlyCounters() }, modifier = Modifier.weight(1f)) {
                                Text("Reset Counters")
                            }
                        }
                        OutlinedButton(
                            onClick = onOpenAdminMonitor,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Open Admin Backend Monitor (15 Metrics)")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, onChanged: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontWeight = FontWeight.SemiBold)
        Switch(checked = checked, onCheckedChange = onChanged)
    }
}
