package com.tablemaster25.app.data.remote

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Backend-agnostic contract for authentication, matchmaking, multiplayer,
 * leaderboards, friends, and offline progress syncing.
 * Implementing this interface allows migrating away from Supabase in the future
 * without rewriting UI, game modes, or local learning engines.
 */
interface GameBackendPort {
    val isConfigured: Boolean
    val realtimeEvents: SharedFlow<String>
    val isRealtimeConnected: StateFlow<Boolean>

    fun updateRuntimeConfig(url: String, anonKey: String)
    fun isSignedIn(): Boolean
    fun getUserId(): String
    fun getUserEmail(): String
    fun clearSession()

    suspend fun signUp(email: String, password: String): Result<SupabaseSession>
    suspend fun signIn(email: String, password: String): Result<SupabaseSession>
    suspend fun recoverPassword(email: String): Result<Unit>

    suspend fun joinOrCreateQuickMatch(mode: String, skillTier: Int): Result<QuickMatchResponse>
    suspend fun createPrivateRoom(mode: String = "FRIEND_1V1"): Result<QuickMatchResponse>
    suspend fun joinRoomByCode(roomCode: String): Result<QuickMatchResponse>
    suspend fun fetchMatchQuestions(matchId: String): Result<List<MatchQuestionDto>>
    suspend fun submitMatchAnswer(
        matchId: String,
        questionIndex: Int,
        submittedAnswer: Int,
        responseTimeMs: Long
    ): Result<SubmitAnswerResponse>
    suspend fun finalizeMatch(matchId: String): Result<FinalizeMatchResponse>
    suspend fun leaveRoom(roomId: String, permanent: Boolean = true): Result<Unit>
    suspend fun fetchRoomPlayers(roomId: String): Result<List<RoomPlayerDto>>

    suspend fun fetchLeaderboard(orderColumn: String = "all_time_xp", limit: Int = 50, forceRefresh: Boolean = false): Result<List<LeaderboardEntryDto>>
    suspend fun fetchFriendsLeaderboard(limit: Int = 50, forceRefresh: Boolean = false): Result<List<LeaderboardEntryDto>>
    suspend fun fetchTournaments(forceRefresh: Boolean = false): Result<List<TournamentDto>>
    suspend fun syncOfflineBatch(
        deltaQuestions: Int,
        deltaCorrect: Int,
        accuracyPercent: Int,
        longestStreak: Int
    ): Result<OfflineSyncResponse>

    suspend fun searchPlayers(query: String): Result<List<FriendSearchDto>>
    suspend fun sendFriendRequest(receiverId: String): Result<Unit>
    suspend fun fetchIncomingRequests(forceRefresh: Boolean = false): Result<List<FriendRequestDto>>

    suspend fun isCurrentUserAdmin(): Result<Boolean>
    suspend fun fetchAdminDashboardMetrics(days: Int = 30): Result<AdminDashboardMetricsDto>
    suspend fun logTelemetryEvent(eventType: String, detail: String = "")

    fun connectRealtimeRoom(roomId: String)
    fun disconnectRealtime()
}
