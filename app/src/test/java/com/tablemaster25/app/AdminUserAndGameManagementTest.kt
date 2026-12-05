package com.tablemaster25.app

import com.tablemaster25.app.data.remote.BackendUsageTracker
import com.tablemaster25.app.data.remote.InMemoryKeyValueStore
import com.tablemaster25.app.data.remote.SupabaseClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * Admin user / game management goes through server-gated RPCs (migration 006).
 * The client must surface the server's rejection for players and must never
 * cache an admin decision locally.
 */
class AdminUserAndGameManagementTest {

    private lateinit var server: MockWebServer
    private lateinit var client: SupabaseClient
    private var currentRole = "player"
    private val recordedBodies = java.util.concurrent.CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                recordedBodies += request.body.readUtf8()
                return when {
                    path.contains("/auth/v1/token") -> MockResponse().setResponseCode(200).setBody(
                        """{"access_token":"jwt_tok","refresh_token":"ref","expires_in":3600,"user":{"id":"u-1","email":"admin@test.com"}}"""
                    )
                    path.contains("/rest/v1/rpc/is_current_user_admin") ->
                        MockResponse().setResponseCode(200).setBody((currentRole == "admin").toString())
                    path.contains("/rest/v1/rpc/admin_list_users") ->
                        if (currentRole != "admin") forbidden() else MockResponse().setResponseCode(200).setBody(
                            """[{"id":"u-1","email":"admin@test.com","player_code":"TM25-AAA","role":"admin","display_name":"Admin","level":5,"total_xp":1200,"total_questions":300,"created_at":"2026-01-01","last_seen_at":"2026-12-05"},
                                {"id":"u-2","email":"kid@test.com","player_code":"TM25-BBB","role":"player","display_name":"Kid","level":2,"total_xp":400,"total_questions":80,"created_at":"2026-02-01","last_seen_at":"2026-12-04"}]"""
                        )
                    path.contains("/rest/v1/rpc/admin_set_user_role") ->
                        if (currentRole != "admin") forbidden() else MockResponse().setResponseCode(200).setBody(
                            """{"ok":true,"user_id":"u-2","role":"admin"}"""
                        )
                    path.contains("/rest/v1/rpc/admin_game_stats") ->
                        if (currentRole != "admin") forbidden() else MockResponse().setResponseCode(200).setBody(
                            """[{"table_number":7,"attempts":40,"correct":30,"accuracy_percent":75},{"table_number":12,"attempts":10,"correct":9,"accuracy_percent":90}]"""
                        )
                    path.contains("/rest/v1/rpc/admin_list_recent_matches") ->
                        if (currentRole != "admin") forbidden() else MockResponse().setResponseCode(200).setBody(
                            """[{"id":"m-1","mode":"QUICK_1V1","status":"COMPLETED","started_at":"2026-12-05T10:00:00Z","ended_at":"2026-12-05T10:02:00Z","player_count":2,"answers_submitted":40}]"""
                        )
                    else -> MockResponse().setResponseCode(404).setBody("""{"message":"Not found"}""")
                }
            }

            private fun forbidden() = MockResponse().setResponseCode(400)
                .setBody("""{"code":"P0001","message":"Forbidden: Admin role required"}""")
        }
        server.start()
        client = SupabaseClient(
            sessionStore = InMemoryKeyValueStore(),
            usageTracker = BackendUsageTracker(InMemoryKeyValueStore())
        )
        client.clearSession()
        client.storeAdminBackendOverride(server.url("/").toString(), "anon-key-test")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun playerAccountIsRejectedByEveryAdminRpc() = runBlocking {
        assertTrue(client.signIn("admin@test.com", "secret").isSuccess)
        currentRole = "player"

        assertFalse(client.isCurrentUserAdmin().getOrDefault(true))
        assertTrue(client.adminListUsers().isFailure)
        assertTrue(client.adminSetUserRole("u-2", "admin").isFailure)
        assertTrue(client.adminGameStats().isFailure)
        assertTrue(client.adminListRecentMatches().isFailure)
        assertTrue(client.adminListUsers().exceptionOrNull()?.message?.contains("Admin role required") == true)
    }

    @Test
    fun adminAccountCanListUsersAndChangeRoles() = runBlocking {
        assertTrue(client.signIn("admin@test.com", "secret").isSuccess)
        currentRole = "admin"

        assertTrue(client.isCurrentUserAdmin().getOrDefault(false))

        val users = client.adminListUsers(limit = 100, offset = 0, search = "kid").getOrThrow()
        assertEquals(2, users.size)
        assertEquals("admin", users[0].role)
        assertEquals("player", users[1].role)
        assertEquals(80L, users[1].totalQuestions)

        val update = client.adminSetUserRole("u-2", "admin").getOrThrow()
        assertTrue(update.ok)
        assertEquals("admin", update.role)

        val roleCall = recordedBodies.last { it.contains("p_user_id") }
        assertTrue(roleCall.contains("\"p_user_id\":\"u-2\""))
        assertTrue(roleCall.contains("\"p_role\":\"admin\""))
    }

    @Test
    fun adminAccountReceivesGameStatisticsAndRecentMatches() = runBlocking {
        assertTrue(client.signIn("admin@test.com", "secret").isSuccess)
        currentRole = "admin"

        val stats = client.adminGameStats().getOrThrow()
        assertEquals(2, stats.size)
        assertEquals(7, stats[0].tableNumber)
        assertEquals(75, stats[0].accuracyPercent)
        assertEquals(40L, stats[0].attempts)

        val matches = client.adminListRecentMatches(limit = 30).getOrThrow()
        assertEquals(1, matches.size)
        assertEquals("COMPLETED", matches[0].status)
        assertEquals(2L, matches[0].playerCount)
        assertEquals("2026-12-05T10:02:00Z", matches[0].endedAt)
    }

    @Test
    fun serviceRoleKeyIsRefusedByTheAdminOverrideApi() {
        val activeBefore = client.activeUrl
        val thrown = runCatching {
            client.storeAdminBackendOverride("https://example.supabase.co", "sb_secret_abcdefghijklmnop")
        }.exceptionOrNull()
        assertNotNull("The app must refuse to store a secret / service_role key", thrown)
        assertTrue(thrown is IllegalArgumentException)
        // The previously active (mock) endpoint is untouched by the refused call.
        assertEquals(activeBefore, client.activeUrl)
    }

    @Test
    fun endpointIsFixedUnlessAnAdminOverrideWasStored() {
        // Without an override the client falls back to the build-time configuration only.
        client.clearAdminBackendOverride()
        assertFalse(client.usesAdminBackendOverride())
        assertFalse(client.hasStoredAdminBackendOverride())
        assertEquals(com.tablemaster25.app.BuildConfig.SUPABASE_URL.trim().trimEnd('/'), client.activeUrl)
    }
}
