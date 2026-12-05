package com.tablemaster25.app

import com.tablemaster25.app.data.remote.AuthErrorMapper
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression tests for the broken "Account & Sync" Sign Up / Sign In flow.
 *
 * They pin the behaviour that was missing before:
 *  - a real Supabase request is made and its real outcome is reported (no fake success),
 *  - email-confirmation sign-ups do NOT create a signed-in session,
 *  - duplicate emails are detected,
 *  - expired sessions are refreshed instead of silently failing,
 *  - 401 responses trigger exactly one token refresh + retry,
 *  - logout revokes the server session and clears local state,
 *  - offline / server errors become understandable messages.
 */
class AuthSignUpFlowTest {

    private lateinit var server: MockWebServer
    private lateinit var sessionStore: InMemoryKeyValueStore
    private lateinit var client: SupabaseClient

    private val requestedPaths = CopyOnWriteArrayList<String>()
    private val achievementBodies = CopyOnWriteArrayList<String>()
    private val achievementPreferHeaders = CopyOnWriteArrayList<String>()
    private val achievementCalls = AtomicInteger(0)
    private val logoutCalls = AtomicInteger(0)
    private val syncCalls = AtomicInteger(0)
    private val firstSyncReturns401 = AtomicBoolean(false)

    /** What GoTrue should answer for /auth/v1/signup. */
    private var signUpMode = "SESSION"
    private var tokenMode = "OK"

    private fun signUpBody(): String = when (signUpMode) {
        // Email confirmation disabled -> a real session is returned immediately.
        "SESSION" -> """{"access_token":"tok_new","refresh_token":"ref_new","expires_in":3600,"token_type":"bearer","user":{"id":"u-new","email":"kid@test.com"}}"""
        // Email confirmation ENABLED -> identities present, but NO access token.
        "CONFIRMATION" -> """{"id":"u-new","email":"kid@test.com","identities":[{"identity_id":"id-1","user_id":"u-new","provider":"email"}],"created_at":"2026-12-05T10:00:00Z"}"""
        // Duplicate email -> GoTrue answers 200 with an EMPTY identities array and no token.
        "DUPLICATE" -> """{"id":"u-existing","email":"kid@test.com","identities":[],"created_at":"2026-11-01T10:00:00Z"}"""
        else -> """{"msg":"User already registered"}"""
    }

    @Before
    fun setUp() {
        requestedPaths.clear()
        achievementBodies.clear()
        achievementPreferHeaders.clear()
        achievementCalls.set(0)
        logoutCalls.set(0)
        syncCalls.set(0)
        firstSyncReturns401.set(false)
        signUpMode = "SESSION"
        tokenMode = "OK"

        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requestedPaths.add(path)
                return when {
                    path.startsWith("/auth/v1/signup") -> when (signUpMode) {
                        "HTTP_DUPLICATE" -> MockResponse().setResponseCode(422)
                            .setBody("""{"code":"user_already_exists","msg":"User already registered"}""")
                        "WEAK_PASSWORD" -> MockResponse().setResponseCode(422)
                            .setBody("""{"msg":"Password should be at least 6 characters"}""")
                        else -> MockResponse().setResponseCode(200).setBody(signUpBody())
                    }

                    path.startsWith("/auth/v1/token") -> when {
                        path.contains("grant_type=refresh_token") ->
                            if (tokenMode == "REFRESH_REJECTED") {
                                MockResponse().setResponseCode(400)
                                    .setBody("""{"error":"invalid_grant","error_description":"Invalid Refresh Token"}""")
                            } else {
                                MockResponse().setResponseCode(200).setBody(
                                    """{"access_token":"tok_refreshed","refresh_token":"ref_refreshed","expires_in":3600,"user":{"id":"u-new","email":"kid@test.com"}}"""
                                )
                            }
                        tokenMode == "BAD_PASSWORD" -> MockResponse().setResponseCode(400).setBody(
                            """{"error":"invalid_grant","error_description":"Invalid login credentials"}"""
                        )
                        else -> MockResponse().setResponseCode(200).setBody(
                            """{"access_token":"tok_login","refresh_token":"ref_login","expires_in":3600,"user":{"id":"u-new","email":"kid@test.com"}}"""
                        )
                    }

                    path.startsWith("/auth/v1/recover") ->
                        MockResponse().setResponseCode(200).setBody("{}")

                    path.startsWith("/auth/v1/logout") -> {
                        logoutCalls.incrementAndGet()
                        MockResponse().setResponseCode(204)
                    }

                    path.contains("/rest/v1/rpc/sync_offline_progress") -> {
                        val n = syncCalls.incrementAndGet()
                        if (n == 1 && firstSyncReturns401.get()) {
                            MockResponse().setResponseCode(401).setBody("""{"message":"JWT expired"}""")
                        } else {
                            MockResponse().setResponseCode(200)
                                .setBody("""{"synced_questions":12,"xp_granted":144,"all_time_xp":1440}""")
                        }
                    }

                    path.startsWith("/rest/v1/user_achievements") -> {
                        achievementBodies.add(request.body.readUtf8())
                        achievementPreferHeaders.add(request.getHeader("Prefer").orEmpty())
                        achievementCalls.incrementAndGet()
                        MockResponse().setResponseCode(201)
                    }

                    path.contains("/rest/v1/rpc/is_current_user_admin") ->
                        MockResponse().setResponseCode(200).setBody("false")

                    path.contains("/rest/v1/rpc/log_telemetry_event") ->
                        MockResponse().setResponseCode(204)

                    else -> MockResponse().setResponseCode(404).setBody("""{"message":"Not found"}""")
                }
            }
        }
        server.start()

        sessionStore = InMemoryKeyValueStore()
        client = SupabaseClient(
            sessionStore = sessionStore,
            usageTracker = BackendUsageTracker(InMemoryKeyValueStore())
        )
        client.clearSession()
        client.updateRuntimeConfig(server.url("/").toString().trimEnd('/'), "anon-key-test")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun pathsStartingWith(prefix: String) = requestedPaths.filter { it.startsWith(prefix) }

    // ------------------------------------------------------------------
    // Sign Up
    // ------------------------------------------------------------------

    @Test
    fun signUpWithImmediateSessionStoresRealSessionAndMarksSignedIn() = runBlocking {
        signUpMode = "SESSION"

        val result = client.signUp("kid@test.com", "secret123")

        assertTrue(result.isSuccess)
        val session = result.getOrNull()
        assertNotNull(session)
        assertTrue("A returned access token means the player really is authenticated", session!!.isAuthenticated)
        assertFalse(session.requiresEmailConfirmation)
        assertFalse(session.alreadyRegistered)
        assertEquals("kid@test.com", session.email)
        assertTrue(client.isSignedIn())
        assertEquals("kid@test.com", client.getUserEmail())
        assertEquals(1, pathsStartingWith("/auth/v1/signup").size)
        assertTrue(
            "Session expiry must be persisted for restart handling",
            sessionStore.getLong("expires_at", 0L) > System.currentTimeMillis()
        )
    }

    @Test
    fun signUpRequiringEmailConfirmationNeverCreatesFakeSignedInState() = runBlocking {
        signUpMode = "CONFIRMATION"

        val session = client.signUp("kid@test.com", "secret123").getOrNull()

        assertNotNull(session)
        assertTrue(session!!.requiresEmailConfirmation)
        assertFalse(session.alreadyRegistered)
        assertFalse("No access token => not authenticated", session.isAuthenticated)
        assertFalse("App must not pretend the player is signed in", client.isSignedIn())
        assertEquals("", client.getAccessToken())
    }

    @Test
    fun duplicateEmailSignUpIsDetectedInsteadOfReportedAsSuccess() = runBlocking {
        signUpMode = "DUPLICATE"

        val session = client.signUp("kid@test.com", "secret123").getOrNull()

        assertNotNull(session)
        assertTrue(session!!.alreadyRegistered)
        assertFalse(session.isAuthenticated)
        assertFalse(client.isSignedIn())
    }

    @Test
    fun duplicateEmailHttpErrorIsSurfacedAsUnderstandableMessage() = runBlocking {
        signUpMode = "HTTP_DUPLICATE"

        val result = client.signUp("kid@test.com", "secret123")

        assertTrue(result.isFailure)
        val friendly = AuthErrorMapper.friendly(result.exceptionOrNull()?.message)
        assertEquals("This email is already registered. Use Sign In instead, or tap Forgot Password.", friendly)
        assertFalse(client.isSignedIn())
    }

    @Test
    fun weakPasswordRejectionBecomesChildFriendlyMessage() = runBlocking {
        signUpMode = "WEAK_PASSWORD"

        val result = client.signUp("kid@test.com", "123")

        assertTrue(result.isFailure)
        val friendly = AuthErrorMapper.friendly(result.exceptionOrNull()?.message)
        assertTrue("Got: $friendly", friendly.contains("at least 6 characters"))
        assertFalse(client.isSignedIn())
    }

    // ------------------------------------------------------------------
    // Sign In / Forgot password / Logout
    // ------------------------------------------------------------------

    @Test
    fun signInWithWrongPasswordFailsWithClearMessageAndNoSession() = runBlocking {
        tokenMode = "BAD_PASSWORD"

        val result = client.signIn("kid@test.com", "wrong-pass")

        assertTrue(result.isFailure)
        assertEquals("Incorrect email or password. Please try again.", AuthErrorMapper.friendly(result.exceptionOrNull()?.message))
        assertFalse(client.isSignedIn())
        assertEquals("", client.getUserId())
    }

    @Test
    fun signInStoresSessionAndSurvivesRestartWithoutNewLogin() = runBlocking {
        assertTrue(client.signIn("kid@test.com", "secret123").isSuccess)
        assertTrue(client.isSignedIn())

        // Simulate an app restart: a brand new client reading the same persisted session store.
        val restarted = SupabaseClient(
            sessionStore = sessionStore,
            usageTracker = BackendUsageTracker(InMemoryKeyValueStore())
        )
        restarted.updateRuntimeConfig(server.url("/").toString().trimEnd('/'), "anon-key-test")

        assertTrue("Session must be restored after restart", restarted.isSignedIn())
        assertEquals("kid@test.com", restarted.getUserEmail())
        val before = pathsStartingWith("/auth/v1/token").size
        assertTrue(restarted.restoreSession().isSuccess)
        assertEquals("A still-valid token must not trigger another login call", before, pathsStartingWith("/auth/v1/token").size)
    }

    @Test
    fun forgotPasswordHitsSupabaseRecoverEndpoint() = runBlocking {
        val result = client.recoverPassword("kid@test.com")

        assertTrue(result.isSuccess)
        assertEquals(1, pathsStartingWith("/auth/v1/recover").size)
    }

    // ------------------------------------------------------------------
    // Achievement sync (idempotent, own rows only)
    // ------------------------------------------------------------------

    @Test
    fun unlockedAchievementsArePushedOnceAndIdempotently() = runBlocking {
        assertTrue(client.signIn("kid@test.com", "secret123").isSuccess)

        val result = client.pushUnlockedAchievements(listOf("first_correct", "streak_7", "first_correct", "  "))

        assertTrue(result.isSuccess)
        assertEquals("Duplicates and blanks must be collapsed before the request", 2, result.getOrNull())
        assertEquals(1, achievementCalls.get())

        val body = achievementBodies.single()
        assertTrue("Rows must be scoped to the signed-in user: $body", body.contains("\"user_id\":\"u-new\""))
        assertTrue(body.contains("first_correct"))
        assertTrue(body.contains("streak_7"))
        assertTrue(
            "Re-syncing must never duplicate rows",
            achievementPreferHeaders.single().contains("resolution=ignore-duplicates")
        )
    }

    @Test
    fun achievementSyncWithoutSessionSendsNothing() = runBlocking {
        val result = client.pushUnlockedAchievements(listOf("first_correct"))

        assertTrue(result.isSuccess)
        assertEquals(0, result.getOrNull())
        assertEquals("No unauthenticated write may leave the device", 0, achievementCalls.get())
    }

    @Test
    fun logoutRevokesServerSessionAndClearsLocalStateOnly() = runBlocking {
        assertTrue(client.signIn("kid@test.com", "secret123").isSuccess)

        assertTrue(client.signOut().isSuccess)

        assertEquals("Server-side session must be revoked", 1, logoutCalls.get())
        assertFalse(client.isSignedIn())
        assertEquals("", client.getAccessToken())
        assertEquals("", client.getUserId())
        assertEquals("", client.getUserEmail())
    }

    // ------------------------------------------------------------------
    // Session expiry / restoration / 401 retry
    // ------------------------------------------------------------------

    @Test
    fun expiredSessionIsNotTreatedAsSignedIn() = runBlocking {
        assertTrue(client.signIn("kid@test.com", "secret123").isSuccess)
        assertTrue(client.isSignedIn())

        sessionStore.putLong("expires_at", System.currentTimeMillis() - 60_000L)

        assertFalse("An expired JWT is not a valid session", client.isSignedIn())
        assertTrue(client.isSessionExpired())
    }

    @Test
    fun restoreSessionRefreshesExpiredTokenWithStoredRefreshToken() = runBlocking {
        assertTrue(client.signIn("kid@test.com", "secret123").isSuccess)
        sessionStore.putLong("expires_at", System.currentTimeMillis() - 60_000L)
        assertFalse(client.isSignedIn())

        val restored = client.restoreSession()

        assertTrue(restored.isSuccess)
        assertEquals(1, pathsStartingWith("/auth/v1/token?grant_type=refresh_token").size)
        assertTrue(client.isSignedIn())
        assertEquals("tok_refreshed", client.getAccessToken())
        assertTrue(sessionStore.getLong("expires_at", 0L) > System.currentTimeMillis())
    }

    @Test
    fun restoreSessionClearsDeadSessionWhenRefreshTokenIsRejected() = runBlocking {
        assertTrue(client.signIn("kid@test.com", "secret123").isSuccess)
        sessionStore.putLong("expires_at", System.currentTimeMillis() - 60_000L)
        tokenMode = "REFRESH_REJECTED"

        val restored = client.restoreSession()

        assertTrue(restored.isFailure)
        assertFalse(client.isSignedIn())
        assertEquals("Dead session must be dropped so the UI asks for a fresh Sign In", "", client.getAccessToken())
    }

    @Test
    fun restoreSessionWithoutAnySavedSessionFailsHonestly() = runBlocking {
        val result = client.restoreSession()

        assertTrue(result.isFailure)
        assertTrue(
            result.exceptionOrNull()?.message?.contains("No saved cloud session") == true
        )
        assertFalse(client.isSignedIn())
    }

    @Test
    fun rpcRetriesExactlyOnceAfterSilentTokenRefreshOn401() = runBlocking {
        assertTrue(client.signIn("kid@test.com", "secret123").isSuccess)
        // Server considers the JWT expired even though the local clock does not.
        firstSyncReturns401.set(true)

        val result = client.syncOfflineBatch(12, 11, 92, 4)

        assertTrue(result.isSuccess)
        assertEquals(144, result.getOrNull()?.xpGranted)
        assertEquals("Exactly one refresh should have been performed", 1, pathsStartingWith("/auth/v1/token?grant_type=refresh_token").size)
        assertEquals(2, syncCalls.get())
    }

    // ------------------------------------------------------------------
    // Offline / unreachable backend
    // ------------------------------------------------------------------

    @Test
    fun networkFailureBecomesUnderstandableOfflineMessage() = runBlocking {
        // A port that nothing is listening on -> connection refused, exactly like airplane mode.
        val deadPort = java.net.ServerSocket(0).use { it.localPort }
        client.updateRuntimeConfig("http://127.0.0.1:$deadPort", "anon-key-test")

        val result = client.signUp("kid@test.com", "secret123")

        assertTrue(result.isFailure)
        val friendly = AuthErrorMapper.friendly(result.exceptionOrNull()?.message)
        assertTrue("Got: $friendly", friendly.contains("Could not reach Supabase") || friendly.contains("No internet connection"))
        assertFalse(client.isSignedIn())
    }

    @Test
    fun unconfiguredBackendFailsFastWithClearReason() = runBlocking {
        // A non-http(s) URL makes the client unconfigured regardless of any compiled-in
        // BuildConfig defaults, so this assertion is deterministic on CI and locally.
        client.updateRuntimeConfig("ftp://not-a-supabase-project", "anon-key-test")
        assertFalse(client.isConfigured)

        val result = client.signUp("kid@test.com", "secret123")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("not configured") == true)
        assertEquals("No HTTP request may leave the device", 0, pathsStartingWith("/auth/v1/signup").size)
    }
}
