package com.tablemaster25.app

import com.tablemaster25.app.data.remote.OAuthCallbackParser
import com.tablemaster25.app.data.remote.OAuthRedirect
import com.tablemaster25.app.data.remote.Pkce
import com.tablemaster25.app.data.remote.SupabaseEndpoints
import org.junit.Assert.*
import org.junit.Test

/**
 * Regression tests for the "Invalid path specified in request URL" failure.
 *
 * That message is PostgREST's `PGRST125` error: it is returned when an AUTH request is sent to the
 * Data API root, which happens when the configured Supabase URL carries a `/rest/v1` suffix and
 * endpoints are appended by naive string concatenation
 * (`https://ref.supabase.co/rest/v1` + `/auth/v1/signup`).
 *
 * These tests pin the normalization rules and guarantee that every API base path appears in a
 * final URL exactly once.
 */
class SupabaseEndpointsTest {

    private val projectUrl = "https://abcdefghijk.supabase.co"

    // ------------------------------------------------------------------
    // Root normalization
    // ------------------------------------------------------------------

    @Test
    fun dataApiSuffixIsStrippedFromConfiguredRoot() {
        val root = SupabaseEndpoints.normalizeRoot("$projectUrl/rest/v1")
        assertTrue(root.problem ?: "", root.isValid)
        assertEquals(projectUrl, root.url)
        assertEquals("rest/v1", root.correctedSuffix)
        assertTrue(root.wasApiSuffixed)
    }

    @Test
    fun everyApiSuffixVariantIsStripped() {
        listOf(
            "/rest/v1", "/rest/v1/", "/auth/v1", "/auth/v1/", "/storage/v1",
            "/realtime/v1", "/functions/v1", "/graphql/v1"
        ).forEach { suffix ->
            val root = SupabaseEndpoints.normalizeRoot(projectUrl + suffix)
            assertEquals("suffix '$suffix' must be stripped", projectUrl, root.url)
        }
    }

    @Test
    fun trailingSlashWhitespaceQuotesAndNewlinesAreCleaned() {
        listOf(
            "$projectUrl/",
            "  $projectUrl  ",
            "\"$projectUrl\"",
            "'$projectUrl'",
            "$projectUrl\n",
            "https://abcdef ghijk.supabase.co".replace(" ", ""),
            "$projectUrl?foo=bar",
            "$projectUrl#fragment"
        ).forEach { raw ->
            val root = SupabaseEndpoints.normalizeRoot(raw)
            assertEquals("raw='$raw' must normalize to the project origin", projectUrl, root.url)
        }
    }

    @Test
    fun missingSchemeAndUppercaseHostAreNormalized() {
        assertEquals(projectUrl, SupabaseEndpoints.normalizeRoot("abcdefghijk.supabase.co").url)
        assertEquals(projectUrl, SupabaseEndpoints.normalizeRoot("HTTPS://ABCDEFGHIJK.SUPABASE.CO").url)
    }

    @Test
    fun unusableRootsAreRejectedWithReadableProblem() {
        val blank = SupabaseEndpoints.normalizeRoot("   ")
        assertFalse(blank.isValid)
        assertNotNull(blank.problem)
        assertTrue(blank.problem!!.contains("https://PROJECT_REF.supabase.co"))

        val wrongScheme = SupabaseEndpoints.normalizeRoot("ftp://abcdefghijk.supabase.co")
        assertFalse(wrongScheme.isValid)
        assertTrue(wrongScheme.problem!!.contains("scheme"))

        val noHost = SupabaseEndpoints.normalizeRoot("https://")
        assertFalse(noHost.isValid)
        assertTrue(noHost.problem!!.contains("host"))

        val nullValue = SupabaseEndpoints.normalizeRoot(null)
        assertFalse(nullValue.isValid)
    }

    // ------------------------------------------------------------------
    // Endpoint construction: each base path exactly once
    // ------------------------------------------------------------------

    @Test
    fun authEndpointsAreBuiltExactlyOnce() {
        assertEquals("$projectUrl/auth/v1/signup", SupabaseEndpoints.signup(projectUrl))
        assertEquals("$projectUrl/auth/v1/token?grant_type=password", SupabaseEndpoints.token(projectUrl, "password"))
        assertEquals("$projectUrl/auth/v1/token?grant_type=refresh_token", SupabaseEndpoints.token(projectUrl, "refresh_token"))
        assertEquals("$projectUrl/auth/v1/token?grant_type=pkce", SupabaseEndpoints.token(projectUrl, "pkce"))
        assertEquals("$projectUrl/auth/v1/recover", SupabaseEndpoints.recover(projectUrl))
        assertEquals("$projectUrl/auth/v1/logout", SupabaseEndpoints.logout(projectUrl))
        assertEquals("$projectUrl/auth/v1/user", SupabaseEndpoints.user(projectUrl))
    }

    @Test
    fun restEndpointsAreBuiltExactlyOnce() {
        assertEquals("$projectUrl/rest/v1/rpc/is_current_user_admin", SupabaseEndpoints.rpc(projectUrl, "is_current_user_admin"))
        assertEquals("$projectUrl/rest/v1/user_achievements", SupabaseEndpoints.table(projectUrl, "user_achievements"))
        assertEquals("$projectUrl/rest/v1/leaderboard?limit=5", SupabaseEndpoints.rest(projectUrl, "/leaderboard?limit=5"))
    }

    @Test
    fun normalizedDataApiRootNeverProducesThePostgrestInvalidPathUrl() {
        // This is the exact request that used to fail with PGRST125.
        val root = SupabaseEndpoints.normalizeRoot("$projectUrl/rest/v1").url
        val signupUrl = SupabaseEndpoints.signup(root)

        assertEquals("$projectUrl/auth/v1/signup", signupUrl)
        assertFalse("Auth must never be routed through PostgREST", signupUrl.contains("/rest/v1/auth/v1"))
        assertFalse(signupUrl.contains("/rest/v1"))
    }

    @Test
    fun duplicatedAuthPathIsRejectedAtRuntime() {
        // If a future change appends the base path twice, fail loudly instead of sending a 404.
        val failure = runCatching { SupabaseEndpoints.auth("$projectUrl/auth/v1", "/signup") }
        assertTrue("A duplicated /auth/v1 base path must be rejected", failure.isFailure)
        assertTrue(
            "Expected an 'appears 2 times' explanation, got: ${failure.exceptionOrNull()?.message}",
            failure.exceptionOrNull()?.message?.contains("appears 2 times") == true
        )
    }

    @Test
    fun duplicatedRestPathIsRejectedAtRuntime() {
        val failure = runCatching { SupabaseEndpoints.rest("$projectUrl/rest/v1", "/leaderboard") }
        assertTrue("A duplicated /rest/v1 base path must be rejected", failure.isFailure)
        assertTrue(
            failure.exceptionOrNull()?.message?.contains("/rest/v1") == true
        )
    }

    @Test
    fun adjacentDuplicateCountingIsNotFooledByOverlappingPaths() {
        // Guards the guard: /auth/v1/auth/v1/ must count as two occurrences, not one.
        val failure = runCatching {
            SupabaseEndpoints.auth("$projectUrl/auth/v1/auth/v1", "/signup")
        }
        assertTrue(failure.isFailure)
        assertTrue(
            "Expected 'appears 3 times', got: ${failure.exceptionOrNull()?.message}",
            failure.exceptionOrNull()?.message?.contains("appears 3 times") == true
        )
    }

    @Test
    fun realtimeUrlUsesWssAndSingleRealtimePath() {
        val ws = SupabaseEndpoints.realtime(projectUrl, "anon key with space")
        assertTrue(ws.startsWith("wss://abcdefghijk.supabase.co/realtime/v1/websocket?apikey="))
        assertTrue(ws.contains("anon%20key%20with%20space"))
        assertTrue(ws.endsWith("&vsn=1.0.0"))
        assertEquals(1, Regex("/realtime/v1").findAll(ws).count())
    }

    // ------------------------------------------------------------------
    // OAuth authorize URL
    // ------------------------------------------------------------------

    @Test
    fun authorizeUrlCarriesProviderRedirectAndPkceChallenge() {
        val url = SupabaseEndpoints.authorize(
            root = projectUrl,
            provider = "google",
            redirectTo = OAuthRedirect.URL,
            codeChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        )

        assertTrue(url.startsWith("$projectUrl/auth/v1/authorize?"))
        assertTrue(url.contains("provider=google"))
        assertTrue("redirect_to must be percent encoded", url.contains("redirect_to=tablemaster25%3A%2F%2Fauth-callback"))
        assertTrue(url.contains("code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertEquals(1, Regex("/auth/v1").findAll(url).count())
    }

    @Test
    fun authorizeUrlWithoutPkceStillTargetsTheAuthEndpoint() {
        val url = SupabaseEndpoints.authorize(projectUrl, "facebook", OAuthRedirect.URL)
        assertEquals(
            "$projectUrl/auth/v1/authorize?provider=facebook&redirect_to=tablemaster25%3A%2F%2Fauth-callback",
            url
        )
    }

    @Test
    fun queryEncodingUsesPercentTwentyForSpaces() {
        assertEquals("a%20b", SupabaseEndpoints.encodeQueryValue("a b"))
        assertEquals("https%3A%2F%2Fx.co%2Fy", SupabaseEndpoints.encodeQueryValue("https://x.co/y"))
    }

    // ------------------------------------------------------------------
    // PKCE (RFC 7636)
    // ------------------------------------------------------------------

    @Test
    fun codeChallengeMatchesTheRfc7636TestVector() {
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", Pkce.codeChallenge(verifier))
    }

    @Test
    fun generatedVerifiersAreUniqueAndWithinRfcLengthBounds() {
        val verifiers = (1..25).map { Pkce.codeVerifier() }
        assertEquals("Each sign-in attempt needs its own verifier", 25, verifiers.toSet().size)
        verifiers.forEach {
            assertTrue("verifier length ${it.length}", it.length in 43..128)
            assertTrue(it.matches(Regex("^[A-Za-z0-9\\-_]+$")))
            assertEquals(43, Pkce.codeChallenge(it).length)
        }
    }

    // ------------------------------------------------------------------
    // Deep-link callback parsing
    // ------------------------------------------------------------------

    @Test
    fun implicitFlowFragmentTokensAreParsed() {
        val callback = OAuthCallbackParser.parse(
            "tablemaster25://auth-callback#access_token=tok123&refresh_token=ref123&expires_in=3600&token_type=bearer&type=signup"
        )
        assertTrue(callback.isCallback)
        assertTrue(callback.hasTokens)
        assertEquals("tok123", callback.accessToken)
        assertEquals("ref123", callback.refreshToken)
        assertEquals(3600L, callback.expiresIn)
        assertEquals("bearer", callback.tokenType)
        assertTrue(callback.isSignupFlow)
    }

    @Test
    fun pkceCodeCallbackIsParsed() {
        val callback = OAuthCallbackParser.parse("tablemaster25://auth-callback?code=abc-123-def")
        assertTrue(callback.isCallback)
        assertTrue(callback.hasCode)
        assertEquals("abc-123-def", callback.code)
        assertFalse(callback.hasTokens)
    }

    @Test
    fun providerErrorsAreParsedAndEncodedValuesDecoded() {
        val callback = OAuthCallbackParser.parse(
            "tablemaster25://auth-callback?error=server_error&error_description=Provider%20is%20not%20enabled"
        )
        assertTrue(callback.hasError)
        assertEquals("server_error", callback.error)
        assertEquals("Provider is not enabled", callback.errorDescription)
    }

    @Test
    fun recoveryFlowIsRecognised() {
        val callback = OAuthCallbackParser.parse(
            "tablemaster25://auth-callback#access_token=tok&refresh_token=ref&expires_in=3600&type=recovery"
        )
        assertTrue(callback.isRecoveryFlow)
    }

    @Test
    fun unrelatedDeepLinksAreNotTreatedAsAuthCallbacks() {
        assertFalse(OAuthCallbackParser.isAuthCallback("tablemaster25://room/AB12CD"))
        assertFalse(OAuthCallbackParser.isAuthCallback("https://abcdefghijk.supabase.co/auth/v1/verify"))
        assertFalse(OAuthCallbackParser.isAuthCallback(""))
        assertFalse(OAuthCallbackParser.isAuthCallback(null))
        assertFalse(OAuthCallbackParser.isAuthCallback("not-a-uri"))
        assertTrue(OAuthCallbackParser.isAuthCallback("tablemaster25://auth-callback?code=x"))
    }

    @Test
    fun redirectConstantMatchesTheManifestDeepLink() {
        assertEquals("tablemaster25://auth-callback", OAuthRedirect.URL)
        assertEquals("tablemaster25", OAuthRedirect.SCHEME)
        assertEquals("auth-callback", OAuthRedirect.HOST)
    }
}
