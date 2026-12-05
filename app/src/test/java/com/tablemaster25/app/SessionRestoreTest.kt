package com.tablemaster25.app

import com.tablemaster25.app.data.remote.BackendUsageTracker
import com.tablemaster25.app.data.remote.InMemoryKeyValueStore
import com.tablemaster25.app.data.remote.SessionRestoreResult
import com.tablemaster25.app.data.remote.SupabaseClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * Verifies that a persisted Supabase session is restored correctly on app start:
 * still-valid tokens are reused without network, expired tokens are refreshed,
 * revoked tokens sign the user out, and network failures keep the session for offline play.
 */
class SessionRestoreTest {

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
        // Point the client at the mock server (admin-only override used purely for testing).
        client.storeAdminBackendOverride(server.url("/").toString(), "test-anon-key")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun seedSession(expiresAt: Long) {
        sessionStore.putString("access_token", "old-access")
        sessionStore.putString("refresh_token", "old-refresh")
        sessionStore.putString("user_id", "user-1")
        sessionStore.putString("user_email", "player@test.com")
        sessionStore.putLong(SupabaseClient.KEY_EXPIRES_AT, expiresAt)
    }

    @Test
    fun noPersistedSessionMeansSignedOutAndNoNetworkCall() = runBlocking {
        val result = client.restoreSession()
        assertEquals("restore result", SessionRestoreResult.NoSession, result)
        assertFalse("isSignedIn", client.isSignedIn())
        assertEquals("network calls", 0, server.requestCount)
    }

    @Test
    fun stillValidTokenIsRestoredWithoutNetwork() = runBlocking {
        seedSession(expiresAt = System.currentTimeMillis() + 30 * 60_000L)
        val result = client.restoreSession()
        assertEquals(SessionRestoreResult.Restored, result)
        assertTrue(client.isSignedIn())
        assertEquals("old-access", client.getAccessToken())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun expiredTokenIsRefreshedAndNewTokensPersisted() = runBlocking {
        seedSession(expiresAt = System.currentTimeMillis() - 60_000L)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"new-access","refresh_token":"new-refresh","expires_in":3600,"user":{"id":"user-1","email":"player@test.com"}}"""
            )
        )

        val result = client.restoreSession()

        assertEquals(SessionRestoreResult.Restored, result)
        assertTrue(client.isSignedIn())
        assertEquals("new-access", client.getAccessToken())
        assertEquals("new-refresh", sessionStore.getString("refresh_token", ""))
        assertTrue(sessionStore.getLong(SupabaseClient.KEY_EXPIRES_AT, 0L) > System.currentTimeMillis())

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.startsWith("/auth/v1/token?grant_type=refresh_token"))
        assertEquals("POST", recorded.method)
        assertTrue(recorded.getHeader("apikey") == "test-anon-key")
        assertTrue(recorded.body.readUtf8().contains("\"refresh_token\":\"old-refresh\""))
    }

    @Test
    fun revokedRefreshTokenSignsUserOut() = runBlocking {
        seedSession(expiresAt = System.currentTimeMillis() - 60_000L)
        server.enqueue(
            MockResponse().setResponseCode(400).setBody("""{"code":"refresh_token_not_found","message":"Invalid Refresh Token: Already Used"}""")
        )

        val result = client.restoreSession()

        assertEquals(SessionRestoreResult.Invalid, result)
        assertFalse(client.isSignedIn())
    }

    @Test
    fun networkFailureKeepsStoredSessionForOfflinePlay() = runBlocking {
        seedSession(expiresAt = System.currentTimeMillis() - 60_000L)
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"message":"boom"}"""))

        val result = client.restoreSession()

        assertEquals(SessionRestoreResult.RestoredOffline, result)
        assertTrue(client.isSignedIn())
        assertEquals("old-access", client.getAccessToken())
    }

    @Test
    fun rpcCallRetriesOnceWithRefreshedTokenAfter401() = runBlocking {
        seedSession(expiresAt = System.currentTimeMillis() + 30 * 60_000L)
        // 1st RPC -> 401, refresh -> 200, retried RPC -> 200
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"message":"JWT expired"}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"refreshed-access","refresh_token":"refreshed-refresh","expires_in":3600,"user":{"id":"user-1","email":"player@test.com"}}"""
            )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("true"))

        val adminCheck = client.isCurrentUserAdmin()

        assertTrue(adminCheck.isSuccess)
        assertEquals(true, adminCheck.getOrNull())
        assertEquals("refreshed-access", client.getAccessToken())

        val first = server.takeRequest()
        val refresh = server.takeRequest()
        val second = server.takeRequest()
        assertTrue(first.path!!.contains("/rest/v1/rpc/is_current_user_admin"))
        assertTrue(refresh.path!!.startsWith("/auth/v1/token?grant_type=refresh_token"))
        assertEquals("Bearer refreshed-access", second.getHeader("Authorization"))
    }

    @Test
    fun endpointIsFixedUnlessAnAdminOverrideWasStored() {
        // setUp() stored an override (to point the client at the mock server): it is reported as such…
        assertTrue("hasStoredAdminBackendOverride", client.hasStoredAdminBackendOverride())
        assertTrue("usesAdminBackendOverride", client.usesAdminBackendOverride)
        assertEquals(server.url("/").toString().trimEnd('/'), client.activeUrl)
        // …and once cleared, the client falls back to the build-time configuration only.
        client.clearAdminBackendOverride()
        assertFalse("hasStoredAdminBackendOverride", client.hasStoredAdminBackendOverride())
        assertFalse("usesAdminBackendOverride", client.usesAdminBackendOverride)
        // Build-time URL is always reduced to the project root (scheme://host), exactly like Gradle does.
        assertEquals(
            com.tablemaster25.app.data.remote.SupabaseEndpoints.normalizeProjectUrl(com.tablemaster25.app.BuildConfig.SUPABASE_URL),
            client.activeUrl
        )
        assertEquals("project root must not carry an API path", false, client.activeUrl.endsWith("/rest/v1") || client.activeUrl.endsWith("/auth/v1"))
    }
}
