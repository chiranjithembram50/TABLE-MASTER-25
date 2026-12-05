package com.tablemaster25.app.data.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class SupabaseSession(
    @SerialName("access_token") val accessToken: String = "",
    @SerialName("refresh_token") val refreshToken: String = "",
    @SerialName("expires_in") val expiresIn: Long = 3600L,
    val user: SupabaseAuthUser? = null,
    /**
     * Absolute expiry of [accessToken] in epoch millis, derived from `expires_in` when the token is
     * stored. 0 means "unknown / legacy session saved before expiry tracking existed".
     */
    val expiresAtMillis: Long = 0L,
    /**
     * True when Supabase accepted the sign-up but returned NO access token because the project has
     * "Confirm email" enabled. The player is NOT authenticated yet: the UI must tell them to check
     * their inbox and must never claim they are signed in.
     */
    val requiresEmailConfirmation: Boolean = false,
    /**
     * True when a sign-up response contains an empty `identities` array - GoTrue's way of reporting
     * "this email is already registered" without leaking account existence.
     */
    val alreadyRegistered: Boolean = false
) {
    val userId: String get() = user?.id.orEmpty()
    val email: String get() = user?.email.orEmpty()

    /** Only a session that carries an access token can authenticate cloud reads/writes. */
    val isAuthenticated: Boolean get() = accessToken.isNotBlank()
}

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
    val status: String = "WAITING",
    /** Added by migration 008. Empty/absent when talking to an older backend. */
    @SerialName("host_id") val hostId: String? = null,
    @SerialName("is_host") val isHost: Boolean = false,
    @SerialName("game_mode") val gameMode: String = "ONLY_TABLE",
    @SerialName("balloon_speed") val balloonSpeed: Int = 3,
    @SerialName("starts_at") val startsAt: String? = null
) {
    val gameModeEnum: RoomGameMode get() = RoomGameMode.fromWire(gameMode)
    val balloonSpeedLevel: BalloonSpeedLevel get() = BalloonSpeedLevel.fromWire(balloonSpeed)
}

/**
 * One row of a room roster, as returned inside [RoomStateDto].
 *
 * Carries only what another player is allowed to see: a display name, a score and presence. No
 * email address and no account detail is ever part of a room payload.
 */
@Serializable
data class RoomStatePlayerDto(
    @SerialName("user_id") val userId: String = "",
    @SerialName("display_name") val displayName: String = "",
    val score: Int = 0,
    @SerialName("correct_count") val correctCount: Int = 0,
    @SerialName("question_index") val questionIndex: Int = 0,
    @SerialName("is_connected") val isConnected: Boolean = true,
    @SerialName("player_state") val playerState: String = "CONNECTED",
    @SerialName("is_host") val isHost: Boolean = false,
    @SerialName("is_self") val isSelf: Boolean = false
) {
    val presence: PlayerPresence get() = PlayerPresence.fromWire(playerState, isConnected)
}

/**
 * The authoritative room snapshot returned by the `get_room_state` RPC (migration 008).
 *
 * This - not a remembered RPC response - is what decides whether a match has started. Both phones
 * read the same row, so they cannot disagree. It is fetched when a room is opened, whenever a
 * Realtime event arrives, whenever the socket reconnects, and on every heartbeat, which is how a
 * delayed or missed event is recovered from instead of leaving a player on the waiting screen.
 */
@Serializable
data class RoomStateDto(
    @SerialName("room_id") val roomId: String = "",
    @SerialName("room_code") val roomCode: String = "",
    val status: String = "WAITING",
    val mode: String = "FRIEND_1V1",
    @SerialName("game_mode") val gameMode: String = "ONLY_TABLE",
    @SerialName("balloon_speed") val balloonSpeed: Int = 3,
    /** Server-authoritative start instant, ISO-8601 UTC. Null until the host starts the match. */
    @SerialName("starts_at") val startsAt: String? = null,
    /** The server's clock at the moment of the response; with [startsAt] it gives a skew-free delay. */
    @SerialName("server_now") val serverNow: String? = null,
    @SerialName("host_id") val hostId: String? = null,
    @SerialName("is_host") val isHost: Boolean = false,
    @SerialName("max_players") val maxPlayers: Int = 2,
    @SerialName("current_players") val currentPlayers: Int = 0,
    @SerialName("expires_at") val expiresAt: String? = null,
    @SerialName("offline_grace_seconds") val offlineGraceSeconds: Int = 45,
    @SerialName("match_id") val matchId: String? = null,
    @SerialName("match_status") val matchStatus: String? = null,
    @SerialName("total_questions") val totalQuestions: Int = 20,
    @SerialName("winner_id") val winnerId: String? = null,
    @SerialName("result_reason") val resultReason: String? = null,
    val players: List<RoomStatePlayerDto> = emptyList()
) {
    val gameModeEnum: RoomGameMode get() = RoomGameMode.fromWire(gameMode)
    val balloonSpeedLevel: BalloonSpeedLevel get() = BalloonSpeedLevel.fromWire(balloonSpeed)

    /** True once the host has started the match and a match row exists. */
    val hasMatch: Boolean get() = !matchId.isNullOrBlank()

    /**
     * True when this phone may open the game screen: a match exists and the shared countdown has
     * elapsed according to SERVER time, never according to this device's clock.
     */
    fun mayStartGame(atElapsedNanos: Long = MatchCountdown.monotonicNow()): Boolean {
        if (!hasMatch) return false
        val countdown = MatchCountdown.from(startsAt, serverNow, atElapsedNanos) ?: return true
        return countdown.hasStarted(atElapsedNanos)
    }

    /** The countdown to render, or null while the room is still waiting for a start. */
    fun countdown(atElapsedNanos: Long = MatchCountdown.monotonicNow()): MatchCountdown? =
        MatchCountdown.from(startsAt, serverNow, atElapsedNanos)

    fun selfId(): String = players.firstOrNull { it.isSelf }?.userId.orEmpty()
}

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
    @SerialName("winner_score") val winnerScore: Int = 0,
    /** SCORE, FORFEIT or NO_WINNER. Added by migration 008; null against an older backend. */
    @SerialName("result_reason") val resultReason: String? = null,
    /** True when the match was already finalised, so this call changed nothing and paid nothing. */
    @SerialName("already_final") val alreadyFinal: Boolean = false
) {
    /** True when the win came from the opponent leaving or going offline rather than from score. */
    val isForfeit: Boolean get() = resultReason?.equals("FORFEIT", ignoreCase = true) == true
    val isNoWinner: Boolean get() = resultReason?.equals("NO_WINNER", ignoreCase = true) == true
}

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
    @SerialName("is_connected") val isConnected: Boolean = true,
    @SerialName("player_state") val playerState: String = "CONNECTED"
) {
    val presence: PlayerPresence get() = PlayerPresence.fromWire(playerState, isConnected)
}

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
