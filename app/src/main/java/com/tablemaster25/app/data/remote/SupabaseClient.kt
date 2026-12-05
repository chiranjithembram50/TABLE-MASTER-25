package com.tablemaster25.app.data.remote

import android.content.Context
import com.tablemaster25.app.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private data class TimedCacheEntry<T>(
    val value: T,
    val expiresAtMillis: Long
)

class SupabaseClient(
    private val sessionStore: KeyValueStore,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build(),
    val usageTracker: BackendUsageTracker
) : GameBackendPort {

    constructor(
        context: Context,
        httpClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build(),
        usageTracker: BackendUsageTracker = BackendUsageTracker(context)
    ) : this(
        sessionStore = SharedPreferencesKeyValueStore(context, "secure_session_prefs"),
        httpClient = httpClient,
        usageTracker = usageTracker
    )

    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private var customUrl: String = ""
    private var customAnonKey: String = ""

    private var webSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var activeRoomId: String? = null
    private var reconnectAttempt = 0
    private val wsScope = CoroutineScope(Dispatchers.IO)

    private val _realtimeEvents = MutableSharedFlow<String>(extraBufferCapacity = 32)
    override val realtimeEvents: SharedFlow<String> = _realtimeEvents.asSharedFlow()

    private val _isRealtimeConnected = MutableStateFlow(false)
    override val isRealtimeConnected: StateFlow<Boolean> = _isRealtimeConnected.asStateFlow()

    /**
     * The authoritative room snapshot, refreshed from the server - never remembered from the RPC
     * response that created or joined the room. That remembered snapshot is exactly why only one
     * phone used to start a match: create_private_room() returns match_id = null, and the host's
     * screen kept showing that null forever because nothing ever re-read the room.
     */
    private val _roomState = MutableStateFlow<RoomStateDto?>(null)
    override val roomState: StateFlow<RoomStateDto?> = _roomState.asStateFlow()

    private val _roomChanges = MutableSharedFlow<RoomChange>(extraBufferCapacity = 32)
    override val roomChanges: SharedFlow<RoomChange> = _roomChanges.asSharedFlow()

    /** Sends heartbeat_room every [DB_HEARTBEAT_MS] while a room is open. */
    private var dbHeartbeatJob: Job? = null
    /** In-flight room refresh; a new one cancels the previous so events are conflated, not queued. */
    private var roomRefreshJob: Job? = null

    /** Friend-system channel: separate socket, so joining a room never drops friend events. */
    private var socialSocket: WebSocket? = null
    private var socialHeartbeatJob: Job? = null
    private var socialRefreshJob: Job? = null
    private var socialUserId: String = ""
    private val _pendingInvitations = MutableStateFlow<List<GameInvitationEntryDto>>(emptyList())
    /** Match ids seen for the open room, so an unfiltered match event can be attributed locally. */
    private val knownMatchIds = ConcurrentHashMap.newKeySet<String>()

    // In-memory TTL caches to eliminate redundant Supabase Free Plan REST reads
    private val leaderboardCache = ConcurrentHashMap<String, TimedCacheEntry<List<LeaderboardEntryDto>>>()
    private var tournamentCache: TimedCacheEntry<List<TournamentDto>>? = null
    private val matchQuestionCache = ConcurrentHashMap<String, List<MatchQuestionDto>>()
    private val submittedAnswerKeys = ConcurrentHashMap.newKeySet<String>()

    /** Client that never follows redirects, so a 3xx from /auth/v1/authorize proves a provider is enabled. */
    private val noRedirectClient by lazy {
        httpClient.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }

    /** Cached provider availability so opening the auth card does not re-probe Supabase every time. */
    private val oauthProviderCache = ConcurrentHashMap<String, OAuthProviderStatus>()

    override fun updateRuntimeConfig(url: String, anonKey: String) {
        customUrl = url.trim()
        customAnonKey = anonKey.trim()
        oauthProviderCache.clear()
    }

    /**
     * The normalized Supabase project origin (scheme + host only). Any `/rest/v1`, `/auth/v1` or
     * similar suffix that was pasted into the configuration is stripped here, which is what fixes
     * the "Invalid path specified in request URL" (PostgREST PGRST125) auth failures.
     */
    private val normalizedRoot: SupabaseRoot
        get() = SupabaseEndpoints.normalizeRoot(customUrl.ifBlank { BuildConfig.SUPABASE_URL })

    val activeUrl: String
        get() = normalizedRoot.url

    val activeAnonKey: String
        get() = customAnonKey.ifBlank { BuildConfig.SUPABASE_ANON_KEY.trim() }

    /** Human readable reason why the backend cannot be used, or null when it is ready. */
    val configurationProblem: String?
        get() {
            val root = normalizedRoot
            return when {
                root.problem != null -> root.problem
                activeAnonKey.isBlank() ->
                    "No Supabase anon (public) key is configured. It is compiled into the app from the " +
                        "SUPABASE_ANON_KEY build value; a service_role key must never be used."
                else -> null
            }
        }

    override val isConfigured: Boolean
        get() = configurationProblem == null

    fun getAccessToken(): String = sessionStore.getString("access_token", "")
    override fun getUserId(): String = sessionStore.getString("user_id", "")
    override fun getUserEmail(): String = sessionStore.getString("user_email", "")

    /**
     * A stored token that has passed its expiry is NOT a valid session. Legacy sessions saved
     * before expiry tracking (expires_at == 0) are still accepted so existing installs keep
     * working; they get refreshed on the next [restoreSession] call.
     */
    fun isSessionExpired(): Boolean {
        val expiresAt = sessionStore.getLong("expires_at", 0L)
        return expiresAt > 0L && System.currentTimeMillis() >= expiresAt - SESSION_EXPIRY_SAFETY_MS
    }

    override fun isSignedIn(): Boolean =
        getAccessToken().isNotBlank() && getUserId().isNotBlank() && !isSessionExpired()

    private fun currentSession(): SupabaseSession = SupabaseSession(
        accessToken = getAccessToken(),
        refreshToken = sessionStore.getString("refresh_token", ""),
        expiresIn = 0L,
        user = SupabaseAuthUser(id = getUserId(), email = getUserEmail()),
        expiresAtMillis = sessionStore.getLong("expires_at", 0L)
    )

    private fun saveSession(session: SupabaseSession) {
        sessionStore.putString("access_token", session.accessToken)
        sessionStore.putString("refresh_token", session.refreshToken)
        sessionStore.putString("user_id", session.user?.id.orEmpty())
        sessionStore.putString("user_email", session.user?.email.orEmpty())
        val expiresAt = if (session.expiresIn > 0) {
            System.currentTimeMillis() + session.expiresIn * 1000L
        } else {
            session.expiresAtMillis
        }
        sessionStore.putLong("expires_at", expiresAt)
    }

    override fun clearSession() {
        sessionStore.clear()
        leaderboardCache.clear()
        tournamentCache = null
        matchQuestionCache.clear()
        submittedAnswerKeys.clear()
        disconnectRealtime()
    }

    /**
     * Session restoration used on app start and before any cloud call that found no live token.
     * Refreshes an expired access token with the stored refresh token instead of silently
     * reporting "not signed in".
     */
    override suspend fun restoreSession(): Result<SupabaseSession> = withContext(Dispatchers.IO) {
        if (!isConfigured) {
            return@withContext Result.failure(IllegalStateException("Supabase backend is not configured."))
        }
        val token = getAccessToken()
        val refreshToken = sessionStore.getString("refresh_token", "")
        when {
            isSignedIn() -> Result.success(currentSession())
            refreshToken.isNotBlank() -> refreshSession(refreshToken)
            token.isBlank() -> Result.failure(
                IllegalStateException("No saved cloud session on this device. Please Sign In.")
            )
            else -> {
                clearSession()
                Result.failure(
                    IllegalStateException("Saved cloud session is no longer valid. Please Sign In again.")
                )
            }
        }
    }

    private suspend fun refreshSession(refreshToken: String): Result<SupabaseSession> {
        val result = runCatching {
            val body = buildJsonObject { put("refresh_token", refreshToken) }
                .toString()
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url(SupabaseEndpoints.token(activeUrl, "refresh_token"))
                .addHeader("apikey", activeAnonKey)
                .post(body)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                usageTracker.recordApiCall(raw.length.toLong(), isAuth = true)
                if (!resp.isSuccessful) error(parseSupabaseError(raw, resp.code))
                val session = json.decodeFromString<SupabaseSession>(raw)
                if (session.accessToken.isBlank()) error("Refresh response did not contain an access token.")
                saveSession(session)
                session
            }
        }
        if (result.isFailure) {
            // The refresh token is dead - drop the local session so the UI asks for a fresh Sign In.
            clearSession()
        }
        return result
    }

    override suspend fun signOut(): Result<Unit> = withContext(Dispatchers.IO) {
        if (!isConfigured) {
            clearSession()
            return@withContext Result.success(Unit)
        }
        // Best effort server-side revocation; local session is always cleared afterwards.
        runCatching {
            val token = getAccessToken()
            if (token.isNotBlank()) {
                val req = Request.Builder()
                    .url(SupabaseEndpoints.logout(activeUrl))
                    .addHeader("apikey", activeAnonKey)
                    .addHeader("Authorization", "Bearer $token")
                    .post("".toRequestBody("application/json".toMediaType()))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    usageTracker.recordApiCall(raw.length.toLong(), isAuth = true)
                }
            }
        }
        clearSession()
        Result.success(Unit)
    }

    override suspend fun signUp(email: String, password: String): Result<SupabaseSession> = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext Result.failure(IllegalStateException("Supabase backend is not configured."))
        runCatching {
            val body = buildJsonObject {
                put("email", email.trim())
                put("password", password)
            }.toString().toRequestBody("application/json".toMediaType())

            val req = Request.Builder()
                .url(SupabaseEndpoints.signup(activeUrl))
                .addHeader("apikey", activeAnonKey)
                .post(body)
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                usageTracker.recordApiCall(raw.length.toLong(), isAuth = true)
                if (!resp.isSuccessful) {
                    val errMsg = parseSupabaseError(raw, resp.code)
                    recordTelemetryBestEffort("AUTH_FAIL", "signUp HTTP ${resp.code}")
                    error(errMsg)
                }
                val decoded = json.decodeFromString<SupabaseSession>(raw)
                // GoTrue answers a duplicate-email sign-up with an empty "identities" array and no
                // access token; a confirmation-required sign-up returns identities but no token.
                val identities = runCatching { json.parseToJsonElement(raw).jsonObject["identities"] }.getOrNull()
                val alreadyRegistered = identities is JsonArray && identities.isEmpty() && decoded.accessToken.isBlank()
                val requiresConfirmation = decoded.accessToken.isBlank() && !alreadyRegistered

                if (decoded.accessToken.isNotBlank()) {
                    saveSession(decoded)
                }
                decoded.copy(
                    requiresEmailConfirmation = requiresConfirmation,
                    alreadyRegistered = alreadyRegistered
                )
            }
        }
    }

    override suspend fun signIn(email: String, password: String): Result<SupabaseSession> = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext Result.failure(IllegalStateException("Supabase backend is not configured."))
        runCatching {
            val body = buildJsonObject {
                put("email", email.trim())
                put("password", password)
            }.toString().toRequestBody("application/json".toMediaType())

            val req = Request.Builder()
                .url(SupabaseEndpoints.token(activeUrl, "password"))
                .addHeader("apikey", activeAnonKey)
                .post(body)
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                usageTracker.recordApiCall(raw.length.toLong(), isAuth = true)
                if (!resp.isSuccessful) {
                    val errMsg = parseSupabaseError(raw, resp.code)
                    recordTelemetryBestEffort("AUTH_FAIL", "signIn HTTP ${resp.code}")
                    error(errMsg)
                }
                val session = json.decodeFromString<SupabaseSession>(raw)
                saveSession(session)
                session
            }
        }
    }

    /**
     * Requests a password recovery email.
     *
     * [redirectTo] is the HTTPS origin of the TABLE MASTER 25 verification website and is sent
     * as the `redirect_to` request header, because GoTrue reads it with
     * `r.Header.Get("redirect_to")` / `r.ParseForm()` and NOT from the JSON body. Supabase only
     * honours values listed in Authentication -> URL Configuration -> Redirect URLs and otherwise
     * falls back to the project Site URL, so both must point at the website.
     *
     * GoTrue answers `200 {}` even when the address has no account (to prevent user
     * enumeration), so success here means "requested", never "account exists".
     */
    override suspend fun recoverPassword(email: String, redirectTo: String): Result<Unit> = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext Result.failure(IllegalStateException("Supabase backend is not configured."))
        runCatching {
            val body = buildJsonObject { put("email", email.trim()) }
                .toString()
                .toRequestBody("application/json".toMediaType())
            val builder = Request.Builder()
                .url(SupabaseEndpoints.recover(activeUrl))
                .addHeader("apikey", activeAnonKey)
            // recoveryRedirectTo() normalizes AND re-attaches the ?flow=recovery
            // marker, so a failed reset link is recognised as a reset link.
            val normalizedRedirect = AuthWebsite.recoveryRedirectTo(redirectTo)
            if (normalizedRedirect.isNotBlank()) builder.addHeader("redirect_to", normalizedRedirect)
            httpClient.newCall(builder.post(body).build()).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                usageTracker.recordApiCall(raw.length.toLong(), isAuth = true)
                if (!resp.isSuccessful) {
                    val errMsg = parseSupabaseError(raw, resp.code)
                    recordTelemetryBestEffort("AUTH_FAIL", "recoverPassword HTTP ${resp.code}")
                    error(errMsg)
                }
            }
        }
    }

    /**
     * Re-sends the account verification email from the verification-pending panel.
     *
     * `POST /auth/v1/resend` only accepts the types `signup`, `email_change`, `sms` and
     * `phone_change`; a recovery email must go through [recoverPassword]. Supabase rate limits
     * this endpoint (default 30 emails/hour) and answers `over_email_send_rate_limit`, which
     * [AuthErrorMapper] turns into an understandable message.
     */
    override suspend fun resendVerificationEmail(email: String): Result<Unit> = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext Result.failure(IllegalStateException("Supabase backend is not configured."))
        val trimmed = email.trim()
        if (trimmed.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Enter the email address of your account first."))
        }
        runCatching {
            val body = buildJsonObject {
                put("type", "signup")
                put("email", trimmed)
            }.toString().toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url(SupabaseEndpoints.resend(activeUrl))
                .addHeader("apikey", activeAnonKey)
                .post(body)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                usageTracker.recordApiCall(raw.length.toLong(), isAuth = true)
                if (!resp.isSuccessful) {
                    val errMsg = parseSupabaseError(raw, resp.code)
                    recordTelemetryBestEffort("AUTH_FAIL", "resendVerificationEmail HTTP ${resp.code}")
                    error(errMsg)
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // Social sign-in through the official Supabase Auth OAuth flow (PKCE).
    // No Google/Facebook client secret is ever stored in the app: Supabase
    // holds the provider credentials and only the redirect result comes back.
    // ---------------------------------------------------------------------

    override suspend fun checkOAuthProvider(provider: String): OAuthProviderStatus = withContext(Dispatchers.IO) {
        if (!isConfigured) {
            return@withContext OAuthProviderStatus(
                provider,
                available = false,
                reason = configurationProblem ?: "Supabase backend is not configured."
            )
        }
        oauthProviderCache[provider]?.let { return@withContext it }

        val status = runCatching {
            val url = SupabaseEndpoints.authorize(activeUrl, provider, OAuthRedirect.URL)
            val req = Request.Builder().url(url).addHeader("apikey", activeAnonKey).get().build()
            noRedirectClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                usageTracker.recordApiCall((url.length + raw.length).toLong(), isAuth = true)
                val name = OAuthProviders.displayName(provider)
                when {
                    // GoTrue answers an enabled provider with a redirect to the consent screen.
                    resp.code in 300..399 -> OAuthProviderStatus(provider, available = true)
                    resp.isSuccessful -> OAuthProviderStatus(
                        provider,
                        available = false,
                        reason = "$name sign-in returned HTTP ${resp.code} instead of a provider redirect. " +
                            "Check the provider configuration in the Supabase Dashboard."
                    )
                    else -> OAuthProviderStatus(
                        provider,
                        available = false,
                        reason = "$name sign-in is not enabled for this Supabase project " +
                            "(${parseSupabaseError(raw, resp.code)})."
                    )
                }
            }
        }.getOrElse { err ->
            OAuthProviderStatus(
                provider,
                available = false,
                reason = AuthErrorMapper.friendly(err.message)
            )
        }
        oauthProviderCache[provider] = status
        status
    }

    override fun buildOAuthAuthorizeUrl(provider: String): Result<String> {
        if (!isConfigured) {
            return Result.failure(
                IllegalStateException(configurationProblem ?: "Supabase backend is not configured.")
            )
        }
        return runCatching {
            // A fresh verifier per attempt; only its S256 challenge is sent to Supabase.
            val verifier = Pkce.codeVerifier()
            sessionStore.putString(KEY_PKCE_VERIFIER, verifier)
            SupabaseEndpoints.authorize(
                root = activeUrl,
                provider = provider,
                redirectTo = OAuthRedirect.URL,
                codeChallenge = Pkce.codeChallenge(verifier)
            )
        }
    }

    override suspend fun handleOAuthCallback(uri: String): Result<SupabaseSession> = withContext(Dispatchers.IO) {
        val callback = OAuthCallbackParser.parse(uri)
        if (!callback.isCallback) {
            return@withContext Result.failure(
                IllegalStateException("That link is not a TABLE MASTER 25 sign-in callback.")
            )
        }
        if (callback.hasError) {
            recordTelemetryBestEffort("AUTH_FAIL", "oauth ${callback.error}")
            return@withContext Result.failure(
                IllegalStateException(
                    AuthErrorMapper.friendly(callback.errorDescription.ifBlank { callback.error })
                )
            )
        }
        if (!isConfigured) {
            return@withContext Result.failure(
                IllegalStateException(configurationProblem ?: "Supabase backend is not configured.")
            )
        }

        when {
            // Implicit flow: tokens come back in the URL fragment. Validate them against GoTrue
            // before trusting them, so a forged link can never create a signed-in state.
            callback.hasTokens -> {
                val user = fetchAuthUser(callback.accessToken).getOrElse {
                    clearSession()
                    return@withContext Result.failure(
                        IllegalStateException("Supabase rejected the returned sign-in token. Please try again.")
                    )
                }
                val session = SupabaseSession(
                    accessToken = callback.accessToken,
                    refreshToken = callback.refreshToken,
                    expiresIn = if (callback.expiresIn > 0) callback.expiresIn else 3600L,
                    user = user
                )
                saveSession(session)
                sessionStore.putString(KEY_PKCE_VERIFIER, "")
                Result.success(session)
            }

            // PKCE flow: exchange the one-time code together with the stored verifier.
            callback.hasCode -> {
                val verifier = sessionStore.getString(KEY_PKCE_VERIFIER, "")
                if (verifier.isBlank()) {
                    return@withContext Result.failure(
                        IllegalStateException(
                            "That sign-in attempt expired. Please tap the social sign-in button again."
                        )
                    )
                }
                exchangePkceCode(callback.code, verifier)
            }

            else -> Result.failure(
                IllegalStateException("The sign-in link did not contain a session. Please try again.")
            )
        }
    }

    /** Confirms a token really belongs to an authenticated Supabase user and returns that user. */
    private suspend fun fetchAuthUser(accessToken: String): Result<SupabaseAuthUser> = runCatching {
        val req = Request.Builder()
            .url(SupabaseEndpoints.user(activeUrl))
            .addHeader("apikey", activeAnonKey)
            .addHeader("Authorization", "Bearer $accessToken")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            usageTracker.recordApiCall(raw.length.toLong(), isAuth = true)
            if (!resp.isSuccessful) error(parseSupabaseError(raw, resp.code))
            json.decodeFromString<SupabaseAuthUser>(raw)
        }
    }

    private suspend fun exchangePkceCode(code: String, verifier: String): Result<SupabaseSession> {
        val result = runCatching {
            val payload = buildJsonObject {
                put("auth_code", code)
                put("code_verifier", verifier)
            }.toString()
            val req = Request.Builder()
                .url(SupabaseEndpoints.token(activeUrl, "pkce"))
                .addHeader("apikey", activeAnonKey)
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                usageTracker.recordApiCall((payload.length + raw.length).toLong(), isAuth = true)
                if (!resp.isSuccessful) {
                    recordTelemetryBestEffort("AUTH_FAIL", "oauth pkce HTTP ${resp.code}")
                    error(parseSupabaseError(raw, resp.code))
                }
                val session = json.decodeFromString<SupabaseSession>(raw)
                if (session.accessToken.isBlank()) error("Supabase did not return a session for this sign-in.")
                saveSession(session)
                session
            }
        }
        sessionStore.putString(KEY_PKCE_VERIFIER, "")
        return result
    }

    override suspend fun joinOrCreateQuickMatch(mode: String, skillTier: Int): Result<QuickMatchResponse> =
        callRpc<QuickMatchResponse>("join_or_create_quick_match", buildJsonObject {
            put("p_mode", mode)
            put("p_skill_tier", skillTier)
        }).onFailure { err ->
            recordTelemetryBestEffort("MATCHMAKING_FAIL", err.message ?: "unknown")
        }

    /**
     * Creates a private room carrying the shared game configuration, so the joiner is handed the
     * same mode and balloon speed the host chose instead of guessing.
     */
    override suspend fun createPrivateRoom(
        mode: String,
        gameMode: RoomGameMode,
        balloonSpeed: BalloonSpeedLevel
    ): Result<QuickMatchResponse> =
        callRpc("create_private_room", buildJsonObject {
            put("p_mode", mode)
            put("p_game_mode", gameMode.wire)
            put("p_balloon_speed", balloonSpeed.wire)
        })

    /** The single authoritative read of a room: state, roster, match id and server clock. */
    override suspend fun getRoomState(roomId: String): Result<RoomStateDto> =
        callRpc<RoomStateDto>("get_room_state", buildJsonObject { put("p_room_id", roomId) })
            .onSuccess { adoptRoomState(it) }

    /**
     * Host-only, atomic and idempotent on the server: a double tap or a retried request returns the
     * same match and the same starts_at instead of creating a second one.
     */
    override suspend fun startMatch(roomId: String): Result<RoomStateDto> =
        callRpc<RoomStateDto>("start_match", buildJsonObject { put("p_room_id", roomId) })
            .onSuccess { adoptRoomState(it) }
            .onFailure { err -> recordTelemetryBestEffort("MATCH_START_FAIL", err.message ?: "unknown") }

    override suspend fun setRoomGameMode(
        roomId: String,
        gameMode: RoomGameMode,
        balloonSpeed: BalloonSpeedLevel
    ): Result<RoomStateDto> =
        callRpc<RoomStateDto>("set_room_game_mode", buildJsonObject {
            put("p_room_id", roomId)
            put("p_game_mode", gameMode.wire)
            put("p_balloon_speed", balloonSpeed.wire)
        }).onSuccess { adoptRoomState(it) }

    override suspend fun heartbeatRoom(roomId: String): Result<RoomStateDto> =
        callRpc<RoomStateDto>("heartbeat_room", buildJsonObject { put("p_room_id", roomId) })
            .onSuccess { adoptRoomState(it) }

    override suspend fun markRoomDisconnected(roomId: String): Result<Unit> =
        callRpc<JsonObject>("mark_room_disconnected", buildJsonObject { put("p_room_id", roomId) })
            .map { Unit }

    /**
     * Publishes a server snapshot. A newer snapshot always wins; an older one is ignored so a slow
     * response arriving out of order cannot move the room backwards.
     */
    private fun adoptRoomState(state: RoomStateDto) {
        if (state.roomId.isBlank()) return
        state.matchId?.takeIf { it.isNotBlank() }?.let { knownMatchIds.add(it) }
        val current = _roomState.value
        if (current != null && current.roomId == state.roomId &&
            current.status == "ACTIVE" && state.status == "COUNTDOWN"
        ) {
            return
        }
        _roomState.value = state
    }

    override suspend fun joinRoomByCode(roomCode: String): Result<QuickMatchResponse> =
        callRpc("join_room_by_code", buildJsonObject {
            put("p_room_code", roomCode.trim().uppercase())
        })

    override suspend fun submitMatchAnswer(
        matchId: String,
        questionIndex: Int,
        submittedAnswer: Int,
        responseTimeMs: Long
    ): Result<SubmitAnswerResponse> {
        val dedupKey = "$matchId:$questionIndex"
        if (!submittedAnswerKeys.add(dedupKey)) {
            return Result.failure(IllegalStateException("Duplicate submission prevented locally."))
        }
        val res = callRpc<SubmitAnswerResponse>("submit_match_answer", buildJsonObject {
            put("p_match_id", matchId)
            put("p_question_index", questionIndex)
            put("p_submitted_answer", submittedAnswer)
            put("p_response_time_ms", responseTimeMs)
        })
        if (res.isFailure) {
            submittedAnswerKeys.remove(dedupKey)
        }
        return res
    }

    override suspend fun finalizeMatch(matchId: String): Result<FinalizeMatchResponse> =
        callRpc("finalize_match", buildJsonObject {
            put("p_match_id", matchId)
        })

    override suspend fun leaveRoom(roomId: String, permanent: Boolean): Result<Unit> =
        callRpc<JsonObject>("leave_or_disconnect_room", buildJsonObject {
            put("p_room_id", roomId)
            put("p_permanent", permanent)
        }).map { Unit }.also {
            if (permanent) disconnectRealtime()
        }

    override suspend fun fetchMatchQuestions(matchId: String): Result<List<MatchQuestionDto>> {
        matchQuestionCache[matchId]?.let { cached ->
            usageTracker.recordCacheHit()
            return Result.success(cached)
        }
        val res = callRpc<List<MatchQuestionDto>>("get_match_questions_safe", buildJsonObject {
            put("p_match_id", matchId)
        })
        res.onSuccess { matchQuestionCache[matchId] = it }
        return res
    }

    override suspend fun fetchRoomPlayers(roomId: String): Result<List<RoomPlayerDto>> =
        getRestList("/multiplayer_players?room_id=eq.$roomId&select=id,room_id,user_id,display_name,score,correct_count,current_question_index,is_connected,player_state&order=score.desc")

    override suspend fun fetchLeaderboard(
        orderColumn: String,
        limit: Int,
        forceRefresh: Boolean
    ): Result<List<LeaderboardEntryDto>> {
        val cacheKey = "$orderColumn:$limit"
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val cached = leaderboardCache[cacheKey]
            if (cached != null && now < cached.expiresAtMillis) {
                usageTracker.recordCacheHit()
                return Result.success(cached.value)
            }
        }
        val res = getRestList<LeaderboardEntryDto>("/leaderboard?order=$orderColumn.desc&limit=$limit")
        res.onSuccess {
            leaderboardCache[cacheKey] = TimedCacheEntry(it, now + LEADERBOARD_CACHE_TTL_MS)
        }
        return res
    }

    override suspend fun fetchFriendsLeaderboard(
        limit: Int,
        forceRefresh: Boolean
    ): Result<List<LeaderboardEntryDto>> {
        val cacheKey = "friends:$limit"
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val cached = leaderboardCache[cacheKey]
            if (cached != null && now < cached.expiresAtMillis) {
                usageTracker.recordCacheHit()
                return Result.success(cached.value)
            }
        }
        val res = callRpc<List<LeaderboardEntryDto>>("get_friends_leaderboard", buildJsonObject {
            put("p_limit", limit)
        })
        res.onSuccess {
            leaderboardCache[cacheKey] = TimedCacheEntry(it, now + LEADERBOARD_CACHE_TTL_MS)
        }
        return res
    }

    override suspend fun fetchTournaments(forceRefresh: Boolean): Result<List<TournamentDto>> {
        val now = System.currentTimeMillis()
        val cached = tournamentCache
        if (!forceRefresh && cached != null && now < cached.expiresAtMillis) {
            usageTracker.recordCacheHit()
            return Result.success(cached.value)
        }
        val res = getRestList<TournamentDto>("/tournament?order=starts_at.desc&limit=10")
        res.onSuccess {
            tournamentCache = TimedCacheEntry(it, now + TOURNAMENT_CACHE_TTL_MS)
        }
        return res
    }

    override suspend fun syncOfflineBatch(
        deltaQuestions: Int,
        deltaCorrect: Int,
        accuracyPercent: Int,
        longestStreak: Int
    ): Result<OfflineSyncResponse> = callRpc("sync_offline_progress", buildJsonObject {
        put("p_delta_questions", deltaQuestions)
        put("p_delta_correct", deltaCorrect)
        put("p_accuracy_percent", accuracyPercent)
        put("p_longest_streak", longestStreak)
    })

    override suspend fun pushUnlockedAchievements(achievementIds: List<String>): Result<Int> =
        withContext(Dispatchers.IO) {
            if (!isConfigured) {
                return@withContext Result.failure(IllegalStateException("Supabase backend is not configured."))
            }
            val uid = getUserId()
            val ids = achievementIds.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            if (uid.isBlank() || ids.isEmpty()) return@withContext Result.success(0)
            if (!isSignedIn() && restoreSession().isFailure) {
                return@withContext Result.failure(
                    IllegalStateException("Sign in with configured Supabase backend first.")
                )
            }
            runCatching {
                val rows = JsonArray(
                    ids.map { id ->
                        buildJsonObject {
                            put("user_id", uid)
                            put("achievement_id", id)
                        }
                    }
                )
                val payload = rows.toString()
                val resp = executeWithAuthRetry { token ->
                    Request.Builder()
                        .url(SupabaseEndpoints.table(activeUrl, "user_achievements"))
                        .addHeader("apikey", activeAnonKey)
                        .addHeader("Authorization", "Bearer $token")
                        // Idempotent: re-syncing the same achievement is ignored, never duplicated.
                        .addHeader("Prefer", "resolution=ignore-duplicates,return=minimal")
                        .post(payload.toRequestBody("application/json".toMediaType()))
                        .build()
                }
                resp.use { response ->
                    val raw = response.body?.string().orEmpty()
                    usageTracker.recordApiCall((payload.length + raw.length).toLong())
                    if (!response.isSuccessful) error(parseSupabaseError(raw, response.code))
                    ids.size
                }
            }
        }

    // =====================================================================================
    // Friend system - every call is one SECURITY DEFINER function from migration 010
    // -------------------------------------------------------------------------------------
    // Before migration 010 these three calls could never have worked: `authenticated` held no
    // SELECT, INSERT, UPDATE or DELETE privilege on friends/friend_requests, `public.users` is not
    // readable at all, and `friends` has no INSERT policy. The old searchPlayers also filtered on
    // pattern-matched on the email column as well, which would have leaked email addresses had the
    // grant existed.
    // =====================================================================================

    override suspend fun searchPlayers(query: String): Result<List<FriendSearchDto>> {
        val code = query.trim()
        if (code.isEmpty()) return Result.success(emptyList())
        return callRpc<PlayerSearchResultDto>(
            "find_player_by_code",
            buildJsonObject { put("p_player_code", code) }
        ).map { found -> if (found.found) listOf(found.toFriendSearchDto()) else emptyList() }
    }

    override suspend fun sendFriendRequest(receiverId: String): Result<FriendRequestResultDto> =
        callRpc<FriendRequestResultDto>(
            "send_friend_request",
            buildJsonObject { put("p_receiver_id", receiverId) }
        )

    override suspend fun respondToFriendRequest(
        requestId: String,
        accept: Boolean
    ): Result<FriendRespondResultDto> =
        callRpc<FriendRespondResultDto>(
            "respond_to_friend_request",
            buildJsonObject {
                put("p_request_id", requestId)
                put("p_accept", accept)
            }
        )

    override suspend fun fetchFriends(forceRefresh: Boolean): Result<List<FriendEntryDto>> =
        callRpc<List<FriendEntryDto>>("list_friends", buildJsonObject { })

    override suspend fun fetchFriendRequests(direction: String): Result<List<FriendRequestEntryDto>> =
        callRpc<List<FriendRequestEntryDto>>(
            "list_friend_requests",
            buildJsonObject { put("p_direction", direction) }
        )

    override suspend fun sendGameInvitation(
        receiverId: String,
        gameMode: String,
        balloonSpeed: Int
    ): Result<InvitationSendResultDto> =
        callRpc<InvitationSendResultDto>(
            "send_game_invitation",
            buildJsonObject {
                put("p_receiver_id", receiverId)
                put("p_game_mode", gameMode)
                put("p_balloon_speed", balloonSpeed)
            }
        )

    override suspend fun respondToGameInvitation(
        invitationId: String,
        accept: Boolean
    ): Result<InvitationAcceptDto> =
        callRpc<InvitationAcceptDto>(
            "respond_to_game_invitation",
            buildJsonObject {
                put("p_invitation_id", invitationId)
                put("p_accept", accept)
            }
        ).onSuccess {
            // The answer changed a row the other phone is watching, and this phone's own badge must
            // drop the invitation it just answered.
            refreshPendingInvitations()
        }

    override suspend fun cancelGameInvitation(invitationId: String): Result<InvitationCancelResultDto> =
        callRpc<InvitationCancelResultDto>(
            "cancel_game_invitation",
            buildJsonObject { put("p_invitation_id", invitationId) }
        )
            .onSuccess { refreshPendingInvitations() }

    override suspend fun fetchGameInvitations(): Result<List<GameInvitationEntryDto>> =
        callRpc<List<GameInvitationEntryDto>>("list_game_invitations", buildJsonObject { })

    // -------------------------------------------------------------------------------------
    // Friend-system Realtime: its own channel, so it never disturbs the room channel a player
    // may already be sitting in. Migration 010 published friend_requests, friends and
    // game_invitations to supabase_realtime with REPLICA IDENTITY FULL; migration 004 had removed
    // friend_requests from the publication, which is why nothing ever arrived before.
    // -------------------------------------------------------------------------------------

    override val pendingInvitations: StateFlow<List<GameInvitationEntryDto>> =
        _pendingInvitations.asStateFlow()

    override fun connectRealtimeSocial() {
        if (!isConfigured || !isSignedIn()) return
        val uid = getUserId()
        if (uid.isBlank()) return
        if (socialUserId == uid && socialSocket != null) {
            refreshPendingInvitations()
            return
        }
        socialUserId = uid
        socialSocket?.cancel()
        val request = Request.Builder()
            .url(SupabaseEndpoints.realtime(activeUrl, activeAnonKey))
            .build()
        socialSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                usageTracker.recordRealtimeConnectionOpened()
                webSocket.send(RealtimeProtocol.socialJoinMessage(uid, getAccessToken()).toString())
                // An invitation that arrived while the socket was closed must not be missed: read
                // the authoritative list the moment the channel opens.
                refreshPendingInvitations()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!RealtimeProtocol.isChangeFrame(text)) return
                // A Realtime event is a HINT, never the answer. Re-reading Supabase is what makes a
                // delayed, duplicated, out-of-order or dropped frame harmless.
                refreshPendingInvitations()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                socialSocket = null
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                socialSocket = null
            }
        })
        socialHeartbeatJob?.cancel()
        socialHeartbeatJob = wsScope.launch {
            var ref = SOCIAL_HEARTBEAT_REF_START
            while (socialUserId == uid) {
                delay(SOCIAL_HEARTBEAT_MS)
                if (socialUserId != uid) break
                ref += 1
                socialSocket?.send(RealtimeProtocol.heartbeatMessage(ref.toString()).toString())
                // Belt and braces: even if every frame were lost, the badge self-corrects.
                refreshPendingInvitations()
            }
        }
        refreshPendingInvitations()
    }

    override fun disconnectRealtimeSocial() {
        socialUserId = ""
        socialHeartbeatJob?.cancel()
        socialHeartbeatJob = null
        socialSocket?.cancel()
        socialSocket = null
    }

    override fun refreshPendingInvitations() {
        if (!isConfigured || !isSignedIn()) {
            _pendingInvitations.value = emptyList()
            return
        }
        // Concurrent calls are conflated: a burst of events produces one refresh, not six.
        if (socialRefreshJob?.isActive == true) return
        socialRefreshJob = wsScope.launch {
            fetchGameInvitations().onSuccess { list ->
                _pendingInvitations.value =
                    list.filter { it.direction == "INCOMING" && it.status == "PENDING" }
            }
        }
    }

    override suspend fun isCurrentUserAdmin(): Result<Boolean> =
        callRpc("is_current_user_admin", buildJsonObject {})

    override suspend fun fetchAdminDashboardMetrics(days: Int): Result<AdminDashboardMetricsDto> =
        callRpc("get_admin_dashboard_metrics", buildJsonObject {
            put("p_days", days.coerceIn(1, 90))
        })

    override suspend fun logTelemetryEvent(eventType: String, detail: String) {
        if (!isConfigured) return
        runCatching {
            val payload = buildJsonObject {
                put("p_event_type", eventType)
                put("p_detail", detail.take(240))
            }.toString()
            val builder = Request.Builder()
                .url(SupabaseEndpoints.rpc(activeUrl, "log_telemetry_event"))
                .addHeader("apikey", activeAnonKey)
                .post(payload.toRequestBody("application/json".toMediaType()))
            val token = getAccessToken()
            if (token.isNotBlank()) builder.addHeader("Authorization", "Bearer $token")
            httpClient.newCall(builder.build()).execute().close()
        }
    }

    private fun recordTelemetryBestEffort(eventType: String, detail: String) {
        wsScope.launch { logTelemetryEvent(eventType, detail) }
    }

    /**
     * Connects to Supabase Realtime ONLY while the user is actively waiting in or playing a match.
     * Uses exponential backoff reconnects while active, and shuts down cleanly on leave/finish.
     */
    override fun connectRealtimeRoom(roomId: String) {
        if (!isConfigured || !isSignedIn()) return
        val sameRoom = activeRoomId == roomId
        activeRoomId = roomId
        if (sameRoom && _isRealtimeConnected.value && dbHeartbeatJob?.isActive == true) return
        reconnectAttempt = 0
        openWebSocket(roomId)
        startDbHeartbeat(roomId)
        // Read the room once immediately: a Realtime event that fired before this socket opened,
        // or while the app was in the background, must not leave the screen behind.
        refreshRoomState(roomId)
    }

    /**
     * Presence heartbeat, separate from the Phoenix protocol keep-alive. The socket heartbeat only
     * proves the TCP connection is alive; this one proves the PLAYER is still in the room, which is
     * what the server uses to decide when an opponent is really offline.
     */
    private fun startDbHeartbeat(roomId: String) {
        dbHeartbeatJob?.cancel()
        dbHeartbeatJob = wsScope.launch {
            while (activeRoomId == roomId) {
                delay(DB_HEARTBEAT_MS)
                if (activeRoomId != roomId) break
                // Each heartbeat returns the full snapshot, so presence and room state stay in step
                // even if every Realtime event for this room were lost.
                val result = heartbeatRoom(roomId)
                if (result.isFailure) refreshRoomState(roomId)
            }
        }
    }

    /**
     * Re-reads the authoritative room snapshot. Concurrent calls are conflated: a burst of Realtime
     * events (room UPDATE + match INSERT + player UPDATE) produces one refresh, not three.
     */
    private fun refreshRoomState(roomId: String) {
        if (roomId.isBlank()) return
        if (roomRefreshJob?.isActive == true) return
        roomRefreshJob = wsScope.launch {
            if (activeRoomId != roomId && _roomState.value?.roomId != roomId) return@launch
            getRoomState(roomId)
        }
    }

    private fun openWebSocket(roomId: String) {
        closeSocketOnly()
        val wsUrl = SupabaseEndpoints.realtime(activeUrl, activeAnonKey)

        val request = Request.Builder().url(wsUrl).build()
        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectAttempt = 0
                _isRealtimeConnected.value = true
                usageTracker.recordRealtimeConnectionOpened()
                // THE FIX: the old subscription watched multiplayer_players ONLY. Starting a match
                // updates multiplayer_rooms and inserts into multiplayer_matches, so the other
                // phone received no event at all and stayed on the waiting screen forever.
                val joinMsg = RealtimeProtocol.joinMessage(roomId, getAccessToken())
                val serialized = json.encodeToString(joinMsg)
                usageTracker.recordRealtimeMessage(serialized.length.toLong())
                webSocket.send(serialized)

                heartbeatJob = wsScope.launch {
                    while (true) {
                        delay(WS_HEARTBEAT_MS)
                        val hb = json.encodeToString(buildJsonObject {
                            put("topic", "phoenix")
                            put("event", "heartbeat")
                            put("payload", buildJsonObject {})
                            put("ref", "hb")
                        })
                        usageTracker.recordRealtimeMessage(hb.length.toLong())
                        webSocket.send(hb)
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                usageTracker.recordRealtimeMessage(text.length.toLong())
                _realtimeEvents.tryEmit(text)

                val change = RealtimeProtocol.parseChange(text) ?: return
                if (!change.isRelevant) return
                // Ignore another room's traffic: matches are the one table Realtime may deliver
                // unfiltered, so attribution is verified locally before anything is refreshed.
                if (!RealtimeProtocol.belongsToRoom(text, roomId, knownMatchIds)) return
                _roomChanges.tryEmit(change)
                refreshRoomState(roomId)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                markRealtimeDisconnected()
                scheduleReconnectIfStillInRoom()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                markRealtimeDisconnected()
                scheduleReconnectIfStillInRoom()
            }
        })
    }

    /** Keeps the "active Realtime connections" gauge honest without double-decrementing. */
    private fun markRealtimeDisconnected() {
        if (_isRealtimeConnected.value) {
            usageTracker.recordRealtimeConnectionClosed()
        }
        _isRealtimeConnected.value = false
    }

    private fun scheduleReconnectIfStillInRoom() {
        val room = activeRoomId ?: return
        if (reconnectAttempt >= 4) return
        reconnectJob?.cancel()
        reconnectJob = wsScope.launch {
            val backoffMs = (2000L shl reconnectAttempt).coerceAtMost(16_000L)
            reconnectAttempt++
            delay(backoffMs)
            if (activeRoomId == room) {
                openWebSocket(room)
                // Events published while the socket was down are lost, so re-read the room: this is
                // how a phone recovers a match that started during a network interruption.
                refreshRoomState(room)
            }
        }
    }

    private fun closeSocketOnly() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        webSocket?.close(1000, "Resetting connection")
        webSocket = null
        markRealtimeDisconnected()
    }

    override fun disconnectRealtime() {
        val room = activeRoomId
        activeRoomId = null
        reconnectJob?.cancel()
        reconnectJob = null
        dbHeartbeatJob?.cancel()
        dbHeartbeatJob = null
        roomRefreshJob?.cancel()
        roomRefreshJob = null
        closeSocketOnly()
        _roomState.value = null
        knownMatchIds.clear()
        // Tell the server this phone went away, so the opponent sees "reconnecting" straight away
        // instead of waiting for the grace period to notice. Fire-and-forget: it must never block
        // navigation, and a failure simply lets the heartbeat timeout do the same job.
        if (room != null && isConfigured && isSignedIn()) {
            wsScope.launch { runCatching { markRoomDisconnected(room) } }
        }
    }

    /**
     * Executes a request and, if Supabase answers 401 (expired JWT), silently refreshes the token
     * once and retries. This is what makes session restoration actually work after an app restart.
     */
    private suspend fun executeWithAuthRetry(build: (String) -> Request): Response {
        val first = httpClient.newCall(build(getAccessToken())).execute()
        if (first.code != 401) return first
        if (sessionStore.getString("refresh_token", "").isBlank()) return first
        first.close()
        refreshSession(sessionStore.getString("refresh_token", ""))
        return httpClient.newCall(build(getAccessToken())).execute()
    }

    private suspend inline fun <reified T> callRpc(fnName: String, bodyObj: JsonObject): Result<T> =
        withContext(Dispatchers.IO) {
            if (!isConfigured) {
                return@withContext Result.failure(IllegalStateException("Supabase backend is not configured."))
            }
            if (!isSignedIn()) {
                // An expired-but-refreshable session must not look like "never signed in".
                if (restoreSession().isFailure) {
                    return@withContext Result.failure(
                        IllegalStateException("Sign in with configured Supabase backend first.")
                    )
                }
            }
            runCatching {
                val payload = bodyObj.toString()
                val resp = executeWithAuthRetry { token ->
                    Request.Builder()
                        .url(SupabaseEndpoints.rpc(activeUrl, fnName))
                        .addHeader("apikey", activeAnonKey)
                        .addHeader("Authorization", "Bearer $token")
                        .post(payload.toRequestBody("application/json".toMediaType()))
                        .build()
                }
                resp.use { response ->
                    val raw = response.body?.string().orEmpty()
                    usageTracker.recordApiCall((payload.length + raw.length).toLong())
                    if (!response.isSuccessful) error(parseSupabaseError(raw, response.code))
                    if (T::class == JsonObject::class && raw.isBlank()) {
                        @Suppress("UNCHECKED_CAST")
                        return@runCatching buildJsonObject {} as T
                    }
                    json.decodeFromString<T>(raw)
                }
            }
        }

    /**
     * Reads a PostgREST collection. [pathAndQuery] must start right after `/rest/v1`
     * (for example "/leaderboard?order=all_time_xp.desc&limit=50"); the base path is appended
     * exactly once by [SupabaseEndpoints.rest].
     */
    private suspend inline fun <reified T> getRestList(pathAndQuery: String): Result<List<T>> =
        withContext(Dispatchers.IO) {
            if (!isConfigured) {
                return@withContext Result.failure(IllegalStateException("Supabase backend is not configured."))
            }
            runCatching {
                val resp = executeWithAuthRetry { token ->
                    val builder = Request.Builder()
                        .url(SupabaseEndpoints.rest(activeUrl, pathAndQuery))
                        .addHeader("apikey", activeAnonKey)
                    if (token.isNotBlank()) {
                        builder.addHeader("Authorization", "Bearer $token")
                    }
                    builder.build()
                }
                resp.use { response ->
                    val raw = response.body?.string().orEmpty()
                    usageTracker.recordApiCall(raw.length.toLong())
                    if (!response.isSuccessful) error(parseSupabaseError(raw, response.code))
                    json.decodeFromString<List<T>>(raw)
                }
            }
        }

    private fun parseSupabaseError(raw: String, code: Int): String {
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            obj["msg"]?.jsonPrimitive?.content
                ?: obj["message"]?.jsonPrimitive?.content
                ?: obj["error_description"]?.jsonPrimitive?.content
                ?: "HTTP $code"
        }.getOrElse { "HTTP $code: ${raw.take(120)}" }
    }

    companion object {
        const val LEADERBOARD_CACHE_TTL_MS = 60_000L
        const val TOURNAMENT_CACHE_TTL_MS = 300_000L
        /** Phoenix keep-alive for the friend-system channel, which has no room heartbeat of its own. */
        const val SOCIAL_HEARTBEAT_MS = 30_000L

        /** Treat a token as expired 30s early so in-flight requests never carry a dead JWT. */
        const val SESSION_EXPIRY_SAFETY_MS = 30_000L

        /** One-time PKCE verifier kept only until the OAuth callback returns. */
        private const val KEY_PKCE_VERIFIER = "pkce_code_verifier"

        /** Phoenix protocol keep-alive on the Realtime websocket. */
        const val WS_HEARTBEAT_MS = 25_000L

        /**
         * Presence heartbeat interval. The server promotes a player from DISCONNECTED to OFFLINE
         * only after `room_offline_grace_seconds()` (45 s) without one, so a single delayed event,
         * a brief network blip or a slow phone can never make an opponent look like they left.
         */
        const val DB_HEARTBEAT_MS = 10_000L

        /** Refs for the social channel start above the room channel's so the two never collide. */
        const val SOCIAL_HEARTBEAT_REF_START = 1000
    }
}
