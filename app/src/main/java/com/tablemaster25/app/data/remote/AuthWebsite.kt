package com.tablemaster25.app.data.remote

import com.tablemaster25.app.BuildConfig

/**
 * The custom TABLE MASTER 25 account-verification website (`web/` in this repository).
 *
 * Every email link a player clicks lands on that site instead of a Supabase-branded
 * page. The app only needs two things from it:
 *
 *  1. `redirect_to` for a password recovery request, so the recovery email button
 *     opens the branded reset page. GoTrue reads `redirect_to` from a **request
 *     header** (or the query string) — never from the JSON body — and only honours
 *     it when the value is listed in Supabase Dashboard → Authentication →
 *     URL Configuration → Redirect URLs. When it is not honoured, GoTrue falls back
 *     to Site URL, which the setup instructions also point at this website.
 *  2. A **token-free** deep link back into the app once the website has finished
 *     the verification or the password change.
 *
 * SECURITY: tokens are never put into a deep link. A custom-scheme URL can be
 * intercepted by any app that registers the same scheme, so the website only
 * reports *that* the email was verified or the password was changed; the player
 * then signs in inside the app (or the app refreshes its own stored session).
 *
 * All functions here are pure so they are covered by plain JVM unit tests.
 */
object AuthWebsite {

    /** Deep link host/scheme reused from the OAuth flow — never a second scheme. */
    private const val CALLBACK_BASE = OAuthRedirect.URL

    /**
     * The website URL baked into the build from the Gradle property
     * `SUPABASE_AUTH_SITE_URL` (empty when it was not provided).
     */
    val buildConfigUrl: String
        get() = BuildConfig.AUTH_SITE_URL

    /** Hostname must be a real domain/IP: a bare word would be silently turned into a URL. */
    private val HOST_REGEX = Regex("^([a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+)(:\\d{1,5})?$")

    /**
     * Normalizes a website URL: strips quotes, invisible characters, surrounding
     * whitespace, query strings and trailing slashes, and requires http(s) plus a
     * real hostname. Returns "" when the value cannot be a real website origin, so
     * a typo can never be sent to Supabase as `redirect_to`.
     */
    fun normalize(raw: String?): String {
        var value = raw.orEmpty()
            .replace("\uFEFF", "")
            .replace("\u200B", "")
            .trim()
            .trim('"', '\'')
            .replace(Regex("\\s+"), "")
        if (value.isBlank()) return ""
        value = value.substringBefore('?').substringBefore('#')
        if (!value.contains("://")) value = "https://$value"
        val scheme = value.substringBefore("://").lowercase()
        if (scheme != "https" && scheme != "http") return ""
        val rest = value.substringAfter("://")
        val host = rest.substringBefore('/').lowercase()
        if (host.isBlank() || !HOST_REGEX.matches(host)) return ""
        val tail = rest.substringAfter('/', "").trimEnd('/')
        val path = if (tail.isBlank()) "" else "/$tail"
        return "$scheme://$host$path"
    }

    /** True when a usable website URL is available. */
    fun isConfigured(url: String? = buildConfigUrl): Boolean = normalize(url).isNotBlank()

    /** The normalized website URL, or "" when the build has none. */
    fun resolve(override: String? = null): String = normalize(override ?: buildConfigUrl)

    /**
     * Query marker appended to a recovery `redirect_to`, e.g.
     * `https://site.example/?flow=recovery`.
     *
     * WHY IT EXISTS: GoTrue answers an email link with a 303 redirect. On success
     * the fragment carries `type=recovery`, but on FAILURE `prepErrorRedirectURL()`
     * writes only `error_code`, `error_description` and `sb` - it drops `type`.
     * A failed reset link is then indistinguishable from a failed verification
     * link, and the website used to answer it with `request a new VERIFICATION
     * email`, which calls `/auth/v1/resend` with `type=signup`. For an address
     * that is already confirmed GoTrue answers `200 {}` and sends **nothing**, so
     * the player waited for an email that could never arrive.
     *
     * The marker survives because `IsRedirectURLValid()` accepts any path/query
     * whose scheme, host and port match the project Site URL, and
     * `prepErrorRedirectURL()` only rewrites RawQuery for the PKCE flow (this
     * project uses the implicit flow: no `code_challenge` is ever sent here).
     * It carries no token, no code and no personal data.
     */
    private const val RECOVERY_FLOW_QUERY = "?flow=recovery"

    /**
     * Value for the `redirect_to` header of a password recovery request, or ""
     * when no website is configured (Supabase then uses its Site URL).
     *
     * [normalize] keeps any path, so a bare origin is given the root path and an
     * existing path is used as it is: the marker is the ONLY query parameter and
     * no fragment survives, because a `redirect_to` must never carry a token.
     * This matches `withRecoveryMarker()` in `web/assets/js/auth-core.js`.
     */
    fun recoveryRedirectTo(override: String? = null): String {
        val base = resolve(override)
        if (base.isEmpty()) return ""
        val hasPath = base.substringAfter("://").contains('/')
        val root = if (hasPath) "" else "/"
        return "$base$root$RECOVERY_FLOW_QUERY"
    }

    /**
     * Deep link the website sends after it confirmed an email address.
     * Contains no tokens, no codes and no email addresses.
     */
    fun verifiedCallbackUri(type: String = "signup"): String =
        "$CALLBACK_BASE?type=${SupabaseEndpoints.encodeQueryValue(type)}&verified=1"

    /** Deep link the website sends after a password was changed successfully. */
    fun passwordResetCompletedUri(): String = "$CALLBACK_BASE?type=recovery&completed=1"

    /** Plain deep link used by "OPEN TABLE MASTER 25" buttons. */
    fun callbackUri(): String = CALLBACK_BASE

    /** Shown in the Admin Settings tab when the website URL is missing. */
    fun missingConfigurationMessage(): String =
        "The account verification website URL is not part of this build. Email links will use " +
            "the Supabase Site URL instead. Set SUPABASE_AUTH_SITE_URL and rebuild to send " +
            "players to the TABLE MASTER 25 verification page."
}
