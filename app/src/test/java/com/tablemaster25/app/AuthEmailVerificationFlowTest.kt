package com.tablemaster25.app

import com.tablemaster25.app.data.remote.AuthErrorMapper
import com.tablemaster25.app.data.remote.AuthWebsite
import com.tablemaster25.app.data.remote.BackendUsageTracker
import com.tablemaster25.app.data.remote.InMemoryKeyValueStore
import com.tablemaster25.app.data.remote.OAuthCallbackParser
import com.tablemaster25.app.data.remote.OAuthRedirect
import com.tablemaster25.app.data.remote.SupabaseClient
import com.tablemaster25.app.data.remote.SupabaseEndpoints
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Email verification & password recovery plumbing on the Android side.
 *
 * These tests pin the contract the custom verification website (`web/`) depends on:
 *  - recovery requests carry the website origin in the `redirect_to` **header**
 *    (GoTrue reads `r.Header.Get("redirect_to")` / `r.ParseForm()`, never the JSON body),
 *  - a verification email can be re-sent through `POST /auth/v1/resend` with type `signup`,
 *  - the callback the website sends back into the app is token-free and is parsed as a notice,
 *    never as a session,
 *  - GoTrue verification/recovery error codes become understandable player wording.
 */
class AuthEmailVerificationFlowTest {

    private lateinit var server: MockWebServer
    private lateinit var client: SupabaseClient

    private val requestedPaths = CopyOnWriteArrayList<String>()
    private val requestedBodies = CopyOnWriteArrayList<String>()
    private val redirectHeaders = CopyOnWriteArrayList<String?>()
    private val apikeyHeaders = CopyOnWriteArrayList<String?>()

    /** What GoTrue should answer for /auth/v1/resend. */
    private var resendMode = "OK"

    @Before
    fun setUp() {
        requestedPaths.clear()
        requestedBodies.clear()
        redirectHeaders.clear()
        apikeyHeaders.clear()
        resendMode = "OK"

        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requestedPaths.add(path)
                requestedBodies.add(request.body.readUtf8())
                redirectHeaders.add(request.getHeader("redirect_to"))
                apikeyHeaders.add(request.getHeader("apikey"))
                return when {
                    path.startsWith("/auth/v1/resend") -> when (resendMode) {
                        "RATE_LIMITED" -> MockResponse().setResponseCode(429)
                            .setBody("""{"error_code":"over_email_send_rate_limit","message":"Rate limit reached"}""")
                        "NOT_FOUND" -> MockResponse().setResponseCode(404)
                            .setBody("""{"error_code":"user_not_found","message":"User not found"}""")
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }

                    path.startsWith("/auth/v1/recover") ->
                        MockResponse().setResponseCode(200).setBody("{}")

                    path.contains("/rest/v1/rpc/log_telemetry_event") ->
                        MockResponse().setResponseCode(204)

                    else -> MockResponse().setResponseCode(404).setBody("""{"message":"Not found"}""")
                }
            }
        }
        server.start()

        client = SupabaseClient(
            sessionStore = InMemoryKeyValueStore(),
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
    // The verification website URL
    // ------------------------------------------------------------------

    @Test
    fun websiteUrlIsNormalizedBeforeItIsUsedAsRedirectTo() {
        assertEquals("https://verify.example.com", AuthWebsite.normalize("  https://verify.example.com/  "))
        assertEquals("https://verify.example.com", AuthWebsite.normalize("\"https://verify.example.com\""))
        assertEquals("https://verify.example.com", AuthWebsite.normalize("verify.example.com"))
        assertEquals("https://verify.example.com", AuthWebsite.normalize("https://verify.example.com?demo=1#top"))
        assertEquals("https://verify.example.com/app", AuthWebsite.normalize("HTTPS://Verify.Example.COM/app/"))
    }

    @Test
    fun unusableWebsiteUrlsAreRejectedInsteadOfSentToSupabase() {
        assertEquals("", AuthWebsite.normalize(""))
        assertEquals("", AuthWebsite.normalize("   "))
        assertEquals("", AuthWebsite.normalize("ftp://verify.example.com"))
        assertEquals("", AuthWebsite.normalize("localhost"))
        assertEquals("", AuthWebsite.normalize("https://"))
        assertFalse(AuthWebsite.isConfigured("ftp://verify.example.com"))
        assertTrue(AuthWebsite.isConfigured("https://verify.example.com"))
    }

    @Test
    fun recoveryRedirectToReturnsTheNormalizedOriginPlusTheRecoveryMarker() {
        assertEquals(
            "https://verify.example.com/?flow=recovery",
            AuthWebsite.recoveryRedirectTo("https://verify.example.com/")
        )
        assertEquals("", AuthWebsite.recoveryRedirectTo("not a url at all"))
        assertEquals("", AuthWebsite.recoveryRedirectTo(""))
    }

    @Test
    fun theRecoveryMarkerCarriesNoTokenAndStaysOnTheConfiguredOrigin() {
        val value = AuthWebsite.recoveryRedirectTo("https://verify.example.com/some/path?x=1#frag")
        assertEquals(
            "the path survives and the marker replaces the old query and fragment",
            "https://verify.example.com/some/path?flow=recovery",
            value
        )
        assertTrue("the marker must be the only query parameter", value.endsWith("?flow=recovery"))
        assertFalse("a path must not gain a double slash", value.contains("//?"))
        assertTrue(value.startsWith("https://verify.example.com"))
        for (forbidden in listOf("access_token", "refresh_token", "token_hash", "code_verifier", "@")) {
            assertFalse("$value must not contain $forbidden", value.contains(forbidden))
        }
    }

    /**
     * Same convention as AdminAccessControlAndUsageTrackerTest: some guarantees
     * are wording guarantees, so they are pinned against the source. A ViewModel
     * unit test would need coroutines-test/turbine, which this project does not
     * depend on.
     */
    private fun sourceFile(relativePath: String): File? = listOf(
        File("app/src/main/java/$relativePath"),
        File("src/main/java/$relativePath"),
        File("../app/src/main/java/$relativePath")
    ).firstOrNull { it.exists() }

    @Test
    fun theAppNeverClaimsThePasswordChangedBeforeTheWebsiteConfirmsIt() {
        val viewModel = sourceFile("com/tablemaster25/app/ui/AppViewModel.kt")
        assertNotNull("AppViewModel must exist", viewModel)
        val src = viewModel!!.readText()

        // Success is only reported for the completed deep link, which the website
        // sends AFTER Supabase confirmed PUT /auth/v1/user.
        assertTrue(
            "the completed reset callback must use the exact success wording",
            src.contains("\"PASSWORD RESET SUCCESSFUL. Tap Sign In and use your new password.\"")
        )
        assertFalse(
            "the old wording must be gone everywhere in the app",
            src.contains("PASSWORD CHANGED SUCCESSFULLY")
        )

        // Requesting the email must stay honest: no claim of a changed password,
        // and no promise that the address exists.
        //
        // Every phrase below must sit inside ONE Kotlin string literal: the
        // message is built by concatenation and these assertions read the raw
        // source, exactly as web/tests/email-templates.test.mjs pins the quoted
        // button label. Keep a phrase inside a single literal when rewording.
        val requestBlock = src.substringAfter("fun requestPasswordReset(email: String)")
            .substringBefore("fun signOutCloud()")
        assertTrue("requesting must tell the player to check their email", requestBlock.contains("Check your email."))
        assertTrue(
            "requesting must not claim the address has an account",
            requestBlock.contains("has a TABLE MASTER 25 account")
        )
        assertTrue(
            "requesting must say the password is unchanged until the page is finished",
            requestBlock.contains("Your password is unchanged until you finish that page")
        )
        assertTrue(
            "the 60 second SMTP frequency limit must be disclosed, so a missing email is not a mystery",
            requestBlock.contains("one reset email per address per minute")
        )
        assertFalse(
            "requesting must never report success wording",
            requestBlock.contains("PASSWORD RESET SUCCESSFUL")
        )
    }

    @Test
    fun recoveryAlwaysUsesTheRecoverEndpointAndNeverTheSignupResendEndpoint() {
        val client = sourceFile("com/tablemaster25/app/data/remote/SupabaseClient.kt")
        assertNotNull("SupabaseClient must exist", client)
        val src = client!!.readText()

        val recoverBlock = src.substringAfter("override suspend fun recoverPassword(")
            .substringBefore("override suspend fun resendVerificationEmail(")
        assertTrue(
            "a recovery email must be requested from /recover",
            recoverBlock.contains("SupabaseEndpoints.recover(activeUrl)")
        )
        assertFalse(
            "/resend with type=signup silently sends nothing for a confirmed address",
            recoverBlock.contains("SupabaseEndpoints.resend(")
        )
        assertTrue(
            "the recovery redirect must go through recoveryRedirectTo so the marker is never forgotten",
            recoverBlock.contains("AuthWebsite.recoveryRedirectTo(redirectTo)")
        )
        assertFalse(
            "redirect_to must not be sent in the JSON body, GoTrue ignores it there",
            recoverBlock.contains("put(\"redirect_to\"")
        )
    }

    @Test
    fun deepLinksBackIntoTheAppReuseTheExistingCallbackAndCarryNoTokens() {
        assertEquals(
            "tablemaster25://auth-callback?type=signup&verified=1",
            AuthWebsite.verifiedCallbackUri()
        )
        assertEquals(
            "tablemaster25://auth-callback?type=recovery&completed=1",
            AuthWebsite.passwordResetCompletedUri()
        )
        assertEquals(OAuthRedirect.URL, AuthWebsite.callbackUri())

        for (link in listOf(
            AuthWebsite.verifiedCallbackUri(),
            AuthWebsite.passwordResetCompletedUri(),
            AuthWebsite.callbackUri()
        )) {
            for (forbidden in listOf("access_token", "refresh_token", "token_hash", "code_verifier", "code=", "@")) {
                assertFalse("$link must not contain $forbidden", link.contains(forbidden))
            }
        }
    }

    // ------------------------------------------------------------------
    // Parsing the callback the website sends
    // ------------------------------------------------------------------

    @Test
    fun tokenFreeVerificationNoticeIsParsedButNeverBecomesASession() {
        val callback = OAuthCallbackParser.parse("tablemaster25://auth-callback?type=signup&verified=1")
        assertTrue(callback.isCallback)
        assertTrue(callback.isVerificationNotice)
        assertTrue(callback.isTokenFreeNotice)
        assertFalse(callback.hasTokens)
        assertFalse(callback.hasCode)
        assertFalse("A notice must not authenticate anybody", callback.hasError)
        assertEquals("", callback.accessToken)
    }

    @Test
    fun passwordResetCompletionNoticeIsParsedSeparatelyFromSignUp() {
        val callback = OAuthCallbackParser.parse("tablemaster25://auth-callback?type=recovery&completed=1")
        assertTrue(callback.isPasswordResetNotice)
        assertFalse(callback.isVerificationNotice)
        assertTrue(callback.isRecoveryFlow)
    }

    @Test
    fun aCallbackCarryingTokensIsNotTreatedAsATokenFreeNotice() {
        val callback = OAuthCallbackParser.parse(
            "tablemaster25://auth-callback#access_token=tok&refresh_token=ref&type=signup&verified=1"
        )
        assertTrue(callback.hasTokens)
        assertFalse(callback.isTokenFreeNotice)
        assertFalse(callback.isVerificationNotice)
    }

    @Test
    fun supabaseErrorCodesArrivingOnTheCallbackAreCaptured() {
        val callback = OAuthCallbackParser.parse(
            "tablemaster25://auth-callback?error_code=otp_expired&error_description=Token%20has%20expired"
        )
        assertTrue(callback.hasError)
        assertEquals("otp_expired", callback.errorCode)
        assertEquals("Token has expired", callback.errorDescription)
    }

    @Test
    fun unrelatedSchemesAndHostsAreIgnored() {
        assertFalse(OAuthCallbackParser.parse("https://verify.example.com/?verified=1").isCallback)
        assertFalse(OAuthCallbackParser.parse("tablemaster25://room?code=ABCD").isCallback)
        assertFalse(OAuthCallbackParser.parse(null).isCallback)
    }

    // ------------------------------------------------------------------
    // Endpoints
    // ------------------------------------------------------------------

    @Test
    fun resendAndVerifyEndpointsAreBuiltExactlyOnce() {
        val root = "https://project.supabase.co"
        assertEquals("https://project.supabase.co/auth/v1/resend", SupabaseEndpoints.resend(root))
        assertEquals("https://project.supabase.co/auth/v1/verify", SupabaseEndpoints.verify(root))
    }

    @Test
    fun aDataApiRootCannotProduceADoubledAuthPath() {
        val normalized = SupabaseEndpoints.normalizeRoot("https://project.supabase.co/rest/v1")
        assertEquals("https://project.supabase.co", normalized.url)
        assertEquals("https://project.supabase.co/auth/v1/resend", SupabaseEndpoints.resend(normalized.url))
    }

    // ------------------------------------------------------------------
    // Real requests through MockWebServer
    // ------------------------------------------------------------------

    @Test
    fun resendVerificationEmailPostsSignupTypeAndTheAnonKey() = runBlocking {
        val result = client.resendVerificationEmail("  kid@test.com  ")

        assertTrue(result.isSuccess)
        assertEquals(listOf("/auth/v1/resend"), requestedPaths)
        assertEquals("""{"type":"signup","email":"kid@test.com"}""", requestedBodies.first())
        assertEquals("anon-key-test", apikeyHeaders.first())
        assertNull("A resend must not carry a redirect_to header", redirectHeaders.first())
    }

    @Test
    fun resendVerificationEmailRefusesToSendToABlankAddress() = runBlocking {
        val result = client.resendVerificationEmail("   ")

        assertTrue(result.isFailure)
        assertTrue(requestedPaths.isEmpty())
        assertNotNull(result.exceptionOrNull()?.message)
    }

    @Test
    fun resendRateLimitingIsReportedAsAFailureNotSilentlySwallowed() = runBlocking {
        resendMode = "RATE_LIMITED"

        val result = client.resendVerificationEmail("kid@test.com")

        assertTrue(result.isFailure)
        val friendly = AuthErrorMapper.friendly(result.exceptionOrNull()?.message)
        assertTrue("Expected a rate-limit message but got: $friendly", friendly.contains("Too many"))
    }

    @Test
    fun resendFailureForUnknownEmailIsSurfaced() = runBlocking {
        resendMode = "NOT_FOUND"

        val result = client.resendVerificationEmail("nobody@test.com")

        assertTrue(result.isFailure)
        assertNotNull(result.exceptionOrNull()?.message)
    }

    @Test
    fun passwordRecoverySendsTheWebsiteOriginAsRedirectToHeaderOnly() = runBlocking {
        val result = client.recoverPassword("kid@test.com", "https://verify.example.com/")

        assertTrue(result.isSuccess)
        assertEquals(listOf("/auth/v1/recover"), requestedPaths)
        assertEquals("https://verify.example.com/?flow=recovery", redirectHeaders.first())
        assertEquals("""{"email":"kid@test.com"}""", requestedBodies.first())
        assertFalse(
            "GoTrue ignores redirect_to inside the JSON body, so it must not be sent there",
            requestedBodies.first().contains("redirect_to")
        )
    }

    @Test
    fun passwordRecoveryWithoutAConfiguredWebsiteSendsNoRedirectHeader() = runBlocking {
        val result = client.recoverPassword("kid@test.com", "")

        assertTrue(result.isSuccess)
        assertNull(redirectHeaders.first())
        assertEquals("""{"email":"kid@test.com"}""", requestedBodies.first())
    }

    @Test
    fun anUnusableWebsiteUrlIsNeverSentAsRedirectTo() = runBlocking {
        val result = client.recoverPassword("kid@test.com", "javascript:alert(1)")

        assertTrue(result.isSuccess)
        assertNull("A non-http(s) value must be dropped, not forwarded", redirectHeaders.first())
    }

    @Test
    fun recoveryIsRequestedWithoutAPkceChallengeSoTheWebsiteReceivesTheSession() = runBlocking {
        client.recoverPassword("kid@test.com", "https://verify.example.com")

        val body = requestedBodies.first()
        assertFalse(
            "A code_challenge would switch GoTrue to the PKCE flow, whose ?code= can only be " +
                "exchanged by the app that created it - the branded website could not reset the password",
            body.contains("code_challenge")
        )
    }

    // ------------------------------------------------------------------
    // Player-facing wording for verification / recovery errors
    // ------------------------------------------------------------------

    @Test
    fun expiredAndUsedLinksAreExplained() {
        assertTrue(AuthErrorMapper.friendly("otp_expired").contains("This link has expired"))
        assertTrue(AuthErrorMapper.friendly("Token has expired").contains("This link has expired"))
        assertTrue(AuthErrorMapper.friendly("refresh_token_already_used").contains("already been used"))
        assertTrue(AuthErrorMapper.friendly("flow_state_already_used").contains("already been used"))
        assertTrue(AuthErrorMapper.friendly("session_expired").contains("reset session expired"))
    }

    @Test
    fun emailRateLimitingAndPasswordRulesAreExplained() {
        assertTrue(AuthErrorMapper.friendly("over_email_send_rate_limit").contains("Too many emails requested"))
        assertTrue(AuthErrorMapper.friendly("same_password").contains("must be different"))
        assertTrue(AuthErrorMapper.friendly("weak_password").contains("at least"))
    }

    @Test
    fun existingErrorMappingsAreUnchanged() {
        assertEquals(
            "Incorrect email or password. Please try again.",
            AuthErrorMapper.friendly("Invalid login credentials")
        )
        assertTrue(AuthErrorMapper.friendly("Email not confirmed").contains("not verified yet"))
        assertEquals(
            "No internet connection. Check your network and try again.",
            AuthErrorMapper.friendly(null)
        )
    }
}
