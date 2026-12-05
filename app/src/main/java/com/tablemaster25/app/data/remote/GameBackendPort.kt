package com.tablemaster25.app.data.remote

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Outcome of restoring a persisted Supabase session when the app starts.
 * The role of the user is NEVER part of this result — it is always verified
 * separately against the backend through [GameBackendPort.isCurrentUserAdmin].
 */
sealed class SessionRestoreResult {
    /** No persisted session — the user must register or log in. */
    data object NoSession : SessionRestoreResult()

    /** Access token still valid or successfully refreshed — user is signed in. */
    data object Restored : SessionRestoreResult()

    /** Refresh failed because of a network error; the stored session is kept so offline play keeps working. */
    data object RestoredOffline : SessionRestoreResult()

    /** Supabase rejected the refresh token (revoked / expired) — session cleared, user must sign in again. */
    data object Invalid : SessionRestoreResult()
}

/**
 * Backend-agnostic contract for authentication, matchmaking, multiplayer,
 * leaderboards, friends, offline progress syncing and admin-only operations.
 *
 * The backend endpoint is fixed at build time (BuildConfig.SUPABASE_URL /
 * SUPABASE_ANON_KEY injected by Gradle from GitHub Actions secrets). Normal
 * users can never change it — only the admin-only emergency override below exists,
 * and it is activated solely after the backend verified the signed-in user as admin.
 */
interface GameBackendPort {
    val isConfigured: Boolean
    val realtimeEvents: SharedFlow<String>
    val isRealtimeConnected: StateFlow<Boolean>

    /** True when the client is currently talking to the admin emergency override instead of the build-time endpoint. */
    val usesAdminBackendOverride: Boolean

    fun hasStoredAdminBackendOverride(): Boolean
    fun storeAdminBackendOverride(url: String, anonKey: String)
    fun activateAdminBackendOverride()
    fun clearAdminBackendOverride()

    suspend fun restoreSession(): SessionRestoreResult

    /** Live `GET /auth/v1/health` probe (no account needed); returns the raw health JSON on success. */
    suspend fun backendHealthCheck(): Result<String>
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

    // ---- Admin-only operations. Every one of them is additionally enforced server-side
    //      (SECURITY DEFINER RPCs that call public.is_current_user_admin()). ----
    suspend fun isCurrentUserAdmin(): Result<Boolean>
    suspend fun fetchAdminDashboardMetrics(days: Int = 30): Result<AdminDashboardMetricsDto>
    suspend fun adminListUsers(limit: Int = 50, offset: Int = 0, search: String = ""): Result<List<AdminUserDto>>
    suspend fun adminSetUserRole(userId: String, role: String): Result<AdminRoleUpdateDto>
    suspend fun adminListRecentMatches(limit: Int = 30): Result<List<AdminMatchDto>>
    suspend fun adminGameStats(): Result<List<AdminTableStatDto>>
    suspend fun logTelemetryEvent(eventType: String, detail: String = "")

    fun connectRealtimeRoom(roomId: String)
    fun disconnectRealtime()
}
