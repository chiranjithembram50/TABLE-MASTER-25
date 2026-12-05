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

// =====================================================================================
// Friend system - migration 010
// -------------------------------------------------------------------------------------
// Every type below mirrors the JSON a SECURITY DEFINER function returns. The app never reads
// `friend_requests`, `friends` or `game_invitations` directly and never reads `public.users`,
// so no email address or other private account detail can reach a phone.
// =====================================================================================

/** One row of `find_player_by_code`. Search is by Player ID only. */
@Serializable
data class PlayerSearchResultDto(
    val found: Boolean = false,
    @SerialName("searched_code") val searchedCode: String = "",
    @SerialName("user_id") val userId: String = "",
    @SerialName("player_code") val playerCode: String = "",
    @SerialName("display_name") val displayName: String = "Player",
    @SerialName("avatar_id") val avatarId: String? = null,
    @SerialName("robot_skin_id") val robotSkinId: String? = null,
    val level: Int = 1,
    @SerialName("total_xp") val totalXp: Int = 0,
    @SerialName("is_self") val isSelf: Boolean = false,
    /** NONE / SELF / ALREADY_FRIENDS / REQUEST_SENT / REQUEST_RECEIVED / REJECTED. */
    val relationship: String = "NONE",
    @SerialName("request_id") val requestId: String? = null
)

/** What a FIND FRIEND result card renders: name, Player ID and avatar. Nothing private. */
@Serializable
data class FriendSearchDto(
    val id: String = "",
    @SerialName("player_code") val playerCode: String = "",
    @SerialName("user_profiles") val profile: FriendProfileSnippet? = null,
    @SerialName("display_name") val displayName: String = "Player",
    @SerialName("avatar_id") val avatarId: String? = null,
    @SerialName("robot_skin_id") val robotSkinId: String? = null,
    val level: Int = 1,
    @SerialName("total_xp") val totalXp: Int = 0,
    @SerialName("is_self") val isSelf: Boolean = false,
    val relationship: String = "NONE",
    @SerialName("request_id") val requestId: String? = null
)

fun PlayerSearchResultDto.toFriendSearchDto(): FriendSearchDto = FriendSearchDto(
    id = userId,
    playerCode = playerCode,
    profile = FriendProfileSnippet(displayName = displayName, level = level, totalXp = totalXp),
    displayName = displayName,
    avatarId = avatarId,
    robotSkinId = robotSkinId,
    level = level,
    totalXp = totalXp,
    isSelf = isSelf,
    relationship = relationship,
    requestId = requestId
)

@Serializable
data class FriendProfileSnippet(
    @SerialName("display_name") val displayName: String = "Player",
    val level: Int = 1,
    @SerialName("total_xp") val totalXp: Int = 0
)

/** Outcome of `send_friend_request`. The server, not the phone, decides which of these applies. */
@Serializable
data class FriendRequestResultDto(
    /** SENT / ALREADY_PENDING / ALREADY_FRIENDS / THEY_ALREADY_ASKED. */
    val status: String = "",
    @SerialName("request_id") val requestId: String? = null,
    @SerialName("receiver_id") val receiverId: String? = null,
    @SerialName("receiver_code") val receiverCode: String? = null,
    @SerialName("receiver_name") val receiverName: String? = null,
    @SerialName("avatar_id") val avatarId: String? = null,
    val level: Int = 1,
    val message: String = ""
)

/** Outcome of `respond_to_friend_request`. */
@Serializable
data class FriendRespondResultDto(
    /** ACCEPTED / REJECTED. */
    val status: String = "",
    @SerialName("already_responded") val alreadyResponded: Boolean = false,
    @SerialName("request_id") val requestId: String? = null,
    val friend: FriendEntryDto? = null
)

/** One row of `list_friends`: a confirmed friendship, as Supabase holds it. */
@Serializable
data class FriendEntryDto(
    @SerialName("user_id") val userId: String = "",
    @SerialName("player_code") val playerCode: String = "",
    @SerialName("display_name") val displayName: String = "Player",
    @SerialName("avatar_id") val avatarId: String? = null,
    @SerialName("robot_skin_id") val robotSkinId: String? = null,
    val level: Int = 1,
    @SerialName("total_xp") val totalXp: Int = 0,
    val since: String? = null
)

/** One row of `list_friend_requests`, incoming or outgoing. */
@Serializable
data class FriendRequestEntryDto(
    @SerialName("request_id") val requestId: String = "",
    val direction: String = "INCOMING",
    /** PENDING / ACCEPTED / REJECTED - the sender reads this to learn the answer. */
    val status: String = "PENDING",
    @SerialName("other_user_id") val otherUserId: String = "",
    @SerialName("player_code") val playerCode: String = "",
    @SerialName("display_name") val displayName: String = "Player",
    @SerialName("avatar_id") val avatarId: String? = null,
    val level: Int = 1,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("responded_at") val respondedAt: String? = null
)

/** Outcome of `send_game_invitation`. */
@Serializable
data class InvitationSendResultDto(
    /** SENT / ALREADY_PENDING / THEY_ALREADY_CHALLENGED. */
    val status: String = "",
    @SerialName("invitation_id") val invitationId: String? = null,
    @SerialName("receiver_id") val receiverId: String? = null,
    @SerialName("receiver_code") val receiverCode: String? = null,
    @SerialName("receiver_name") val receiverName: String? = null,
    @SerialName("game_mode") val gameMode: String? = null,
    @SerialName("balloon_speed") val balloonSpeed: Int? = null,
    @SerialName("expires_at") val expiresAt: String? = null,
    val message: String = ""
)

/** One row of `list_game_invitations`, incoming or outgoing. */
@Serializable
data class GameInvitationEntryDto(
    @SerialName("invitation_id") val invitationId: String = "",
    val direction: String = "INCOMING",
    /** PENDING / ACCEPTED / REJECTED / CANCELLED / EXPIRED. */
    val status: String = "PENDING",
    @SerialName("game_mode") val gameMode: String = "ONLY_TABLE",
    @SerialName("balloon_speed") val balloonSpeed: Int = 3,
    @SerialName("other_user_id") val otherUserId: String = "",
    @SerialName("player_code") val playerCode: String = "",
    @SerialName("display_name") val displayName: String = "Player",
    @SerialName("avatar_id") val avatarId: String? = null,
    val level: Int = 1,
    /** Present once the invitation became a match: the ONE room both phones share. */
    @SerialName("room_id") val roomId: String? = null,
    @SerialName("match_id") val matchId: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("expires_at") val expiresAt: String? = null,
    @SerialName("responded_at") val respondedAt: String? = null,
    @SerialName("seconds_left") val secondsLeft: Int = 0
)

/**
 * Outcome of `respond_to_game_invitation`.
 *
 * On ACCEPTED the function returns migration 008's full room state merged with the invitation
 * fields, so one response carries everything both phones need: the shared `roomId`, the shared
 * `matchId`, the single server-issued [startsAt] and the seated [players]. Neither player presses
 * Start again - the match already exists and is already counting down.
 */
@Serializable
data class InvitationAcceptDto(
    @SerialName("invitation_id") val invitationId: String? = null,
    @SerialName("invitation_status") val invitationStatus: String = "",
    @SerialName("already_responded") val alreadyResponded: Boolean = false,
    @SerialName("challenger_id") val challengerId: String? = null,
    @SerialName("challenger_code") val challengerCode: String? = null,
    val message: String? = null,
    // --- room state, present when the invitation was accepted ---
    @SerialName("room_id") val roomId: String? = null,
    @SerialName("room_code") val roomCode: String? = null,
    val status: String? = null,
    @SerialName("game_mode") val gameMode: String? = null,
    @SerialName("balloon_speed") val balloonSpeed: Int? = null,
    @SerialName("starts_at") val startsAt: String? = null,
    @SerialName("server_now") val serverNow: String? = null,
    @SerialName("is_host") val isHost: Boolean? = null,
    @SerialName("match_id") val matchId: String? = null,
    @SerialName("match_status") val matchStatus: String? = null,
    @SerialName("total_questions") val totalQuestions: Int? = null,
    val players: List<RoomStatePlayerDto> = emptyList()
) {
    /** True when this response really carries a started match both phones can play. */
    val matchStarted: Boolean
        get() = invitationStatus == "ACCEPTED" && !roomId.isNullOrBlank() && !matchId.isNullOrBlank()
}

/** Outcome of `cancel_game_invitation`. */
@Serializable
data class InvitationCancelResultDto(
    @SerialName("invitation_id") val invitationId: String? = null,
    @SerialName("invitation_status") val invitationStatus: String = "",
    @SerialName("already_responded") val alreadyResponded: Boolean = false,
    @SerialName("room_id") val roomId: String? = null,
    @SerialName("match_id") val matchId: String? = null,
    val message: String = ""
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
