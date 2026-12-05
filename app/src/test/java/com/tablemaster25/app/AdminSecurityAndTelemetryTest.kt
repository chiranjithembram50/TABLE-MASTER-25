package com.tablemaster25.app

import com.tablemaster25.app.data.remote.BackendUsageTracker
import com.tablemaster25.app.data.remote.InMemoryKeyValueStore
import com.tablemaster25.app.data.remote.SupabaseClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class AdminSecurityAndTelemetryTest {

    private lateinit var server: MockWebServer
    private lateinit var client: SupabaseClient
    private var currentRole = "player"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("/auth/v1/token") -> MockResponse().setResponseCode(200).setBody(
                        """{"access_token":"jwt_tok","refresh_token":"ref","expires_in":3600,"user":{"id":"u-1","email":"admin@test.com"}}"""
                    )
                    path.contains("/rest/v1/rpc/is_current_user_admin") -> {
                        val isAdmin = currentRole == "admin"
                        MockResponse().setResponseCode(200).setBody(isAdmin.toString())
                    }
                    path.contains("/rest/v1/rpc/get_admin_dashboard_metrics") -> {
                        if (currentRole != "admin") {
                            MockResponse().setResponseCode(403).setBody("""{"message":"Forbidden: Admin role required to access backend monitoring metrics"}""")
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """{"total_registered_users":42,"daily_active_users":12,"monthly_active_users":35,"currently_online_users":6,"active_multiplayer_matches":2,"peak_simultaneous_connections":14,"database_storage_bytes":10485760,"failed_matchmaking_requests":1,"authentication_failures":2,"database_errors":0,"daily_series":[{"date":"12-05","dau":12,"matches":5,"failures":1}],"synced_at":"2026-12-05T10:00:00Z"}"""
                            )
                        }
                    }
                    path.contains("/rest/v1/rpc/log_telemetry_event") -> MockResponse().setResponseCode(204).setBody("")
                    else -> MockResponse().setResponseCode(404).setBody("""{"message":"Not found"}""")
                }
            }
        }
        server.start()
        client = SupabaseClient(
            sessionStore = InMemoryKeyValueStore(),
            usageTracker = BackendUsageTracker(InMemoryKeyValueStore())
        )
        client.clearSession()
        client.updateRuntimeConfig(server.url("/").toString().trimEnd('/'), "anon-key-test")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun nonAdminUserIsBlockedFromAdminDashboardMetrics() = runBlocking {
        assertTrue(client.signIn("admin@test.com", "secret").isSuccess)
        currentRole = "player"

        val adminCheck = client.isCurrentUserAdmin()
        assertEquals(false, adminCheck.getOrNull())

        val metrics = client.fetchAdminDashboardMetrics(30)
        assertTrue("Non-admin must receive failure", metrics.isFailure)
        assertTrue(metrics.exceptionOrNull()?.message?.contains("Admin role required") == true)
    }

    @Test
    fun adminUserReceivesVerifiedMetricsAndDailySeries() = runBlocking {
        assertTrue(client.signIn("admin@test.com", "secret").isSuccess)
        currentRole = "admin"

        val adminCheck = client.isCurrentUserAdmin()
        assertEquals(true, adminCheck.getOrNull())

        val metrics = client.fetchAdminDashboardMetrics(30).getOrNull()
        assertNotNull(metrics)
        assertEquals(42L, metrics?.totalRegisteredUsers)
        assertEquals(10_485_760L, metrics?.databaseStorageBytes)
        assertEquals(1, metrics?.dailySeries?.size)
        assertEquals("12-05", metrics?.dailySeries?.first()?.date)
    }
}
