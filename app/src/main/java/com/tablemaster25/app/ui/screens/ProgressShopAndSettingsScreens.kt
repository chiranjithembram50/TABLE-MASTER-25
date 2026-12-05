package com.tablemaster25.app.ui.screens

import android.content.Context
import android.content.Intent
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MarkEmailRead
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.VerifiedUser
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
import com.tablemaster25.app.data.remote.OAuthProviderStatus
import com.tablemaster25.app.data.remote.OAuthProviders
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

/**
 * Player-facing Profile & Settings.
 *
 * REMOVED FROM THIS SCREEN (administrator-only, now in Admin Portal -> Admin Settings):
 *  - the backend usage / free-plan monitoring card (counters, egress, alert thresholds),
 *  - the backend configuration card. Players must never be asked for a Supabase URL, anon key or
 *    any backend endpoint. The app uses the build-time configuration injected from the GitHub
 *    Actions secrets; an emergency override lives inside the authorized Admin Portal only.
 *
 * Sign Up now opens the dedicated CREATE YOUR ACCOUNT screen instead of registering inline.
 */
@Composable
fun ProfileSettingsScreen(
    state: MainUiState,
    vm: AppViewModel,
    onOpenSignUp: () -> Unit = {},
    onOpenAdminPortal: () -> Unit = {},
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var displayName by remember(state.profile.displayName) { mutableStateOf(state.profile.displayName) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    // Observable cloud/auth state from the ViewModel: this is what makes the buttons respond,
    // show a spinner, disable re-entry and report real Supabase results.
    val auth by vm.cloudAuth.collectAsState()

    LaunchedEffect(Unit) { vm.restoreCloudSession() }

    // While an address is waiting for verification (or has just been verified) it is copied
    // into the sign-in field once, so the player does not have to type it again after
    // returning from the email.
    LaunchedEffect(auth.email, auth.emailVerificationRequired, auth.emailVerified) {
        if (!auth.signedIn && auth.email.isNotBlank() && email.isBlank()) email = auth.email
    }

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

            // Supabase Account Auth (optional - players can always just play offline)
            item {
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Cloud Account & Sync",
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 16.sp,
                                modifier = Modifier.weight(1f)
                            )
                            if (auth.busy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        Text(
                            if (auth.busy) "Working: ${auth.busyLabel}…" else auth.statusLine,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            "Optional. Your player name alone is never treated as a cloud identity - " +
                                "sign up only if you want your progress backed up online.",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        // ----------------------------------------------------------
                        // Email verification states. The pending panel appears after
                        // registration and again when the player returns from the
                        // email; the verified panel appears when the TABLE MASTER 25
                        // verification website reports success through the token-free
                        // deep link tablemaster25://auth-callback?type=signup&verified=1
                        // ----------------------------------------------------------
                        if (auth.emailVerificationRequired && !auth.signedIn) {
                            VerificationPendingPanel(
                                email = auth.email,
                                busy = auth.busy,
                                resending = auth.busy && auth.busyLabel == "Resend Verification Email",
                                onResend = { vm.resendVerificationEmail(auth.email) }
                            )
                        } else if (auth.emailVerified && !auth.signedIn) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color(0x1A06D6A0))
                                    .padding(12.dp)
                            ) {
                                Icon(
                                    Icons.Default.VerifiedUser,
                                    contentDescription = null,
                                    tint = Color(0xFF06D6A0),
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    "EMAIL VERIFIED SUCCESSFULLY - enter your password below and tap Sign In.",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFF06D6A0)
                                )
                            }
                        }

                        val emailFieldError = auth.emailError
                        val passwordFieldError = auth.passwordError
                        OutlinedTextField(
                            value = email,
                            onValueChange = {
                                email = it
                                if (auth.emailError != null) vm.clearAuthFeedback()
                            },
                            label = { Text("Email") },
                            singleLine = true,
                            isError = emailFieldError != null,
                            supportingText = if (emailFieldError != null) {
                                { Text(emailFieldError, color = Color(0xFFFF6B6B), fontSize = 11.sp) }
                            } else {
                                null
                            },
                            enabled = !auth.busy,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = {
                                password = it
                                if (auth.passwordError != null) vm.clearAuthFeedback()
                            },
                            label = { Text("Password") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            isError = passwordFieldError != null,
                            supportingText = if (passwordFieldError != null) {
                                { Text(passwordFieldError, color = Color(0xFFFF6B6B), fontSize = 11.sp) }
                            } else {
                                null
                            },
                            enabled = !auth.busy,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                onClick = { vm.signIn(email, password) },
                                enabled = !auth.busy,
                                modifier = Modifier.weight(1f)
                            ) {
                                AuthButtonLabel("Sign In", auth.busy && auth.busyLabel == "Sign In")
                            }

                            OutlinedButton(
                                onClick = onOpenSignUp,
                                enabled = !auth.busy,
                                modifier = Modifier.weight(1f)
                            ) { Text("Sign Up") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            TextButton(
                                onClick = { vm.requestPasswordReset(email) },
                                enabled = !auth.busy
                            ) { Text("Reset Password") }

                            // Sync is a signed-in-only cloud action.
                            if (auth.signedIn) {
                                TextButton(
                                    onClick = { vm.syncNow() },
                                    enabled = !auth.busy
                                ) { Text("Sync Now") }

                                TextButton(
                                    onClick = { vm.signOutCloud() },
                                    enabled = !auth.busy
                                ) { Text("Logout", color = Color(0xFFFF6B6B)) }
                            }
                        }

                        // Social sign-in through the official Supabase OAuth flow. A button is only
                        // shown when Supabase confirms the provider is enabled for this project.
                        SocialSignInButton(
                            label = "CONTINUE WITH GOOGLE",
                            status = auth.googleStatus,
                            busy = auth.busy,
                            busyLabel = auth.busyLabel,
                            onClick = { vm.startOAuthSignIn(OAuthProviders.GOOGLE) { url -> launchInSecureBrowser(context, url) } }
                        )
                        SocialSignInButton(
                            label = "CONTINUE WITH FACEBOOK",
                            status = auth.facebookStatus,
                            busy = auth.busy,
                            busyLabel = auth.busyLabel,
                            onClick = { vm.startOAuthSignIn(OAuthProviders.FACEBOOK) { url -> launchInSecureBrowser(context, url) } }
                        )

                        auth.message?.let { msg ->
                            Text(msg, fontSize = 12.sp, color = Color(0xFF06D6A0), fontWeight = FontWeight.SemiBold)
                        }
                        auth.error?.let { err ->
                            Text(err, fontSize = 12.sp, color = Color(0xFFFF6B6B), fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // Admin Portal entry point - rendered ONLY after the backend verified the admin role.
            if (auth.adminVerified) {
                item {
                    Card(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Admin Portal", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                            Text(
                                "Your administrator role was verified by the Supabase backend " +
                                    "(public.users.role = 'admin'). Admin Dashboard & Admin Settings — including " +
                                    "backend usage and free-plan monitoring — are available there.",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(onClick = onOpenAdminPortal, modifier = Modifier.fillMaxWidth()) {
                                Text("Open Admin Portal")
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

            // The player-side backend configuration card was REMOVED: backend configuration is
            // internal to the app (build-time SUPABASE_URL / SUPABASE_ANON_KEY from the GitHub
            // Actions secrets). An emergency override remains available only in Admin Portal ->
            // Admin Settings, after backend admin-role verification.

            // NOTE: The backend usage / free-plan monitoring card intentionally no longer exists
            // here either. It was moved to Admin Portal -> Admin Settings, gated by a
            // backend-verified admin role, because normal players must never see backend
            // counters, alert thresholds or backend configuration.
        }
    }
}

/**
 * Social sign-in row. Shows a real, working button only when Supabase reports the provider as
 * enabled; otherwise it explains that provider configuration is still required instead of
 * offering a button that cannot authenticate anyone.
 */
@Composable
private fun SocialSignInButton(
    label: String,
    status: OAuthProviderStatus?,
    busy: Boolean,
    busyLabel: String,
    onClick: () -> Unit
) {
    when {
        status == null -> Unit // availability not probed yet (backend not configured / still loading)
        status.available -> OutlinedButton(
            onClick = onClick,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        ) {
            AuthButtonLabel(label, busy && busyLabel == label)
        }
        else -> Text(
            text = "$label is not available yet: ${status.reason} " +
                "Enable it in Supabase Dashboard -> Authentication -> Providers, then rebuild.",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * Opens the Supabase OAuth authorize URL in a Chrome Custom Tab (falling back to the system
 * browser). The provider consent screen therefore runs in a real, secure browser session and the
 * result comes back through the verified `tablemaster25://auth-callback` deep link.
 */
internal fun launchInSecureBrowser(context: Context, url: String) {
    val uri = android.net.Uri.parse(url)
    val launched = runCatching {
        CustomTabsIntent.Builder()
            .setShowTitle(true)
            .build()
            .launchUrl(context, uri)
    }.isSuccess
    if (!launched) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
    }
}

/** Button content that swaps its label for a spinner while that specific action is in flight. */
/**
 * "Please check your email to verify your TABLE MASTER 25 account."
 *
 * Shown while a registration waits for its confirmation link. Resending goes through
 * `POST /auth/v1/resend`, which Supabase rate limits, so the button is disabled while a
 * request is in flight and any refusal is reported by the ViewModel as an error message.
 */
@Composable
private fun VerificationPendingPanel(
    email: String,
    busy: Boolean,
    resending: Boolean,
    onResend: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x1AFFD166))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(
                Icons.Default.MarkEmailRead,
                contentDescription = null,
                tint = Color(0xFFFFD166),
                modifier = Modifier.size(20.dp)
            )
            Text(
                "VERIFY YOUR EMAIL",
                fontSize = 12.sp,
                fontWeight = FontWeight.ExtraBold,
                color = Color(0xFFFFD166)
            )
        }
        Text(
            "Please check your email to verify your TABLE MASTER 25 account.",
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            if (email.isNotBlank()) {
                "Sent to $email. The button in that email opens the TABLE MASTER 25 verification page, " +
                    "then you can Sign In here. Check Spam or Promotions if it is not in your inbox."
            } else {
                "The button in the email opens the TABLE MASTER 25 verification page, then you can Sign In here. " +
                    "Check Spam or Promotions if it is not in your inbox."
            },
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            "Each link works once and expires 24 hours after it was sent.",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedButton(
            onClick = onResend,
            enabled = !busy && email.isNotBlank(),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (resending) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Text("SENDING…", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                } else {
                    Icon(Icons.Default.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text("RESEND VERIFICATION EMAIL", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun AuthButtonLabel(text: String, busy: Boolean) {
    if (busy) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(
                modifier = Modifier.size(15.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary
            )
            Text(text)
        }
    } else {
        Text(text)
    }
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, onChanged: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontWeight = FontWeight.SemiBold)
        Switch(checked = checked, onCheckedChange = onChanged)
    }
}
