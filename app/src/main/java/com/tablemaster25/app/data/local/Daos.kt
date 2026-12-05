package com.tablemaster25.app.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface UserProfileDao {
    @Query("SELECT * FROM user_profile LIMIT 1")
    fun observeProfile(): Flow<UserProfileEntity?>

    @Query("SELECT * FROM user_profile LIMIT 1")
    suspend fun getProfile(): UserProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: UserProfileEntity)
}

@Dao
interface TableProgressDao {
    @Query("SELECT * FROM table_progress ORDER BY tableNumber ASC")
    fun observeAll(): Flow<List<TableProgressEntity>>

    @Query("SELECT * FROM table_progress ORDER BY tableNumber ASC")
    suspend fun getAll(): List<TableProgressEntity>

    @Query("SELECT * FROM table_progress WHERE tableNumber = :tableNumber LIMIT 1")
    suspend fun getByTable(tableNumber: Int): TableProgressEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<TableProgressEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: TableProgressEntity)
}

@Dao
interface QuestionHistoryDao {
    @Query("SELECT * FROM question_history ORDER BY timestampMillis DESC LIMIT :limit")
    fun observeRecent(limit: Int = 200): Flow<List<QuestionHistoryEntity>>

    @Query("SELECT * FROM question_history ORDER BY timestampMillis DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 300): List<QuestionHistoryEntity>

    @Insert
    suspend fun insert(entry: QuestionHistoryEntity)

    @Query("SELECT * FROM question_history WHERE synced = 0 LIMIT 100")
    suspend fun getUnsynced(): List<QuestionHistoryEntity>

    @Query("UPDATE question_history SET synced = 1 WHERE id IN (:ids)")
    suspend fun markSynced(ids: List<Long>)
}

@Dao
interface DailyMissionDao {
    @Query("SELECT * FROM daily_missions WHERE dateIso = :dateIso LIMIT 1")
    fun observeMission(dateIso: String): Flow<DailyMissionEntity?>

    @Query("SELECT * FROM daily_missions WHERE dateIso = :dateIso LIMIT 1")
    suspend fun getMission(dateIso: String): DailyMissionEntity?

    @Query("SELECT * FROM daily_missions ORDER BY dateIso DESC LIMIT 35")
    fun observeCalendarHistory(): Flow<List<DailyMissionEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(mission: DailyMissionEntity)
}

@Dao
interface AchievementDao {
    @Query("SELECT * FROM achievements ORDER BY unlocked DESC, rewardXp ASC")
    fun observeAll(): Flow<List<AchievementEntity>>

    @Query("SELECT * FROM achievements")
    suspend fun getAll(): List<AchievementEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMissing(items: List<AchievementEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: AchievementEntity)
}

@Dao
interface InventoryDao {
    @Query("SELECT * FROM inventory_items")
    fun observeAll(): Flow<List<InventoryItemEntity>>

    @Query("SELECT * FROM inventory_items")
    suspend fun getAll(): List<InventoryItemEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMissing(items: List<InventoryItemEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: InventoryItemEntity)
}

@Dao
interface ProtectedAppDao {
    @Query("SELECT * FROM protected_apps ORDER BY isProtected DESC, appName ASC")
    fun observeAll(): Flow<List<ProtectedAppEntity>>

    @Query("SELECT * FROM protected_apps WHERE isProtected = 1")
    suspend fun getProtectedApps(): List<ProtectedAppEntity>

    @Query("SELECT * FROM protected_apps WHERE packageName = :pkg LIMIT 1")
    suspend fun getByPackage(pkg: String): ProtectedAppEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(app: ProtectedAppEntity)

    @Query("DELETE FROM protected_apps WHERE packageName = :pkg")
    suspend fun deleteByPackage(pkg: String)
}

@Dao
interface UnlockHistoryDao {
    @Query("SELECT * FROM unlock_history ORDER BY timestampMillis DESC LIMIT 50")
    fun observeRecent(): Flow<List<UnlockHistoryEntity>>

    @Insert
    suspend fun insert(entry: UnlockHistoryEntity)
}

@Dao
interface GameHighScoreDao {
    @Query("SELECT * FROM game_high_scores")
    fun observeAll(): Flow<List<GameHighScoreEntity>>

    @Query("SELECT * FROM game_high_scores WHERE modeId = :modeId LIMIT 1")
    suspend fun getByMode(modeId: String): GameHighScoreEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(score: GameHighScoreEntity)
}

@Dao
interface SyncQueueDao {
    @Query("SELECT * FROM sync_queue ORDER BY createdAtMillis ASC LIMIT 50")
    suspend fun getPending(): List<SyncQueueEntity>

    @Insert
    suspend fun enqueue(item: SyncQueueEntity)

    @Query("DELETE FROM sync_queue WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)
}

@Dao
interface UserSettingsDao {
    @Query("SELECT * FROM user_settings WHERE id = 1")
    fun observeSettings(): Flow<UserSettingsEntity?>

    @Query("SELECT * FROM user_settings WHERE id = 1")
    suspend fun getSettings(): UserSettingsEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(settings: UserSettingsEntity)
}
