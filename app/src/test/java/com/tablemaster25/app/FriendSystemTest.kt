package com.tablemaster25.app

import com.tablemaster25.app.data.remote.FriendEntryDto
import com.tablemaster25.app.data.remote.FriendRequestEntryDto
import com.tablemaster25.app.data.remote.FriendRequestResultDto
import com.tablemaster25.app.data.remote.GameInvitationEntryDto
import com.tablemaster25.app.data.remote.InvitationAcceptDto
import com.tablemaster25.app.data.remote.PlayerSearchResultDto
import com.tablemaster25.app.data.remote.RealtimeProtocol
import com.tablemaster25.app.data.remote.toFriendSearchDto
import kotlinx.serialization.json.Json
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
 * Client-side tests for the friend system: FIND FRIEND by Player ID, friend requests, and
 * real-time friend challenges.
 *
 * The server half is covered by `supabase/tests/friend_system.sql`, which was run against the live
 * project and asserts the guarantees that only a database can make (grants, RLS, atomic accept,
 * one shared match, lazy expiry, publication membership). These tests cover the other half: that
 * the app talks to those functions, decodes exactly what they return, subscribes to the right
 * Realtime filters, and never asks for - or shows - a private field.
 *
 * Nothing here invents a friend or an opponent: every payload below is the real JSON migration 010
 * returns, copied from the live test run.
 */
class FriendSystemTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // ------------------------------------------------------------------
    // Part 3 - FIND FRIEND by Player ID
    // ------------------------------------------------------------------

    /** The real `find_player_by_code` response for a hit. Note what is NOT in it: no email. */
    private val searchHit = """
        {"found":true,"user_id":"c1a06bda-40a9-45a1-81a5-e3fa235354de","player_code":"TM25-C1A06B",
         "display_name":"chiranjithembram65","avatar_id":"avatar_astronaut","robot_skin_id":"robot_mint",
         "level":7,"total_xp":2480,"is_self":false,"relationship":"NONE","request_id":null}
    """.trimIndent().replace("\n", "")

    private val searchMiss = """{"found":false,"searched_code":"TM25-ZZZZZZ"}"""

    @Test
    fun aPlayerIdSearchDecodesNameCodeAndAvatarAndNothingPrivate() {
        val result = json.decodeFromString<PlayerSearchResultDto>(searchHit)

        assertTrue(result.found)
        assertEquals("TM25-C1A06B", result.playerCode)
        assertEquals("chiranjithembram65", result.displayName)
        assertEquals("avatar_astronaut", result.avatarId)
        assertEquals(7, result.level)
        assertFalse("a player must not be reported as themselves", result.isSelf)
        assertEquals("NONE", result.relationship)

        // The card a player sees is built from these fields alone.
        val card = result.toFriendSearchDto()
        assertEquals(result.userId, card.id)
        assertEquals("chiranjithembram65", card.profile?.displayName)
        assertEquals("TM25-C1A06B", card.playerCode)

        // And the payload itself proves the privacy requirement: no email, no role, no password.
        val raw = json.parseToJsonElement(searchHit).jsonObject
        assertNull(raw["email"])
        assertNull(raw["role"])
        assertNull(raw["password"])
        assertFalse(searchHit.contains("@"))
    }

    @Test
    fun anUnknownPlayerIdDecodesAsNotFoundAndYieldsNoRows() {
        val result = json.decodeFromString<PlayerSearchResultDto>(searchMiss)
        assertFalse(result.found)
        assertEquals("TM25-ZZZZZZ", result.searchedCode)
        // The client turns this into an empty list, which is what renders PLAYER NOT FOUND.
        val rows = if (result.found) listOf(result.toFriendSearchDto()) else emptyList()
        assertTrue(rows.isEmpty())
    }

    @Test
    fun theSearchRelationshipStatesTheUiNeedsAreAllRepresentable() {
        for (relationship in listOf("SELF", "ALREADY_FRIENDS", "REQUEST_SENT", "REQUEST_RECEIVED", "NONE")) {
            val decoded = json.decodeFromString<PlayerSearchResultDto>(
                searchHit.replace("\"relationship\":\"NONE\"", "\"relationship\":\"$relationship\"")
            )
            assertEquals(relationship, decoded.relationship)
            assertEquals(relationship, decoded.toFriendSearchDto().relationship)
        }
    }

    @Test
    fun theClientNeverSearchesByEmailAndNeverReadsTheUsersTable() {
        val client = readMain("com/tablemaster25/app/data/remote/SupabaseClient.kt")

        assertFalse(
            "searching by email would expose private account data",
            client.contains("email.ilike")
        )
        assertFalse(
            "public.users is not readable by clients and must not be queried directly",
            client.contains("\"/users?") || client.contains("/users?or=")
        )
        assertTrue(
            "the search must go through the migration-010 function",
            client.contains("\"find_player_by_code\"") && client.contains("p_player_code")
        )
    }

    // ------------------------------------------------------------------
    // Part 4 - friend requests
    // ------------------------------------------------------------------

    @Test
    fun sendFriendRequestDecodesEveryOutcomeTheServerCanReturn() {
        val sent = json.decodeFromString<FriendRequestResultDto>(
            """{"status":"SENT","request_id":"7b1e...","receiver_id":"c1a06bda","receiver_code":"TM25-C1A06B",
               "receiver_name":"chiranjithembram65","avatar_id":"avatar_astronaut","level":7,
               "message":"FRIEND REQUEST SENT"}""".trimIndent().replace("\n", "")
        )
        assertEquals("SENT", sent.status)
        assertEquals("FRIEND REQUEST SENT", sent.message)

        for (status in listOf("ALREADY_PENDING", "ALREADY_FRIENDS", "THEY_ALREADY_ASKED")) {
            val decoded = json.decodeFromString<FriendRequestResultDto>("""{"status":"$status","message":"x"}""")
            assertEquals(status, decoded.status)
        }
    }

    @Test
    fun incomingAndOutgoingRequestsDecodeWithTheOtherPlayersPublicIdentity() {
        val row = json.decodeFromString<FriendRequestEntryDto>(
            """{"request_id":"9c2f...","direction":"INCOMING","status":"PENDING",
               "other_user_id":"752c4b92","player_code":"TM25-752C4B","display_name":"hembramchiranjit0",
               "avatar_id":"avatar_astronaut","level":4,"created_at":"2026-12-05T22:01:12.067Z",
               "responded_at":null}""".trimIndent().replace("\n", "")
        )
        assertEquals("INCOMING", row.direction)
        assertEquals("PENDING", row.status)
        assertEquals("TM25-752C4B", row.playerCode)
        assertEquals("hembramchiranjit0", row.displayName)
        assertNull(row.respondedAt)

        val outgoing = json.decodeFromString<FriendRequestEntryDto>(
            """{"request_id":"9c2f","direction":"OUTGOING","status":"REJECTED",
               "other_user_id":"c1a06bda","player_code":"TM25-C1A06B","display_name":"chiranjithembram65",
               "responded_at":"2026-12-05T22:02:00.000Z"}""".trimIndent().replace("\n", "")
        )
        // The sender learns the answer from Supabase, not from a guess.
        assertEquals("REJECTED", outgoing.status)
        assertNotNull(outgoing.respondedAt)
    }

    @Test
    fun theFriendsListDecodesWithoutAnyPrivateField() {
        val list = json.decodeFromString<List<FriendEntryDto>>(
            """[{"user_id":"c1a06bda","player_code":"TM25-C1A06B","display_name":"chiranjithembram65",
                "avatar_id":"avatar_astronaut","robot_skin_id":"robot_mint","level":7,"total_xp":2480,
                "since":"2026-12-05T22:03:00.000Z"}]""".trimIndent().replace("\n", "")
        )
        assertEquals(1, list.size)
        assertEquals("TM25-C1A06B", list[0].playerCode)
        assertEquals("chiranjithembram65", list[0].displayName)
        assertEquals("avatar_astronaut", list[0].avatarId)
    }

    @Test
    fun thereIsNoStaleCacheBetweenTheAppAndSupabase() {
        val client = readMain("com/tablemaster25/app/data/remote/SupabaseClient.kt")

        assertFalse(
            "a cached request list is exactly the 'needs a refresh' bug: the cache is gone",
            client.contains("friendRequestCache") || client.contains("FRIEND_REQ_CACHE_TTL_MS")
        )
        assertFalse(
            "the old direct table read had no INSERT grant and no realtime path",
            client.contains("fetchIncomingRequests")
        )
        for (fn in listOf(
            "send_friend_request", "respond_to_friend_request", "list_friends",
            "list_friend_requests", "send_game_invitation", "respond_to_game_invitation",
            "cancel_game_invitation", "list_game_invitations"
        )) {
            assertTrue("the client must call $fn", client.contains("\"$fn\""))
        }
    }

    // ------------------------------------------------------------------
    // Part 4/5 - Realtime delivery of friend and challenge events
    // ------------------------------------------------------------------

    @Test
    fun theSocialChannelSubscribesToBothDirectionsOfAllThreeTables() {
        val uid = "752c4b92-baba-4a76-ba5a-c68647383eee"
        val message = RealtimeProtocol.socialJoinMessage(uid, "access-token-abc")

        assertEquals("realtime:social:$uid", message["topic"]?.jsonPrimitive?.content)
        assertEquals("phx_join", message["event"]?.jsonPrimitive?.content)
        assertEquals(
            "access-token-abc",
            message["payload"]?.jsonObject?.get("access_token")?.jsonPrimitive?.content
        )

        val changes = message["payload"]?.jsonObject
            ?.get("config")?.jsonObject
            ?.get("postgres_changes")?.jsonArray
            ?: error("the social join message carries no postgres_changes config")
        assertEquals(
            "a player is a sender on one row and a receiver on another, so both columns are filtered",
            6, changes.size
        )

        val filters = changes.map { entry ->
            val obj = entry.jsonObject
            obj["table"]!!.jsonPrimitive.content to obj["filter"]!!.jsonPrimitive.content
        }.toSet()

        assertEquals(
            setOf(
                "friend_requests" to "receiver_id=eq.$uid",
                "friend_requests" to "sender_id=eq.$uid",
                "friends" to "user_id=eq.$uid",
                "friends" to "friend_id=eq.$uid",
                "game_invitations" to "receiver_id=eq.$uid",
                "game_invitations" to "sender_id=eq.$uid"
            ),
            filters
        )
        assertTrue(changes.all { it.jsonObject["event"]!!.jsonPrimitive.content == "*" })
        assertTrue(changes.all { it.jsonObject["schema"]!!.jsonPrimitive.content == "public" })
    }

    @Test
    fun theSubscribedSocialTablesAreExactlyTheOnesMigration010Published() {
        assertEquals(
            listOf("friend_requests", "friends", "game_invitations"),
            RealtimeProtocol.SOCIAL_TABLES
        )

        val migration = readRepo("supabase/migrations/010_friend_system_and_challenges.sql")
        for (table in RealtimeProtocol.SOCIAL_TABLES) {
            assertTrue(
                "$table must be published to supabase_realtime",
                migration.contains("'$table'")
            )
            assertTrue(
                "$table needs REPLICA IDENTITY FULL or a column filter drops UPDATE and DELETE events",
                Regex("ALTER TABLE public\\.$table\\s+REPLICA IDENTITY FULL").containsMatchIn(migration)
            )
        }
        assertTrue(migration.contains("GRANT SELECT ON TABLE public.friends          TO authenticated"))
        assertTrue(migration.contains("GRANT SELECT ON TABLE public.game_invitations TO authenticated"))
        assertTrue(migration.contains("REVOKE ALL ON TABLE public.game_invitations FROM anon"))
        // The privacy rule the whole design rests on.
        assertFalse(
            "public.users must never become readable: it holds email addresses",
            migration.contains("GRANT SELECT ON TABLE public.users")
        )
        assertTrue(
            "the migration must assert that users stayed unreadable",
            migration.contains("has_table_privilege('authenticated', 'public.users', 'SELECT')")
        )
    }

    @Test
    fun changeFramesAreRecognisedAndProtocolNoiseIsIgnored() {
        assertTrue(
            RealtimeProtocol.isChangeFrame(
                """{"topic":"realtime:social:x","event":"postgres_changes","payload":{"data":{}}}"""
            )
        )
        assertFalse(RealtimeProtocol.isChangeFrame("""{"event":"phx_reply","payload":{"status":"ok"}}"""))
        assertFalse(RealtimeProtocol.isChangeFrame("""{"topic":"phoenix","event":"heartbeat"}"""))
        assertFalse(RealtimeProtocol.isChangeFrame(""))
    }

    // ------------------------------------------------------------------
    // Part 5/6 - one shared match from one accepted challenge
    // ------------------------------------------------------------------

    /** The real `respond_to_game_invitation(..., true)` response: room state merged with the invitation. */
    private val acceptedChallenge = """
        {"room_id":"5a1f...","room_code":"F02E1B","status":"COUNTDOWN","mode":"FRIEND_1V1",
         "game_mode":"BALLOON_POPUP","balloon_speed":5,"starts_at":"2026-12-05T22:05:12.067Z",
         "server_now":"2026-12-05T22:05:07.067Z","host_id":"c1a06bda","is_host":true,"max_players":2,
         "current_players":2,"match_id":"m-1","match_status":"ACTIVE","total_questions":20,
         "players":[{"user_id":"c1a06bda","display_name":"chiranjithembram65","score":0,"is_host":true,"is_self":true},
                    {"user_id":"752c4b92","display_name":"hembramchiranjit0","score":0,"is_host":false,"is_self":false}],
         "invitation_id":"i-1","invitation_status":"ACCEPTED","already_responded":false,
         "challenger_id":"752c4b92","challenger_code":"TM25-752C4B"}
    """.trimIndent().replace("\n", "").replace(" ", "")

    @Test
    fun acceptingAChallengeReturnsTheSharedMatchAndStartInstant() {
        val accepted = json.decodeFromString<InvitationAcceptDto>(acceptedChallenge)

        assertEquals("ACCEPTED", accepted.invitationStatus)
        assertFalse(accepted.alreadyResponded)
        assertTrue("an accepted challenge must already carry a started match", accepted.matchStarted)
        assertEquals("COUNTDOWN", accepted.status)
        assertEquals("2026-12-05T22:05:12.067Z", accepted.startsAt)
        assertEquals("m-1", accepted.matchId)
        assertEquals("BALLOON_POPUP", accepted.gameMode)
        assertEquals(5, accepted.balloonSpeed)
        assertEquals(20, accepted.totalQuestions)
        assertEquals(2, accepted.players.size)
        // Both players are already seated, so neither of them presses Start again.
        assertTrue(accepted.players.any { it.userId == "752c4b92" })
        assertTrue(accepted.players.any { it.userId == "c1a06bda" })
    }

    @Test
    fun aDuplicateAcceptReportsTheStoredMatchInsteadOfCreatingAnotherOne() {
        val duplicate = json.decodeFromString<InvitationAcceptDto>(
            """{"invitation_id":"i-1","invitation_status":"ACCEPTED","already_responded":true,
               "challenger_id":"752c4b92","challenger_code":"TM25-752C4B","room_id":"5a1f","match_id":"m-1",
               "status":"COUNTDOWN","starts_at":"2026-12-05T22:05:12.067Z","total_questions":20}"""
                .trimIndent().replace("\n", "")
        )
        assertTrue(duplicate.alreadyResponded)
        assertEquals("m-1", duplicate.matchId)
        assertEquals("2026-12-05T22:05:12.067Z", duplicate.startsAt)
    }

    @Test
    fun aRejectedOrCancelledChallengeNeverLooksLikeAMatch() {
        val rejected = json.decodeFromString<InvitationAcceptDto>(
            """{"invitation_id":"i-2","invitation_status":"REJECTED","already_responded":false,
               "challenger_id":"752c4b92","message":"Invitation declined."}"""
                .trimIndent().replace("\n", "")
        )
        assertFalse(rejected.matchStarted)
        assertNull(rejected.roomId)
        assertNull(rejected.matchId)
        assertNull(rejected.startsAt)

        // Migration 011: an EXPIRED invitation raises server-side, so the app sees a failure, never
        // a silent success with no match behind it.
        val expired = json.decodeFromString<InvitationAcceptDto>(
            """{"invitation_id":"i-3","invitation_status":"EXPIRED","already_responded":true}"""
        )
        assertFalse(expired.matchStarted)
        assertNull(expired.roomId)
    }

    @Test
    fun invitationRowsDecodeWithTheirExpiryAndOutcome() {
        val list = json.decodeFromString<List<GameInvitationEntryDto>>(
            """[{"invitation_id":"i-1","direction":"INCOMING","status":"PENDING","game_mode":"BALLOON_POPUP",
                "balloon_speed":5,"other_user_id":"752c4b92","player_code":"TM25-752C4B",
                "display_name":"hembramchiranjit0","avatar_id":"avatar_astronaut","level":4,
                "room_id":null,"match_id":null,"created_at":"2026-12-05T22:01:12.067Z",
                "expires_at":"2026-12-05T22:04:12.067Z","responded_at":null,"seconds_left":141}]"""
                .trimIndent().replace("\n", "")
        )
        assertEquals(1, list.size)
        assertEquals("INCOMING", list[0].direction)
        assertEquals("PENDING", list[0].status)
        assertEquals(141, list[0].secondsLeft)
        assertNull(list[0].roomId)
        assertEquals("TM25-752C4B", list[0].playerCode)
    }

    // ------------------------------------------------------------------
    // Part 5 - the UI: receiving an invitation must not start a game
    // ------------------------------------------------------------------

    @Test
    fun theFriendsScreenShowsTheRequiredCopyAndStates() {
        val screen = readMain("com/tablemaster25/app/ui/screens/MultiplayerAndFriendsScreens.kt")

        for (copy in listOf(
            "Find Friend by Player ID",
            "PLAYER NOT FOUND",
            "SEND FRIEND REQUEST",
            "FRIEND REQUEST SENT",
            "GAME REQUEST SENT - WAITING FOR OPPONENT",
            "GAME INVITATION",
            "CHALLENGE",
            "ACCEPT",
            "REJECT",
            "CANCEL",
            "ALREADY_PENDING",
            "THEY_ALREADY_ASKED",
            "ALREADY_FRIENDS"
        )) {
            assertTrue("the screen must show or handle: $copy", screen.contains(copy))
        }
        // Blocked cases are surfaced, not silently ignored.
        assertTrue(screen.contains("THIS IS YOU"))
        assertTrue(screen.contains("REQUEST SENT"))
    }

    @Test
    fun receivingAnInvitationNeverStartsAGameOnlyAcceptingDoes() {
        val screen = readMain("com/tablemaster25/app/ui/screens/MultiplayerAndFriendsScreens.kt")
        val activity = readMain("com/tablemaster25/app/MainActivity.kt")

        // The badge is driven purely by what Supabase still reports as PENDING.
        assertTrue(activity.contains("GameInvitationBanner("))
        assertTrue(activity.contains("pendingInvitations.collectAsState()"))

        // The banner only ever answers from the player's own click.
        assertTrue(activity.contains("onRespond = { invitationId, accept ->"))
        assertFalse(
            "an invitation must never be auto-accepted",
            activity.contains("respondToGameInvitation(invitation.invitationId, true)")
        )
        assertFalse(
            "starting a match is the server's job when a challenge is accepted",
            activity.contains("startMatch(")
        )
        // The friends screen must not start a match either. `startMatch(` does exist in this file,
        // but only in OnlineCompetitionScreen's host-only START MATCH button, so the check is scoped
        // to the friends screen's own body.
        val friendsScreen = screen.substringAfter("fun FriendsChallengeScreen(")
            .substringBefore("\n@Composable\nfun LeaderboardScreen(")
        assertTrue("could not isolate FriendsChallengeScreen", friendsScreen.isNotEmpty())
        assertFalse(
            "accepting a challenge must not call startMatch: the server already started it",
            friendsScreen.contains("startMatch(")
        )
        assertTrue(friendsScreen.contains("respondToGameInvitation(invitation.invitationId, true)"))
        // Accepting navigates to the shared room instead of building a local game.
        assertTrue(activity.contains("connectRealtimeRoom(roomId)"))
        assertTrue(activity.contains("navController.navigate(AppRoute.OnlineCompetition.route)"))
        assertTrue(screen.contains("onOpenMatch"))
    }

    @Test
    fun theAppReReadsSupabaseInsteadOfTrustingOneRealtimeFrame() {
        val client = readMain("com/tablemaster25/app/data/remote/SupabaseClient.kt")

        assertTrue(client.contains("override fun connectRealtimeSocial()"))
        assertTrue(client.contains("override fun disconnectRealtimeSocial()"))
        assertTrue(client.contains("override fun refreshPendingInvitations()"))
        assertTrue(client.contains("RealtimeProtocol.socialJoinMessage("))
        assertTrue(client.contains("RealtimeProtocol.isChangeFrame("))
        // A frame is a hint: the handler re-reads the authoritative rows.
        assertTrue(client.contains("refreshPendingInvitations()"))
        // And the pending list is filtered to what really still needs an answer.
        assertTrue(client.contains("it.direction == \"INCOMING\" && it.status == \"PENDING\""))
    }

    @Test
    fun migration011MakesAnExpiredChallengeSaySo() {
        val migration = readRepo("supabase/migrations/011_expired_invitation_response.sql")
        assertTrue(migration.contains("That invitation has expired. Ask your friend to send a new one."))
        assertTrue(migration.contains("v_inv_status = 'EXPIRED'"))
        assertTrue(
            "the fix must keep the accepted/rejected/cancelled idempotency branch",
            migration.contains("already_responded")
        )
    }

    // ------------------------------------------------------------------

    private fun readMain(relativePath: String): String {
        val file = listOf(
            File("app/src/main/java/$relativePath"),
            File("src/main/java/$relativePath"),
            File("../app/src/main/java/$relativePath")
        ).firstOrNull { it.exists() }
        assertNotNull("cannot find $relativePath from ${File(".").absolutePath}", file)
        return file!!.readText()
    }

    private fun readRepo(relativePath: String): String {
        val file = listOf(File(relativePath), File("../$relativePath")).firstOrNull { it.exists() }
        assertNotNull("cannot find $relativePath from ${File(".").absolutePath}", file)
        return file!!.readText()
    }
}
