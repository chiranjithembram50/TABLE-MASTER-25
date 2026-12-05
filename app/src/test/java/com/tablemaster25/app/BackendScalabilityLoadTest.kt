package com.tablemaster25.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.tablemaster25.app.data.remote.BackendUsageTracker
import com.tablemaster25.app.data.remote.GameBackendPort
import com.tablemaster25.app.data.remote.SupabaseClient
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class BackendScalabilityLoadTest {

    private lateinit var server: MockWebServer
    private lateinit var client: SupabaseClient
    private lateinit var backend: GameBackendPort
    private lateinit var tracker: BackendUsageTracker

    private val leaderboardCalls = AtomicInteger(0)
    private val submitAnswerCalls = AtomicInteger(0)
    private val syncBatchCalls = AtomicInteger(0)
    private val matchJoinCalls = AtomicInteger(0)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("/auth/v1/token") -> MockResponse().setResponseCode(200).setBody(
                        """{"access_token":"jwt_load_test","refresh_token":"ref","expires_in":3600,"user":{"id":"user-1","email":"load@test.com"}}"""
                    )
                    path.contains("/rest/v1/leaderboard") -> {
                        leaderboardCalls.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """[{"user_id":"u1","display_name":"Aarav","avatar_id":"avatar_astronaut","daily_xp":500,"weekly_xp":1200,"monthly_xp":3000,"all_time_xp":4500,"accuracy_percent":96,"highest_streak":14}]"""
                        )
                    }
                    path.contains("/rest/v1/rpc/submit_match_answer") -> {
                        submitAnswerCalls.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """{"is_correct":true,"correct_answer":136,"points_awarded":18}"""
                        )
                    }
                    path.contains("/rest/v1/rpc/sync_offline_progress") -> {
                        syncBatchCalls.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """{"synced_questions":200,"xp_granted":2200,"all_time_xp":5200}"""
                        )
                    }
                    path.contains("/rest/v1/rpc/join_or_create_quick_match") -> {
                        matchJoinCalls.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """{"room_id":"r-1","room_code":"AB12CD","match_id":"m-1","status":"ACTIVE"}"""
                        )
                    }
                    path.contains("/rest/v1/rpc/get_match_questions_safe") -> MockResponse().setResponseCode(200).setBody(
                        """[{"question_index":0,"table_number":17,"multiplier":8,"options":[136,128,144,153]}]"""
                    )
                    path.contains("/rest/v1/rpc/finalize_match") -> MockResponse().setResponseCode(200).setBody(
                        """{"match_id":"m-1","winner_id":"user-1","winner_name":"Aarav","winner_score":360}"""
                    )
                    path.contains("/rest/v1/rpc/leave_or_disconnect_room") -> MockResponse().setResponseCode(200).setBody("""{}""")
                    else -> MockResponse().setResponseCode(404).setBody("""{"message":"Not found"}""")
                }
            }
        }
        server.start()

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        tracker = BackendUsageTracker(ctx)
        tracker.resetMonthlyCounters()
        client = SupabaseClient(ctx, usageTracker = tracker)
        client.clearSession()
        client.updateRuntimeConfig(server.url("/").toString().trimEnd('/'), "anon-key-test")
        backend = client
    }

    @After
    fun tearDown() {
        client.disconnectRealtime()
        server.shutdown()
    }

    @Test
    fun leaderboardTtlCacheEliminatesRedundantReadsUnder200ConcurrentRequests() = runBlocking {
        val results = (1..200).map {
            async { backend.fetchLeaderboard("all_time_xp", limit = 50) }
        }.awaitAll()

        assertTrue(results.all { it.isSuccess })
        // Within 60s TTL, only 1 (or tiny race window <= 4 on cold start) HTTP calls occur across 200 requests
        assertTrue("Expected <= 4 HTTP calls with TTL cache, got ${leaderboardCalls.get()}", leaderboardCalls.get() <= 4)
        val snap = tracker.snapshot.value
        assertTrue("Expected >= 190 cache hits, got ${snap.cacheHitsCount}", snap.cacheHitsCount >= 190)
        println("LOAD_TEST_LEADERBOARD: 200 requests -> ${leaderboardCalls.get()} HTTP reads, ${snap.cacheHitsCount} cache hits, egress=${snap.egressBytes} bytes")
    }

    @Test
    fun duplicateMatchSubmissionGuardBlocksConcurrentDoubleTap() = runBlocking {
        assertTrue(backend.signIn("load@test.com", "pass1234").isSuccess)

        val responses = (1..50).map {
            async { backend.submitMatchAnswer("match-dup-1", 0, 136, 1100L) }
        }.awaitAll()

        val successes = responses.count { it.isSuccess }
        assertEquals(1, successes)
        assertEquals(1, submitAnswerCalls.get())
        println("LOAD_TEST_DEDUP: 50 concurrent answer submissions -> $successes accepted, ${50 - successes} blocked")
    }

    @Test
    fun batchOfflineSyncCompresses200QuestionsIntoSingleRpcAndTracksUsageWarnings() = runBlocking {
        assertTrue(backend.signIn("load@test.com", "pass1234").isSuccess)
        tracker.configureThresholds(egressLimitMb = 4096, apiBudgetWarning = 50)

        val res = backend.syncOfflineBatch(deltaQuestions = 200, deltaCorrect = 180, accuracyPercent = 90, longestStreak = 12)
        assertTrue(res.isSuccess)
        assertEquals(1, syncBatchCalls.get())

        val q1 = backend.fetchMatchQuestions("m-1")
        val q2 = backend.fetchMatchQuestions("m-1") // cached
        assertTrue(q1.isSuccess && q2.isSuccess)
        assertEquals(1, tracker.snapshot.value.cacheHitsCount)

        // Verify 50 concurrent matchmaking calls complete cleanly and Realtime stays disconnected when idle
        val matches = (1..50).map {
            async { backend.joinOrCreateQuickMatch("QUICK_1V1", 1) }
        }.awaitAll()
        assertEquals(50, matches.count { it.isSuccess })
        assertFalse(backend.isRealtimeConnected.value)

        val snap = tracker.snapshot.value
        assertNotNull("Expected API budget warning after 50+ calls", snap.warningMessage)
        println("LOAD_TEST_BATCH_AND_USAGE: apiCalls=${snap.apiCallsCount}, egressBytes=${snap.egressBytes}, warning='${snap.warningMessage}'")
    }
}
