package com.tablemaster25.app.data.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant

/**
 * Pure, unit-testable logic for real-time multiplayer synchronisation.
 *
 * WHY THIS FILE EXISTS
 * --------------------
 * Two phones could join the same room and only one of them ever started the match. The match used
 * to be created as a side effect of the join call that happened to fill the room, and its id was
 * returned only to that caller - so the other phone had no way at all to learn a match existed.
 * The fix is that Supabase is now the single authority for room state (migration 008): the host
 * calls `start_match`, which writes a shared `starts_at`, and BOTH phones read that same row -
 * through Realtime when it works and through `get_room_state` whenever it might not.
 *
 * Everything in here is free of Android, Compose, coroutines and networking so the decisions that
 * used to be wrong can be asserted directly in unit tests:
 *  - which Realtime tables are subscribed (the old subscription watched only multiplayer_players,
 *    so the room-status update that starts a match produced no event at all),
 *  - how a countdown is derived from SERVER timestamps, never from a device clock,
 *  - when an opponent may be called offline, and when they may not,
 *  - which game mode and balloon speed a room carries.
 */

/** The only two game types a room can be created with. */
enum class RoomGameMode(val wire: String, val label: String, val description: String) {
    ONLY_TABLE(
        "ONLY_TABLE",
        "ONLY TABLE",
        "Normal multiplication-table questions, answered in order."
    ),
    BALLOON_POPUP(
        "BALLOON_POPUP",
        "BALLOON POP-UP",
        "The Balloon Pop-up game. Both players pop the same answers at the same speed."
    );

    companion object {
        /** Falls back to [ONLY_TABLE] for an unknown or missing value, never to a crash. */
        fun fromWire(value: String?): RoomGameMode =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) } ?: ONLY_TABLE
    }
}

/**
 * The five horizontal slider positions for balloon movement speed.
 *
 * [multiplier] scales the SAME per-tick drift the single-player Balloon Pop game has always used,
 * so MEDIUM (the default) reproduces existing behaviour exactly and no balloon appearance, scoring
 * or collision rule changes. VERY LOW drifts slowly; VERY HIGH drifts much faster.
 */
enum class BalloonSpeedLevel(val wire: Int, val label: String, val multiplier: Float) {
    VERY_LOW(1, "VERY LOW", 0.45f),
    LOW(2, "LOW", 0.70f),
    MEDIUM(3, "MEDIUM", 1.00f),
    HIGH(4, "HIGH", 1.55f),
    VERY_HIGH(5, "VERY HIGH", 2.30f);

    /** The base drift per animation tick, from the single-player default of 0.012f. */
    fun baseSpeed(): Float = SINGLE_PLAYER_BASE_SPEED * multiplier

    companion object {
        /** The drift the Balloon Pop game has always used at level 1. MEDIUM keeps it unchanged. */
        const val SINGLE_PLAYER_BASE_SPEED = 0.012f

        val DEFAULT: BalloonSpeedLevel get() = MEDIUM

        fun fromWire(value: Int?): BalloonSpeedLevel =
            entries.firstOrNull { it.wire == value } ?: DEFAULT

        /** Slider positions are 0-based; the database stores 1-based. */
        fun fromSliderPosition(position: Int): BalloonSpeedLevel =
            entries.getOrElse(position) { DEFAULT }

        fun sliderPositionOf(level: BalloonSpeedLevel): Int = entries.indexOf(level)
    }
}

/** Presence of one player in a room, exactly as the server records it. */
enum class PlayerPresence(val wire: String) {
    CONNECTED("CONNECTED"),
    /** Connection lost; the grace period is running and they may still come back. */
    DISCONNECTED("DISCONNECTED"),
    /** Grace period elapsed. Confirmed offline; the opponent may now win by forfeit. */
    OFFLINE("OFFLINE"),
    /** The player explicitly exited. */
    LEFT("LEFT");

    /** Gone for good: cannot come back and may not be waited for. */
    val isGone: Boolean get() = this == OFFLINE || this == LEFT

    companion object {
        fun fromWire(value: String?, isConnected: Boolean = true): PlayerPresence =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) }
                ?: if (isConnected) CONNECTED else DISCONNECTED
    }
}

/** What the room screen should say about the other player. */
enum class OpponentStatus {
    /** Nobody has joined yet. */
    WAITING_FOR_PLAYER,
    /** Everyone else is present and heartbeating. */
    CONNECTED,
    /** Somebody's connection dropped but the grace period has not elapsed. */
    RECONNECTING,
    /** Somebody explicitly left. */
    LEFT,
    /** Somebody was confirmed offline after the grace period. */
    OFFLINE,
    /** A mix: at least one gone, at least one still here (group rooms). */
    MIXED;

    /**
     * True when the player may finish and be awarded the win by forfeit.
     *
     * Only when EVERY opponent is confirmed gone. While anyone is still connected - even in a group
     * room where somebody else has left - the match continues normally, because awarding a win while
     * a real opponent is still playing would be both wrong and exploitable.
     */
    val forfeitAvailable: Boolean get() = this == LEFT || this == OFFLINE

    /** The message shown on the connected player's screen. Never blank while a match is live. */
    fun banner(opponentName: String): String = when (this) {
        WAITING_FOR_PLAYER -> "Waiting for a second player to join the room."
        CONNECTED -> ""
        RECONNECTING -> "$opponentName lost connection. Waiting for them to return…"
        LEFT -> "OPPONENT LEFT THE MATCH. You can finish and win by forfeit."
        OFFLINE -> "OPPONENT OFFLINE. You can finish and win by forfeit."
        MIXED -> "Some players left the match. The players still connected are carrying on."
    }
}

/**
 * A countdown anchored to SERVER time.
 *
 * The server returns `starts_at` and `server_now` in the same response, so their difference is a
 * pure duration that is correct on any device regardless of that device's clock. The client then
 * measures how long ago it received the response with [System.nanoTime]-style monotonic time. A
 * phone with the wrong date, or one that was asleep, therefore still starts the match at the same
 * instant as its opponent - which a local timer could never guarantee.
 */
data class MatchCountdown(
    /** Server-issued delay between "now on the server" and the match start, in millis. */
    val serverDelayMillis: Long,
    /** Monotonic timestamp (elapsed real time nanos) when this snapshot was received. */
    val receivedAtElapsedNanos: Long
) {
    /** Milliseconds left before the match starts, at the given monotonic timestamp. Never negative. */
    fun remainingMillis(atElapsedNanos: Long = monotonicNow()): Long {
        val elapsedSinceReceived = (atElapsedNanos - receivedAtElapsedNanos) / 1_000_000L
        return (serverDelayMillis - elapsedSinceReceived).coerceAtLeast(0L)
    }

    /** True once the shared start instant has passed. */
    fun hasStarted(atElapsedNanos: Long = monotonicNow()): Boolean =
        remainingMillis(atElapsedNanos) <= 0L

    /** The number shown on screen: 3, 2, 1 then START. Capped so a long delay never shows 12. */
    fun displayNumber(atElapsedNanos: Long = monotonicNow()): Int {
        val remaining = remainingMillis(atElapsedNanos)
        if (remaining <= 0L) return 0
        val seconds = ((remaining + 999L) / 1000L).toInt()
        return seconds.coerceIn(1, MAX_SHOWN_SECONDS)
    }

    companion object {
        const val MAX_SHOWN_SECONDS = 3

        /**
         * Monotonic clock. Deliberately NOT [System.currentTimeMillis]: wall-clock time can jump
         * when the network resynchronises the device, which would restart or skip the countdown.
         */
        fun monotonicNow(): Long = System.nanoTime()

        /**
         * Builds a countdown from a room-state snapshot.
         *
         * Returns null when the room has no start time yet (still waiting) or when the timestamps
         * cannot be parsed, so the caller keeps showing the lobby instead of a broken countdown.
         */
        fun from(startsAt: String?, serverNow: String?, receivedAtElapsedNanos: Long = monotonicNow()): MatchCountdown? {
            if (startsAt.isNullOrBlank() || serverNow.isNullOrBlank()) return null
            val start = parseInstant(startsAt) ?: return null
            val now = parseInstant(serverNow) ?: return null
            val delay = start.toEpochMilli() - now.toEpochMilli()
            return MatchCountdown(delay.coerceAtLeast(0L), receivedAtElapsedNanos)
        }

        /** True when the shared start instant is already behind us, i.e. a late joiner. */
        fun alreadyStarted(startsAt: String?, serverNow: String?): Boolean {
            val start = startsAt?.let { parseInstant(it) } ?: return false
            val now = serverNow?.let { parseInstant(it) } ?: return false
            return !start.isAfter(now)
        }

        private fun parseInstant(value: String): Instant? = try {
            Instant.parse(value.trim())
        } catch (_: Exception) {
            null
        }
    }
}

/** Which room a Realtime change belongs to, and what changed. */
data class RoomChange(val table: String, val eventType: String) {
    val isRoomTable: Boolean get() = table == TABLE_ROOMS
    val isPlayerTable: Boolean get() = table == TABLE_PLAYERS
    val isMatchTable: Boolean get() = table == TABLE_MATCHES

    /** Anything that can change what a phone should render right now. */
    val isRelevant: Boolean get() = isRoomTable || isPlayerTable || isMatchTable

    companion object {
        const val TABLE_ROOMS = "multiplayer_rooms"
        const val TABLE_PLAYERS = "multiplayer_players"
        const val TABLE_MATCHES = "multiplayer_matches"
    }
}

/**
 * Realtime plumbing, kept pure so the subscription itself is testable.
 *
 * THE BUG THIS FIXES: the old subscription watched only `multiplayer_players`. Starting a match
 * updates `multiplayer_rooms` and inserts into `multiplayer_matches`, so the other phone received
 * no event whatsoever and stayed on the waiting screen forever.
 */
object RealtimeProtocol {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Every table whose changes must reach a phone that is sitting in a room. */
    val SUBSCRIBED_TABLES: List<String> = listOf(
        RoomChange.TABLE_ROOMS,
        RoomChange.TABLE_PLAYERS,
        RoomChange.TABLE_MATCHES
    )

    fun topic(roomId: String): String =
        "realtime:public:${RoomChange.TABLE_PLAYERS}:room_id=eq.$roomId"

    /**
     * The `phx_join` message that subscribes one channel to all three tables for one room.
     *
     * All three carry a `room_id` column, so all three are filtered by it: a phone receives only
     * its own room's changes. The filter also works for DELETE because migration 009 sets
     * `REPLICA IDENTITY FULL` on these tables - with the default replica identity a DELETE would
     * carry only the primary key and the `room_id` filter would silently drop it, which is how a
     * player leaving could go unnoticed. [belongsToRoom] still re-checks locally as a safety net.
     */
    fun joinMessage(roomId: String, accessToken: String, ref: String = "1"): JsonObject = buildJsonObject {
        put("topic", topic(roomId))
        put("event", "phx_join")
        put("payload", buildJsonObject {
            put("config", buildJsonObject {
                put("postgres_changes", JsonArray(SUBSCRIBED_TABLES.map { table ->
                    buildJsonObject {
                        put("event", "*")
                        put("schema", "public")
                        put("table", table)
                        put("filter", "room_id=eq.$roomId")
                    }
                }))
            })
            put("access_token", accessToken)
        })
        put("ref", ref)
    }

    fun heartbeatMessage(ref: String): JsonObject = buildJsonObject {
        put("topic", "phoenix")
        put("event", "heartbeat")
        put("payload", buildJsonObject { })
        put("ref", ref)
    }

    /** The three social tables migration 010 published to `supabase_realtime`. */
    val SOCIAL_TABLES: List<String> = listOf("friend_requests", "friends", "game_invitations")

    fun socialTopic(userId: String): String = "realtime:social:$userId"

    /**
     * The `phx_join` message for the FRIEND SYSTEM, on its own channel so it never disturbs the
     * room channel a player may already be sitting in.
     *
     * Each table is filtered on BOTH of its user columns, because a player is the sender on one row
     * and the receiver on another, and must hear about both. Migration 010 sets
     * `REPLICA IDENTITY FULL` on all three tables, which is what lets a column filter survive an
     * UPDATE or a DELETE: with the default identity a DELETE carries only the primary key and the
     * filter would silently drop it - the same defect migration 009 fixed for the room tables.
     */
    fun socialJoinMessage(userId: String, accessToken: String, ref: String = "1"): JsonObject = buildJsonObject {
        put("topic", socialTopic(userId))
        put("event", "phx_join")
        put("payload", buildJsonObject {
            put("config", buildJsonObject {
                put("postgres_changes", JsonArray(
                    listOf(
                        socialFilter("friend_requests", "receiver_id", userId),
                        socialFilter("friend_requests", "sender_id", userId),
                        socialFilter("friends", "user_id", userId),
                        socialFilter("friends", "friend_id", userId),
                        socialFilter("game_invitations", "receiver_id", userId),
                        socialFilter("game_invitations", "sender_id", userId)
                    )
                ))
            })
            put("access_token", accessToken)
        })
        put("ref", ref)
    }

    private fun socialFilter(table: String, column: String, userId: String): JsonObject = buildJsonObject {
        put("event", "*")
        put("schema", "public")
        put("table", table)
        put("filter", "$column=eq.$userId")
    }

    /**
     * True when a raw frame carries at least one row change, whatever the table. The friend system
     * treats an event as a HINT to re-read Supabase, never as the new state itself, so this does not
     * need to decode the row.
     */
    fun isChangeFrame(rawMessage: String): Boolean = rawMessage.contains("\"postgres_changes\"")

    /**
     * Turns one raw websocket frame into a [RoomChange], or null when the frame carries no row
     * change (join replies, heartbeats, presence, system frames).
     */
    fun parseChange(rawMessage: String): RoomChange? {
        if (rawMessage.isBlank()) return null
        val root = try {
            json.parseToJsonElement(rawMessage).jsonObject
        } catch (_: Exception) {
            return null
        }
        if (root["event"].textOrNull() != "postgres_changes") return null
        val data = root["payload"]?.jsonObject?.get("data")?.jsonObject ?: return null
        val table = data["table"].textOrNull() ?: return null
        val eventType = data["eventType"].textOrNull() ?: return null
        return RoomChange(table, eventType)
    }

    /**
     * Whether a change belongs to the room this phone is in. Rows carry `room_id` directly, or a
     * match id whose room we know; anything unrecognised is accepted only for the match table,
     * which is subscribed unfiltered, and then verified against [knownMatchIds].
     */
    fun belongsToRoom(
        rawMessage: String,
        roomId: String,
        knownMatchIds: Set<String> = emptySet()
    ): Boolean {
        val root = try {
            json.parseToJsonElement(rawMessage).jsonObject
        } catch (_: Exception) {
            return false
        }
        val data = root["payload"]?.jsonObject?.get("data")?.jsonObject ?: return false
        for (key in listOf("new", "old")) {
            val record = data[key]?.jsonObject ?: continue
            if (record["room_id"].textOrNull() == roomId) return true
            val matchId = record["id"].textOrNull()
            if (matchId != null && knownMatchIds.contains(matchId)) return true
        }
        return false
    }

    /** Text of a JSON primitive, or null when the key is absent or not a primitive. */
    private fun kotlinx.serialization.json.JsonElement?.textOrNull(): String? = try {
        this?.jsonPrimitive?.content
    } catch (_: Exception) {
        null
    }
}

/** Derives what the room screen shows about the OTHER players, from the server's own roster. */
object OpponentWatcher {
    /**
     * @param players    the roster exactly as `get_room_state` returned it
     * @param selfUserId this phone's own user id, so a player is never their own opponent
     */
    fun status(players: List<RoomStatePlayerDto>, selfUserId: String): OpponentStatus {
        val others = players.filter { it.userId.isNotBlank() && it.userId != selfUserId }
        if (others.isEmpty()) return OpponentStatus.WAITING_FOR_PLAYER

        val presence = others.map { PlayerPresence.fromWire(it.playerState, it.isConnected) }
        val gone = presence.filter { it.isGone }
        val here = presence.filter { !it.isGone }

        return when {
            gone.isEmpty() && presence.all { it == PlayerPresence.CONNECTED } -> OpponentStatus.CONNECTED
            gone.isEmpty() -> OpponentStatus.RECONNECTING
            here.isEmpty() && gone.all { it == PlayerPresence.LEFT } -> OpponentStatus.LEFT
            here.isEmpty() && gone.all { it == PlayerPresence.OFFLINE } -> OpponentStatus.OFFLINE
            here.isEmpty() -> OpponentStatus.MIXED
            else -> OpponentStatus.MIXED
        }
    }

    /** The name used in the banner; the first opponent, or a neutral phrase when there is none. */
    fun opponentName(players: List<RoomStatePlayerDto>, selfUserId: String): String =
        players.firstOrNull { it.userId.isNotBlank() && it.userId != selfUserId }?.displayName
            ?.takeIf { it.isNotBlank() }
            ?: "Your opponent"

    /** True when the server has recorded a winner for this match. */
    fun hasRecordedWinner(state: RoomStateDto): Boolean = !state.winnerId.isNullOrBlank()
}
