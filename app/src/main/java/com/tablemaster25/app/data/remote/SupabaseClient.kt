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

    // In-memory TTL caches to eliminate redundant Supabase Free Plan REST reads
    private val leaderboardCache = ConcurrentHashMap<String, TimedCacheEntry<List<LeaderboardEntryDto>>>()
    private var tournamentCache: TimedCacheEntry<List<TournamentDto>>? = null
    private var friendRequestCache: TimedCacheEntry<List<FriendRequestDto>>? = null
    private val matchQuestionCache = ConcurrentHashMap<String, List<MatchQuestionDto>>()
    private val submittedAnswerKeys = ConcurrentHashMap.newKeySet<String>()

    override fun updateRuntimeConfig(url: String, anonKey: String) {
        customUrl = url.trim().trimEnd('/')
        customAnonKey = anonKey.trim()
    }

    val activeUrl: String
        get() = customUrl.ifBlank { BuildConfig.SUPABASE_URL.trim().trimEnd('/') }

    val activeAnonKey: String
        get() = customAnonKey.ifBlank { BuildConfig.SUPABASE_ANON_KEY.trim() }

    override val isConfigured: Boolean
        get() = activeUrl.startsWith("http") && activeAnonKey.isNotBlank()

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
        friendRequestCache = null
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
                .url("$activeUrl/auth/v1/token?grant_type=refresh_token")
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
                    .url("$activeUrl/auth/v1/logout")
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
                .url("$activeUrl/auth/v1/signup")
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
                .url("$activeUrl/auth/v1/token?grant_type=password")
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

    override suspend fun recoverPassword(email: String): Result<Unit> = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext Result.failure(IllegalStateException("Supabase backend is not configured."))
        runCatching {
            val body = buildJsonObject { put("email", email.trim()) }
                .toString()
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url("$activeUrl/auth/v1/recover")
                .addHeader("apikey", activeAnonKey)
                .post(body)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                usageTracker.recordApiCall(raw.length.toLong(), isAuth = true)
                if (!resp.isSuccessful) error(parseSupabaseError(raw, resp.code))
            }
        }
    }

    override suspend fun joinOrCreateQuickMatch(mode: String, skillTier: Int): Result<QuickMatchResponse> =
        callRpc<QuickMatchResponse>("join_or_create_quick_match", buildJsonObject {
            put("p_mode", mode)
            put("p_skill_tier", skillTier)
        }).onFailure { err ->
            recordTelemetryBestEffort("MATCHMAKING_FAIL", err.message ?: "unknown")
        }

    override suspend fun createPrivateRoom(mode: String): Result<QuickMatchResponse> =
        callRpc("create_private_room", buildJsonObject {
            put("p_mode", mode)
        })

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
        getRestList("/rest/v1/multiplayer_players?room_id=eq.$roomId&select=id,room_id,user_id,display_name,score,correct_count,current_question_index,is_connected&order=score.desc")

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
        val res = getRestList<LeaderboardEntryDto>("/rest/v1/leaderboard?order=$orderColumn.desc&limit=$limit")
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
        val res = getRestList<TournamentDto>("/rest/v1/tournament?order=starts_at.desc&limit=10")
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
                        .url("$activeUrl/rest/v1/user_achievements")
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

    override suspend fun searchPlayers(query: String): Result<List<FriendSearchDto>> =
        getRestList("/rest/v1/users?or=(player_code.ilike.*${query.trim()}*,email.ilike.*${query.trim()}*)&select=id,player_code,user_profiles(display_name,level,total_xp)&limit=15")

    override suspend fun sendFriendRequest(receiverId: String): Result<Unit> = withContext(Dispatchers.IO) {
        if (!isConfigured || !isSignedIn()) return@withContext Result.failure(IllegalStateException("Not signed in"))
        runCatching {
            val payload = buildJsonObject {
                put("sender_id", getUserId())
                put("receiver_id", receiverId)
                put("status", "PENDING")
            }.toString()
            val req = Request.Builder()
                .url("$activeUrl/rest/v1/friend_requests")
                .addHeader("apikey", activeAnonKey)
                .addHeader("Authorization", "Bearer ${getAccessToken()}")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                usageTracker.recordApiCall((payload.length + raw.length).toLong())
                if (!resp.isSuccessful) error("Request failed: ${resp.code}")
            }
        }
    }

    override suspend fun fetchIncomingRequests(forceRefresh: Boolean): Result<List<FriendRequestDto>> {
        val uid = getUserId()
        if (uid.isBlank()) return Result.success(emptyList())
        val now = System.currentTimeMillis()
        val cached = friendRequestCache
        if (!forceRefresh && cached != null && now < cached.expiresAtMillis) {
            usageTracker.recordCacheHit()
            return Result.success(cached.value)
        }
        val res = getRestList<FriendRequestDto>("/rest/v1/friend_requests?receiver_id=eq.$uid&status=eq.PENDING")
        res.onSuccess {
            friendRequestCache = TimedCacheEntry(it, now + FRIEND_REQ_CACHE_TTL_MS)
        }
        return res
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
                .url("$activeUrl/rest/v1/rpc/log_telemetry_event")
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
        if (activeRoomId == roomId && _isRealtimeConnected.value) return
        activeRoomId = roomId
        reconnectAttempt = 0
        openWebSocket(roomId)
    }

    private fun openWebSocket(roomId: String) {
        closeSocketOnly()
        val wsUrl = activeUrl
            .replace("https://", "wss://")
            .replace("http://", "ws://") + "/realtime/v1/websocket?apikey=$activeAnonKey&vsn=1.0.0"

        val request = Request.Builder().url(wsUrl).build()
        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectAttempt = 0
                _isRealtimeConnected.value = true
                usageTracker.recordRealtimeConnectionOpened()
                val joinMsg = buildJsonObject {
                    put("topic", "realtime:public:multiplayer_players:room_id=eq.$roomId")
                    put("event", "phx_join")
                    put("payload", buildJsonObject {
                        put("config", buildJsonObject {
                            put("postgres_changes", JsonArray(listOf(
                                buildJsonObject {
                                    put("event", "*")
                                    put("schema", "public")
                                    put("table", "multiplayer_players")
                                    put("filter", "room_id=eq.$roomId")
                                }
                            )))
                        })
                        put("access_token", getAccessToken())
                    })
                    put("ref", "1")
                }
                val serialized = json.encodeToString(joinMsg)
                usageTracker.recordRealtimeMessage(serialized.length.toLong())
                webSocket.send(serialized)

                heartbeatJob = wsScope.launch {
                    while (true) {
                        delay(25_000)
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
        activeRoomId = null
        reconnectJob?.cancel()
        reconnectJob = null
        closeSocketOnly()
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
                        .url("$activeUrl/rest/v1/rpc/$fnName")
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

    private suspend inline fun <reified T> getRestList(pathAndQuery: String): Result<List<T>> =
        withContext(Dispatchers.IO) {
            if (!isConfigured) {
                return@withContext Result.failure(IllegalStateException("Supabase backend is not configured."))
            }
            runCatching {
                val resp = executeWithAuthRetry { token ->
                    val builder = Request.Builder()
                        .url("$activeUrl$pathAndQuery")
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
        const val FRIEND_REQ_CACHE_TTL_MS = 15_000L

        /** Treat a token as expired 30s early so in-flight requests never carry a dead JWT. */
        const val SESSION_EXPIRY_SAFETY_MS = 30_000L
    }
}
