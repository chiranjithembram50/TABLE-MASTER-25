package com.tablemaster25.app.data.remote

import android.content.Context
import android.content.SharedPreferences
import com.tablemaster25.app.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
import java.util.concurrent.TimeUnit

class SupabaseClient(
    context: Context,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("secure_session_prefs", Context.MODE_PRIVATE)

    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private var customUrl: String = ""
    private var customAnonKey: String = ""

    private var webSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private val wsScope = CoroutineScope(Dispatchers.IO)

    private val _realtimeEvents = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val realtimeEvents: SharedFlow<String> = _realtimeEvents.asSharedFlow()

    fun updateRuntimeConfig(url: String, anonKey: String) {
        customUrl = url.trim().trimEnd('/')
        customAnonKey = anonKey.trim()
    }

    val activeUrl: String
        get() = customUrl.ifBlank { BuildConfig.SUPABASE_URL.trim().trimEnd('/') }

    val activeAnonKey: String
        get() = customAnonKey.ifBlank { BuildConfig.SUPABASE_ANON_KEY.trim() }

    val isConfigured: Boolean
        get() = activeUrl.startsWith("http") && activeAnonKey.isNotBlank()

    fun getAccessToken(): String = prefs.getString("access_token", "").orEmpty()
    fun getUserId(): String = prefs.getString("user_id", "").orEmpty()
    fun getUserEmail(): String = prefs.getString("user_email", "").orEmpty()
    fun isSignedIn(): Boolean = getAccessToken().isNotBlank() && getUserId().isNotBlank()

    private fun saveSession(session: SupabaseSession) {
        prefs.edit()
            .putString("access_token", session.accessToken)
            .putString("refresh_token", session.refreshToken)
            .putString("user_id", session.user?.id.orEmpty())
            .putString("user_email", session.user?.email.orEmpty())
            .apply()
    }

    fun clearSession() {
        prefs.edit().clear().apply()
        disconnectRealtime()
    }

    suspend fun signUp(email: String, password: String): Result<SupabaseSession> = withContext(Dispatchers.IO) {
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
                if (!resp.isSuccessful) error(parseSupabaseError(raw, resp.code))
                val session = json.decodeFromString<SupabaseSession>(raw)
                if (session.accessToken.isNotBlank()) saveSession(session)
                session
            }
        }
    }

    suspend fun signIn(email: String, password: String): Result<SupabaseSession> = withContext(Dispatchers.IO) {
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
                if (!resp.isSuccessful) error(parseSupabaseError(raw, resp.code))
                val session = json.decodeFromString<SupabaseSession>(raw)
                saveSession(session)
                session
            }
        }
    }

    suspend fun recoverPassword(email: String): Result<Unit> = withContext(Dispatchers.IO) {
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
                if (!resp.isSuccessful) error(parseSupabaseError(resp.body?.string().orEmpty(), resp.code))
            }
        }
    }

    suspend fun joinOrCreateQuickMatch(mode: String, skillTier: Int): Result<QuickMatchResponse> =
        callRpc("join_or_create_quick_match", buildJsonObject {
            put("p_mode", mode)
            put("p_skill_tier", skillTier)
        })

    suspend fun submitMatchAnswer(
        matchId: String,
        questionIndex: Int,
        submittedAnswer: Int,
        responseTimeMs: Long
    ): Result<SubmitAnswerResponse> = callRpc("submit_match_answer", buildJsonObject {
        put("p_match_id", matchId)
        put("p_question_index", questionIndex)
        put("p_submitted_answer", submittedAnswer)
        put("p_response_time_ms", responseTimeMs)
    })

    suspend fun fetchMatchQuestions(matchId: String): Result<List<MatchQuestionDto>> =
        getRestList("/rest/v1/match_questions?match_id=eq.$matchId&order=question_index.asc")

    suspend fun fetchRoomPlayers(roomId: String): Result<List<RoomPlayerDto>> =
        getRestList("/rest/v1/multiplayer_players?room_id=eq.$roomId&order=score.desc")

    suspend fun fetchLeaderboard(orderColumn: String = "all_time_xp", limit: Int = 50): Result<List<LeaderboardEntryDto>> =
        getRestList("/rest/v1/leaderboard?order=$orderColumn.desc&limit=$limit")

    suspend fun fetchTournaments(): Result<List<TournamentDto>> =
        getRestList("/rest/v1/tournament?order=starts_at.desc&limit=10")

    suspend fun syncLeaderboardSnapshot(
        displayName: String,
        avatarId: String,
        allTimeXp: Int,
        accuracyPercent: Int,
        highestStreak: Int
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (!isConfigured || !isSignedIn()) return@withContext Result.failure(IllegalStateException("Offline"))
        runCatching {
            val payload = buildJsonObject {
                put("user_id", getUserId())
                put("display_name", displayName)
                put("avatar_id", avatarId)
                put("daily_xp", allTimeXp)
                put("weekly_xp", allTimeXp)
                put("monthly_xp", allTimeXp)
                put("all_time_xp", allTimeXp)
                put("accuracy_percent", accuracyPercent)
                put("highest_streak", highestStreak)
            }
            val req = Request.Builder()
                .url("$activeUrl/rest/v1/leaderboard")
                .addHeader("apikey", activeAnonKey)
                .addHeader("Authorization", "Bearer ${getAccessToken()}")
                .addHeader("Prefer", "resolution=merge-duplicates")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Sync failed: ${resp.code}")
            }
        }
    }

    suspend fun searchPlayers(query: String): Result<List<FriendSearchDto>> =
        getRestList("/rest/v1/users?or=(player_code.ilike.*$query*,email.ilike.*$query*)&select=id,player_code,user_profiles(display_name,level,total_xp)&limit=15")

    suspend fun sendFriendRequest(receiverId: String): Result<Unit> = withContext(Dispatchers.IO) {
        if (!isConfigured || !isSignedIn()) return@withContext Result.failure(IllegalStateException("Not signed in"))
        runCatching {
            val payload = buildJsonObject {
                put("sender_id", getUserId())
                put("receiver_id", receiverId)
                put("status", "PENDING")
            }
            val req = Request.Builder()
                .url("$activeUrl/rest/v1/friend_requests")
                .addHeader("apikey", activeAnonKey)
                .addHeader("Authorization", "Bearer ${getAccessToken()}")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Request failed: ${resp.code}")
            }
        }
    }

    suspend fun fetchIncomingRequests(): Result<List<FriendRequestDto>> {
        val uid = getUserId()
        if (uid.isBlank()) return Result.success(emptyList())
        return getRestList("/rest/v1/friend_requests?receiver_id=eq.$uid&status=eq.PENDING")
    }

    fun connectRealtimeRoom(roomId: String) {
        if (!isConfigured || !isSignedIn()) return
        disconnectRealtime()
        val wsUrl = activeUrl
            .replace("https://", "wss://")
            .replace("http://", "ws://") + "/realtime/v1/websocket?apikey=$activeAnonKey&vsn=1.0.0"

        val request = Request.Builder().url(wsUrl).build()
        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val joinMsg = buildJsonObject {
                    put("topic", "realtime:public:multiplayer_players:room_id=eq.$roomId")
                    put("event", "phx_join")
                    put("payload", buildJsonObject {
                        put("config", buildJsonObject {
                            put("postgres_changes", kotlinx.serialization.json.JsonArray(listOf(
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
                webSocket.send(json.encodeToString(joinMsg))
                heartbeatJob = wsScope.launch {
                    while (true) {
                        delay(25_000)
                        val hb = buildJsonObject {
                            put("topic", "phoenix")
                            put("event", "heartbeat")
                            put("payload", buildJsonObject {})
                            put("ref", "hb")
                        }
                        webSocket.send(json.encodeToString(hb))
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                _realtimeEvents.tryEmit(text)
            }
        })
    }

    fun disconnectRealtime() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        webSocket?.close(1000, "Leaving room")
        webSocket = null
    }

    private suspend inline fun <reified T> callRpc(fnName: String, bodyObj: JsonObject): Result<T> =
        withContext(Dispatchers.IO) {
            if (!isConfigured || !isSignedIn()) {
                return@withContext Result.failure(IllegalStateException("Sign in with configured Supabase backend first."))
            }
            runCatching {
                val req = Request.Builder()
                    .url("$activeUrl/rest/v1/rpc/$fnName")
                    .addHeader("apikey", activeAnonKey)
                    .addHeader("Authorization", "Bearer ${getAccessToken()}")
                    .post(bodyObj.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) error(parseSupabaseError(raw, resp.code))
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
                httpClient.newCall(builder.build()).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) error(parseSupabaseError(raw, resp.code))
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
}
