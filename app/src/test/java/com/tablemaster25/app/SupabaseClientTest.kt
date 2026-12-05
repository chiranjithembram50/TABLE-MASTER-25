package com.tablemaster25.app

import com.tablemaster25.app.data.remote.BackendUsageTracker
import com.tablemaster25.app.data.remote.InMemoryKeyValueStore
import com.tablemaster25.app.data.remote.SupabaseClient
import com.tablemaster25.app.data.remote.SupabaseEndpoints
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SupabaseClientTest {

    private lateinit var server: MockWebServer
    private lateinit var sessionStore: InMemoryKeyValueStore
    private lateinit var client: SupabaseClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        sessionStore = InMemoryKeyValueStore()
        client = SupabaseClient(
            sessionStore = sessionStore,
            usageTracker = BackendUsageTracker(InMemoryKeyValueStore())
        )
        client.clearSession()
        client.storeAdminBackendOverride(server.url("/").toString(), "test-anon-key")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun seedValidSession() {
        sessionStore.putString("access_token", "old-access")
        sessionStore.putString("refresh_token", "old-refresh")
        sessionStore.putString("user_id", "user-1")
        sessionStore.putString("user_email", "player@test.com")
        sessionStore.putLong(SupabaseClient.KEY_EXPIRES_AT, System.currentTimeMillis() + 30 * 60_000L)
    }

    @Test
    fun signInAndSubmitMatchAnswerValidateServerResponses() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"tok123","refresh_token":"ref123","expires_in":3600,"user":{"id":"u1","email":"player@test.com"}}"""
            )
        )
        val login = client.signIn("player@test.com", "secret123")
        assertTrue(login.isSuccess)
        assertTrue(client.isSignedIn())

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"is_correct":true,"correct_answer":136,"points_awarded":18}"""
            )
        )
        val submit = client.submitMatchAnswer("match-1", 0, 136, 1200L)
        assertTrue(submit.isSuccess)
        assertEquals(true, submit.getOrNull()?.isCorrect)
        assertEquals(18, submit.getOrNull()?.pointsAwarded)
    }

    // ---- URL normalisation: root cause of "Invalid path specified in request URL" ----------

    @Test
    fun loginRequestPathIsExactlyAuthV1TokenRegardlessOfBaseUrlShape() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"access_token":"a","refresh_token":"r","expires_in":3600,"user":{"id":"u","email":"e@x.com"}}"""))
        // A base URL that already carries an API path must still yield exactly /auth/v1/token.
        client.storeAdminBackendOverride(server.url("/rest/v1").toString(), "k")
        client.signIn("player@test.com", "secret123")
        assertEquals("/auth/v1/token?grant_type=password", server.takeRequest().path)
    }

    @Test
    fun trailingSlashAndApiSuffixesAreStrippedFromBaseUrls() {
        val root = server.url("/").toString().trimEnd('/')
        assertEquals(root, SupabaseEndpoints.normalizeProjectUrl(root + "/"))
        assertEquals(root, SupabaseEndpoints.normalizeProjectUrl(root + "/rest/v1"))
        assertEquals(root, SupabaseEndpoints.normalizeProjectUrl(root + "/rest/v1/"))
        assertEquals(root, SupabaseEndpoints.normalizeProjectUrl(root + "/auth/v1"))
        assertEquals(root, SupabaseEndpoints.normalizeProjectUrl(root + "/storage/v1"))
        assertEquals(root, SupabaseEndpoints.normalizeProjectUrl("  " + root + "  "))
        assertEquals(root, SupabaseEndpoints.normalizeProjectUrl(root + "/rest/v1?apikey=eyJhbGciOi.tail.sig"))
        assertEquals(root, SupabaseEndpoints.normalizeProjectUrl(root + "?apikey=xxx"))
    }

    @Test
    fun supabaseProjectUrlShapesFromTheDashboardDoNotProduceDoubledPaths() {
        // Shapes a developer might paste from the Supabase dashboard (host is fictional).
        val cases = mapOf(
            "https://abcdefgh.supabase.co" to "https://abcdefgh.supabase.co",
            "https://abcdefgh.supabase.co/" to "https://abcdefgh.supabase.co",
            "https://abcdefgh.supabase.co/rest/v1" to "https://abcdefgh.supabase.co",
            "https://abcdefgh.supabase.co/rest/v1/" to "https://abcdefgh.supabase.co",
            "https://abcdefgh.supabase.co/auth/v1/" to "https://abcdefgh.supabase.co",
            "https://abcdefgh.supabase.co/storage/v1" to "https://abcdefgh.supabase.co"
        )
        cases.forEach { (raw, expected) ->
            assertEquals("input: $raw", expected, SupabaseEndpoints.normalizeProjectUrl(raw))
        }
    }

    @Test
    fun rpcRequestPathIsExactlyRestV1RpcFunction() = runBlocking {
        seedValidSession()
        server.enqueue(MockResponse().setResponseCode(200).setBody("true"))
        assertTrue(client.isCurrentUserAdmin().getOrDefault(false))
        assertEquals("/rest/v1/rpc/is_current_user_admin", server.takeRequest().path)
    }

    @Test
    fun healthCheckPathIsExactlyAuthV1Health() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"date":"2026-01-01T00:00:00Z","version":"v1.0.0"}"""))
        val result = client.backendHealthCheck()
        assertTrue(result.isSuccess)
        assertEquals("/auth/v1/health", server.takeRequest().path)
    }

    @Test
    fun pathOfReturnsLeadingSlashPathWithoutQueryOrHost() {
        assertEquals("/auth/v1/token", SupabaseEndpoints.pathOf("https://ref.supabase.co/auth/v1/token?grant_type=password"))
        assertEquals("/realtime/v1/websocket", SupabaseEndpoints.pathOf("wss://ref.supabase.co/realtime/v1/websocket?apikey=eyJhbGciOi.secret.sig&vsn=1.0.0"))
        assertEquals("/", SupabaseEndpoints.pathOf("https://ref.supabase.co"))
        assertEquals("/rest/v1/rpc/fn", SupabaseEndpoints.pathOf("http://127.0.0.1:54321/rest/v1/rpc/fn#frag"))
    }

    @Test
    fun diagnosticsNeverContainTokensKeysOrPasswords() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"message":"Invalid login credentials"}"""))
        client.signIn("player@test.com", "secret123")
        val entry = com.tablemaster25.app.data.remote.BackendDiagnostics.recent.value.last()
        assertEquals("/auth/v1/token", entry.endpoint)
        assertFalse(entry.endpoint.contains("127.0.0.1"))
        val all = entry.endpoint + " " + entry.message
        assertFalse(all.contains("secret123"))
        assertFalse(all.contains("test-anon-key"))
    }

    @Test
    fun diagnosticsTransportFailureNeverContainsTokensKeysOrPasswords() = runBlocking {
        // Point the client at a closed port so the request fails at transport level.
        val dead = MockWebServer()
        dead.start()
        val deadUrl = dead.url("/").toString()
        dead.shutdown()
        client.storeAdminBackendOverride(deadUrl, "test-anon-key")
        val result = client.backendHealthCheck()
        assertTrue(result.isFailure)
        val entry = com.tablemaster25.app.data.remote.BackendDiagnostics.recent.value.last()
        assertTrue("expected an endpoint path", entry.endpoint.startsWith("/auth/v1"))
        assertFalse((entry.endpoint + entry.message).contains("test-anon-key"))
    }

    @Test
    fun refreshPathIsExactlyAuthV1TokenRefresh() = runBlocking {
        seedValidSession()
        sessionStore.putLong(SupabaseClient.KEY_EXPIRES_AT, System.currentTimeMillis() - 60_000L)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"access_token":"n","refresh_token":"nr","expires_in":3600,"user":{"id":"user-1","email":"player@test.com"}}"""))
        assertEquals(com.tablemaster25.app.data.remote.SessionRestoreResult.Restored, client.restoreSession())
        assertTrue(server.takeRequest().path!!.startsWith("/auth/v1/token?grant_type=refresh_token"))
    }
}
