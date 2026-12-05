package com.tablemaster25.app.data.remote

import java.net.URLEncoder

/**
 * Result of normalizing a Supabase project root URL.
 *
 * [url] is the clean origin (scheme + host, NO path, NO trailing slash) that every endpoint is
 * appended to exactly once. [problem] is non-null when the value cannot be used at all.
 */
data class SupabaseRoot(
    val url: String,
    val problem: String? = null,
    /** Non-null when an API path suffix (e.g. "rest/v1") was stripped from the configured value. */
    val correctedSuffix: String? = null
) {
    val isValid: Boolean get() = problem == null && url.isNotBlank()

    /** True when the caller pasted a Data API URL such as https://ref.supabase.co/rest/v1. */
    val wasApiSuffixed: Boolean get() = isValid && correctedSuffix != null
}

/**
 * Single source of truth for Supabase endpoint construction.
 *
 * WHY THIS EXISTS
 * ---------------
 * The app used to build URLs by naive string concatenation:
 * `"$activeUrl/auth/v1/signup"` where `activeUrl` only had a trailing slash trimmed. If the
 * configured value was the **Data API** URL copied from the Supabase Dashboard
 * (`https://PROJECT_REF.supabase.co/rest/v1`), auth calls went to
 * `https://PROJECT_REF.supabase.co/rest/v1/auth/v1/signup`. That path is served by PostgREST, not
 * GoTrue, and PostgREST answers HTTP 404 with:
 *
 *     {"code":"PGRST125","message":"Invalid path specified in request URL"}
 *
 * which is exactly the error the installed app displayed. The same class of bug also appears when
 * the value is pasted with quotes, spaces, a trailing slash or an explicit `/auth/v1`.
 *
 * Every request in [SupabaseClient] now goes through the helpers below, so:
 *  - the root is normalized and validated once,
 *  - `/auth/v1`, `/rest/v1` and friends are appended exactly once,
 *  - a duplicated or invalid path fails fast with a developer-readable message instead of a
 *    confusing server error.
 */
object SupabaseEndpoints {

    /** API version paths that must never be part of the configured root. */
    private val API_PATH_SUFFIXES = listOf(
        "rest/v1", "auth/v1", "auth/v2", "storage/v1", "realtime/v1",
        "functions/v1", "graphql/v1", "pg/meta"
    )

    /** Dotted host with optional port. A single label (e.g. localhost) is allowed for test servers. */
    private val HOST_REGEX = Regex("^[A-Za-z0-9]([A-Za-z0-9\\-]*[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9\\-]*[A-Za-z0-9])?)*(:\\d{1,5})?$")

    const val AUTH_BASE = "/auth/v1"
    const val REST_BASE = "/rest/v1"

    /**
     * Cleans a raw configured value into a usable Supabase origin.
     * Accepts `https://ref.supabase.co`, `ref.supabase.co`, values wrapped in quotes, values with
     * stray whitespace/newlines and values that accidentally include an API path suffix.
     */
    fun normalizeRoot(raw: String?): SupabaseRoot {
        var value = raw.orEmpty()
            .replace("\u200B", "")
            .replace("\uFEFF", "")
            .trim()
            .trim('"', '\'')
            .trim()
        // Remove whitespace pasted from dashboards / .env files, then any query or fragment.
        value = value.replace(Regex("\\s+"), "")
        value = value.substringBefore('?').substringBefore('#')

        if (value.isBlank()) {
            return SupabaseRoot(
                "",
                "No Supabase project URL is configured. The URL is compiled into the app from the " +
                    "SUPABASE_URL build value; it must look like https://PROJECT_REF.supabase.co"
            )
        }

        var candidate = value
        if (!candidate.contains("://")) candidate = "https://$candidate"

        val schemeIndex = candidate.indexOf("://")
        val scheme = candidate.substring(0, schemeIndex).lowercase()
        if (scheme != "https" && scheme != "http") {
            return SupabaseRoot(
                "",
                "Invalid Supabase project URL scheme \"$scheme\". It must start with https:// " +
                    "(for example https://PROJECT_REF.supabase.co)."
            )
        }

        val afterScheme = candidate.substring(schemeIndex + 3)
        val slashIndex = afterScheme.indexOf('/')
        val host = (if (slashIndex < 0) afterScheme else afterScheme.substring(0, slashIndex)).lowercase()
        val rawPath = if (slashIndex < 0) "" else afterScheme.substring(slashIndex).lowercase()

        if (!HOST_REGEX.matches(host)) {
            return SupabaseRoot(
                "",
                "Invalid Supabase project URL host \"$host\". Expected https://PROJECT_REF.supabase.co"
            )
        }

        // Strip any API version path so /auth/v1 and /rest/v1 are appended exactly once later.
        var corrected: String? = null
        var path = rawPath.trimEnd('/')
        var changed = true
        while (changed && path.isNotEmpty()) {
            changed = false
            for (suffix in API_PATH_SUFFIXES) {
                val withSlash = "/$suffix"
                if (path == withSlash || path.endsWith(withSlash)) {
                    corrected = suffix
                    path = path.removeSuffix(withSlash).trimEnd('/')
                    changed = true
                }
            }
        }

        return SupabaseRoot(
            url = "$scheme://$host$path",
            problem = null,
            correctedSuffix = corrected
        )
    }

    /** Percent-encodes a value for use inside a query string (space becomes %20, not '+'). */
    fun encodeQueryValue(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun join(root: String, path: String): String {
        require(path.startsWith("/")) { "Endpoint path must start with '/': $path" }
        val url = root.trimEnd('/') + path
        assertSingleApiPath(url)
        return url
    }

    /**
     * Runtime guard: an endpoint may contain each Supabase API base at most once. This turns a
     * future concatenation bug into an immediate, readable failure instead of a PGRST125 404.
     *
     * A lookahead is used for the boundary so that adjacent duplicates such as
     * `/auth/v1/auth/v1/signup` are counted twice: a consuming group would eat the second
     * occurrence's leading slash and `findAll` (which never reports overlapping matches) would
     * only see one.
     */
    private fun assertSingleApiPath(url: String) {
        API_PATH_SUFFIXES.forEach { suffix ->
            val occurrences = Regex("/${Regex.escape(suffix)}(?=/|$|\\?)").findAll(url).count()
            check(occurrences <= 1) {
                "Invalid Supabase endpoint: \"/$suffix\" appears $occurrences times in $url. " +
                    "The project root must not contain an API path."
            }
        }
    }

    fun auth(root: String, path: String): String = join(root, "$AUTH_BASE$path")

    fun signup(root: String): String = auth(root, "/signup")
    fun token(root: String, grantType: String): String = auth(root, "/token?grant_type=$grantType")
    fun recover(root: String): String = auth(root, "/recover")

    /**
     * Re-sends a confirmation email: POST `{"type":"signup","email":...}`.
     * GoTrue only supports the types `signup`, `email_change`, `sms` and `phone_change` here;
     * a password recovery email must be requested through [recover] instead.
     */
    fun resend(root: String): String = auth(root, "/resend")

    /** Completes an email link: POST `{"type":...,"token_hash":...}`. Used by the website. */
    fun verify(root: String): String = auth(root, "/verify")

    fun logout(root: String): String = auth(root, "/logout")
    fun user(root: String): String = auth(root, "/user")

    fun rest(root: String, pathAndQuery: String): String = join(root, "$REST_BASE$pathAndQuery")
    fun rpc(root: String, functionName: String): String = rest(root, "/rpc/$functionName")
    fun table(root: String, tableName: String): String = rest(root, "/$tableName")

    fun realtime(root: String, anonKey: String): String {
        val ws = root.trimEnd('/')
            .replace("https://", "wss://")
            .replace("http://", "ws://")
        return "$ws/realtime/v1/websocket?apikey=${encodeQueryValue(anonKey)}&vsn=1.0.0"
    }

    /**
     * Official Supabase Auth OAuth entry point. Opening this URL in the browser starts the
     * provider consent flow; Supabase then redirects to [redirectTo] with either a PKCE `code`
     * or (implicit flow) the tokens in the URL fragment.
     *
     * No client secret is involved: Google/Facebook credentials live only in the Supabase
     * Dashboard, which is why nothing secret is ever shipped inside the APK.
     */
    fun authorize(
        root: String,
        provider: String,
        redirectTo: String,
        codeChallenge: String? = null
    ): String {
        val query = buildString {
            append("provider=").append(encodeQueryValue(provider))
            append("&redirect_to=").append(encodeQueryValue(redirectTo))
            if (!codeChallenge.isNullOrBlank()) {
                append("&code_challenge=").append(encodeQueryValue(codeChallenge))
                append("&code_challenge_method=S256")
            }
        }
        return auth(root, "/authorize?$query")
    }
}
