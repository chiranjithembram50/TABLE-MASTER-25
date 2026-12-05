package com.tablemaster25.app.data.remote

/**
 * Builds Supabase endpoint URLs from the PROJECT ROOT URL only.
 *
 * Root cause of the "Invalid path specified in request URL" login error: the client appends
 * `/auth/v1/...` and `/rest/v1/...` to the configured base URL, so a base URL that already
 * contained an API path (e.g. `https://<ref>.supabase.co/rest/v1`) produced requests such as
 * `/rest/v1/auth/v1/token`, which the Supabase gateway rejects. [normalizeProjectUrl] reduces
 * any pasted URL to `scheme://host[:port]`; the same normalisation runs in Gradle at build time.
 */
object SupabaseEndpoints {

    private val KNOWN_API_SUFFIXES = listOf(
        "/rest/v1", "/auth/v1", "/storage/v1", "/realtime/v1", "/functions/v1",
        "/rest", "/auth", "/storage", "/realtime", "/functions", "/rpc"
    )

    /** `https://ref.supabase.co/rest/v1/` → `https://ref.supabase.co` (also strips trailing slashes). */
    fun normalizeProjectUrl(raw: String): String {
        // Project root only: drop any query string / fragment, trailing slashes and known API path suffixes.
        var url = raw.trim().substringBefore('?').substringBefore('#').trimEnd('/')
        var changed = true
        while (changed && url.isNotEmpty()) {
            changed = false
            for (suffix in KNOWN_API_SUFFIXES) {
                if (url.endsWith(suffix, ignoreCase = true)) {
                    val candidate = url.removeSuffix(suffix).trimEnd('/')
                    // Never strip down to a bare scheme (e.g. "https://rest")
                    if (candidate.length > "https://".length) {
                        url = candidate
                        changed = true
                    }
                }
            }
        }
        return url
    }

    fun isPlausibleUrl(url: String): Boolean = url.startsWith("https://") || url.startsWith("http://")

    fun auth(base: String, path: String): String =
        "${normalizeProjectUrl(base)}/auth/v1/${path.trimStart('/')}"

    fun rest(base: String, path: String): String =
        "${normalizeProjectUrl(base)}/rest/v1/${path.trimStart('/')}"

    fun realtime(base: String): String =
        "${normalizeProjectUrl(base).replace("https://", "wss://").replace("http://", "ws://")}/realtime/v1/websocket"

    /**
     * Path ONLY, always starting with "/" (never scheme/host, never the query string — which can
     * carry `apikey=` — and never fragments). Safe to show in the UI diagnostics list.
     */
    fun pathOf(url: String): String {
        val noScheme = url.substringAfter("://", url)
        val path = noScheme.substringAfter('/', "").substringBefore('?').substringBefore('#')
        val trimmed = "/" + path.trimStart('/')
        return if (trimmed.length > 80) trimmed.take(77) + "…" else trimmed
    }
}
