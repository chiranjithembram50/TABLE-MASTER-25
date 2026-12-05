package com.tablemaster25.app.data.remote

import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Deep link that Supabase Auth redirects back to after the provider consent screen. */
object OAuthRedirect {
    const val SCHEME = "tablemaster25"
    const val HOST = "auth-callback"
    const val URL = "$SCHEME://$HOST"

    /**
     * This exact value must be listed in
     * Supabase Dashboard -> Authentication -> URL Configuration -> Redirect URLs.
     */
    const val REQUIRED_DASHBOARD_ENTRY = URL
}

object OAuthProviders {
    const val GOOGLE = "google"
    const val FACEBOOK = "facebook"

    fun displayName(provider: String): String = when (provider) {
        GOOGLE -> "Google"
        FACEBOOK -> "Facebook"
        else -> provider.replaceFirstChar { it.uppercase() }
    }
}

/**
 * Whether a social provider is actually enabled for this Supabase project.
 *
 * This is probed against the real GoTrue `/auth/v1/authorize` endpoint, so the app never shows a
 * "Continue with Google/Facebook" button that cannot work: if the provider is not configured in
 * the Supabase Dashboard, [available] is false and [reason] explains what must be configured.
 */
data class OAuthProviderStatus(
    val provider: String,
    val available: Boolean,
    val reason: String = ""
)

/** RFC 7636 PKCE helpers. The verifier never leaves the device; only the S256 challenge is sent. */
object Pkce {
    private const val VERIFIER_BYTES = 64

    fun codeVerifier(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(VERIFIER_BYTES).also { random.nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun codeChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }
}

/**
 * Parsed result of an OAuth deep link.
 *
 * Supabase returns either
 *  - PKCE:        `tablemaster25://auth-callback?code=...`
 *  - implicit:    `tablemaster25://auth-callback#access_token=...&refresh_token=...&expires_in=3600&type=signup`
 *  - a failure:   `tablemaster25://auth-callback?error=server_error&error_description=...`
 *
 * Parsing is deliberately implemented without `android.net.Uri` so it is covered by plain JVM
 * unit tests (no Robolectric, no "not mocked" failures).
 */
data class OAuthCallback(
    val isCallback: Boolean = false,
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresIn: Long = 0L,
    val tokenType: String = "",
    val flowType: String = "",
    val code: String = "",
    val error: String = "",
    val errorDescription: String = ""
) {
    val hasTokens: Boolean get() = accessToken.isNotBlank()
    val hasCode: Boolean get() = code.isNotBlank()
    val hasError: Boolean get() = error.isNotBlank() || errorDescription.isNotBlank()
    val isRecoveryFlow: Boolean get() = flowType.equals("recovery", ignoreCase = true)
    val isSignupFlow: Boolean get() = flowType.equals("signup", ignoreCase = true)
}

object OAuthCallbackParser {

    fun isAuthCallback(uri: String?): Boolean = parse(uri).isCallback

    fun parse(uri: String?): OAuthCallback {
        val raw = uri.orEmpty().trim()
        if (raw.isBlank() || !raw.contains("://")) return OAuthCallback(isCallback = false)

        val scheme = raw.substringBefore("://").lowercase()
        if (scheme != OAuthRedirect.SCHEME) return OAuthCallback(isCallback = false)

        val afterScheme = raw.substringAfter("://")
        val host = afterScheme
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .lowercase()
        if (host != OAuthRedirect.HOST) return OAuthCallback(isCallback = false)

        val fragment = if (raw.contains('#')) raw.substringAfter('#') else ""
        val queryPart = afterScheme.substringBefore('#')
        val query = if (queryPart.contains('?')) queryPart.substringAfter('?') else ""

        val fragmentParams = parseParams(fragment)
        val queryParams = parseParams(query)
        // Tokens arrive in the fragment (implicit flow); codes and errors arrive in the query.
        val combined = queryParams + fragmentParams

        return OAuthCallback(
            isCallback = true,
            accessToken = combined["access_token"].orEmpty(),
            refreshToken = combined["refresh_token"].orEmpty(),
            expiresIn = combined["expires_in"]?.toLongOrNull() ?: 0L,
            tokenType = combined["token_type"].orEmpty(),
            flowType = combined["type"].orEmpty(),
            code = combined["code"].orEmpty(),
            error = combined["error"].orEmpty(),
            errorDescription = combined["error_description"].orEmpty()
        )
    }

    private fun parseParams(queryString: String): Map<String, String> {
        if (queryString.isBlank()) return emptyMap()
        return queryString.split('&')
            .filter { it.contains('=') }
            .associate { pair ->
                val key = pair.substringBefore('=').trim()
                val value = pair.substringAfter('=').trim()
                key.lowercase() to runCatching { URLDecoder.decode(value, "UTF-8") }.getOrElse { value }
            }
    }
}
