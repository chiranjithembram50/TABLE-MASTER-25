package com.tablemaster25.app.ui

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tablemaster25.app.TableMasterApp
import com.tablemaster25.app.data.local.*
import com.tablemaster25.app.data.remote.AuthErrorMapper
import com.tablemaster25.app.data.remote.AuthValidator
import com.tablemaster25.app.data.remote.GameBackendPort
import com.tablemaster25.app.data.repository.AnswerRecordResult
import com.tablemaster25.app.data.repository.GameRepository
import com.tablemaster25.app.domain.model.GameCatalog
import com.tablemaster25.app.domain.model.SmartLearningEngine
import com.tablemaster25.app.domain.model.SmartLearningReport
import com.tablemaster25.app.notifications.DailyReminderWorker
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

/**
 * Observable state for the Cloud Account & Sync card.
 *
 * The previous implementation kept auth status in a local `remember { }` string inside the screen
 * and read `supabase.isConfigured` directly in `enabled = ...`. Neither value is Compose state, so
 * the Sign Up / Sign In buttons never re-enabled, never showed a spinner and never surfaced a
 * reason - which is exactly why the button looked dead. Every field below is snapshot state.
 */
data class CloudAuthState(
    val configured: Boolean = false,
    val signedIn: Boolean = false,
    val email: String = "",
    /** Backend-verified admin role (from the `is_current_user_admin` RPC). Never device-only. */
    val adminVerified: Boolean = false,
    val busy: Boolean = false,
    val busyLabel: String = "",
    val message: String? = null,
    val error: String? = null,
    val emailError: String? = null,
    val passwordError: String? = null,
    val urlError: String? = null,
    val keyError: String? = null,
    val syncMessage: String? = null
) {
    val statusLine: String
        get() = when {
            signedIn && email.isNotBlank() -> "Signed in as $email"
            signedIn -> "Signed in to Supabase"
            configured -> "Supabase configured — sign in or create an account (optional)"
            else -> "Local Offline Mode (add a Supabase URL & Anon Key below for online multiplayer)"
        }
}

data class MainUiState(
    val profile: UserProfileEntity = UserProfileEntity(),
    val tables: List<TableProgressEntity> = (1..25).map { TableProgressEntity(it) },
    val history: List<QuestionHistoryEntity> = emptyList(),
    val todayMission: DailyMissionEntity? = null,
    val missionCalendar: List<DailyMissionEntity> = emptyList(),
    val achievements: List<AchievementEntity> = emptyList(),
    val inventory: List<InventoryItemEntity> = emptyList(),
    val protectedApps: List<ProtectedAppEntity> = emptyList(),
    val unlockHistory: List<UnlockHistoryEntity> = emptyList(),
    val highScores: List<GameHighScoreEntity> = emptyList(),
    val settings: UserSettingsEntity = UserSettingsEntity(),
    val smartReport: SmartLearningReport = SmartLearningEngine.analyze(emptyList(), emptyList()),
    val bannerNotification: String? = null,
    val confettiTrigger: Int = 0
)

class AppViewModel(
    private val app: TableMasterApp
) : ViewModel() {

    val repo: GameRepository = app.repository
    val sound = app.soundManager
    val tts = app.ttsSpeaker

    private val _bannerNotification = MutableStateFlow<String?>(null)
    private val _confettiTrigger = MutableStateFlow(0)

    private val _cloudAuth = MutableStateFlow(CloudAuthState())
    val cloudAuth: StateFlow<CloudAuthState> = _cloudAuth.asStateFlow()

    private val baseDataFlow = combine(
        repo.profileFlow,
        repo.tableProgressFlow,
        repo.historyFlow,
        repo.observeTodayMission(),
        repo.missionCalendarFlow
    ) { profile, tables, history, mission, calendar ->
        listOf(profile, tables, history, mission, calendar)
    }

    private val secondaryDataFlow = combine(
        repo.achievementsFlow,
        repo.inventoryFlow,
        repo.protectedAppsFlow,
        repo.unlockHistoryFlow,
        repo.highScoresFlow
    ) { ach, inv, apps, unlocks, scores ->
        listOf(ach, inv, apps, unlocks, scores)
    }

    @Suppress("UNCHECKED_CAST")
    val uiState: StateFlow<MainUiState> = combine(
        baseDataFlow,
        secondaryDataFlow,
        repo.settingsFlow,
        _bannerNotification,
        _confettiTrigger
    ) { base, sec, settings, banner, confetti ->
        val profile = (base[0] as? UserProfileEntity) ?: UserProfileEntity()
        val tables = (base[1] as? List<TableProgressEntity>).orEmpty().ifEmpty { (1..25).map { TableProgressEntity(it) } }
        val history = (base[2] as? List<QuestionHistoryEntity>).orEmpty()
        val mission = base[3] as? DailyMissionEntity
        val calendar = (base[4] as? List<DailyMissionEntity>).orEmpty()
        val ach = (sec[0] as? List<AchievementEntity>).orEmpty()
        val inv = (sec[1] as? List<InventoryItemEntity>).orEmpty()
        val apps = (sec[2] as? List<ProtectedAppEntity>).orEmpty()
        val unlocks = (sec[3] as? List<UnlockHistoryEntity>).orEmpty()
        val scores = (sec[4] as? List<GameHighScoreEntity>).orEmpty()
        val resolvedSettings = settings ?: UserSettingsEntity()

        sound.soundEnabled = resolvedSettings.soundEnabled
        sound.hapticsEnabled = resolvedSettings.hapticsEnabled

        MainUiState(
            profile = profile,
            tables = tables,
            history = history,
            todayMission = mission,
            missionCalendar = calendar,
            achievements = ach,
            inventory = inv,
            protectedApps = apps,
            unlockHistory = unlocks,
            highScores = scores,
            settings = resolvedSettings,
            smartReport = SmartLearningEngine.analyze(tables, history),
            bannerNotification = banner,
            confettiTrigger = confetti
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), MainUiState())

    init {
        viewModelScope.launch {
            // ensureInitialized() also restores (and silently refreshes) a persisted cloud session,
            // so a player who restarts the app stays signed in without tapping Sign In again.
            repo.ensureInitialized()
            refreshCloudAuth()
            verifyAdminRole()
        }
    }

    fun clearBanner() {
        _bannerNotification.value = null
    }

    fun triggerCelebration(message: String) {
        sound.playVictory()
        _confettiTrigger.value += 1
        _bannerNotification.value = message
    }

    // ---------------------------------------------------------------------
    // Cloud Account & Sync — optional for players, never required to play.
    // All state is published through [cloudAuth] so Compose recomposes when
    // the request starts, succeeds or fails (the old code had none of this).
    // ---------------------------------------------------------------------

    /** Mirrors the live backend state into observable state. */
    fun refreshCloudAuth() {
        val backend = repo.backend
        val signedIn = backend.isSignedIn()
        _cloudAuth.update {
            it.copy(
                configured = backend.isConfigured,
                signedIn = signedIn,
                email = if (signedIn) backend.getUserEmail() else "",
                adminVerified = if (signedIn) it.adminVerified else false
            )
        }
    }

    /** App restart / screen entry: restore the persisted session, refreshing an expired token. */
    fun restoreCloudSession() {
        viewModelScope.launch {
            if (repo.backend.isConfigured) runCatching { repo.backend.restoreSession() }
            refreshCloudAuth()
            verifyAdminRole()
        }
    }

    /**
     * The admin role is ALWAYS re-verified by the backend RPC `is_current_user_admin()`. A role
     * stored only on the device is never trusted, and `get_admin_dashboard_metrics` additionally
     * raises an exception server-side for non-admins (migration 005).
     */
    fun verifyAdminRole() {
        viewModelScope.launch {
            val backend = repo.backend
            val verified = backend.isConfigured && backend.isSignedIn() &&
                backend.isCurrentUserAdmin().getOrNull() == true
            _cloudAuth.update { it.copy(adminVerified = verified) }
        }
    }

    /**
     * Records the outcome of a backend admin verification performed by the Admin Portal screen.
     * The value always originates from the `is_current_user_admin()` RPC, never from local storage.
     */
    fun onAdminRoleVerified(verified: Boolean) {
        _cloudAuth.update { it.copy(adminVerified = verified) }
    }

    /** Clears transient success/error text, e.g. when the player edits a field. */
    fun clearAuthFeedback() {
        _cloudAuth.update {
            it.copy(
                message = null,
                error = null,
                emailError = null,
                passwordError = null,
                urlError = null,
                keyError = null
            )
        }
    }

    private fun runAuthAction(
        label: String,
        requireConfigured: Boolean = true,
        block: suspend (GameBackendPort) -> Unit
    ) {
        // Hard re-entry guard: taps while a request is in flight are ignored, so no duplicate
        // sign-up/sign-in coroutines can ever be launched.
        if (_cloudAuth.value.busy) return
        val backend = repo.backend
        if (requireConfigured && !backend.isConfigured) {
            refreshCloudAuth()
            _cloudAuth.update {
                it.copy(
                    message = null,
                    error = "Cloud backend is not configured yet. Enter your Supabase Project URL and " +
                        "anon public key under \"Supabase Backend Configuration\", then tap Apply Backend Config."
                )
            }
            return
        }
        _cloudAuth.update {
            it.copy(
                busy = true,
                busyLabel = label,
                message = null,
                error = null,
                emailError = null,
                passwordError = null,
                urlError = null,
                keyError = null
            )
        }
        viewModelScope.launch {
            try {
                block(backend)
            } catch (throwable: Throwable) {
                _cloudAuth.update { it.copy(error = AuthErrorMapper.friendly(throwable.message)) }
            } finally {
                refreshCloudAuth()
                _cloudAuth.update { it.copy(busy = false, busyLabel = "") }
                verifyAdminRole()
            }
        }
    }

    fun signUp(email: String, password: String) = runAuthAction("Sign Up") { backend ->
        val errors = AuthValidator.validateCredentials(email, password)
        _cloudAuth.update { it.copy(emailError = errors.emailError, passwordError = errors.passwordError) }
        if (!errors.isValid) {
            _cloudAuth.update { it.copy(error = "Please fix the highlighted fields and try again.") }
            return@runAuthAction
        }
        backend.signUp(email.trim(), password)
            .onSuccess { session ->
                val shownEmail = session.email.ifBlank { email.trim() }
                when {
                    session.alreadyRegistered -> _cloudAuth.update {
                        it.copy(
                            error = "This email is already registered. Use Sign In instead, or tap Reset Password."
                        )
                    }
                    session.requiresEmailConfirmation -> {
                        // Deliberately NOT marked authenticated: no fake success.
                        repo.updateAuthState(shownEmail, false)
                        _cloudAuth.update {
                            it.copy(
                                message = "Account created for $shownEmail. Check your inbox (and spam folder) and tap " +
                                    "the confirmation link, then use Sign In to connect your cloud save."
                            )
                        }
                    }
                    else -> {
                        repo.updateAuthState(shownEmail, true)
                        _cloudAuth.update {
                            it.copy(message = "Sign up successful! You are signed in as $shownEmail.")
                        }
                    }
                }
            }
            .onFailure { err ->
                _cloudAuth.update { it.copy(error = AuthErrorMapper.friendly(err.message)) }
            }
    }

    fun signIn(email: String, password: String) = runAuthAction("Sign In") { backend ->
        val errors = AuthValidator.validateCredentials(email, password)
        _cloudAuth.update { it.copy(emailError = errors.emailError, passwordError = errors.passwordError) }
        if (!errors.isValid) {
            _cloudAuth.update { it.copy(error = "Please fix the highlighted fields and try again.") }
            return@runAuthAction
        }
        backend.signIn(email.trim(), password)
            .onSuccess { session ->
                val shownEmail = session.email.ifBlank { email.trim() }
                if (session.isAuthenticated) {
                    repo.updateAuthState(shownEmail, true)
                    _cloudAuth.update {
                        it.copy(message = "Signed in as $shownEmail. Cloud sync is now active.")
                    }
                } else {
                    _cloudAuth.update {
                        it.copy(
                            error = "Supabase did not return a session. If email confirmation is enabled, " +
                                "verify your email address first, then Sign In again."
                        )
                    }
                }
            }
            .onFailure { err ->
                _cloudAuth.update { it.copy(error = AuthErrorMapper.friendly(err.message)) }
            }
    }

    fun requestPasswordReset(email: String) = runAuthAction("Reset Password") { backend ->
        val emailError = AuthValidator.validateEmail(email)
        _cloudAuth.update { it.copy(emailError = emailError) }
        if (emailError != null) {
            _cloudAuth.update { it.copy(error = "Enter the email address of your cloud account first.") }
            return@runAuthAction
        }
        backend.recoverPassword(email.trim())
            .onSuccess {
                _cloudAuth.update {
                    it.copy(
                        message = "Password reset link sent to ${email.trim()}. Open the link in the email " +
                            "to choose a new password, then Sign In."
                    )
                }
            }
            .onFailure { err ->
                _cloudAuth.update { it.copy(error = AuthErrorMapper.friendly(err.message)) }
            }
    }

    /** Clears the cloud session only. Local XP, coins, achievements and progress are untouched. */
    fun signOutCloud() = runAuthAction("Logout") { backend ->
        runCatching { backend.signOut() }
        repo.updateAuthState("", false)
        _cloudAuth.update {
            it.copy(
                message = "Signed out. Your XP, coins, achievements and progress stay safe on this device.",
                adminVerified = false
            )
        }
    }

    fun syncNow() = runAuthAction("Sync") {
        repo.syncProgressWithSupabase()
            .onSuccess { msg -> _cloudAuth.update { it.copy(syncMessage = msg, message = msg) } }
            .onFailure { err -> _cloudAuth.update { it.copy(error = AuthErrorMapper.friendly(err.message)) } }
    }

    fun applyBackendConfig(url: String, anonKey: String) =
        runAuthAction("Apply Backend Config", requireConfigured = false) { backend ->
            val errors = AuthValidator.validateCloudEndpoint(url, anonKey)
            _cloudAuth.update { it.copy(urlError = errors.emailError, keyError = errors.passwordError) }
            if (!errors.isValid) {
                _cloudAuth.update { it.copy(error = "Please fix the highlighted fields and try again.") }
                return@runAuthAction
            }
            repo.updateSettings {
                it.copy(customSupabaseUrl = url.trim(), customSupabaseAnonKey = anonKey.trim())
            }
            backend.updateRuntimeConfig(url.trim(), anonKey.trim())
            runCatching { backend.restoreSession() }
            _cloudAuth.update {
                it.copy(
                    message = "Supabase backend configuration saved on this device only. " +
                        "Use Sign In to connect your cloud account."
                )
            }
        }

    fun recordAnswer(
        table: Int,
        multiplier: Int,
        userAnswer: Int?,
        correctAnswer: Int,
        isCorrect: Boolean,
        responseTimeMs: Long,
        modeName: String,
        missionBucket: String = "REVISION"
    ) {
        if (isCorrect) sound.playCorrect() else sound.playWrong()
        viewModelScope.launch {
            val res: AnswerRecordResult = repo.recordQuestionResult(
                tableNumber = table,
                multiplier = multiplier,
                userAnswer = userAnswer,
                correctAnswer = correctAnswer,
                isCorrect = isCorrect,
                responseTimeMs = responseTimeMs,
                modeName = modeName,
                missionBucket = missionBucket
            )
            if (res.newlyUnlockedAchievements.isNotEmpty()) {
                val titles = res.newlyUnlockedAchievements.joinToString(", ") { it.title }
                triggerCelebration("Achievement Unlocked: $titles!")
            } else if (res.leveledUpTo != null) {
                triggerCelebration("Level Up! You reached Level ${res.leveledUpTo}!")
            }
        }
    }

    fun finishTableStage(
        table: Int,
        stage: com.tablemaster25.app.domain.model.TableStage,
        accuracy: Int
    ) {
        viewModelScope.launch {
            val unlocked = repo.recordTableStageResult(table, stage, accuracy)
            if (accuracy >= stage.requiredAccuracy) {
                val extra = if (unlocked.isNotEmpty()) " + ${unlocked.first().title}!" else ""
                triggerCelebration("Passed ${stage.title} for Table $table ($accuracy%)$extra")
            }
        }
    }

    fun recordGameFinished(modeId: String, score: Int, streak: Int, wonBoss: Boolean = false) {
        viewModelScope.launch {
            repo.updateGameHighScore(modeId, score, streak, wonBoss)
        }
    }

    fun claimDailyMissionReward() {
        viewModelScope.launch {
            if (repo.claimDailyMissionReward()) {
                triggerCelebration("Daily Mission Complete! +120 XP, +100 Coins, +2 Diamonds!")
            }
        }
    }

    fun activateRestDay() {
        viewModelScope.launch {
            if (repo.activateRestDay()) {
                _bannerNotification.value = "Rest Day activated! Take a breather — your streak is safe."
            } else {
                _bannerNotification.value = "No rest days remaining right now."
            }
        }
    }

    fun spinDailyWheel(onResult: (String, Int) -> Unit) {
        viewModelScope.launch {
            val prize = repo.spinDailyWheel()
            if (prize != null) {
                triggerCelebration("Spin Wheel Prize: +${prize.second} ${prize.first}!")
                onResult(prize.first, prize.second)
            } else {
                _bannerNotification.value = "You already spun today's wheel. Come back tomorrow!"
            }
        }
    }

    fun claimWeeklyBox() {
        viewModelScope.launch {
            val box = repo.claimWeeklyMysteryBox()
            if (box != null) {
                triggerCelebration("Weekly Mystery Box: +${box.first} XP, +${box.second} Coins, +${box.third} Diamonds!")
            } else {
                _bannerNotification.value = "Weekly Mystery Box already claimed this week!"
            }
        }
    }

    fun buyOrEquip(item: GameCatalog.ShopItem) {
        viewModelScope.launch {
            val res = repo.purchaseOrEquipShopItem(item)
            res.onSuccess { msg ->
                sound.playVictory()
                _bannerNotification.value = msg
            }.onFailure { err ->
                _bannerNotification.value = err.message
            }
        }
    }

    fun completeOnboarding(name: String, dailyTarget: Int) {
        viewModelScope.launch {
            repo.completeOnboarding(name, dailyTarget)
            triggerCelebration("Welcome to TABLE MASTER 25, ${name.ifBlank { "Explorer" }}!")
        }
    }

    fun changeLanguage(context: Context, code: String) {
        viewModelScope.launch {
            repo.updateSettings { it.copy(languageCode = code) }
            val locales = LocaleListCompat.forLanguageTags(code)
            AppCompatDelegate.setApplicationLocales(locales)
        }
    }

    fun updateThemeMode(mode: String) {
        viewModelScope.launch {
            repo.updateSettings { it.copy(themeMode = mode) }
        }
    }

    fun toggleSound(enabled: Boolean) {
        sound.soundEnabled = enabled
        viewModelScope.launch { repo.updateSettings { it.copy(soundEnabled = enabled) } }
    }

    fun toggleMusic(enabled: Boolean) {
        sound.setBackgroundMusic(enabled)
        viewModelScope.launch { repo.updateSettings { it.copy(musicEnabled = enabled) } }
    }

    fun toggleHaptics(enabled: Boolean) {
        sound.hapticsEnabled = enabled
        viewModelScope.launch { repo.updateSettings { it.copy(hapticsEnabled = enabled) } }
    }

    fun toggleReminders(context: Context, enabled: Boolean) {
        DailyReminderWorker.schedule(context, enabled)
        viewModelScope.launch { repo.updateSettings { it.copy(reminderEnabled = enabled) } }
    }

    class Factory(private val app: TableMasterApp) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AppViewModel(app) as T
        }
    }
}
