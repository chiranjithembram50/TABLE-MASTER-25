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

    /**
     * Restores a persisted cloud session after an app restart. If the stored access token has
     * expired but a refresh token exists, a silent token refresh is attempted so the player stays
     * signed in. Never invents a session - on failure the caller must show "please sign in".
     */
    suspend fun restoreSession(): Result<SupabaseSession>

    suspend fun signUp(email: String, password: String): Result<SupabaseSession>
    suspend fun signIn(email: String, password: String): Result<SupabaseSession>

    /**
     * Requests a password recovery email.
     *
     * [redirectTo] is sent as the `redirect_to` **request header** (GoTrue reads it from a
     * header or the query string, never from the JSON body) and must be listed in
     * Supabase Dashboard -> Authentication -> URL Configuration -> Redirect URLs; otherwise
     * Supabase falls back to the project Site URL. Passing "" keeps that fallback.
     * The value must be the HTTPS origin of the TABLE MASTER 25 verification website so the
     * player lands on the branded reset page instead of a Supabase page.
     */
    suspend fun recoverPassword(email: String, redirectTo: String = ""): Result<Unit>

    /**
     * Re-sends the account verification email (`POST /auth/v1/resend` with type `signup`).
     * Supabase rate limits email sends, so a failure here is reported, never hidden.
     */
    suspend fun resendVerificationEmail(email: String): Result<Unit>

    /** Revokes the session server-side (best effort) and clears it locally. */
    suspend fun signOut(): Result<Unit>

    /**
     * Asks the real Supabase Auth endpoint whether a social provider (google / facebook) is
     * enabled for this project, so the UI never shows a button that cannot work.
     */
    suspend fun checkOAuthProvider(provider: String): OAuthProviderStatus

    /** Builds the Supabase `/auth/v1/authorize` URL (PKCE) to open in the system browser. */
    fun buildOAuthAuthorizeUrl(provider: String): Result<String>

    /**
     * Consumes the `tablemaster25://auth-callback` deep link, validates the returned session with
     * Supabase and stores it. Never produces a signed-in state without a real access token.
     */
    suspend fun handleOAuthCallback(uri: String): Result<SupabaseSession>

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

    /**
     * Idempotently pushes locally unlocked achievements into `public.user_achievements`.
     * Duplicate (user_id, achievement_id) pairs are ignored by PostgREST, and the existing RLS
     * policy "Users manage own achievements" guarantees a player can only ever write rows for
     * their own `auth.uid()`. Returns the number of achievement ids submitted.
     */
    suspend fun pushUnlockedAchievements(achievementIds: List<String>): Result<Int>

    suspend fun searchPlayers(query: String): Result<List<FriendSearchDto>>
    suspend fun sendFriendRequest(receiverId: String): Result<Unit>
    suspend fun fetchIncomingRequests(forceRefresh: Boolean = false): Result<List<FriendRequestDto>>

    suspend fun isCurrentUserAdmin(): Result<Boolean>
    suspend fun fetchAdminDashboardMetrics(days: Int = 30): Result<AdminDashboardMetricsDto>
    suspend fun logTelemetryEvent(eventType: String, detail: String = "")

    fun connectRealtimeRoom(roomId: String)
    fun disconnectRealtime()
}
