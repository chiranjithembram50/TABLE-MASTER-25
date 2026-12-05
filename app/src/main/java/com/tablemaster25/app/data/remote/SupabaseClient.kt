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
import java.io.IOException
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
    val usageTracker: BackendUsageTracker,
    // Dedicated store for the ADMIN-ONLY emergency backend override. It is separate from the
    // normal user settings so that no player-facing code path can ever write to it.
    private val adminOverrideStore: KeyValueStore = InMemoryKeyValueStore()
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
        usageTracker = usageTracker,
        adminOverrideStore = SharedPreferencesKeyValueStore(context, "admin_backend_override")
    )

    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    // ---- Realtime (Supabase WebSocket) state ----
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

    // ------------------------------------------------------------------
    // Endpoint resolution
    //
    // The production endpoint comes from BuildConfig, which Gradle populates from the
    // SUPABASE_URL / SUPABASE_ANON_KEY environment variables (GitHub Actions secrets).
    // There is deliberately NO API for normal users to change the endpoint.
    // The only exception is an admin-only emergency override stored in a separate
    // preferences file, which is activated exclusively after the backend verified
    // the signed-in account as admin (see AppViewModel / GameRepository).
    // ------------------------------------------------------------------
    @Volatile
    private var adminOverrideActive = false

    // Always the PROJECT ROOT (scheme://host[:port]); any pasted API path is stripped here too,
    // so `/auth/v1/...` and `/rest/v1/...` are appended exactly once.
    private val buildUrl: String
        get() = SupabaseEndpoints.normalizeProjectUrl(BuildConfig.SUPABASE_URL)

    private val buildAnonKey: String
        get() = BuildConfig.SUPABASE_ANON_KEY.trim()

    private val storedOverrideUrl: String
        get() = SupabaseEndpoints.normalizeProjectUrl(adminOverrideStore.getString("url", ""))

    private val storedOverrideAnonKey: String
        get() = adminOverrideStore.getString("anon_key", "").trim()

    val activeUrl: String
        get() = if (adminOverrideActive) storedOverrideUrl.ifBlank { buildUrl } else buildUrl

    val activeAnonKey: String
        get() = if (adminOverrideActive) storedOverrideAnonKey.ifBlank { buildAnonKey } else buildAnonKey

    override val isConfigured: Boolean
        get() = activeUrl.startsWith("http") && activeAnonKey.isNotBlank()

    override val usesAdminBackendOverride: Boolean
        get() = adminOverrideActive && storedOverrideUrl.isNotBlank()

    override fun hasStoredAdminBackendOverride(): Boolean =
        storedOverrideUrl.startsWith("http") && storedOverrideAnonKey.isNotBlank()

    override fun storeAdminBackendOverride(url: String, anonKey: String) {
        val trimmedUrl = SupabaseEndpoints.normalizeProjectUrl(url)
        val trimmedKey = anonKey.trim()
        require(SupabaseEndpoints.isPlausibleUrl(trimmedUrl)) { "Backend URL must start with http:// or https://" }
        require(trimmedKey.isNotBlank()) { "Anon public key must not be empty" }
        require(!trimmedKey.startsWith("sb_secret_")) { "Never store the Supabase secret / service_role key in the app" }
        adminOverrideStore.putString("url", trimmedUrl)
        adminOverrideStore.putString("anon_key", trimmedKey)
        adminOverrideActive = true
    }

    override fun activateAdminBackendOverride() {
        if (hasStoredAdminBackendOverride()) adminOverrideActive = true
    }

    override fun clearAdminBackendOverride() {
        adminOverrideStore.clear()
        adminOverrideActive = false
    }

    private fun recordHttpFailure(method: String, url: String, resp: Response, raw: String) {
        BackendDiagnostics.record(method, url, resp.code, parseSupabaseError(raw, resp.code))
    }

    fun getAccessToken(): String = sessionStore.getString("access_token", "")
    override fun getUserId(): String = sessionStore.getString("user_id", "")
    override fun getUserEmail(): String = sessionStore.getString("user_email", "")
    override fun isSignedIn(): Boolean = getAccessToken().isNotBlank() && getUserId().isNotBlank()

    private fun saveSession(session: SupabaseSession) {
        sessionStore.putString("access_token", session.accessToken)
        if (session.refreshToken.isNotBlank()) {
            sessionStore.putString("refresh_token", session.refreshToken)
        }
        session.user?.id?.takeIf { it.isNotBlank() }?.let { sessionStore.putString("user_id", it) }
        session.user?.email?.takeIf { it.isNotBlank() }?.let { sessionStore.putString("user_email", it) }
        val ttlSeconds = if (session.expiresIn > 0) session.expiresIn else DEFAULT_TOKEN_TTL_SECONDS
        sessionStore.putLong(KEY_EXPIRES_AT, System.currentTimeMillis() + ttlSeconds * 1000L)
    }

    private sealed class RefreshOutcome {
        class Success(val session: SupabaseSession) : RefreshOutcome()
        data object Rejected : RefreshOutcome()
        data object NetworkError : RefreshOutcome()
    }

    /**
     * Exchanges the stored refresh token for a fresh access token.
     * 4xx auth rejections invalidate the session; transport errors / 429 / 5xx keep it.
     */
    private fun refreshAccessToken(refreshToken: String): RefreshOutcome {
        val refreshUrl = SupabaseEndpoints.auth(activeUrl, "token") + "?grant_type=refresh_token"
        return try {
            val body = buildJsonObject { put("refresh_token", refreshToken) }
                .toString()
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url(refreshUrl)
                .addHeader("apikey", activeAnonKey)
                .post(body)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                usageTracker.recordApiCall(raw.length.toLong(), isAuth = true)
                when {
                    resp.isSuccessful -> {
                        val session = runCatching { json.decodeFromString<SupabaseSession>(raw) }.getOrNull()
                        if (session == null || session.accessToken.isBlank()) {
                            recordHttpFailure("POST", refreshUrl, resp, raw)
                            RefreshOutcome.Rejected
                        } else RefreshOutcome.Success(session)
                    }
                    resp.code == 400 || resp.code == 401 || resp.code == 403 -> {
                        recordHttpFailure("POST", refreshUrl, resp, raw)
                        RefreshOutcome.Rejected
                    }
                    else -> {
                        recordHttpFailure("POST", refreshUrl, resp, raw)
                        RefreshOutcome.NetworkError
                    }
                }
            }
        } catch (e: IOException) {
            BackendDiagnostics.recordTransportFailure("POST", refreshUrl, e)
            RefreshOutcome.NetworkError
        } catch (e: IllegalArgumentException) {
            // Blank / malformed URL — backend not configured in this build.
            BackendDiagnostics.recordTransportFailure("POST", "$activeUrl/auth/v1/token", e)
            RefreshOutcome.NetworkError
        }
    }

    /**
     * Restores a persisted session at app start. A still-valid access token is used as-is;
     * an expired one is refreshed. Revoked sessions are cleared, network failures keep the
     * session so offline learning continues to work and the token is retried later.
     */
    override suspend fun restoreSession(): SessionRestoreResult = withContext(Dispatchers.IO) {
        val accessToken = sessionStore.getString("access_token", "")
        val userId = sessionStore.getString("user_id", "")
        val refreshToken = sessionStore.getString("refresh_token", "")
        if (accessToken.isBlank() || userId.isBlank()) {
            return@withContext SessionRestoreResult.NoSession
        }
        if (!isConfigured) {
            return@withContext SessionRestoreResult.RestoredOffline
        }
        val expiresAt = sessionStore.getLong(KEY_EXPIRES_AT, 0L)
        if (expiresAt > System.currentTimeMillis() + TOKEN_EXPIRY_SKEW_MS) {
            return@withContext SessionRestoreResult.Restored
        }
        if (refreshToken.isBlank()) {
            // Nothing to refresh with; keep the session, a later 401 will clear it.
            return@withContext SessionRestoreResult.RestoredOffline
        }
        when (val outcome = refreshAccessToken(refreshToken)) {
            is RefreshOutcome.Success -> {
                saveSession(outcome.session)
                SessionRestoreResult.Restored
            }
            is RefreshOutcome.Rejected -> {
                clearSession()
                SessionRestoreResult.Invalid
            }
            is RefreshOutcome.NetworkError -> SessionRestoreResult.RestoredOffline
        }
    }

    /**
     * Executes an authenticated request. On a 401 the stored refresh token is exchanged once
     * for a new access token and the request is retried a single time.
     */
    private fun executeWithAuthRetry(builder: Request.Builder): Response {
        val response = httpClient.newCall(builder.build()).execute()
        if (response.code != 401) return response
        val refreshToken = sessionStore.getString("refresh_token", "")
        if (refreshToken.isBlank()) return response
        val outcome = refreshAccessToken(refreshToken)
        if (outcome !is RefreshOutcome.Success) return response
        response.close()
        saveSession(outcome.session)
        val retried = builder
            .removeHeader("Authorization")
            .addHeader("Authorization", "Bearer ${outcome.session.accessToken}")
            .build()
        return httpClient.newCall(retried).execute()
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

    override suspend fun signUp(email: String, password: String): Result<SupabaseSession> = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext Result.failure(IllegalStateException("Supabase backend is not configured."))
        runCatching {
            val body = buildJsonObject {
                put("email", email.trim())
                put("password", password)
            }.toString().toRequestBody("application/json".toMediaType())

            val url = SupabaseEndpoints.auth(activeUrl, "signup")
            val req = Request.Builder()
                .url(url)
                .addHeader("apikey", activeAnonKey)
                .post(body)
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                usageTracker.recordApiCall(raw.length.toLong(), isAuth = true)
                if (!resp.isSuccessful) {
                    recordHttpFailure("POST", url, resp, raw)
                    error(parseSupabaseError(raw, resp.code))
                }
                val session = json.decodeFromString<SupabaseSession>(raw)
                if (session.accessToken.isNotBlank()) saveSession(session)
                session
            }
        }.onFailure { err ->
            if (err !is IllegalStateException) BackendDiagnostics.recordTransportFailure("POST", SupabaseEndpoints.auth(activeUrl, "signup"), err)
        }
    }

    override suspend fun signIn(email: String, password: String): Result<SupabaseSession> = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext Result.failure(IllegalStateException("Supabase backend is not configured."))
        runCatching {
            val body = buildJsonObject {
                put("email", email.trim())
                put("password", password)
            }.toString().toRequestBody("application/json".toMediaType())

            val url = SupabaseEndpoints.auth(activeUrl, "token") + "?grant_type=password"
            val req = Request.Builder()
                .url(url)
                .addHeader("apikey", activeAnonKey)
                .post(body)
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                usageTracker.recordApiCall(raw.length.toLong(), isAuth = true)
                if (!resp.isSuccessful) {
                    recordHttpFailure("POST", url, resp, raw)
                    recordTelemetryBestEffort("AUTH_FAIL", "signIn HTTP ${resp.code}")
                    error(parseSupabaseError(raw, resp.code))
                }
                val session = json.decodeFromString<SupabaseSession>(raw)
                saveSession(session)
                session
            }
        }.onFailure { err ->
            if (err !is IllegalStateException) BackendDiagnostics.recordTransportFailure("POST", SupabaseEndpoints.auth(activeUrl, "token"), err)
        }
    }

    override suspend fun recoverPassword(email: String): Result<Unit> = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext Result.failure(IllegalStateException("Supabase backend is not configured."))
        runCatching {
            val body = buildJsonObject { put("email", email.trim()) }
                .toString()
                .toRequestBody("application/json".toMediaType())
            val url = SupabaseEndpoints.auth(activeUrl, "recover")
            val req = Request.Builder()
                .url(url)
                .addHeader("apikey", activeAnonKey)
                .post(body)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                usageTracker.recordApiCall(raw.length.toLong(), isAuth = true)
                if (!resp.isSuccessful) {
                    recordHttpFailure("POST", url, resp, raw)
                    error(parseSupabaseError(raw, resp.code))
                }
            }
        }
    }

    /**
     * Live connectivity probe against GoTrue (`GET /auth/v1/health`, no account needed).
     * Returns the raw health body on success, e.g. {"date":"...","version":"v1.0.0"}.
     */
    override suspend fun backendHealthCheck(): Result<String> = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext Result.failure(IllegalStateException("Supabase backend is not configured in this build."))
        val url = SupabaseEndpoints.auth(activeUrl, "health")
        runCatching {
            val req = Request.Builder()
                .url(url)
                .addHeader("apikey", activeAnonKey)
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                usageTracker.recordApiCall(raw.length.toLong())
                if (!resp.isSuccessful) {
                    recordHttpFailure("GET", url, resp, raw)
                    error(parseSupabaseError(raw, resp.code))
                }
                raw
            }
        }.onFailure { err ->
            if (err !is IllegalStateException) BackendDiagnostics.recordTransportFailure("GET", url, err)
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

    /**
     * Player lookup for friend invites. Matches PUBLIC player codes and display names only —
     * email addresses are never exposed to clients (migration 006 removes client read access
     * to users.email / users.role).
     */
    override suspend fun searchPlayers(query: String): Result<List<FriendSearchDto>> {
        val q = query.trim()
        if (q.isEmpty()) return Result.success(emptyList())
        val selectUsers = "select=id,player_code,user_profiles(display_name,level,total_xp)&limit=15"

        val byCode = getRestList<FriendSearchDto>("/rest/v1/users?player_code=ilike.*$q*&$selectUsers")
        val byName = getRestList<PlayerNameSearchRow>(
            "/rest/v1/user_profiles?display_name=ilike.*$q*&select=user_id,display_name,level,total_xp&limit=15"
        )
        if (byCode.isFailure && byName.isFailure) {
            return Result.failure(byCode.exceptionOrNull() ?: byName.exceptionOrNull() ?: IllegalStateException("Search failed"))
        }

        val merged = LinkedHashMap<String, FriendSearchDto>()
        byCode.getOrDefault(emptyList()).forEach { merged[it.id] = it }

        val extraIds = byName.getOrDefault(emptyList()).map { it.userId }.filter { it.isNotBlank() && it !in merged }.distinct().take(15)
        val codesForNames = if (extraIds.isEmpty()) emptyList() else
            getRestList<FriendSearchDto>("/rest/v1/users?id=in.(${extraIds.joinToString(",")})&$selectUsers").getOrDefault(emptyList())

        byName.getOrDefault(emptyList()).forEach { row ->
            if (row.userId.isBlank() || row.userId in merged) return@forEach
            val withCode = codesForNames.firstOrNull { it.id == row.userId }
            merged[row.userId] = withCode ?: FriendSearchDto(
                id = row.userId,
                playerCode = "",
                profile = FriendProfileSnippet(displayName = row.displayName, level = row.level, totalXp = row.totalXp)
            )
        }
        return Result.success(merged.values.toList())
    }

    override suspend fun sendFriendRequest(receiverId: String): Result<Unit> = withContext(Dispatchers.IO) {
        if (!isConfigured || !isSignedIn()) return@withContext Result.failure(IllegalStateException("Not signed in"))
        runCatching {
            val payload = buildJsonObject {
                put("sender_id", getUserId())
                put("receiver_id", receiverId)
                put("status", "PENDING")
            }.toString()
            val req = Request.Builder()
                .url(SupabaseEndpoints.rest(activeUrl, "friend_requests"))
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

    // ---- Admin-only operations (server re-checks the admin role on every call) ----

    override suspend fun adminListUsers(limit: Int, offset: Int, search: String): Result<List<AdminUserDto>> =
        callRpc("admin_list_users", buildJsonObject {
            put("p_limit", limit.coerceIn(1, 200))
            put("p_offset", offset.coerceAtLeast(0))
            put("p_search", search.trim())
        })

    override suspend fun adminSetUserRole(userId: String, role: String): Result<AdminRoleUpdateDto> =
        callRpc("admin_set_user_role", buildJsonObject {
            put("p_user_id", userId.trim())
            put("p_role", role.trim().lowercase())
        })

    override suspend fun adminListRecentMatches(limit: Int): Result<List<AdminMatchDto>> =
        callRpc("admin_list_recent_matches", buildJsonObject {
            put("p_limit", limit.coerceIn(1, 200))
        })

    override suspend fun adminGameStats(): Result<List<AdminTableStatDto>> =
        callRpc("admin_game_stats", buildJsonObject {})

    override suspend fun logTelemetryEvent(eventType: String, detail: String) {
        if (!isConfigured) return
        runCatching {
            val payload = buildJsonObject {
                put("p_event_type", eventType)
                put("p_detail", detail.take(240))
            }.toString()
            val builder = Request.Builder()
                .url(SupabaseEndpoints.rest(activeUrl, "rpc/log_telemetry_event"))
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
        val wsUrl = SupabaseEndpoints.realtime(activeUrl) + "?apikey=$activeAnonKey&vsn=1.0.0"

        val request = Request.Builder().url(wsUrl).build()
        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectAttempt = 0
                _isRealtimeConnected.value = true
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
                _isRealtimeConnected.value = false
                scheduleReconnectIfStillInRoom()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                _isRealtimeConnected.value = false
                scheduleReconnectIfStillInRoom()
            }
        })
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
        _isRealtimeConnected.value = false
    }

    override fun disconnectRealtime() {
        activeRoomId = null
        reconnectJob?.cancel()
        reconnectJob = null
        closeSocketOnly()
    }

    private suspend inline fun <reified T> callRpc(fnName: String, bodyObj: JsonObject): Result<T> =
        withContext(Dispatchers.IO) {
            if (!isConfigured || !isSignedIn()) {
                return@withContext Result.failure(IllegalStateException("Sign in with configured Supabase backend first."))
            }
            val rpcUrl = SupabaseEndpoints.rest(activeUrl, "rpc/$fnName")
            runCatching {
                val payload = bodyObj.toString()
                val req = Request.Builder()
                    .url(rpcUrl)
                    .addHeader("apikey", activeAnonKey)
                    .addHeader("Authorization", "Bearer ${getAccessToken()}")
                    .post(payload.toRequestBody("application/json".toMediaType()))
                executeWithAuthRetry(req).use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    usageTracker.recordApiCall((payload.length + raw.length).toLong())
                    if (resp.code == 401) {
                        recordHttpFailure("POST", rpcUrl, resp, raw)
                        clearSession()
                        error("Your session has expired. Please sign in again.")
                    }
                    if (!resp.isSuccessful) {
                        recordHttpFailure("POST", rpcUrl, resp, raw)
                        error(parseSupabaseError(raw, resp.code))
                    }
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
                val builder = Request.Builder()
                    .url("$activeUrl$pathAndQuery")
                    .addHeader("apikey", activeAnonKey)
                val token = getAccessToken()
                if (token.isNotBlank()) {
                    builder.addHeader("Authorization", "Bearer $token")
                }
                executeWithAuthRetry(builder).use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    usageTracker.recordApiCall(raw.length.toLong())
                    if (!resp.isSuccessful) {
                        recordHttpFailure("GET", "$activeUrl$pathAndQuery", resp, raw)
                        error(parseSupabaseError(raw, resp.code))
                    }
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
        const val KEY_EXPIRES_AT = "expires_at"
        const val DEFAULT_TOKEN_TTL_SECONDS = 3600L
        const val TOKEN_EXPIRY_SKEW_MS = 60_000L
    }
}
