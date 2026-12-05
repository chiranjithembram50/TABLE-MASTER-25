package com.tablemaster25.app

import com.tablemaster25.app.data.remote.BalloonSpeedLevel
import com.tablemaster25.app.data.remote.MatchCountdown
import com.tablemaster25.app.data.remote.OpponentStatus
import com.tablemaster25.app.data.remote.OpponentWatcher
import com.tablemaster25.app.data.remote.PlayerPresence
import com.tablemaster25.app.data.remote.RealtimeProtocol
import com.tablemaster25.app.data.remote.RoomChange
import com.tablemaster25.app.data.remote.RoomGameMode
import com.tablemaster25.app.data.remote.RoomStateDto
import com.tablemaster25.app.data.remote.RoomStatePlayerDto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Unit tests for the real-time multiplayer start / presence / room-configuration logic.
 *
 * These cover the client half of the fix for "host starts the match, the other phone stays on the
 * waiting screen". The database half is covered by `supabase/tests/match_start_sync.sql`, which is
 * run against the live project and asserts the server-side guarantees (host-only start, atomic and
 * idempotent start, one ACTIVE match per room, grace-period offline, forfeit without duplicate
 * rewards).
 *
 * Nothing here invents an opponent: every assertion is about how the app reacts to server data.
 */
class MultiplayerStartSyncTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // ------------------------------------------------------------------
    // Room game mode (Part 3)
    // ------------------------------------------------------------------

    @Test
    fun onlyTheTwoShippedGameTypesAreOffered() {
        assertEquals(2, RoomGameMode.entries.size)
        assertEquals(listOf("ONLY_TABLE", "BALLOON_POPUP"), RoomGameMode.entries.map { it.wire })
        assertEquals("ONLY TABLE", RoomGameMode.ONLY_TABLE.label)
        assertEquals("BALLOON POP-UP", RoomGameMode.BALLOON_POPUP.label)
    }

    @Test
    fun unknownOrMissingGameModeFallsBackToOnlyTableRatherThanCrashing() {
        assertEquals(RoomGameMode.ONLY_TABLE, RoomGameMode.fromWire(null))
        assertEquals(RoomGameMode.ONLY_TABLE, RoomGameMode.fromWire(""))
        assertEquals(RoomGameMode.ONLY_TABLE, RoomGameMode.fromWire("RACING_MODE"))
        assertEquals(RoomGameMode.BALLOON_POPUP, RoomGameMode.fromWire("balloon_popup"))
        assertEquals(RoomGameMode.BALLOON_POPUP, RoomGameMode.fromWire("  BALLOON_POPUP "))
    }

    // ------------------------------------------------------------------
    // Balloon speed slider (Part 4)
    // ------------------------------------------------------------------

    @Test
    fun sliderHasExactlyFiveLabelledLevelsDefaultingToMedium() {
        assertEquals(5, BalloonSpeedLevel.entries.size)
        assertEquals(listOf(1, 2, 3, 4, 5), BalloonSpeedLevel.entries.map { it.wire })
        assertEquals(
            listOf("VERY LOW", "LOW", "MEDIUM", "HIGH", "VERY HIGH"),
            BalloonSpeedLevel.entries.map { it.label }
        )
        assertEquals(BalloonSpeedLevel.MEDIUM, BalloonSpeedLevel.DEFAULT)
        // The Compose Slider is 0-based; the database stores 1-based.
        assertEquals(2, BalloonSpeedLevel.sliderPositionOf(BalloonSpeedLevel.MEDIUM))
        assertEquals(BalloonSpeedLevel.MEDIUM, BalloonSpeedLevel.fromSliderPosition(2))
        assertEquals(BalloonSpeedLevel.VERY_LOW, BalloonSpeedLevel.fromSliderPosition(0))
        assertEquals(BalloonSpeedLevel.VERY_HIGH, BalloonSpeedLevel.fromSliderPosition(4))
        assertEquals(BalloonSpeedLevel.MEDIUM, BalloonSpeedLevel.fromSliderPosition(99))
    }

    @Test
    fun everyLevelActuallyChangesBalloonMovementAndMediumKeepsTheExistingDrift() {
        // The single-player Balloon Pop game has always drifted 0.012f per tick. MEDIUM must be
        // exactly that, so choosing the default changes nothing about existing gameplay, while the
        // other four levels really do move the balloons differently.
        assertEquals(0.012f, BalloonSpeedLevel.MEDIUM.baseSpeed(), 0.0000001f)
        val speeds = BalloonSpeedLevel.entries.map { it.baseSpeed() }
        assertEquals(5, speeds.distinct().size)
        assertTrue("speed must increase with the level", speeds == speeds.sorted())
        assertTrue(speeds.first() < 0.012f)
        assertTrue(speeds.last() > 0.012f)
    }

    @Test
    fun speedOutsideOneToFiveIsRejectedAndDefaultsToMedium() {
        assertEquals(BalloonSpeedLevel.MEDIUM, BalloonSpeedLevel.fromWire(null))
        assertEquals(BalloonSpeedLevel.MEDIUM, BalloonSpeedLevel.fromWire(0))
        assertEquals(BalloonSpeedLevel.MEDIUM, BalloonSpeedLevel.fromWire(6))
        assertEquals(BalloonSpeedLevel.VERY_HIGH, BalloonSpeedLevel.fromWire(5))
        assertEquals(BalloonSpeedLevel.VERY_LOW, BalloonSpeedLevel.fromWire(1))
    }

    // ------------------------------------------------------------------
    // Server-authoritative countdown (Part 1)
    // ------------------------------------------------------------------

    @Test
    fun countdownIsDerivedFromServerTimestampsNotFromTheDeviceClock() {
        // starts_at and server_now arrive in the same response, so their difference is a duration
        // that is right even on a phone whose own clock is wrong. Both timestamps below are a
        // decade in the future; the delay is still exactly 5 seconds.
        val countdown = MatchCountdown.from(
            startsAt = "2036-12-05T18:06:43.365Z",
            serverNow = "2036-12-05T18:06:38.365Z",
            receivedAtElapsedNanos = 1_000_000_000L
        )
        assertNotNull(countdown)
        assertEquals(5_000L, countdown!!.serverDelayMillis)

        // 1s, 3s and 5s of monotonic time later.
        assertEquals(4_000L, countdown.remainingMillis(2_000_000_000L))
        assertEquals(2_000L, countdown.remainingMillis(4_000_000_000L))
        assertEquals(0L, countdown.remainingMillis(6_000_000_000L))
        // Never negative, no matter how long the device was asleep.
        assertEquals(0L, countdown.remainingMillis(9_000_000_000_000L))
    }

    @Test
    fun countdownShowsThreeTwoOneStartOnBothPhones() {
        val countdown = MatchCountdown(serverDelayMillis = 3_000L, receivedAtElapsedNanos = 0L)
        assertEquals(3, countdown.displayNumber(0L))
        assertEquals(3, countdown.displayNumber(100_000_000L))
        assertEquals(2, countdown.displayNumber(1_500_000_000L))
        assertEquals(1, countdown.displayNumber(2_500_000_000L))
        assertEquals(0, countdown.displayNumber(3_000_000_000L))
        assertTrue(countdown.hasStarted(3_000_000_001L))
        assertFalse(countdown.hasStarted(2_999_999_999L))
    }

    @Test
    fun aLongServerDelayNeverRendersAnAbsurdCountdownNumber() {
        val countdown = MatchCountdown(serverDelayMillis = 30_000L, receivedAtElapsedNanos = 0L)
        assertEquals(MatchCountdown.MAX_SHOWN_SECONDS, countdown.displayNumber(0L))
    }

    @Test
    fun unparseableOrMissingTimestampsProduceNoCountdownInsteadOfAFakeStart() {
        assertNull(MatchCountdown.from(null, null))
        assertNull(MatchCountdown.from("", ""))
        assertNull(MatchCountdown.from("not-a-timestamp", "2026-12-05T18:06:38.365Z"))
        assertNull(MatchCountdown.from("2026-12-05T18:06:43.365Z", "yesterday"))
    }

    @Test
    fun aStartInThePastCountsAsAlreadyStartedSoALateJoinerGoesStraightIn() {
        assertTrue(
            MatchCountdown.alreadyStarted(
                startsAt = "2026-12-05T18:06:38.365Z",
                serverNow = "2026-12-05T18:06:43.365Z"
            )
        )
        assertFalse(
            MatchCountdown.alreadyStarted(
                startsAt = "2026-12-05T18:06:43.365Z",
                serverNow = "2026-12-05T18:06:38.365Z"
            )
        )
        // No start time at all means the room is still waiting - never "go".
        assertFalse(MatchCountdown.alreadyStarted(null, "2026-12-05T18:06:43.365Z"))

        val late = MatchCountdown.from("2026-12-05T18:06:38.365Z", "2026-12-05T18:06:43.365Z")
        assertNotNull(late)
        assertTrue(late!!.hasStarted())
        assertEquals(0L, late.remainingMillis())
    }

    // ------------------------------------------------------------------
    // Realtime subscription (Part 1 - the actual root cause)
    // ------------------------------------------------------------------

    @Test
    fun theRoomSubscriptionWatchesRoomsPlayersAndMatchesNotJustPlayers() {
        // THE BUG: the previous subscription named multiplayer_players only. Starting a match
        // updates multiplayer_rooms and inserts into multiplayer_matches, so the second phone
        // received no event at all and stayed on the waiting screen forever.
        assertEquals(
            listOf("multiplayer_rooms", "multiplayer_players", "multiplayer_matches"),
            RealtimeProtocol.SUBSCRIBED_TABLES
        )

        val message: JsonObject = RealtimeProtocol.joinMessage("room-1", "token-abc")
        assertEquals("phx_join", message["event"]!!.jsonPrimitive.content)
        assertEquals(
            "realtime:public:multiplayer_players:room_id=eq.room-1",
            message["topic"]!!.jsonPrimitive.content
        )

        val changes = message["payload"]!!.jsonObject["config"]!!.jsonObject["postgres_changes"]!!.jsonArray
        assertEquals(3, changes.size)
        val tables = changes.map { it.jsonObject["table"]!!.jsonPrimitive.content }
        assertEquals(RealtimeProtocol.SUBSCRIBED_TABLES, tables)
        changes.forEach { change ->
            val obj = change.jsonObject
            assertEquals("*", obj["event"]!!.jsonPrimitive.content)
            assertEquals("public", obj["schema"]!!.jsonPrimitive.content)
            // Every table is scoped to this room, so a phone never receives another room's rows.
            assertEquals("room_id=eq.room-1", obj["filter"]!!.jsonPrimitive.content)
        }
        assertEquals(
            "token-abc",
            message["payload"]!!.jsonObject["access_token"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun heartbeatFramesAreNotMistakenForRowChanges() {
        val message = RealtimeProtocol.heartbeatMessage("7")
        assertEquals("phoenix", message["topic"]!!.jsonPrimitive.content)
        assertEquals("heartbeat", message["event"]!!.jsonPrimitive.content)
        assertEquals("7", message["ref"]!!.jsonPrimitive.content)
    }

    @Test
    fun onlyRealRowChangesAreParsedAndEverythingElseIsIgnored() {
        // The frame a phone really receives when the host starts the match: a rooms UPDATE.
        val roomUpdate = "{\"topic\":\"realtime:public:multiplayer_players:room_id=eq.r1\"," +
            "\"event\":\"postgres_changes\",\"payload\":{\"data\":{\"schema\":\"public\"," +
            "\"table\":\"multiplayer_rooms\",\"eventType\":\"UPDATE\"," +
            "\"new\":{\"id\":\"r1\",\"room_id\":\"r1\",\"status\":\"COUNTDOWN\"}," +
            "\"old\":{\"id\":\"r1\",\"room_id\":\"r1\"}}},\"ref\":null}"
        val change = RealtimeProtocol.parseChange(roomUpdate)
        assertNotNull(change)
        assertEquals(RoomChange("multiplayer_rooms", "UPDATE"), change)
        assertTrue(change!!.isRelevant)
        assertTrue(change.isRoomTable)

        // Frames that carry no row change must not trigger a refresh storm.
        assertNull(RealtimeProtocol.parseChange(""))
        assertNull(RealtimeProtocol.parseChange("not json at all"))
        assertNull(
            RealtimeProtocol.parseChange(
                """{"topic":"t","event":"phx_reply","payload":{"status":"ok"},"ref":"1"}"""
            )
        )
        assertNull(
            RealtimeProtocol.parseChange(
                """{"topic":"t","event":"postgres_changes","payload":{"data":{}},"ref":"1"}"""
            )
        )
        // A table this feature does not subscribe to is not relevant.
        val other = RealtimeProtocol.parseChange(
            """{"event":"postgres_changes","payload":{"data":{"table":"match_questions","eventType":"INSERT"}}}"""
        )
        assertNotNull(other)
        assertFalse(other!!.isRelevant)
    }

    @Test
    fun changesFromAnotherRoomAreDroppedBeforeTheScreenIsRefreshed() {
        fun eventFor(recordJson: String, table: String = "multiplayer_players", eventType: String = "UPDATE") =
            """{"event":"postgres_changes","payload":{"data":{"table":"$table","eventType":"$eventType","new":$recordJson,"old":$recordJson}}}"""

        assertTrue(
            RealtimeProtocol.belongsToRoom(eventFor("""{"id":"p1","room_id":"r1"}"""), "r1")
        )
        assertFalse(
            RealtimeProtocol.belongsToRoom(eventFor("""{"id":"p1","room_id":"r2"}"""), "r1")
        )
        // A DELETE carries only the old record, which is why migration 009 sets REPLICA IDENTITY
        // FULL on these tables; the local check honours it either way.
        val delete = """
            {"event":"postgres_changes","payload":{"data":{"table":"multiplayer_players","eventType":"DELETE",
             "old":{"id":"p1","room_id":"r1"}}}}
        """.trimIndent()
        assertTrue(RealtimeProtocol.belongsToRoom(delete, "r1"))
        assertFalse(RealtimeProtocol.belongsToRoom(delete, "r9"))
        // matches rows are attributed through the match id this room is known to own.
        val matchEvent = """{"event":"postgres_changes","payload":{"data":{"table":"multiplayer_matches","eventType":"INSERT","new":{"id":"m1","room_id":"r1"}}}}"""
        assertTrue(RealtimeProtocol.belongsToRoom(matchEvent, "r1"))
        assertFalse(RealtimeProtocol.belongsToRoom(matchEvent, "r2"))
        assertTrue(
            RealtimeProtocol.belongsToRoom(
                """{"event":"postgres_changes","payload":{"data":{"table":"multiplayer_matches","eventType":"UPDATE","new":{"id":"m1"}}}}""",
                "r1",
                knownMatchIds = setOf("m1")
            )
        )
        assertFalse(
            RealtimeProtocol.belongsToRoom(
                """{"event":"postgres_changes","payload":{"data":{"table":"multiplayer_matches","eventType":"UPDATE","new":{"id":"m9"}}}}""",
                "r1",
                knownMatchIds = setOf("m1")
            )
        )
        assertFalse(RealtimeProtocol.belongsToRoom("garbage", "r1"))
    }

    // ------------------------------------------------------------------
    // Offline / left / forfeit (Part 2)
    // ------------------------------------------------------------------

    private fun player(
        userId: String,
        name: String = "P$userId",
        state: String = "CONNECTED",
        connected: Boolean = true,
        isSelf: Boolean = false
    ) = RoomStatePlayerDto(
        userId = userId,
        displayName = name,
        playerState = state,
        isConnected = connected,
        isSelf = isSelf
    )

    @Test
    fun presenceStatesMapToTheServerVocabulary() {
        assertEquals(PlayerPresence.CONNECTED, PlayerPresence.fromWire("CONNECTED"))
        assertEquals(PlayerPresence.DISCONNECTED, PlayerPresence.fromWire("DISCONNECTED"))
        assertEquals(PlayerPresence.OFFLINE, PlayerPresence.fromWire("OFFLINE"))
        assertEquals(PlayerPresence.LEFT, PlayerPresence.fromWire("LEFT"))
        // A pre-008 backend has no player_state column: fall back to is_connected, never to "gone".
        assertEquals(PlayerPresence.CONNECTED, PlayerPresence.fromWire(null, isConnected = true))
        assertEquals(PlayerPresence.DISCONNECTED, PlayerPresence.fromWire(null, isConnected = false))
        assertFalse(PlayerPresence.DISCONNECTED.isGone)
        assertTrue(PlayerPresence.OFFLINE.isGone)
        assertTrue(PlayerPresence.LEFT.isGone)
    }

    @Test
    fun aSingleDelayedEventNeverDeclaresTheOpponentOffline() {
        // DISCONNECTED means the grace period is running: the player may still come back.
        val reconnecting = OpponentWatcher.status(listOf(player("u2", state = "DISCONNECTED", connected = false)), "u1")
        assertEquals(OpponentStatus.RECONNECTING, reconnecting)
        assertFalse(reconnecting.forfeitAvailable)
        assertTrue(reconnecting.banner("Bob").contains("lost connection"))

        // Only the server, after the grace period, says OFFLINE - and only then may we win by forfeit.
        val offline = OpponentWatcher.status(listOf(player("u2", state = "OFFLINE", connected = false)), "u1")
        assertEquals(OpponentStatus.OFFLINE, offline)
        assertTrue(offline.forfeitAvailable)
        assertTrue(offline.banner("Bob").contains("OPPONENT OFFLINE"))

        val left = OpponentWatcher.status(listOf(player("u2", state = "LEFT", connected = false)), "u1")
        assertEquals(OpponentStatus.LEFT, left)
        assertTrue(left.forfeitAvailable)
        assertTrue(left.banner("Bob").contains("OPPONENT LEFT THE MATCH"))
    }

    @Test
    fun opponentStatusIgnoresTheLocalPlayerAndReportsWaitingWhenAlone() {
        val alone = OpponentWatcher.status(listOf(player("u1", isSelf = true)), "u1")
        assertEquals(OpponentStatus.WAITING_FOR_PLAYER, alone)
        assertFalse(alone.forfeitAvailable)
        assertTrue(alone.banner("nobody").contains("Waiting for a second player"))

        assertEquals(OpponentStatus.WAITING_FOR_PLAYER, OpponentWatcher.status(emptyList(), "u1"))

        val healthy = OpponentWatcher.status(
            listOf(player("u1", isSelf = true), player("u2", state = "CONNECTED")),
            "u1"
        )
        assertEquals(OpponentStatus.CONNECTED, healthy)
        assertEquals("", healthy.banner("Bob"))
    }

    @Test
    fun groupRoomsReportAMixedStatusWhenSomePlayersStay() {
        val mixed = OpponentWatcher.status(
            listOf(
                player("u1", isSelf = true),
                player("u2", state = "CONNECTED"),
                player("u3", state = "OFFLINE", connected = false)
            ),
            "u1"
        )
        assertEquals(OpponentStatus.MIXED, mixed)
        // Somebody is still connected, so the match carries on: no forfeit may be offered, and the
        // banner must not promise one.
        assertFalse("a forfeit must not be offered while an opponent is still connected", mixed.forfeitAvailable)
        assertFalse(mixed.banner("Bob").contains("forfeit"))
    }

    @Test
    fun opponentNameNeverExposesAccountData() {
        val roster = listOf(player("u1", "Me", isSelf = true), player("u2", "Bob"))
        assertEquals("Bob", OpponentWatcher.opponentName(roster, "u1"))
        assertEquals("Your opponent", OpponentWatcher.opponentName(listOf(player("u1", "Me", isSelf = true)), "u1"))
        assertEquals("Your opponent", OpponentWatcher.opponentName(listOf(player("u2", "  ")), "u1"))
        // A roster row has no email field at all, so none can be rendered by accident.
        val fields = RoomStatePlayerDto::class.java.declaredFields.map { it.name }
        assertFalse(fields.any { it.contains("mail", ignoreCase = true) })
        assertFalse(RoomStateDto::class.java.declaredFields.map { it.name }.any { it.contains("mail", ignoreCase = true) })
    }

    // ------------------------------------------------------------------
    // Authoritative room snapshot (Part 1 + Part 5)
    // ------------------------------------------------------------------

    @Test
    fun roomStateDeserialisesTheRealGetRoomStatePayload() {
        // This is the exact shape returned by the get_room_state RPC after migration 008.
        val payload = """
        {
          "room_id": "9f1c1c6a-0000-4000-8000-000000000001",
          "room_code": "F02E1B",
          "status": "COUNTDOWN",
          "mode": "FRIEND_1V1",
          "game_mode": "BALLOON_POPUP",
          "balloon_speed": 5,
          "starts_at": "2026-12-05T18:06:43.365Z",
          "server_now": "2026-12-05T18:06:38.365Z",
          "host_id": "u-host",
          "is_host": false,
          "max_players": 2,
          "current_players": 2,
          "expires_at": "2026-12-05T18:36:38.365Z",
          "offline_grace_seconds": 45,
          "match_id": "m-1",
          "match_status": "ACTIVE",
          "total_questions": 20,
          "winner_id": null,
          "result_reason": null,
          "players": [
            {"user_id":"u-host","display_name":"Host","score":0,"correct_count":0,"question_index":0,
             "is_connected":true,"player_state":"CONNECTED","is_host":true,"is_self":false},
            {"user_id":"u-me","display_name":"Me","score":12,"correct_count":1,"question_index":1,
             "is_connected":true,"player_state":"CONNECTED","is_host":false,"is_self":true}
          ],
          "some_future_column": "ignored"
        }
        """.trimIndent()

        val state = json.decodeFromString<RoomStateDto>(payload)
        assertEquals("F02E1B", state.roomCode)
        assertEquals(RoomGameMode.BALLOON_POPUP, state.gameModeEnum)
        assertEquals(BalloonSpeedLevel.VERY_HIGH, state.balloonSpeedLevel)
        assertEquals(45, state.offlineGraceSeconds)
        assertTrue(state.hasMatch)
        assertEquals("u-me", state.selfId())
        assertEquals(2, state.players.size)
        assertEquals(OpponentStatus.CONNECTED, OpponentWatcher.status(state.players, state.selfId()))
        assertFalse(state.mayStartGame())
    }

    @Test
    fun aRoomWithoutAMatchNeverOpensTheGameScreen() {
        val waiting = RoomStateDto(roomId = "r1", status = "WAITING", matchId = null)
        assertFalse(waiting.hasMatch)
        assertFalse(waiting.mayStartGame())
        assertNull(waiting.countdown())
    }

    @Test
    fun theGameScreenOpensOnlyWhenTheServerStartInstantHasPassed() {
        val notYet = RoomStateDto(
            roomId = "r1",
            matchId = "m1",
            status = "COUNTDOWN",
            startsAt = "2036-12-05T18:06:43.365Z",
            serverNow = "2036-12-05T18:06:38.365Z"
        )
        assertTrue(notYet.hasMatch)
        assertFalse("the countdown has not elapsed yet", notYet.mayStartGame())

        val go = notYet.copy(serverNow = "2036-12-05T18:06:44.365Z")
        assertTrue("the shared start instant has passed", go.mayStartGame())

        // A snapshot with no parsable server_now must not strand the player: treat as started.
        val legacy = RoomStateDto(roomId = "r1", matchId = "m1", startsAt = null, serverNow = null)
        assertTrue(legacy.mayStartGame())
    }

    // ------------------------------------------------------------------
    // Source-level guards against regressing to the old behaviour
    // ------------------------------------------------------------------

    private fun sourceFile(relativePath: String): File? = listOf(
        File("app/src/main/java/$relativePath"),
        File("src/main/java/$relativePath"),
        File("../app/src/main/java/$relativePath")
    ).firstOrNull { it.exists() }

    @Test
    fun theClientCallsTheServerForStartStateAndPresence() {
        val client = sourceFile("com/tablemaster25/app/data/remote/SupabaseClient.kt")
        assertNotNull(client)
        val src = client!!.readText()

        // The five new server-authoritative RPCs must be wired up by name.
        listOf(
            "\"get_room_state\"",
            "\"start_match\"",
            "\"set_room_game_mode\"",
            "\"heartbeat_room\"",
            "\"mark_room_disconnected\""
        ).forEach { rpc -> assertTrue("missing RPC call $rpc", src.contains(rpc)) }

        // The websocket must subscribe through the protocol helper that covers all three tables.
        assertTrue(src.contains("RealtimeProtocol.joinMessage(roomId, getAccessToken())"))
        assertFalse(
            "the players-only subscription must not come back",
            src.contains("\"table\", \"multiplayer_players\"")
        )

        // Room state must be published for the UI, and cleaned up on disconnect.
        assertTrue(src.contains("_roomState.value = null"))
        assertTrue(src.contains("startDbHeartbeat(roomId)"))
        assertTrue(src.contains("refreshRoomState(roomId)"))
    }

    @Test
    fun theRoomScreenHasAHostStartButtonAndTheSharedCountdown() {
        val screen = sourceFile("com/tablemaster25/app/ui/screens/MultiplayerAndFriendsScreens.kt")
        assertNotNull(screen)
        val src = screen!!.readText()

        assertTrue("host START button missing", src.contains("Text(\"START MATCH\")"))
        assertTrue("room state must be observed, not remembered", src.contains("supabase.roomState.collectAsState()"))
        assertTrue("countdown must come from server timestamps", src.contains("MatchCountdown.from(startsAt, serverNow)"))
        assertTrue(src.contains("\"MATCH STARTING\""))
        assertTrue(src.contains("Both players start together at the same server time."))
        // The old, wrong promise must be gone.
        assertFalse(
            "the auto-start-on-join copy must not remain",
            src.contains("Match starts automatically once another real player joins")
        )
        // Part 2 UI.
        assertTrue(src.contains("FINISH & WIN BY FORFEIT"))
        assertTrue(src.contains("OPPONENT OFFLINE") || src.contains("opponentStatus.banner(opponentName)"))
        // Part 3 + Part 4 UI.
        assertTrue(src.contains("BALLOON POP-UP SPEED"))
        assertTrue(src.contains("Selected speed: \${speed.label}"))
        assertTrue(src.contains("steps = 3"))
        // Part 4 must actually drive movement.
        assertTrue(src.contains("speedLevel.baseSpeed()"))
        // Re-read on resume, notify the server when backgrounded.
        assertTrue(src.contains("Lifecycle.Event.ON_RESUME"))
        assertTrue(src.contains("supabase.markRoomDisconnected(roomId)"))
        // Subscriptions and jobs are always torn down.
        assertTrue(src.contains("supabase.disconnectRealtime()"))
    }

    @Test
    fun theBackendPortExposesTheNewAuthoritativeOperations() {
        val port = sourceFile("com/tablemaster25/app/data/remote/GameBackendPort.kt")
        assertNotNull(port)
        val src = port!!.readText()
        listOf(
            "val roomState: StateFlow<RoomStateDto?>",
            "suspend fun getRoomState(roomId: String): Result<RoomStateDto>",
            "suspend fun startMatch(roomId: String): Result<RoomStateDto>",
            "suspend fun setRoomGameMode(",
            "suspend fun heartbeatRoom(roomId: String): Result<RoomStateDto>",
            "suspend fun markRoomDisconnected(roomId: String): Result<Unit>",
            "gameMode: RoomGameMode = RoomGameMode.ONLY_TABLE",
            "balloonSpeed: BalloonSpeedLevel = BalloonSpeedLevel.MEDIUM"
        ).forEach { assertTrue("port is missing: $it", src.contains(it)) }
    }

    @Test
    fun theSinglePlayerBalloonGameIsLeftAlone() {
        // Part 4 must not change balloon appearance, scoring or collision in the existing game.
        val game = sourceFile("com/tablemaster25/app/ui/screens/GameModesPart1.kt")
        assertNotNull(game)
        val src = game!!.readText()
        assertTrue(src.contains("fun spawnBalloons(q: MathQuestion, spd: Float)"))
        assertTrue(src.contains("speed = spd + (idx % 2) * 0.004f"))
        assertTrue(src.contains("balloons = spawnBalloons(question, 0.012f)"))
        assertTrue(src.contains("score += 15 + combo * 5"))
    }

    @Test
    fun migrationsShipTheServerSideGuaranteesTheClientReliesOn() {
        val migration = listOf(
            File("supabase/migrations/008_server_authoritative_match_start.sql"),
            File("../supabase/migrations/008_server_authoritative_match_start.sql")
        ).firstOrNull { it.exists() }
        assertNotNull("migration 008 must be committed with the client fix", migration)
        val sql = migration!!.readText()
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION public.start_match("))
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION public.get_room_state("))
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION public.heartbeat_room("))
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION public.set_room_game_mode("))
        assertTrue(sql.contains("uq_one_active_match_per_room"))
        assertTrue(sql.contains("starts_at"))
        assertTrue(sql.contains("game_mode"))
        assertTrue(sql.contains("balloon_speed"))
        assertTrue(sql.contains("player_state"))
        assertTrue(sql.contains("result_reason"))
        // Only the two documented modes may be stored.
        assertTrue(sql.contains("'ONLY_TABLE'") && sql.contains("'BALLOON_POPUP'"))
        // The answer key must stay out of reach of players.
        assertFalse("match_questions must not be granted SELECT to players", sql.contains("GRANT SELECT ON public.match_questions TO authenticated"))

        val replica = listOf(
            File("supabase/migrations/009_realtime_replica_identity.sql"),
            File("../supabase/migrations/009_realtime_replica_identity.sql")
        ).firstOrNull { it.exists() }
        assertNotNull("migration 009 must ship the replica identity fix", replica)
        val replicaSql = replica!!.readText()
        assertTrue(replicaSql.contains("ALTER TABLE public.multiplayer_rooms   REPLICA IDENTITY FULL;"))
        assertTrue(replicaSql.contains("ALTER TABLE public.multiplayer_players REPLICA IDENTITY FULL;"))
        assertTrue(replicaSql.contains("ALTER TABLE public.multiplayer_matches REPLICA IDENTITY FULL;"))
        assertFalse("match_questions must not become REPLICA IDENTITY FULL", replicaSql.contains("ALTER TABLE public.match_questions"))
    }
}
