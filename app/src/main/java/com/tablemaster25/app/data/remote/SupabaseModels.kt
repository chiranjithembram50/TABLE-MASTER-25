package com.tablemaster25.app.data.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class SupabaseSession(
    @SerialName("access_token") val accessToken: String = "",
    @SerialName("refresh_token") val refreshToken: String = "",
    @SerialName("expires_in") val expiresIn: Long = 3600L,
    val user: SupabaseAuthUser? = null
)

@Serializable
data class SupabaseAuthUser(
    val id: String = "",
    val email: String? = null
)

@Serializable
data class QuickMatchResponse(
    @SerialName("room_id") val roomId: String = "",
    @SerialName("room_code") val roomCode: String = "",
    @SerialName("match_id") val matchId: String? = null,
    val status: String = "WAITING"
)

@Serializable
data class MatchQuestionDto(
    val id: String = "",
    @SerialName("match_id") val matchId: String = "",
    @SerialName("question_index") val questionIndex: Int = 0,
    @SerialName("table_number") val tableNumber: Int = 2,
    val multiplier: Int = 2,
    val options: List<Int> = emptyList()
)

@Serializable
data class SubmitAnswerResponse(
    @SerialName("is_correct") val isCorrect: Boolean = false,
    @SerialName("correct_answer") val correctAnswer: Int = 0,
    @SerialName("points_awarded") val pointsAwarded: Int = 0
)

@Serializable
data class FinalizeMatchResponse(
    @SerialName("match_id") val matchId: String = "",
    @SerialName("winner_id") val winnerId: String? = null,
    @SerialName("winner_name") val winnerName: String? = null,
    @SerialName("winner_score") val winnerScore: Int = 0
)

@Serializable
data class OfflineSyncResponse(
    @SerialName("synced_questions") val syncedQuestions: Int = 0,
    @SerialName("xp_granted") val xpGranted: Int = 0,
    @SerialName("all_time_xp") val allTimeXp: Int = 0
)

@Serializable
data class RoomPlayerDto(
    val id: String = "",
    @SerialName("room_id") val roomId: String = "",
    @SerialName("user_id") val userId: String = "",
    @SerialName("display_name") val displayName: String = "",
    val score: Int = 0,
    @SerialName("correct_count") val correctCount: Int = 0,
    @SerialName("current_question_index") val currentQuestionIndex: Int = 0,
    @SerialName("is_connected") val isConnected: Boolean = true
)

@Serializable
data class LeaderboardEntryDto(
    @SerialName("user_id") val userId: String = "",
    @SerialName("display_name") val displayName: String = "",
    @SerialName("avatar_id") val avatarId: String = "avatar_astronaut",
    @SerialName("daily_xp") val dailyXp: Int = 0,
    @SerialName("weekly_xp") val weeklyXp: Int = 0,
    @SerialName("monthly_xp") val monthlyXp: Int = 0,
    @SerialName("all_time_xp") val allTimeXp: Int = 0,
    @SerialName("accuracy_percent") val accuracyPercent: Int = 0,
    @SerialName("highest_streak") val highestStreak: Int = 0
)

@Serializable
data class FriendSearchDto(
    val id: String = "",
    @SerialName("player_code") val playerCode: String = "",
    @SerialName("user_profiles") val profile: FriendProfileSnippet? = null
)

@Serializable
data class FriendProfileSnippet(
    @SerialName("display_name") val displayName: String = "Player",
    val level: Int = 1,
    @SerialName("total_xp") val totalXp: Int = 0
)

/** Row of the public display-name search used by friend invites (never exposes emails). */
@Serializable
data class PlayerNameSearchRow(
    @SerialName("user_id") val userId: String = "",
    @SerialName("display_name") val displayName: String = "Player",
    val level: Int = 1,
    @SerialName("total_xp") val totalXp: Int = 0
)

@Serializable
data class FriendRequestDto(
    val id: String = "",
    @SerialName("sender_id") val senderId: String = "",
    @SerialName("receiver_id") val receiverId: String = "",
    val status: String = "PENDING"
)

@Serializable
data class TournamentDto(
    val id: String = "",
    val title: String = "",
    val cadence: String = "DAILY",
    val status: String = "ACTIVE",
    @SerialName("reward_coins") val rewardCoins: Int = 300,
    @SerialName("reward_diamonds") val rewardDiamonds: Int = 5
)

@Serializable
data class AdminDailySeriesPoint(
    val date: String = "",
    val dau: Int = 0,
    val matches: Int = 0,
    val failures: Int = 0
)

// ---- Admin-only DTOs (returned by admin-gated SECURITY DEFINER RPCs, migration 006) ----

@Serializable
data class AdminUserDto(
    val id: String = "",
    val email: String = "",
    @SerialName("player_code") val playerCode: String = "",
    val role: String = "player",
    @SerialName("display_name") val displayName: String = "Player",
    val level: Int = 1,
    @SerialName("total_xp") val totalXp: Long = 0L,
    @SerialName("total_questions") val totalQuestions: Long = 0L,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("last_seen_at") val lastSeenAt: String = ""
)

@Serializable
data class AdminRoleUpdateDto(
    val ok: Boolean = false,
    @SerialName("user_id") val userId: String = "",
    val role: String = "player"
)

@Serializable
data class AdminMatchDto(
    val id: String = "",
    val mode: String = "",
    val status: String = "",
    @SerialName("started_at") val startedAt: String = "",
    @SerialName("ended_at") val endedAt: String? = null,
    @SerialName("player_count") val playerCount: Long = 0L,
    @SerialName("answers_submitted") val answersSubmitted: Long = 0L
)

@Serializable
data class AdminTableStatDto(
    @SerialName("table_number") val tableNumber: Int = 0,
    val attempts: Long = 0L,
    val correct: Long = 0L,
    @SerialName("accuracy_percent") val accuracyPercent: Int = 0
)

@Serializable
data class AdminDashboardMetricsDto(
    @SerialName("total_registered_users") val totalRegisteredUsers: Long? = null,
    @SerialName("daily_active_users") val dailyActiveUsers: Long? = null,
    @SerialName("monthly_active_users") val monthlyActiveUsers: Long? = null,
    @SerialName("currently_online_users") val currentlyOnlineUsers: Long? = null,
    @SerialName("active_multiplayer_matches") val activeMultiplayerMatches: Long? = null,
    @SerialName("peak_simultaneous_connections") val peakSimultaneousConnections: Int? = null,
    @SerialName("database_storage_bytes") val databaseStorageBytes: Long? = null,
    @SerialName("failed_matchmaking_requests") val failedMatchmakingRequests: Long? = null,
    @SerialName("authentication_failures") val authenticationFailures: Long? = null,
    @SerialName("database_errors") val databaseErrors: Long? = null,
    @SerialName("daily_series") val dailySeries: List<AdminDailySeriesPoint> = emptyList(),
    @SerialName("synced_at") val syncedAt: String = ""
)
