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
import com.tablemaster25.app.data.remote.AuthWebsite
import com.tablemaster25.app.data.remote.GameBackendPort
import com.tablemaster25.app.data.remote.OAuthCallbackParser
import com.tablemaster25.app.data.remote.OAuthProviders
import com.tablemaster25.app.data.remote.OAuthProviderStatus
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
    val confirmPasswordError: String? = null,
    val syncMessage: String? = null,
    /** True when Supabase created the account but requires email verification before Sign In. */
    val emailVerificationRequired: Boolean = false,
    /** True only after Supabase really created the account / returned a session. */
    val registrationSucceeded: Boolean = false,
    /**
     * True when the TABLE MASTER 25 verification website reported (token-free deep link) or
     * Supabase confirmed that the address is verified. Never grants a session by itself: the
     * player still signs in with their password.
     */
    val emailVerified: Boolean = false,
    /** Provider availability probed against the real Supabase Auth endpoint. */
    val googleStatus: OAuthProviderStatus? = null,
    val facebookStatus: OAuthProviderStatus? = null
) {
    val statusLine: String
        get() = when {
            signedIn && email.isNotBlank() -> "Signed in as $email"
            signedIn -> "Signed in to Supabase"
            emailVerified -> "Email verified — Sign In to activate cloud sync"
            emailVerificationRequired && email.isNotBlank() -> "Waiting for email verification — $email"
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

    /** Provider of the OAuth attempt currently waiting for its browser callback. */
    private var pendingOAuthProvider: String? = null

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
                // While a verification is pending the address is kept, so the
                // "Resend Verification Email" button knows where to send and the
                // player does not have to type it again.
                email = when {
                    signedIn -> backend.getUserEmail()
                    it.emailVerificationRequired || it.emailVerified -> it.email
                    else -> ""
                },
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
            probeOAuthProviders()
        }
    }

    /**
     * Asks Supabase whether Google / Facebook sign-in is actually enabled for this project.
     * The UI shows a real button only for an available provider; otherwise it explains that the
     * provider still has to be configured in the Supabase Dashboard, instead of offering a
     * non-functional button.
     */
    fun probeOAuthProviders(force: Boolean = false) {
        val backend = repo.backend
        if (!backend.isConfigured) return
        if (!force && _cloudAuth.value.googleStatus != null) return
        viewModelScope.launch {
            val google = backend.checkOAuthProvider(OAuthProviders.GOOGLE)
            val facebook = backend.checkOAuthProvider(OAuthProviders.FACEBOOK)
            _cloudAuth.update { it.copy(googleStatus = google, facebookStatus = facebook) }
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
                confirmPasswordError = null,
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
                confirmPasswordError = null,
                urlError = null,
                keyError = null,
                emailVerificationRequired = false,
                emailVerified = false,
                registrationSucceeded = false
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

    /**
     * Registration from the CREATE YOUR ACCOUNT screen.
     *
     * Validation happens before any request, and success is reported ONLY from Supabase's real
     * response: a confirmation-required sign-up is never presented as a signed-in account.
     */
    fun registerAccount(email: String, password: String, confirmPassword: String) =
        runAuthAction("Create Account") { backend ->
            val errors = AuthValidator.validateRegistration(email, password, confirmPassword)
            _cloudAuth.update {
                it.copy(
                    emailError = errors.emailError,
                    passwordError = errors.passwordError,
                    confirmPasswordError = errors.confirmPasswordError
                )
            }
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
                                    registrationSucceeded = true,
                                    emailVerificationRequired = true,
                                    email = shownEmail,
                                    message = "Account created successfully. Please verify your email before signing in."
                                )
                            }
                        }
                        else -> {
                            repo.updateAuthState(shownEmail, true)
                            _cloudAuth.update {
                                it.copy(
                                    registrationSucceeded = true,
                                    emailVerificationRequired = false,
                                    message = "Account created successfully. You are now signed in as $shownEmail."
                                )
                            }
                        }
                    }
                }
                .onFailure { err ->
                    _cloudAuth.update { it.copy(error = AuthErrorMapper.friendly(err.message)) }
                }
        }

    /**
     * Starts the official Supabase OAuth flow: builds the `/auth/v1/authorize` PKCE URL and hands
     * it to the caller, which opens it in the secure system browser / Custom Tab. Supabase then
     * redirects back to `tablemaster25://auth-callback`.
     */
    fun startOAuthSignIn(provider: String, launchBrowser: (String) -> Unit) {
        val backend = repo.backend
        val name = OAuthProviders.displayName(provider)
        if (_cloudAuth.value.busy) return
        if (!backend.isConfigured) {
            refreshCloudAuth()
            _cloudAuth.update {
                it.copy(
                    error = "Cloud backend is not configured, so $name sign-in cannot start. " +
                        "This is fixed in the build configuration, not by the player."
                )
            }
            return
        }
        backend.buildOAuthAuthorizeUrl(provider)
            .onSuccess { url ->
                pendingOAuthProvider = provider
                _cloudAuth.update {
                    it.copy(
                        message = "Opening $name sign-in in your browser. Finish there, then return to the app.",
                        error = null
                    )
                }
                launchBrowser(url)
            }
            .onFailure { err ->
                _cloudAuth.update { it.copy(error = AuthErrorMapper.friendly(err.message)) }
            }
    }

    /** Consumes the browser callback deep link and validates the returned session with Supabase. */
    fun handleOAuthCallback(uri: String) = runAuthAction("Finishing sign-in") { backend ->
        val providerName = pendingOAuthProvider?.let { OAuthProviders.displayName(it) } ?: "the provider"
        pendingOAuthProvider = null
        backend.handleOAuthCallback(uri)
            .onSuccess { session ->
                val shownEmail = session.email.ifBlank { backend.getUserEmail() }
                if (session.isAuthenticated) {
                    repo.updateAuthState(shownEmail, true)
                    _cloudAuth.update {
                        it.copy(
                            signedIn = true,
                            email = shownEmail,
                            registrationSucceeded = true,
                            emailVerificationRequired = false,
                            message = "Signed in with $providerName" +
                                if (shownEmail.isBlank()) "." else " as $shownEmail. Cloud sync is now active."
                        )
                    }
                } else {
                    _cloudAuth.update {
                        it.copy(
                            emailVerificationRequired = true,
                            error = "Supabase did not return a session for this $providerName sign-in. " +
                                "If email confirmation is enabled, verify your email and Sign In again."
                        )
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

    /**
     * Re-sends the account verification email while the player waits.
     *
     * Supabase rate limits email sends, so a refusal is reported honestly instead of being
     * swallowed. The address defaults to the one that was just registered.
     */
    fun resendVerificationEmail(email: String = _cloudAuth.value.email) =
        runAuthAction("Resend Verification Email") { backend ->
            val target = email.trim()
            val emailError = AuthValidator.validateEmail(target)
            _cloudAuth.update { it.copy(emailError = emailError) }
            if (emailError != null) {
                _cloudAuth.update {
                    it.copy(error = "Enter the email address you registered with first.")
                }
                return@runAuthAction
            }
            backend.resendVerificationEmail(target)
                .onSuccess {
                    _cloudAuth.update {
                        it.copy(
                            emailVerificationRequired = true,
                            email = target,
                            message = "A new verification email is on its way to $target. Earlier links stop " +
                                "working, so open the newest email."
                        )
                    }
                }
                .onFailure { err ->
                    _cloudAuth.update {
                        it.copy(
                            emailVerificationRequired = true,
                            email = target,
                            error = AuthErrorMapper.friendly(err.message)
                        )
                    }
                }
        }

    /**
     * Routes any `tablemaster25://auth-callback` deep link.
     *
     * Three distinct cases, handled separately so that a password recovery never looks like a
     * sign-in and a token-free notice never creates a session:
     *  - tokens or a PKCE code  -> the existing OAuth/sign-in path (validated with Supabase),
     *  - `verified=1`           -> the website confirmed the address: report it, ask to Sign In,
     *  - `completed=1`          -> the website changed the password: report it, ask to Sign In,
     *  - an error               -> translated into player wording.
     */
    fun handleAuthCallback(uri: String) {
        val callback = OAuthCallbackParser.parse(uri)
        if (!callback.isCallback) return

        when {
            callback.hasTokens || callback.hasCode -> handleOAuthCallback(uri)

            callback.isVerificationNotice -> _cloudAuth.update {
                it.copy(
                    emailVerified = true,
                    emailVerificationRequired = false,
                    registrationSucceeded = true,
                    busy = false,
                    busyLabel = "",
                    error = null,
                    message = "EMAIL VERIFIED SUCCESSFULLY. Your TABLE MASTER 25 account is now ready - " +
                        "tap Sign In and enter your password to activate cloud sync."
                )
            }

            callback.isPasswordResetNotice -> _cloudAuth.update {
                it.copy(
                    emailVerified = true,
                    emailVerificationRequired = false,
                    busy = false,
                    busyLabel = "",
                    error = null,
                    message = "PASSWORD RESET SUCCESSFUL. Tap Sign In and use your new password."
                )
            }

            callback.hasError -> _cloudAuth.update {
                it.copy(
                    busy = false,
                    busyLabel = "",
                    emailVerified = false,
                    error = AuthErrorMapper.friendly(
                        callback.errorDescription.ifBlank { callback.errorCode.ifBlank { callback.error } }
                    )
                )
            }
        }
    }

    fun requestPasswordReset(email: String) = runAuthAction("Reset Password") { backend ->
        val emailError = AuthValidator.validateEmail(email)
        _cloudAuth.update { it.copy(emailError = emailError) }
        if (emailError != null) {
            _cloudAuth.update { it.copy(error = "Enter the email address of your cloud account first.") }
            return@runAuthAction
        }
        val website = AuthWebsite.recoveryRedirectTo()
        backend.recoverPassword(email.trim(), website)
            .onSuccess {
                _cloudAuth.update {
                    it.copy(
                        // GoTrue answers 200 even for unknown addresses, so this says
                        // "requested" and never claims the account exists or that the
                        // password already changed. The button label is quoted exactly
                        // as web/email-templates/reset-password.html has it - the
                        // email-templates test pins that, so the app can never name a
                        // button the email does not have.
                        // The quoted button label must stay inside ONE string literal:
                        // web/tests/email-templates.test.mjs matches the raw source.
                        message = "Check your email. If ${email.trim()} has a TABLE MASTER 25 account, a " +
                            "password reset email is on its way. Open the RESET MY PASSWORD button in that email - " +
                            "always the NEWEST one, because an older link stops working as soon as a new one is " +
                            "sent. You set the new password on the TABLE MASTER 25 page, then Sign In here with " +
                            "it. Your password is unchanged until you finish that page, and Supabase allows only " +
                            "one reset email per address per minute."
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
        pendingOAuthProvider = null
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
