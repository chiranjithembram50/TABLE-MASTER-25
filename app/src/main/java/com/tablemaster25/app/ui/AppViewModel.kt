package com.tablemaster25.app.ui

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tablemaster25.app.TableMasterApp
import com.tablemaster25.app.data.local.*
import com.tablemaster25.app.data.remote.SessionRestoreResult
import com.tablemaster25.app.data.repository.AnswerRecordResult
import com.tablemaster25.app.data.repository.GameRepository
import com.tablemaster25.app.domain.model.GameCatalog
import com.tablemaster25.app.domain.model.SmartLearningEngine
import com.tablemaster25.app.domain.model.SmartLearningReport
import com.tablemaster25.app.notifications.DailyReminderWorker
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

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
    val confettiTrigger: Int = 0,
    /** True once every Room flow has emitted at least once (the combine below only produces values then). */
    val initialized: Boolean = false
)

class AppViewModel(
    private val app: TableMasterApp
) : ViewModel() {

    val repo: GameRepository = app.repository
    val sound = app.soundManager
    val tts = app.ttsSpeaker

    private val _bannerNotification = MutableStateFlow<String?>(null)
    private val _confettiTrigger = MutableStateFlow(0)

    // ---- Authentication & backend-verified role --------------------------------------------
    // Role is NEVER read from local storage: it is fetched from the backend RPC
    // `is_current_user_admin` after every successful (re)store of the session.
    private val _authState = MutableStateFlow(AuthState())
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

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
            confettiTrigger = confetti,
            initialized = true
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), MainUiState())

    init {
        viewModelScope.launch {
            repo.ensureInitialized()
            restoreSession()
        }
    }

    // ------------------------------------------------------------------------------------------
    // Authentication lifecycle
    // ------------------------------------------------------------------------------------------

    /** Restores a persisted session at startup (refreshing the token when needed) and verifies the role. */
    fun restoreSession() {
        viewModelScope.launch {
            val configured = repo.backend.isConfigured
            _authState.value = AuthState(status = AuthStatus.CHECKING, backendConfigured = configured)
            if (!configured) {
                _authState.value = _authState.value.copy(
                    status = AuthStatus.SIGNED_OUT,
                    error = "This build is missing the TABLE MASTER 25 backend configuration. " +
                        "Please install the official APK built from GitHub Actions."
                )
                return@launch
            }
            when (repo.backend.restoreSession()) {
                SessionRestoreResult.NoSession -> {
                    _authState.value = _authState.value.copy(status = AuthStatus.SIGNED_OUT)
                }
                SessionRestoreResult.Invalid -> {
                    repo.updateAuthState("", false)
                    _authState.value = _authState.value.copy(
                        status = AuthStatus.SIGNED_OUT,
                        isAdmin = false,
                        roleVerified = false,
                        error = "Your session has expired. Please sign in again."
                    )
                }
                SessionRestoreResult.Restored, SessionRestoreResult.RestoredOffline -> verifyRole()
            }
        }
    }

    /**
     * Marks the user signed in and asks the backend whether this account is an admin.
     * Admin navigation is unlocked only when the backend confirms the role.
     */
    fun verifyRole() {
        viewModelScope.launch {
            val backend = repo.backend
            if (!backend.isSignedIn()) {
                _authState.value = _authState.value.copy(status = AuthStatus.SIGNED_OUT, isAdmin = false, roleVerified = false)
                return@launch
            }
            _authState.value = _authState.value.copy(
                status = AuthStatus.SIGNED_IN,
                userId = backend.getUserId(),
                email = backend.getUserEmail(),
                isAdmin = false,
                roleVerified = false,
                busy = true,
                error = null
            )
            repo.updateAuthState(backend.getUserEmail(), true)
            val check = backend.isCurrentUserAdmin()
            val isAdmin = check.getOrDefault(false)
            // A failed check simply leaves the role unverified (admin UI stays hidden); it is not
            // an error for players, who never need the cloud account to play.
            _authState.value = _authState.value.copy(
                isAdmin = isAdmin,
                roleVerified = check.isSuccess,
                busy = false
            )
            if (isAdmin && backend.hasStoredAdminBackendOverride()) {
                // The emergency backend override is applied only after the backend confirmed admin.
                repo.activateAdminBackendOverride()
            }
        }
    }

    /**
     * Re-verifies the role against the backend without clearing the current flags first
     * (no AccessDenied flicker). Used whenever the admin panel is opened.
     */
    fun refreshRole() {
        viewModelScope.launch {
            val backend = repo.backend
            if (!backend.isSignedIn()) return@launch
            val check = backend.isCurrentUserAdmin()
            _authState.value = _authState.value.copy(
                isAdmin = check.getOrDefault(false),
                roleVerified = check.isSuccess
            )
        }
    }

    fun signIn(email: String, password: String) {
        if (_authState.value.busy) return
        _authState.value = _authState.value.copy(busy = true, error = null, notice = null)
        viewModelScope.launch {
            repo.backend.signIn(email, password)
                .onSuccess { verifyRole() }
                .onFailure { err ->
                    _authState.value = _authState.value.copy(
                        busy = false,
                        status = AuthStatus.SIGNED_OUT,
                        error = friendlyAuthError(err)
                    )
                }
        }
    }

    fun signUp(email: String, password: String) {
        if (_authState.value.busy) return
        _authState.value = _authState.value.copy(busy = true, error = null, notice = null)
        viewModelScope.launch {
            repo.backend.signUp(email, password)
                .onSuccess { session ->
                    if (session.accessToken.isBlank()) {
                        // Email confirmation is enabled on the Supabase project.
                        _authState.value = _authState.value.copy(
                            busy = false,
                            status = AuthStatus.SIGNED_OUT,
                            notice = "Account created for ${email.trim()}. Open the confirmation email, then sign in here."
                        )
                    } else {
                        verifyRole()
                    }
                }
                .onFailure { err ->
                    _authState.value = _authState.value.copy(
                        busy = false,
                        status = AuthStatus.SIGNED_OUT,
                        error = friendlyAuthError(err)
                    )
                }
        }
    }

    fun recoverPassword(email: String) {
        viewModelScope.launch {
            repo.backend.recoverPassword(email)
                .onSuccess { _authState.value = _authState.value.copy(notice = "Password reset email sent to ${email.trim()}.") }
                .onFailure { err -> _authState.value = _authState.value.copy(error = friendlyAuthError(err)) }
        }
    }

    fun signOut() {
        viewModelScope.launch {
            repo.backend.clearSession()
            repo.updateAuthState("", false)
            _authState.value = AuthState(status = AuthStatus.SIGNED_OUT, backendConfigured = repo.backend.isConfigured)
        }
    }

    fun clearAuthMessages() {
        _authState.value = _authState.value.copy(error = null, notice = null)
    }

    private fun friendlyAuthError(err: Throwable): String {
        val raw = err.message?.trim().orEmpty()
        if (raw.contains("Unable to resolve host") || raw.contains("Failed to connect") ||
            raw.contains("timeout") || raw.contains("timed out", ignoreCase = true)
        ) {
            return "Cannot reach the TABLE MASTER 25 server. Check your internet connection and retry."
        }
        if (raw.contains("Invalid login credentials", ignoreCase = true) || raw.contains("invalid_credentials")) {
            return "Incorrect email or password."
        }
        if (raw.contains("already registered", ignoreCase = true) || raw.contains("already been registered", ignoreCase = true)) {
            return "An account with this email already exists. Try signing in instead."
        }
        if (raw.contains("not configured", ignoreCase = true)) {
            return "This build is missing the backend configuration. Please install the official APK."
        }
        return raw.ifBlank { "Authentication failed. Please retry." }
    }

    fun clearBanner() {
        _bannerNotification.value = null
    }

    fun triggerCelebration(message: String) {
        sound.playVictory()
        _confettiTrigger.value += 1
        _bannerNotification.value = message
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
