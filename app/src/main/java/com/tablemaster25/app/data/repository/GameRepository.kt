package com.tablemaster25.app.data.repository

import com.tablemaster25.app.data.local.*
import com.tablemaster25.app.data.remote.GameBackendPort
import com.tablemaster25.app.data.remote.SupabaseClient
import com.tablemaster25.app.domain.model.GameCatalog
import com.tablemaster25.app.domain.model.SpacedRepetitionScheduler
import com.tablemaster25.app.domain.model.TableStage
import kotlinx.coroutines.flow.Flow
import java.time.LocalDate
import java.time.temporal.WeekFields
import java.util.Locale

data class AnswerRecordResult(
    val newlyUnlockedAchievements: List<AchievementEntity>,
    val leveledUpTo: Int?
)

class GameRepository(
    private val db: AppDatabase,
    val backend: GameBackendPort
) {
    val supabase: GameBackendPort get() = backend
    val profileFlow: Flow<UserProfileEntity?> = db.userProfileDao().observeProfile()
    val tableProgressFlow: Flow<List<TableProgressEntity>> = db.tableProgressDao().observeAll()
    val historyFlow: Flow<List<QuestionHistoryEntity>> = db.questionHistoryDao().observeRecent()
    val achievementsFlow: Flow<List<AchievementEntity>> = db.achievementDao().observeAll()
    val inventoryFlow: Flow<List<InventoryItemEntity>> = db.inventoryDao().observeAll()
    val protectedAppsFlow: Flow<List<ProtectedAppEntity>> = db.protectedAppDao().observeAll()
    val unlockHistoryFlow: Flow<List<UnlockHistoryEntity>> = db.unlockHistoryDao().observeRecent()
    val highScoresFlow: Flow<List<GameHighScoreEntity>> = db.gameHighScoreDao().observeAll()
    val settingsFlow: Flow<UserSettingsEntity?> = db.userSettingsDao().observeSettings()
    val missionCalendarFlow: Flow<List<DailyMissionEntity>> = db.dailyMissionDao().observeCalendarHistory()

    fun observeTodayMission(): Flow<DailyMissionEntity?> =
        db.dailyMissionDao().observeMission(todayIso())

    suspend fun ensureInitialized() {
        AppDatabase.seedDefaultsIfNeeded(db)
        val settings = db.userSettingsDao().getSettings()
        if (settings != null) {
            backend.updateRuntimeConfig(settings.customSupabaseUrl, settings.customSupabaseAnonKey)
            (backend as? SupabaseClient)?.usageTracker?.configureThresholds(
                settings.egressWarningMb,
                settings.apiBudgetWarningCount
            )
        }
        // Session restoration after an app restart: a persisted (possibly expired) session is
        // silently refreshed here so cloud sync keeps working without another Sign In.
        if (backend.isConfigured) {
            runCatching { backend.restoreSession() }
        }
        val today = todayIso()
        val profile = db.userProfileDao().getProfile()
        if (db.dailyMissionDao().getMission(today) == null) {
            db.dailyMissionDao().upsert(
                DailyMissionEntity(
                    dateIso = today,
                    targetCount = profile?.dailyTargetQuestions ?: 20
                )
            )
        }
    }

    suspend fun recordQuestionResult(
        tableNumber: Int,
        multiplier: Int,
        userAnswer: Int?,
        correctAnswer: Int,
        isCorrect: Boolean,
        responseTimeMs: Long,
        modeName: String,
        xpEarned: Int = if (isCorrect) 12 else 2,
        coinsEarned: Int = if (isCorrect) 4 else 0,
        missionBucket: String = "REVISION"
    ): AnswerRecordResult {
        db.questionHistoryDao().insert(
            QuestionHistoryEntity(
                tableNumber = tableNumber.coerceIn(1, 25),
                multiplier = multiplier.coerceIn(1, 20),
                userAnswer = userAnswer,
                correctAnswer = correctAnswer,
                isCorrect = isCorrect,
                responseTimeMs = responseTimeMs.coerceAtLeast(0L),
                modeName = modeName
            )
        )

        val currentTable = db.tableProgressDao().getByTable(tableNumber.coerceIn(1, 25))
            ?: TableProgressEntity(tableNumber = tableNumber.coerceIn(1, 25))
        val newAttempts = currentTable.attemptsCount + 1
        val newCorrect = currentTable.correctCount + if (isCorrect) 1 else 0
        val newAcc = (newCorrect * 100 / newAttempts).coerceIn(0, 100)
        val newAvgMs = if (currentTable.attemptsCount == 0) responseTimeMs
        else ((currentTable.averageResponseMs * currentTable.attemptsCount) + responseTimeMs) / newAttempts

        db.tableProgressDao().upsert(
            currentTable.copy(
                attemptsCount = newAttempts,
                correctCount = newCorrect,
                accuracyPercent = newAcc,
                averageResponseMs = newAvgMs,
                lastPracticedMillis = System.currentTimeMillis()
            )
        )

        val today = todayIso()
        val mission = db.dailyMissionDao().getMission(today) ?: DailyMissionEntity(dateIso = today)
        val newCompleted = mission.completedCount + 1
        val missionNowDone = !mission.isRestDay && newCompleted >= mission.targetCount
        db.dailyMissionDao().upsert(
            mission.copy(
                completedCount = newCompleted,
                easyCompleted = mission.easyCompleted + if (missionBucket == "EASY") 1 else 0,
                mediumCompleted = mission.mediumCompleted + if (missionBucket == "MEDIUM") 1 else 0,
                hardCompleted = mission.hardCompleted + if (missionBucket == "HARD") 1 else 0,
                revisionCompleted = mission.revisionCompleted + if (missionBucket == "REVISION") 1 else 0,
                isCompleted = mission.isCompleted || missionNowDone
            )
        )

        val profile = db.userProfileDao().getProfile() ?: UserProfileEntity()
        val newTotalXp = profile.totalXp + xpEarned
        val newLevel = 1 + (newTotalXp / 250)
        val leveledUpTo = if (newLevel > profile.level) newLevel else null

        val updatedStreak = updateStreakIfNeeded(profile.currentStreak, profile.lastActiveDate, today)
        db.userProfileDao().upsert(
            profile.copy(
                totalXp = newTotalXp,
                level = newLevel,
                coins = profile.coins + coinsEarned,
                currentStreak = updatedStreak,
                longestStreak = maxOf(profile.longestStreak, updatedStreak),
                lastActiveDate = today,
                totalQuestionsAnswered = profile.totalQuestionsAnswered + 1,
                totalCorrectAnswers = profile.totalCorrectAnswers + if (isCorrect) 1 else 0,
                updatedAtMillis = System.currentTimeMillis()
            )
        )

        val unlocked = evaluateAndUnlockAchievements()
        return AnswerRecordResult(unlocked, leveledUpTo)
    }

    suspend fun recordTableStageResult(
        tableNumber: Int,
        stage: TableStage,
        accuracyPercent: Int
    ): List<AchievementEntity> {
        val current = db.tableProgressDao().getByTable(tableNumber) ?: TableProgressEntity(tableNumber)
        val passed = accuracyPercent >= stage.requiredAccuracy
        val basic = current.basicPassed || (stage == TableStage.BASIC_PRACTICE && passed)
        val random = current.randomPassed || (stage == TableStage.RANDOM_PRACTICE && passed)
        val reverse = current.reversePassed || (stage == TableStage.REVERSE_DIVISION && passed)
        val timed = current.timedPassed || (stage == TableStage.TIMED_DRILL && passed)
        val finalAcc = if (stage == TableStage.FINAL_MASTERY_EXAM) maxOf(current.finalExamAccuracy, accuracyPercent) else current.finalExamAccuracy

        val allCleared = basic && random && reverse && timed && finalAcc >= 90
        val newRevCount = if (allCleared) current.revisionCount + 1 else current.revisionCount
        val nextReview = if (allCleared) {
            SpacedRepetitionScheduler.nextReviewTimestamp(newRevCount, accuracyPercent)
        } else current.nextReviewDueMillis

        db.tableProgressDao().upsert(
            current.copy(
                basicPassed = basic,
                randomPassed = random,
                reversePassed = reverse,
                timedPassed = timed,
                finalExamAccuracy = finalAcc,
                mastered = allCleared,
                revisionCount = newRevCount,
                nextReviewDueMillis = nextReview,
                lastPracticedMillis = System.currentTimeMillis()
            )
        )

        if (passed) {
            grantRewards(xp = 45, coins = 30, diamonds = if (allCleared && !current.mastered) 2 else 0)
        }
        return evaluateAndUnlockAchievements(perfectExam10 = accuracyPercent == 100 && stage == TableStage.FINAL_MASTERY_EXAM)
    }

    suspend fun updateGameHighScore(modeId: String, score: Int, streak: Int, wonBoss: Boolean = false) {
        val prev = db.gameHighScoreDao().getByMode(modeId) ?: GameHighScoreEntity(modeId = modeId)
        db.gameHighScoreDao().upsert(
            prev.copy(
                highScore = maxOf(prev.highScore, score),
                bestStreak = maxOf(prev.bestStreak, streak),
                gamesPlayed = prev.gamesPlayed + 1,
                updatedAtMillis = System.currentTimeMillis()
            )
        )
        evaluateAndUnlockAchievements(wonBoss = wonBoss, speedScore = if (modeId == "SPEED_CHALLENGE") score else 0)
    }

    suspend fun grantRewards(xp: Int, coins: Int, diamonds: Int = 0) {
        val profile = db.userProfileDao().getProfile() ?: UserProfileEntity()
        val newXp = profile.totalXp + xp
        db.userProfileDao().upsert(
            profile.copy(
                totalXp = newXp,
                level = 1 + (newXp / 250),
                coins = (profile.coins + coins).coerceAtLeast(0),
                diamonds = (profile.diamonds + diamonds).coerceAtLeast(0),
                updatedAtMillis = System.currentTimeMillis()
            )
        )
    }

    suspend fun claimDailyMissionReward(): Boolean {
        val today = todayIso()
        val mission = db.dailyMissionDao().getMission(today) ?: return false
        if (!mission.isCompleted || mission.rewardClaimed) return false
        db.dailyMissionDao().upsert(mission.copy(rewardClaimed = true))
        grantRewards(xp = 120, coins = 100, diamonds = 2)
        return true
    }

    suspend fun activateRestDay(): Boolean {
        val profile = db.userProfileDao().getProfile() ?: return false
        if (profile.restDaysRemaining <= 0) return false
        val today = todayIso()
        val mission = db.dailyMissionDao().getMission(today) ?: DailyMissionEntity(dateIso = today)
        db.dailyMissionDao().upsert(mission.copy(isRestDay = true, isCompleted = true))
        db.userProfileDao().upsert(profile.copy(restDaysRemaining = profile.restDaysRemaining - 1, lastActiveDate = today))
        return true
    }

    suspend fun spinDailyWheel(): Pair<String, Int>? {
        val profile = db.userProfileDao().getProfile() ?: return null
        val today = todayIso()
        if (profile.lastDailySpinDate == today) return null
        val prizes = listOf(
            "Coins" to 40, "Coins" to 75, "XP Boost" to 60, "Coins" to 120, "Diamonds" to 2, "XP Boost" to 100
        )
        val won = prizes.random()
        db.userProfileDao().upsert(profile.copy(lastDailySpinDate = today))
        when (won.first) {
            "Coins" -> grantRewards(0, won.second, 0)
            "XP Boost" -> grantRewards(won.second, 0, 0)
            "Diamonds" -> grantRewards(0, 0, won.second)
        }
        return won
    }

    suspend fun claimWeeklyMysteryBox(): Triple<Int, Int, Int>? {
        val profile = db.userProfileDao().getProfile() ?: return null
        val weekKey = currentWeekKey()
        if (profile.lastWeeklyBoxWeek == weekKey) return null
        val xp = 150
        val coins = 180
        val diamonds = 3
        db.userProfileDao().upsert(profile.copy(lastWeeklyBoxWeek = weekKey))
        grantRewards(xp, coins, diamonds)
        return Triple(xp, coins, diamonds)
    }

    suspend fun purchaseOrEquipShopItem(item: GameCatalog.ShopItem): Result<String> {
        val profile = db.userProfileDao().getProfile() ?: return Result.failure(IllegalStateException("No profile"))
        val existing = db.inventoryDao().getAll().firstOrNull { it.itemId == item.id }
        val isUnlocked = existing?.unlocked == true

        if (!isUnlocked) {
            if (profile.coins < item.priceCoins || profile.diamonds < item.priceDiamonds) {
                return Result.failure(IllegalStateException("Need ${item.priceCoins} coins & ${item.priceDiamonds} diamonds"))
            }
            db.userProfileDao().upsert(
                profile.copy(
                    coins = profile.coins - item.priceCoins,
                    diamonds = profile.diamonds - item.priceDiamonds
                )
            )
            db.inventoryDao().upsert(
                InventoryItemEntity(itemId = item.id, category = item.category, unlocked = true, unlockedAtMillis = System.currentTimeMillis())
            )
        }

        val latest = db.userProfileDao().getProfile() ?: profile
        val updated = when (item.category) {
            "AVATAR" -> latest.copy(avatarId = item.id)
            "ROBOT" -> latest.copy(robotSkinId = item.id)
            "CAR" -> latest.copy(carSkinId = item.id)
            "THEME" -> latest.copy(themeId = item.id)
            else -> latest
        }
        db.userProfileDao().upsert(updated)
        return Result.success(if (isUnlocked) "Equipped ${item.name}!" else "Unlocked & equipped ${item.name}!")
    }

    suspend fun completeOnboarding(name: String, dailyTarget: Int) {
        val profile = db.userProfileDao().getProfile() ?: UserProfileEntity()
        db.userProfileDao().upsert(
            profile.copy(
                displayName = name.ifBlank { "Math Explorer" },
                dailyTargetQuestions = dailyTarget.coerceIn(10, 50),
                onboardingCompleted = true
            )
        )
        val today = todayIso()
        val m = db.dailyMissionDao().getMission(today) ?: DailyMissionEntity(dateIso = today)
        db.dailyMissionDao().upsert(m.copy(targetCount = dailyTarget.coerceIn(10, 50)))
    }

    suspend fun updateProfileName(name: String) {
        val profile = db.userProfileDao().getProfile() ?: return
        db.userProfileDao().upsert(profile.copy(displayName = name.trim().ifBlank { profile.displayName }))
    }

    suspend fun updateAuthState(email: String, authenticated: Boolean) {
        val profile = db.userProfileDao().getProfile() ?: return
        db.userProfileDao().upsert(profile.copy(email = email, isAuthenticated = authenticated))
    }

    suspend fun updateSettings(transform: (UserSettingsEntity) -> UserSettingsEntity) {
        val current = db.userSettingsDao().getSettings() ?: UserSettingsEntity()
        val updated = transform(current)
        db.userSettingsDao().upsert(updated)
        backend.updateRuntimeConfig(updated.customSupabaseUrl, updated.customSupabaseAnonKey)
        (backend as? SupabaseClient)?.usageTracker?.configureThresholds(
            updated.egressWarningMb,
            updated.apiBudgetWarningCount
        )
    }

    suspend fun toggleProtectedApp(packageName: String, appName: String, isProtected: Boolean) {
        val existing = db.protectedAppDao().getByPackage(packageName)
        db.protectedAppDao().upsert(
            existing?.copy(isProtected = isProtected, appName = appName)
                ?: ProtectedAppEntity(packageName = packageName, appName = appName, isProtected = isProtected)
        )
    }

    suspend fun grantTemporaryAppAccess(
        packageName: String,
        appName: String,
        questionsSolved: Int,
        minutes: Int,
        wasEmergency: Boolean
    ) {
        val now = System.currentTimeMillis()
        val until = now + minutes * 60_000L
        val existing = db.protectedAppDao().getByPackage(packageName)
        if (existing != null) {
            db.protectedAppDao().upsert(existing.copy(unlockedUntilMillis = until))
        }
        db.unlockHistoryDao().insert(
            UnlockHistoryEntity(
                packageName = packageName,
                appName = appName,
                questionsSolved = questionsSolved,
                wasEmergencyOverride = wasEmergency,
                grantedMinutes = minutes,
                timestampMillis = now
            )
        )
        if (!wasEmergency) {
            grantRewards(xp = 30, coins = 25)
            evaluateAndUnlockAchievements(completedUnlockChallenge = true)
        }
    }

    suspend fun syncProgressWithSupabase(): Result<String> {
        if (!backend.isConfigured) {
            return Result.failure(IllegalStateException("Connect & sign in to Supabase in Profile & Settings to sync."))
        }
        if (!backend.isSignedIn()) {
            // The stored token may simply have expired - refresh it before giving up, so a player
            // who restarts the app does not lose their queued offline progress.
            runCatching { backend.restoreSession() }
        }
        if (!backend.isSignedIn()) {
            return Result.failure(IllegalStateException("Connect & sign in to Supabase in Profile & Settings to sync."))
        }
        val profile = db.userProfileDao().getProfile() ?: return Result.failure(IllegalStateException("No local profile"))

        // Achievements: idempotent insert into public.user_achievements. The existing RLS policy
        // ("Users manage own achievements") means these rows can only ever belong to auth.uid(),
        // and nothing local is modified or deleted by this step.
        val unlockedIds = db.achievementDao().getAll().filter { it.unlocked }.map { it.id }
        val achievementNote = if (unlockedIds.isEmpty()) {
            ""
        } else {
            backend.pushUnlockedAchievements(unlockedIds)
                .map { " Achievements synced: $it." }
                .getOrElse { " Achievements could not be synced yet (${it.message ?: "server rejected the write"})." }
        }

        val unsynced = db.questionHistoryDao().getUnsynced()
        if (unsynced.isEmpty()) {
            return Result.success("All offline progress is already synced (0 extra writes).$achievementNote")
        }
        val deltaQ = unsynced.size
        val deltaCorrect = unsynced.count { it.isCorrect }
        val acc = if (profile.totalQuestionsAnswered == 0) 100
        else (profile.totalCorrectAnswers * 100 / profile.totalQuestionsAnswered)

        val syncRes = backend.syncOfflineBatch(
            deltaQuestions = deltaQ,
            deltaCorrect = deltaCorrect,
            accuracyPercent = acc,
            longestStreak = profile.longestStreak
        )
        return if (syncRes.isSuccess) {
            db.questionHistoryDao().markSynced(unsynced.map { it.id })
            val resp = syncRes.getOrNull()
            Result.success("Batch synced ${resp?.syncedQuestions ?: deltaQ} offline questions (+${resp?.xpGranted ?: 0} XP)!$achievementNote")
        } else {
            Result.failure(syncRes.exceptionOrNull() ?: IllegalStateException("Sync failed"))
        }
    }

    suspend fun evaluateAndUnlockAchievements(
        perfectExam10: Boolean = false,
        wonBoss: Boolean = false,
        speedScore: Int = 0,
        wonMultiplayer: Boolean = false,
        completedUnlockChallenge: Boolean = false
    ): List<AchievementEntity> {
        val profile = db.userProfileDao().getProfile() ?: return emptyList()
        val tables = db.tableProgressDao().getAll()
        val masteredCount = tables.count { it.mastered }
        val exploredAll25 = tables.count { it.attemptsCount > 0 } == 25
        val level1Mastered = tables.filter { it.tableNumber in 1..5 }.all { it.mastered }

        val candidates = mapOf(
            "first_correct" to (profile.totalCorrectAnswers >= 1),
            "questions_100" to (profile.totalQuestionsAnswered >= 100),
            "questions_500" to (profile.totalQuestionsAnswered >= 500),
            "streak_7" to (profile.longestStreak >= 7),
            "explorer_25" to exploredAll25,
            "master_5" to level1Mastered,
            "master_15" to (masteredCount >= 15),
            "math_master" to (masteredCount >= 25),
            "speed_champ" to (speedScore >= 150),
            "perfect_accuracy" to perfectExam10,
            "boss_slayer" to wonBoss,
            "multiplayer_champ" to wonMultiplayer,
            "unlock_guardian" to completedUnlockChallenge
        )

        val all = db.achievementDao().getAll()
        val newlyUnlocked = mutableListOf<AchievementEntity>()
        for (ach in all) {
            if (!ach.unlocked && candidates[ach.id] == true) {
                val updated = ach.copy(unlocked = true, unlockedAtMillis = System.currentTimeMillis())
                db.achievementDao().upsert(updated)
                grantRewards(ach.rewardXp, ach.rewardCoins, ach.rewardDiamonds)
                newlyUnlocked += updated
            }
        }
        return newlyUnlocked
    }

    private fun updateStreakIfNeeded(currentStreak: Int, lastDate: String, today: String): Int {
        if (lastDate == today) return currentStreak.coerceAtLeast(1)
        if (lastDate.isBlank()) return 1
        return runCatching {
            val prev = LocalDate.parse(lastDate)
            val now = LocalDate.parse(today)
            if (prev.plusDays(1) == now) currentStreak + 1 else 1
        }.getOrElse { 1 }
    }

    private fun todayIso(): String = LocalDate.now().toString()

    private fun currentWeekKey(): String {
        val now = LocalDate.now()
        val wf = WeekFields.of(Locale.getDefault())
        return "${now.year}-W${now.get(wf.weekOfWeekBasedYear())}"
    }
}
