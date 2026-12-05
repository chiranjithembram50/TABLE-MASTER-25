package com.tablemaster25.app.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "user_profile")
data class UserProfileEntity(
    @PrimaryKey val id: String = "local_player",
    val playerCode: String = "TM25-1001",
    val displayName: String = "Math Explorer",
    val email: String = "",
    val isAuthenticated: Boolean = false,
    val level: Int = 1,
    val totalXp: Int = 0,
    val coins: Int = 100,
    val diamonds: Int = 2,
    val currentStreak: Int = 0,
    val longestStreak: Int = 0,
    val lastActiveDate: String = "",
    val restDaysRemaining: Int = 2,
    val avatarId: String = "avatar_astronaut",
    val robotSkinId: String = "robot_classic",
    val carSkinId: String = "car_bolt",
    val themeId: String = "theme_arcade",
    val totalQuestionsAnswered: Int = 0,
    val totalCorrectAnswers: Int = 0,
    val dailyTargetQuestions: Int = 20,
    val onboardingCompleted: Boolean = false,
    val parentPin: String = "1234",
    val lastDailySpinDate: String = "",
    val lastWeeklyBoxWeek: String = "",
    val updatedAtMillis: Long = System.currentTimeMillis()
)

@Entity(tableName = "table_progress")
data class TableProgressEntity(
    @PrimaryKey val tableNumber: Int,
    val basicPassed: Boolean = false,
    val randomPassed: Boolean = false,
    val reversePassed: Boolean = false,
    val timedPassed: Boolean = false,
    val finalExamAccuracy: Int = 0,
    val mastered: Boolean = false,
    val attemptsCount: Int = 0,
    val correctCount: Int = 0,
    val accuracyPercent: Int = 0,
    val averageResponseMs: Long = 0L,
    val revisionCount: Int = 0,
    val lastPracticedMillis: Long = 0L,
    val nextReviewDueMillis: Long = 0L
)

@Entity(tableName = "question_history")
data class QuestionHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val tableNumber: Int,
    val multiplier: Int,
    val userAnswer: Int?,
    val correctAnswer: Int,
    val isCorrect: Boolean,
    val responseTimeMs: Long,
    val modeName: String,
    val timestampMillis: Long = System.currentTimeMillis(),
    val synced: Boolean = false
)

@Entity(tableName = "daily_missions")
data class DailyMissionEntity(
    @PrimaryKey val dateIso: String,
    val targetCount: Int = 20,
    val completedCount: Int = 0,
    val easyCompleted: Int = 0,
    val mediumCompleted: Int = 0,
    val hardCompleted: Int = 0,
    val revisionCompleted: Int = 0,
    val isCompleted: Boolean = false,
    val rewardClaimed: Boolean = false,
    val isRestDay: Boolean = false,
    val surpriseRewardClaimed: Boolean = false
)

@Entity(tableName = "achievements")
data class AchievementEntity(
    @PrimaryKey val id: String,
    val title: String,
    val description: String,
    val iconName: String,
    val rewardXp: Int,
    val rewardCoins: Int,
    val rewardDiamonds: Int,
    val unlocked: Boolean = false,
    val unlockedAtMillis: Long = 0L
)

@Entity(tableName = "inventory_items")
data class InventoryItemEntity(
    @PrimaryKey val itemId: String,
    val category: String,
    val unlocked: Boolean = false,
    val unlockedAtMillis: Long = 0L
)

@Entity(tableName = "protected_apps")
data class ProtectedAppEntity(
    @PrimaryKey val packageName: String,
    val appName: String,
    val isProtected: Boolean = true,
    val unlockedUntilMillis: Long = 0L
)

@Entity(tableName = "unlock_history")
data class UnlockHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val packageName: String,
    val appName: String,
    val questionsSolved: Int,
    val wasEmergencyOverride: Boolean,
    val grantedMinutes: Int,
    val timestampMillis: Long = System.currentTimeMillis()
)

@Entity(tableName = "game_high_scores")
data class GameHighScoreEntity(
    @PrimaryKey val modeId: String,
    val highScore: Int = 0,
    val bestStreak: Int = 0,
    val gamesPlayed: Int = 0,
    val updatedAtMillis: Long = System.currentTimeMillis()
)

@Entity(tableName = "sync_queue")
data class SyncQueueEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val actionType: String,
    val payloadJson: String,
    val createdAtMillis: Long = System.currentTimeMillis()
)

@Entity(tableName = "user_settings")
data class UserSettingsEntity(
    @PrimaryKey val id: Int = 1,
    val themeMode: String = "DARK", // SYSTEM, LIGHT, DARK
    val languageCode: String = "en", // en, bn, hi
    val soundEnabled: Boolean = true,
    val musicEnabled: Boolean = false,
    val hapticsEnabled: Boolean = true,
    val reminderEnabled: Boolean = true,
    val reminderHour: Int = 19,
    val reminderMinute: Int = 0,
    val appLockEnabled: Boolean = false,
    val appLockQuestionsCount: Int = 2,
    val appLockAccessMinutes: Int = 15,
    val appLockDifficulty: String = "MEDIUM",
    val appLockVoiceEnabled: Boolean = false,
    // DEPRECATED & inert: the Supabase endpoint is build-time configuration (BuildConfig) and is
    // never read from player settings. Columns are kept only to avoid a destructive Room migration.
    val customSupabaseUrl: String = "",
    val customSupabaseAnonKey: String = "",
    val egressWarningMb: Int = 4096,
    val apiBudgetWarningCount: Int = 500
)
