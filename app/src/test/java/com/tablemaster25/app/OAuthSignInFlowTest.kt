package com.tablemaster25.app

import com.tablemaster25.app.data.remote.BackendUsageTracker
import com.tablemaster25.app.data.remote.InMemoryKeyValueStore
import com.tablemaster25.app.data.remote.OAuthProviders
import com.tablemaster25.app.data.remote.OAuthRedirect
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Social sign-in through the official Supabase Auth OAuth flow.
 *
 * These tests run against a simulated Supabase GoTrue server over real HTTP, so they verify:
 *  - provider availability is probed from the server, never assumed (no fake buttons),
 *  - the authorize URL is built once, with PKCE and the registered deep-link redirect,
 *  - a returned token is validated with `/auth/v1/user` before the app trusts it,
 *  - a PKCE `code` is exchanged with the stored verifier,
 *  - errors and forged/expired callbacks never produce a signed-in state.
 */
class OAuthSignInFlowTest {

    private lateinit var server: MockWebServer
    private lateinit var sessionStore: InMemoryKeyValueStore
    private lateinit var client: SupabaseClient

    private val requestedPaths = CopyOnWriteArrayList<String>()
    private val pkceBodies = CopyOnWriteArrayList<String>()
    private val authorizeCalls = AtomicInteger(0)
    private val userCalls = AtomicInteger(0)

    /** google -> enabled, facebook -> disabled, unless overridden. */
    private val enabledProviders = mutableSetOf("google")
    private var authUserResponse = """{"id":"u-google","email":"player@gmail.com","email_confirmed_at":"2026-12-05T10:00:00Z"}"""
    private var authUserStatus = 200
    private var pkceTokenResponse =
        """{"access_token":"tok_oauth","refresh_token":"ref_oauth","expires_in":3600,"user":{"id":"u-google","email":"player@gmail.com"}}"""
    private var pkceTokenStatus = 200

    @Before
    fun setUp() {
        requestedPaths.clear()
        pkceBodies.clear()
        authorizeCalls.set(0)
        userCalls.set(0)
        enabledProviders.clear()
        enabledProviders.add("google")
        authUserResponse = """{"id":"u-google","email":"player@gmail.com","email_confirmed_at":"2026-12-05T10:00:00Z"}"""
        authUserStatus = 200
        pkceTokenResponse =
            """{"access_token":"tok_oauth","refresh_token":"ref_oauth","expires_in":3600,"user":{"id":"u-google","email":"player@gmail.com"}}"""
        pkceTokenStatus = 200

        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requestedPaths.add(path)
                return when {
                    path.startsWith("/auth/v1/authorize") -> {
                        authorizeCalls.incrementAndGet()
                        val provider = path.substringAfter("provider=").substringBefore('&')
                        if (enabledProviders.contains(provider)) {
                            MockResponse()
                                .setResponseCode(302)
                                .setHeader("Location", "https://accounts.example.com/consent?state=xyz")
                        } else {
                            MockResponse().setResponseCode(400)
                                .setBody("""{"error":"server_error","msg":"provider is not enabled"}""")
                        }
                    }

                    path.startsWith("/auth/v1/user") -> {
                        userCalls.incrementAndGet()
                        MockResponse().setResponseCode(authUserStatus).setBody(authUserResponse)
                    }

                    path.startsWith("/auth/v1/token") -> {
                        pkceBodies.add(request.body.readUtf8())
                        MockResponse().setResponseCode(pkceTokenStatus).setBody(pkceTokenResponse)
                    }

                    path.contains("/rest/v1/rpc/log_telemetry_event") -> MockResponse().setResponseCode(204)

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

    // ------------------------------------------------------------------
    // Provider availability (no fake buttons)
    // ------------------------------------------------------------------

    @Test
    fun enabledProviderIsReportedAvailableFromTheRealAuthorizeEndpoint() = runBlocking {
        val status = client.checkOAuthProvider(OAuthProviders.GOOGLE)

        assertTrue(status.available)
        assertEquals(1, authorizeCalls.get())
        assertTrue(
            requestedPaths.single { it.startsWith("/auth/v1/authorize") }
                .contains("provider=google")
        )
    }

    @Test
    fun disabledProviderIsReportedUnavailableWithAReason() = runBlocking {
        val status = client.checkOAuthProvider(OAuthProviders.FACEBOOK)

        assertFalse("An unconfigured provider must not be offered as a working button", status.available)
        assertTrue(status.reason.contains("Facebook"))
        assertTrue(status.reason.contains("not enabled"))
    }

    @Test
    fun providerAvailabilityIsCachedPerConfiguration() = runBlocking {
        client.checkOAuthProvider(OAuthProviders.GOOGLE)
        client.checkOAuthProvider(OAuthProviders.GOOGLE)
        client.checkOAuthProvider(OAuthProviders.GOOGLE)

        assertEquals("Opening the auth card repeatedly must not spam Supabase", 1, authorizeCalls.get())
    }

    @Test
    fun providerAvailabilityIsUnavailableWhenBackendIsNotConfigured() = runBlocking {
        client.updateRuntimeConfig("ftp://not-a-supabase-project", "anon-key-test")
        assertFalse(client.isConfigured)

        val status = client.checkOAuthProvider(OAuthProviders.GOOGLE)

        assertFalse(status.available)
        assertTrue(status.reason.isNotBlank())
        assertEquals("No probe request may leave the device", 0, authorizeCalls.get())
    }

    // ------------------------------------------------------------------
    // Authorize URL construction
    // ------------------------------------------------------------------

    @Test
    fun authorizeUrlUsesPkceAndTheRegisteredDeepLink() {
        val url = client.buildOAuthAuthorizeUrl(OAuthProviders.GOOGLE).getOrNull()

        assertNotNull(url)
        assertTrue(url!!.startsWith(server.url("/").toString().trimEnd('/') + "/auth/v1/authorize?"))
        assertTrue(url.contains("provider=google"))
        assertTrue(url.contains("redirect_to=${java.net.URLEncoder.encode(OAuthRedirect.URL, "UTF-8").replace("+", "%20")}"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("code_challenge="))
        assertEquals(1, Regex("/auth/v1").findAll(url).count())
        assertFalse("No client secret may be sent from the app", url.contains("client_secret"))
    }

    @Test
    fun authorizeUrlCannotBeBuiltWithoutBackendConfiguration() {
        client.updateRuntimeConfig("", "")
        client.updateRuntimeConfig("ftp://nope", "anon-key-test")

        assertTrue(client.buildOAuthAuthorizeUrl(OAuthProviders.GOOGLE).isFailure)
    }

    @Test
    fun eachAuthorizeUrlUsesAFreshPkceVerifier() {
        val first = client.buildOAuthAuthorizeUrl(OAuthProviders.GOOGLE).getOrThrow()
        val second = client.buildOAuthAuthorizeUrl(OAuthProviders.GOOGLE).getOrThrow()

        val challengeOf = { u: String -> u.substringAfter("code_challenge=").substringBefore('&') }
        assertNotEquals(challengeOf(first), challengeOf(second))
    }

    // ------------------------------------------------------------------
    // Callback handling
    // ------------------------------------------------------------------

    @Test
    fun implicitFlowTokensAreValidatedAgainstGoTrueBeforeSignIn() = runBlocking {
        val result = client.handleOAuthCallback(
            "tablemaster25://auth-callback#access_token=tok_from_browser&refresh_token=ref_from_browser" +
                "&expires_in=3600&token_type=bearer&type=signup"
        )

        assertTrue(result.isSuccess)
        val session = result.getOrNull()
        assertNotNull(session)
        assertTrue(session!!.isAuthenticated)
        assertEquals("player@gmail.com", session.email)
        assertEquals("u-google", session.userId)
        assertEquals(1, userCalls.get())
        assertTrue(client.isSignedIn())
        assertEquals("player@gmail.com", client.getUserEmail())
        assertTrue(sessionStore.getLong("expires_at", 0L) > System.currentTimeMillis())
    }

    @Test
    fun forgedOrRejectedTokenNeverCreatesSignedInState() = runBlocking {
        authUserStatus = 401
        authUserResponse = """{"msg":"invalid token"}"""

        val result = client.handleOAuthCallback(
            "tablemaster25://auth-callback#access_token=forged&refresh_token=x&expires_in=3600&type=signup"
        )

        assertTrue(result.isFailure)
        assertFalse("No fake success is allowed", client.isSignedIn())
        assertEquals("", client.getAccessToken())
    }

    @Test
    fun pkceCodeIsExchangedWithTheStoredVerifier() = runBlocking {
        val authorizeUrl = client.buildOAuthAuthorizeUrl(OAuthProviders.GOOGLE).getOrThrow()
        val sentChallenge = authorizeUrl.substringAfter("code_challenge=").substringBefore('&')
        assertTrue(sentChallenge.isNotBlank())

        val result = client.handleOAuthCallback("tablemaster25://auth-callback?code=one-time-code-123")

        assertTrue(result.isSuccess)
        assertTrue(client.isSignedIn())
        assertEquals("tok_oauth", client.getAccessToken())

        val body = pkceBodies.single()
        assertTrue(body.contains("\"auth_code\":\"one-time-code-123\""))
        assertTrue("The PKCE verifier must be sent with the code", body.contains("code_verifier"))
        val verifier = body.substringAfter("\"code_verifier\":\"").substringBefore('"')
        assertTrue("verifier length ${verifier.length}", verifier.length in 43..128)
        assertEquals(
            "The verifier sent must match the challenge that was issued",
            sentChallenge,
            com.tablemaster25.app.data.remote.Pkce.codeChallenge(verifier)
        )
        assertTrue(
            requestedPaths.any { it.startsWith("/auth/v1/token?grant_type=pkce") }
        )
    }

    @Test
    fun pkceCodeWithoutStoredVerifierIsRejectedAsExpired() = runBlocking {
        val result = client.handleOAuthCallback("tablemaster25://auth-callback?code=stale-code")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("expired") == true)
        assertFalse(client.isSignedIn())
        assertEquals("No token exchange may be attempted", 0, pkceBodies.size)
    }

    @Test
    fun failedTokenExchangeDoesNotSignIn() = runBlocking {
        client.buildOAuthAuthorizeUrl(OAuthProviders.GOOGLE).getOrThrow()
        pkceTokenStatus = 400
        pkceTokenResponse = """{"error":"invalid_grant","error_description":"invalid code"}"""

        val result = client.handleOAuthCallback("tablemaster25://auth-callback?code=bad-code")

        assertTrue(result.isFailure)
        assertFalse(client.isSignedIn())
        assertEquals("", client.getAccessToken())
    }

    @Test
    fun providerErrorCallbackIsSurfacedAsUnderstandableMessage() = runBlocking {
        val result = client.handleOAuthCallback(
            "tablemaster25://auth-callback?error=server_error&error_description=Invalid%20login%20credentials"
        )

        assertTrue(result.isFailure)
        assertEquals(
            "Incorrect email or password. Please try again.",
            result.exceptionOrNull()?.message
        )
        assertFalse(client.isSignedIn())
    }

    @Test
    fun callbackWithoutTokensOrCodeIsRejected() = runBlocking {
        val result = client.handleOAuthCallback("tablemaster25://auth-callback")

        assertTrue(result.isFailure)
        assertFalse(client.isSignedIn())
    }

    @Test
    fun nonAuthDeepLinksAreIgnored() = runBlocking {
        val result = client.handleOAuthCallback("tablemaster25://room/AB12CD")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("not a TABLE MASTER 25 sign-in callback") == true)
        assertFalse(client.isSignedIn())
        assertEquals("No auth request may be sent for a room invite link", 0, userCalls.get())
    }

    @Test
    fun oauthSessionSurvivesAppRestart() = runBlocking {
        assertTrue(
            client.handleOAuthCallback(
                "tablemaster25://auth-callback#access_token=tok_oauth&refresh_token=ref_oauth&expires_in=3600&type=signup"
            ).isSuccess
        )

        val restarted = SupabaseClient(
            sessionStore = sessionStore,
            usageTracker = BackendUsageTracker(InMemoryKeyValueStore())
        )
        restarted.updateRuntimeConfig(server.url("/").toString().trimEnd('/'), "anon-key-test")

        assertTrue(restarted.isSignedIn())
        assertEquals("player@gmail.com", restarted.getUserEmail())
        assertTrue(restarted.restoreSession().isSuccess)
    }
}
