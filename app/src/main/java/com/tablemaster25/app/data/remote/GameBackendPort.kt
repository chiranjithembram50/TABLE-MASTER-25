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

    /**
     * The authoritative room snapshot, always re-read from the server. Screens must gate on THIS,
     * not on the response of the RPC that created or joined the room: that response is stale the
     * moment the host starts the match, which is why only one phone used to start.
     */
    val roomState: StateFlow<RoomStateDto?>

    /** Typed room/player/match changes for the open room, filtered to that room only. */
    val roomChanges: SharedFlow<RoomChange>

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

    /**
     * Creates a private room and stores the shared game configuration with it.
     *
     * [gameMode] is restricted to the two real game types the app already ships: ONLY TABLE and
     * BALLOON POP-UP. [balloonSpeed] is one of the five labelled levels and defaults to MEDIUM,
     * which reproduces the single-player drift exactly. Both are locked by the server once the
     * match has started.
     */
    suspend fun createPrivateRoom(
        mode: String = "FRIEND_1V1",
        gameMode: RoomGameMode = RoomGameMode.ONLY_TABLE,
        balloonSpeed: BalloonSpeedLevel = BalloonSpeedLevel.MEDIUM
    ): Result<QuickMatchResponse>

    suspend fun joinRoomByCode(roomCode: String): Result<QuickMatchResponse>

    /**
     * The single source of truth for one room: status, game mode, balloon speed, the server-issued
     * start instant, the match id and the roster with every player's presence. Called when a room
     * is opened, on every Realtime change, on reconnect and on resume.
     */
    suspend fun getRoomState(roomId: String): Result<RoomStateDto>

    /**
     * Starts the match. Host-only, atomic and idempotent server-side: two competing requests cannot
     * both win, and a repeated request returns the same match instead of creating a second one or
     * regenerating the questions.
     */
    suspend fun startMatch(roomId: String): Result<RoomStateDto>

    /** Changes the room's game mode and balloon speed. Refused by the server once started. */
    suspend fun setRoomGameMode(
        roomId: String,
        gameMode: RoomGameMode,
        balloonSpeed: BalloonSpeedLevel
    ): Result<RoomStateDto>

    /**
     * Reports that this player is still in the room and returns the current snapshot. The server
     * promotes a missing player from DISCONNECTED to OFFLINE only after the grace period, so a
     * single delayed event can never make an opponent look like they left.
     */
    suspend fun heartbeatRoom(roomId: String): Result<RoomStateDto>

    /**
     * Marks this player DISCONNECTED without removing them. Called when the room goes to the
     * background, so the opponent sees "reconnecting" immediately rather than after a timeout.
     */
    suspend fun markRoomDisconnected(roomId: String): Result<Unit>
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

    // ---------------------------------------------------------------------------------
    // Friend system. Every call goes to a SECURITY DEFINER function from migration 010, so
    // Supabase - never one phone's memory - is the authority on who is a friend, what a
    // request's status is, and which match an accepted challenge produced.
    // ---------------------------------------------------------------------------------

    /**
     * FIND FRIEND by Player ID only (`find_player_by_code`). Returns an empty list for
     * PLAYER NOT FOUND. It never queries an email address and the response carries no private
     * account detail: `public.users` is still unreadable to clients.
     */
    suspend fun searchPlayers(query: String): Result<List<FriendSearchDto>>

    /** SEND FRIEND REQUEST. The result says which case applied: SENT, ALREADY_PENDING, ALREADY_FRIENDS or THEY_ALREADY_ASKED. */
    suspend fun sendFriendRequest(receiverId: String): Result<FriendRequestResultDto>

    /** ACCEPT or REJECT a request. Accepting writes both directions of the friendship server-side. */
    suspend fun respondToFriendRequest(requestId: String, accept: Boolean): Result<FriendRespondResultDto>

    /** The confirmed friends list, straight from `list_friends`. Not cached: Supabase is the source. */
    suspend fun fetchFriends(forceRefresh: Boolean = false): Result<List<FriendEntryDto>>

    /** Incoming or outgoing requests from `list_friend_requests`. */
    suspend fun fetchFriendRequests(direction: String = "INCOMING"): Result<List<FriendRequestEntryDto>>

    /** CHALLENGE a friend: creates the invitation row and returns GAME REQUEST SENT - WAITING FOR OPPONENT. */
    suspend fun sendGameInvitation(
        receiverId: String,
        gameMode: String = "ONLY_TABLE",
        balloonSpeed: Int = 3
    ): Result<InvitationSendResultDto>

    /**
     * Answer a challenge. Accepting creates ONE room and ONE match through migration 008's
     * `start_match`, so the response already contains the shared match id and start instant.
     */
    suspend fun respondToGameInvitation(invitationId: String, accept: Boolean): Result<InvitationAcceptDto>

    /** The sender stops waiting while an invitation is still PENDING. */
    suspend fun cancelGameInvitation(invitationId: String): Result<InvitationCancelResultDto>

    /** Every invitation involving this player, both directions, with stale ones already expired. */
    suspend fun fetchGameInvitations(): Result<List<GameInvitationEntryDto>>

    /**
     * Incoming challenges that still need an answer. Updated by the friend-system Realtime channel,
     * by [refreshPendingInvitations] and on app resume, so an invitation that arrives while the
     * player is on ANY screen is shown without a restart or a manual refresh.
     */
    val pendingInvitations: StateFlow<List<GameInvitationEntryDto>>

    /** Opens the friend-system Realtime channel. Independent of [connectRealtimeRoom]. */
    fun connectRealtimeSocial()

    /** Closes the friend-system Realtime channel without touching the room channel. */
    fun disconnectRealtimeSocial()

    /** Re-reads [pendingInvitations] from Supabase. A Realtime event is a hint, never the answer. */
    fun refreshPendingInvitations()

    suspend fun isCurrentUserAdmin(): Result<Boolean>
    suspend fun fetchAdminDashboardMetrics(days: Int = 30): Result<AdminDashboardMetricsDto>
    suspend fun logTelemetryEvent(eventType: String, detail: String = "")

    fun connectRealtimeRoom(roomId: String)
    fun disconnectRealtime()
}
