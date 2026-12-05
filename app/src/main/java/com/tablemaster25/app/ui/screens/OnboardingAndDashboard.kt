package com.tablemaster25.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tablemaster25.app.R
import com.tablemaster25.app.domain.model.GameCatalog
import com.tablemaster25.app.domain.model.MasteryStatus
import com.tablemaster25.app.domain.model.SpacedRepetitionScheduler
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.AuthState
import com.tablemaster25.app.ui.MainUiState
import com.tablemaster25.app.ui.NavigationPolicy
import com.tablemaster25.app.ui.components.*

sealed class AppRoute(val route: String) {
    data object Loading : AppRoute("loading")
    data object Onboarding : AppRoute("onboarding")
    data object Dashboard : AppRoute("dashboard")
    data object LearnTables : AppRoute("learn_tables")
    data object DailyMission : AppRoute("daily_mission")
    data object PlayGames : AppRoute("play_games")
    data class GameSession(val modeId: String) : AppRoute("game_session/$modeId")
    data object PhoneUnlock : AppRoute("phone_unlock")
    data object OnlineCompetition : AppRoute("online_competition")
    data object FriendsChallenge : AppRoute("friends_challenge")
    data object Leaderboard : AppRoute("leaderboard")
    data object MyProgress : AppRoute("my_progress")
    data object AchievementsShop : AppRoute("achievements_shop")
    data object ProfileSettings : AppRoute("profile_settings")
    data object AdminPortal : AppRoute("admin_portal")
    data object AdminDashboard : AppRoute("admin_dashboard")
    data object AdminMonitoring : AppRoute("admin_monitoring")
    data object AdminUsers : AppRoute("admin_users")
    data object AdminPlayers : AppRoute("admin_players")
    data object AdminGames : AppRoute("admin_games")
    data object AdminReports : AppRoute("admin_reports")
    data object AdminSettings : AppRoute("admin_settings")
}

@Composable
fun OnboardingScreen(
    vm: AppViewModel,
    onDone: () -> Unit
) {
    val context = LocalContext.current
    var name by remember { mutableStateOf("") }
    var target by remember { mutableIntStateOf(20) }
    var selectedLang by remember { mutableStateOf("en") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF0D132B), Color(0xFF1A2552), Color(0xFF0D132B))
                )
            )
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Spacer(Modifier.height(12.dp))
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            MathyRobotAvatar(mood = MathyMood.CELEBRATE, size = 120.dp)
            Spacer(Modifier.height(14.dp))
            Text(
                text = "TABLE MASTER 25",
                fontSize = 28.sp,
                fontWeight = FontWeight.ExtraBold,
                color = Color(0xFF4CC9F0)
            )
            Text(
                text = stringResource(R.string.app_tagline),
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFFFFD166)
            )
            Spacer(Modifier.height(14.dp))
            MathyBanner(
                message = "Welcome! I'm MATHY. Together we'll conquer multiplication tables 1 to 25 with games, bosses, and daily quests!",
                mood = MathyMood.HAPPY
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Your Player Name") },
                placeholder = { Text("e.g., Aarav, Ananya, Alex") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Text("Choose Daily Learning Target", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                listOf(10 to "Relaxed (10)", 20 to "Balanced (20)", 30 to "Pro (30)").forEach { (cnt, lbl) ->
                    FilterChip(
                        selected = target == cnt,
                        onClick = { target = cnt },
                        label = { Text(lbl, fontSize = 12.sp) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Text("Language", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                listOf("en" to "English", "bn" to "বাংলা", "hi" to "हिन्दी").forEach { (code, label) ->
                    FilterChip(
                        selected = selectedLang == code,
                        onClick = {
                            selectedLang = code
                            vm.changeLanguage(context, code)
                        },
                        label = { Text(label, fontSize = 12.sp) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        Button(
            onClick = {
                vm.completeOnboarding(name, target)
                onDone()
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            shape = RoundedCornerShape(18.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF06D6A0), contentColor = Color(0xFF051B14))
        ) {
            Text("START ADVENTURE", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
        }
    }
}

@Composable
fun DashboardScreen(
    state: MainUiState,
    auth: AuthState,
    onNavigate: (String) -> Unit
) {
    val profile = state.profile
    val showAdmin = NavigationPolicy.canAccessAdmin(auth)
    val masteredCount = state.tables.count {
        SpacedRepetitionScheduler.evaluateStatus(
            it.basicPassed, it.randomPassed, it.reversePassed, it.timedPassed,
            it.finalExamAccuracy, it.nextReviewDueMillis, it.accuracyPercent
        ) == MasteryStatus.MASTERED
    }
    val accuracy = if (profile.totalQuestionsAnswered == 0) 100
    else (profile.totalCorrectAnswers * 100 / profile.totalQuestionsAnswered)

    val missionDone = state.todayMission?.completedCount ?: 0
    val missionTarget = state.todayMission?.targetCount ?: profile.dailyTargetQuestions.coerceAtLeast(1)
    val missionProgress = (missionDone.toFloat() / missionTarget.toFloat()).coerceIn(0f, 1f)

    val weeklyQuestions = state.missionCalendar.take(7).sumOf { it.completedCount }
    val weeklyTarget = missionTarget * 7
    val unlockedAchievements = state.achievements.filter { it.unlocked }
    val avatarColor = Color(
        GameCatalog.shopItems.firstOrNull { it.id == profile.avatarId }?.previewHex ?: 0xFF4CC9F0
    )

    val baseTiles = listOf(
        DashboardTile(stringResource(R.string.section_learn_tables), "Tables 1 to 25 • 5 Levels", Icons.Default.MenuBook, listOf(Color(0xFF2563EB), Color(0xFF4CC9F0)), "$masteredCount/25", AppRoute.LearnTables.route),
        DashboardTile(stringResource(R.string.section_daily_mission), "Daily Quest, Spin & Box", Icons.Default.Today, listOf(Color(0xFFD97706), Color(0xFFFFB703)), "$missionDone/$missionTarget", AppRoute.DailyMission.route),
        DashboardTile(stringResource(R.string.section_play_games), "9 Full Playable Game Modes", Icons.Default.SportsEsports, listOf(Color(0xFF7209B7), Color(0xFFB5179E)), "9 MODES", AppRoute.PlayGames.route),
        DashboardTile(stringResource(R.string.section_phone_unlock), "Math To Unlock Distracting Apps", Icons.Default.LockOpen, listOf(Color(0xFF059669), Color(0xFF06D6A0)), if (state.settings.appLockEnabled) "ON" else "OPT", AppRoute.PhoneUnlock.route),
        DashboardTile(stringResource(R.string.section_online_competition), "Quick Match, 1v1, Group & Cup", Icons.Default.Public, listOf(Color(0xFFE11D48), Color(0xFFF97316)), "ARENA", AppRoute.OnlineCompetition.route),
        DashboardTile(stringResource(R.string.section_friends_challenge), "Room Codes & Friend Invites", Icons.Default.Group, listOf(Color(0xFF0284C7), Color(0xFF38BDF8)), "VS", AppRoute.FriendsChallenge.route),
        DashboardTile(stringResource(R.string.section_leaderboard), "Daily, Weekly, Accuracy & Streak", Icons.Default.Leaderboard, listOf(Color(0xFF4F46E5), Color(0xFF818CF8)), "RANKS", AppRoute.Leaderboard.route),
        DashboardTile(stringResource(R.string.section_my_progress), "Smart AI, Parent View & Certs", Icons.Default.Insights, listOf(Color(0xFF0D9488), Color(0xFF2DD4BF)), "AI", AppRoute.MyProgress.route),
        DashboardTile(stringResource(R.string.section_achievements), "Trophies, Robot & Car Skins", Icons.Default.Stars, listOf(Color(0xFF9333EA), Color(0xFFC084FC)), "${unlockedAchievements.size}/${state.achievements.size}", AppRoute.AchievementsShop.route),
        DashboardTile(stringResource(R.string.section_profile_settings), "Account, Languages, Theme & Audio", Icons.Default.Settings, listOf(Color(0xFF334155), Color(0xFF64748B)), "CFG", AppRoute.ProfileSettings.route)
    )

    // The Admin tile exists ONLY for accounts whose admin role was verified by the backend.
    val tiles = if (showAdmin) {
        baseTiles + DashboardTile(
            "Admin Panel",
            "Users, Games, Monitoring & Reports",
            Icons.Default.AdminPanelSettings,
            listOf(Color(0xFFBE123C), Color(0xFFFB7185)),
            "ADMIN",
            AppRoute.AdminDashboard.route
        )
    } else {
        baseTiles
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Profile Header & Currencies
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(
                        Brush.horizontalGradient(listOf(Color(0xFF19244D), Color(0xFF281B5A)))
                    )
                    .clickable { onNavigate(AppRoute.ProfileSettings.route) }
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(CircleShape)
                        .background(avatarColor.copy(alpha = 0.25f))
                        .border(2.dp, avatarColor, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Face, contentDescription = null, tint = avatarColor, modifier = Modifier.size(30.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile.displayName,
                        color = Color.White,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 18.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Lv.${profile.level} • ${profile.playerCode}",
                        color = Color(0xFF4CC9F0),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { ((profile.totalXp % 250) / 250f).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = Color(0xFF06D6A0),
                        trackColor = Color.White.copy(alpha = 0.15f)
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(horizontalAlignment = Alignment.End) {
                    Text("🪙 ${profile.coins}", color = Color(0xFFFFD166), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Text("💎 ${profile.diamonds}", color = Color(0xFF4CC9F0), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Text("⚡ ${profile.totalXp} XP", color = Color(0xFF06D6A0), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }

        // Key Stats Row
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StatBadge("Streak", "${profile.currentStreak}d", Color(0xFFFF9F1C), Icons.Default.LocalFireDepartment, Modifier.weight(1f))
                StatBadge("Mastered", "$masteredCount/25", Color(0xFF06D6A0), Icons.Default.Verified, Modifier.weight(1f))
                StatBadge("Accuracy", "$accuracy%", Color(0xFF4CC9F0), Icons.Default.TrackChanges, Modifier.weight(1f))
            }
        }

        // MATHY Greeting + Smart Focus
        item {
            MathyBanner(
                message = state.smartReport.recommendedFocusMessage,
                mood = if (profile.currentStreak >= 3) MathyMood.CELEBRATE else MathyMood.HAPPY,
                skinId = profile.robotSkinId
            )
        }

        // Daily Mission + Weekly Challenge Progress
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(18.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .clickable { onNavigate(AppRoute.DailyMission.route) }
                        .padding(14.dp)
                ) {
                    Text("Daily Mission", fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                    Spacer(Modifier.height(4.dp))
                    Text("$missionDone / $missionTarget Qs", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { missionProgress },
                        modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(4.dp)),
                        color = Color(0xFFFFD166)
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(18.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .clickable { onNavigate(AppRoute.Leaderboard.route) }
                        .padding(14.dp)
                ) {
                    Text("Weekly & Rank", fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                    Spacer(Modifier.height(4.dp))
                    Text("$weeklyQuestions/$weeklyTarget • Local #1", color = Color(0xFF06D6A0), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { (weeklyQuestions.toFloat() / weeklyTarget.coerceAtLeast(1)).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(4.dp)),
                        color = Color(0xFF06D6A0)
                    )
                }
            }
        }

        // Upcoming Competition & Recent Achievements Strip
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f))
                    .clickable { onNavigate(AppRoute.OnlineCompetition.route) }
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.EmojiEvents, contentDescription = null, tint = Color(0xFFFFD166))
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("Daily Sprint Cup • Active", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Text(
                        text = if (unlockedAchievements.isNotEmpty())
                            "Recent badge: ${unlockedAchievements.first().title}"
                        else "Solve 1 question to earn your first badge!",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(Icons.Default.ChevronRight, contentDescription = null)
            }
        }

        // All 10 Working Dashboard Sections
        item {
            Text(
                text = "PLAY • THINK • SOLVE • UNLOCK • MASTER",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
        }

        items(tiles.chunked(2)) { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                pair.forEach { tile ->
                    GradientActionCard(
                        title = tile.title,
                        subtitle = tile.subtitle,
                        icon = tile.icon,
                        colors = tile.colors,
                        badge = tile.badge,
                        onClick = { onNavigate(tile.route) },
                        modifier = Modifier.weight(1f)
                    )
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }

        // Recent Achievements strip if any unlocked
        if (unlockedAchievements.isNotEmpty()) {
            item {
                Text("Recent Achievements", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Spacer(Modifier.height(6.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(unlockedAchievements.take(6)) { ach ->
                        AssistChip(
                            onClick = { onNavigate(AppRoute.AchievementsShop.route) },
                            label = { Text("🏆 ${ach.title}") }
                        )
                    }
                }
            }
        }
    }
}

private data class DashboardTile(
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val colors: List<Color>,
    val badge: String,
    val route: String
)
