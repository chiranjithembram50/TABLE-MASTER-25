package com.tablemaster25.app.ui

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tablemaster25.app.TableMasterApp
import com.tablemaster25.app.data.local.*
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
            repo.ensureInitialized()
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
