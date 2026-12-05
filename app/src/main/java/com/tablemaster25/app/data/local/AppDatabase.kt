package com.tablemaster25.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.tablemaster25.app.domain.model.GameCatalog
import com.tablemaster25.app.domain.model.GameModeId
import kotlin.random.Random

@Database(
    entities = [
        UserProfileEntity::class,
        TableProgressEntity::class,
        QuestionHistoryEntity::class,
        DailyMissionEntity::class,
        AchievementEntity::class,
        InventoryItemEntity::class,
        ProtectedAppEntity::class,
        UnlockHistoryEntity::class,
        GameHighScoreEntity::class,
        SyncQueueEntity::class,
        UserSettingsEntity::class
    ],
    version = 2,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun userProfileDao(): UserProfileDao
    abstract fun tableProgressDao(): TableProgressDao
    abstract fun questionHistoryDao(): QuestionHistoryDao
    abstract fun dailyMissionDao(): DailyMissionDao
    abstract fun achievementDao(): AchievementDao
    abstract fun inventoryDao(): InventoryDao
    abstract fun protectedAppDao(): ProtectedAppDao
    abstract fun unlockHistoryDao(): UnlockHistoryDao
    abstract fun gameHighScoreDao(): GameHighScoreDao
    abstract fun syncQueueDao(): SyncQueueDao
    abstract fun userSettingsDao(): UserSettingsDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE user_settings ADD COLUMN egressWarningMb INTEGER NOT NULL DEFAULT 4096")
                db.execSQL("ALTER TABLE user_settings ADD COLUMN apiBudgetWarningCount INTEGER NOT NULL DEFAULT 500")
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "table_master_25.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }

        suspend fun seedDefaultsIfNeeded(db: AppDatabase) {
            if (db.userProfileDao().getProfile() == null) {
                val codeSuffix = Random.nextInt(1000, 9999)
                db.userProfileDao().upsert(
                    UserProfileEntity(
                        id = "local_player",
                        playerCode = "TM25-$codeSuffix",
                        displayName = "Math Explorer"
                    )
                )
            }
            if (db.userSettingsDao().getSettings() == null) {
                db.userSettingsDao().upsert(UserSettingsEntity())
            }
            if (db.tableProgressDao().getAll().size < 25) {
                val defaults = (1..25).map { TableProgressEntity(tableNumber = it) }
                db.tableProgressDao().upsertAll(defaults)
            }
            db.achievementDao().insertMissing(defaultAchievements())
            db.inventoryDao().insertMissing(
                GameCatalog.shopItems.map {
                    InventoryItemEntity(
                        itemId = it.id,
                        category = it.category,
                        unlocked = it.priceCoins == 0 && it.priceDiamonds == 0
                    )
                }
            )
            GameModeId.entries.forEach { mode ->
                if (db.gameHighScoreDao().getByMode(mode.name) == null) {
                    db.gameHighScoreDao().upsert(GameHighScoreEntity(modeId = mode.name))
                }
            }
        }

        fun defaultAchievements(): List<AchievementEntity> = listOf(
            AchievementEntity("first_correct", "First Spark", "Answer your very first multiplication question correctly", "star", 25, 20, 0),
            AchievementEntity("questions_100", "Century Solver", "Complete 100 total multiplication questions", "bolt", 100, 75, 1),
            AchievementEntity("questions_500", "Calculation Engine", "Complete 500 total multiplication questions", "rocket", 300, 200, 3),
            AchievementEntity("streak_7", "7-Day Streak", "Learn 7 days in a row without breaking focus", "flame", 200, 150, 2),
            AchievementEntity("explorer_25", "25 Tables Explorer", "Practice at least once on all 25 multiplication tables", "explore", 250, 180, 3),
            AchievementEntity("master_5", "Starter Legend", "Master all Level 1 tables (1–5) at 90%+", "medal", 150, 100, 2),
            AchievementEntity("master_15", "Teen Conqueror", "Master 15 multiplication tables", "trophy", 400, 300, 5),
            AchievementEntity("math_master", "Table Master 25", "Master all 25 multiplication tables!", "crown", 1000, 800, 15),
            AchievementEntity("speed_champ", "Speed Champion", "Score 150+ in Speed Challenge", "timer", 150, 100, 2),
            AchievementEntity("perfect_accuracy", "Perfect Accuracy", "Finish a 10+ question exam with 100% accuracy", "check", 180, 120, 2),
            AchievementEntity("boss_slayer", "Boss Slayer", "Defeat a Monster Boss in battle", "sword", 180, 140, 2),
            AchievementEntity("multiplayer_champ", "Arena Victor", "Win a 1v1, Group, or Tournament match", "people", 220, 150, 3),
            AchievementEntity("unlock_guardian", "Focus Guardian", "Complete a Math To Unlock challenge", "lock", 120, 80, 1)
        )
    }
}
