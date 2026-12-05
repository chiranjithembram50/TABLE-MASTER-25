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
import java.io.File

/**
 * Security / access-control tests for the relocated backend monitor:
 *
 *  1. A non-admin can never read admin dashboard metrics - the backend rejects the RPC, and the
 *     client surfaces that rejection instead of falling back to device-local numbers.
 *  2. The locally tracked usage counters behave as documented (they are device counters, not
 *     Supabase billing data).
 *  3. Source-level guard: "Backend Usage & Free-Plan Monitor" is gone from the normal player's
 *     Profile & Settings screen and lives in the Admin Portal screen instead.
 *  4. No service_role / secret key material is referenced anywhere in the app sources or build.
 */
class AdminAccessControlAndUsageTrackerTest {

    private lateinit var server: MockWebServer
    private lateinit var client: SupabaseClient
    private var signedInRole = "player"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/auth/v1/token") -> MockResponse().setResponseCode(200).setBody(
                        """{"access_token":"tok","refresh_token":"ref","expires_in":3600,"user":{"id":"u-1","email":"player@test.com"}}"""
                    )
                    path.contains("/rest/v1/rpc/is_current_user_admin") ->
                        MockResponse().setResponseCode(200).setBody((signedInRole == "admin").toString())
                    path.contains("/rest/v1/rpc/get_admin_dashboard_metrics") ->
                        if (signedInRole != "admin") {
                            MockResponse().setResponseCode(403).setBody(
                                """{"message":"Forbidden: Admin role required to access backend monitoring metrics"}"""
                            )
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """{"total_registered_users":7,"monthly_active_users":5,"peak_simultaneous_connections":3,"database_storage_bytes":2097152,"daily_series":[],"synced_at":"2026-12-05T09:00:00Z"}"""
                            )
                        }
                    path.contains("/rest/v1/rpc/log_telemetry_event") -> MockResponse().setResponseCode(204)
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
    fun normalPlayerIsRejectedByBackendAndReceivesNoAdminMetrics() = runBlocking {
        assertTrue(client.signIn("player@test.com", "secret123").isSuccess)
        signedInRole = "player"

        assertEquals(false, client.isCurrentUserAdmin().getOrNull())

        val metrics = client.fetchAdminDashboardMetrics(30)
        assertTrue("Backend must refuse admin metrics for a player", metrics.isFailure)
        assertNull(metrics.getOrNull())
        assertTrue(metrics.exceptionOrNull()?.message?.contains("Admin role required") == true)
    }

    @Test
    fun verifiedAdminReceivesOfficialServerMetrics() = runBlocking {
        assertTrue(client.signIn("player@test.com", "secret123").isSuccess)
        signedInRole = "admin"

        assertEquals(true, client.isCurrentUserAdmin().getOrNull())

        val metrics = client.fetchAdminDashboardMetrics(30).getOrNull()
        assertNotNull(metrics)
        assertEquals(7L, metrics?.totalRegisteredUsers)
        assertEquals(2_097_152L, metrics?.databaseStorageBytes)
    }

    @Test
    fun adminMetricsAreUnavailableForAnAnonymousUnauthenticatedDevice() = runBlocking {
        signedInRole = "admin" // even if the server would allow it, no session => no RPC call at all

        val metrics = client.fetchAdminDashboardMetrics(30)
        assertTrue(metrics.isFailure)
    }

    // ------------------------------------------------------------------
    // Locally tracked counters (device telemetry, never billing data)
    // ------------------------------------------------------------------

    @Test
    fun localCountersTrackEgressApiCallsCacheHitsAndRealtimeUsage() {
        val tracker = BackendUsageTracker(InMemoryKeyValueStore())
        tracker.resetMonthlyCounters()

        tracker.recordApiCall(2_048)
        tracker.recordApiCall(1_024, isAuth = true)
        tracker.recordCacheHit()
        tracker.recordRealtimeMessage(512)
        tracker.recordRealtimeConnectionOpened()

        val snap = tracker.snapshot.value
        assertEquals(2L, snap.apiCallsCount)
        assertEquals(1L, snap.authCallsCount)
        assertEquals(1L, snap.cacheHitsCount)
        assertEquals(1L, snap.realtimeMessagesCount)
        assertEquals(1L, snap.realtimeConnectionsOpened)
        assertEquals(1L, snap.activeRealtimeConnections)
        assertEquals(2_048L + 1_024L + 512L, snap.egressBytes)
        assertTrue(snap.monthKey.isNotBlank())
    }

    @Test
    fun activeRealtimeConnectionGaugeNeverGoesNegative() {
        val tracker = BackendUsageTracker(InMemoryKeyValueStore())
        tracker.resetMonthlyCounters()

        tracker.recordRealtimeConnectionClosed() // closed without ever opening
        assertEquals(0L, tracker.snapshot.value.activeRealtimeConnections)

        tracker.recordRealtimeConnectionOpened()
        tracker.recordRealtimeConnectionClosed()
        tracker.recordRealtimeConnectionClosed()
        assertEquals(0L, tracker.snapshot.value.activeRealtimeConnections)
        assertEquals(1L, tracker.snapshot.value.realtimeConnectionsOpened)
    }

    @Test
    fun warningThresholdsFireAndResetCountersClearsOnlyLocalCounters() {
        val tracker = BackendUsageTracker(InMemoryKeyValueStore())
        tracker.resetMonthlyCounters()
        tracker.configureThresholds(egressLimitMb = 100, apiBudgetWarning = 50)

        repeat(55) { tracker.recordApiCall(10) }
        assertNotNull("API budget warning must fire", tracker.snapshot.value.warningMessage)

        val egressBefore = tracker.snapshot.value.egressBytes
        assertTrue(egressBefore > 0L)

        tracker.resetMonthlyCounters()
        val after = tracker.snapshot.value
        assertEquals(0L, after.egressBytes)
        assertEquals(0L, after.apiCallsCount)
        assertEquals(0L, after.cacheHitsCount)
        assertEquals(0L, after.realtimeMessagesCount)
        assertEquals(0L, after.realtimeConnectionsOpened)
        assertNull(after.warningMessage)
    }

    // ------------------------------------------------------------------
    // Source-level guard for the monitor relocation
    // ------------------------------------------------------------------

    private fun sourceFile(relativePath: String): File? = listOf(
        File("app/src/main/java/$relativePath"),
        File("src/main/java/$relativePath"),
        File("../app/src/main/java/$relativePath")
    ).firstOrNull { it.exists() }

    @Test
    fun playerSideBackendConfigurationIsRemovedAndOnlyAdminsCanOverrideIt() {
        val profile = sourceFile("com/tablemaster25/app/ui/screens/ProgressShopAndSettingsScreens.kt")
        val admin = sourceFile("com/tablemaster25/app/ui/screens/AdminMonitoringScreen.kt")
        assertNotNull(profile)
        assertNotNull(admin)
        val profileSrc = profile!!.readText()
        val adminSrc = admin!!.readText()

        // Players must never be asked for a Supabase URL, anon key or backend endpoint.
        listOf(
            "Supabase Backend Configuration",
            "Supabase Project URL",
            "Supabase Anon Public Key",
            "Apply Backend Config",
            "customSupabaseUrl",
            "customSupabaseAnonKey"
        ).forEach { forbidden ->
            assertFalse(
                "Player Profile & Settings must not contain \"$forbidden\"",
                profileSrc.contains(forbidden)
            )
        }

        // The emergency override still exists, but only inside the admin-gated Admin Settings tab.
        assertTrue(adminSrc.contains("Emergency Backend Configuration"))
        assertTrue(adminSrc.contains("Supabase Project URL"))
        assertTrue(adminSrc.contains("Apply Backend Config"))
        val settingsTabIndex = adminSrc.indexOf("adminTab == TAB_SETTINGS")
        val configIndex = adminSrc.indexOf("Emergency Backend Configuration")
        assertTrue("Admin config must live in the Admin Settings tab", settingsTabIndex in 0 until configIndex)
        assertTrue(
            "Admin config must stay behind the verified admin check",
            adminSrc.contains("if (isAdmin == true && adminTab == TAB_SETTINGS)")
        )
    }

    @Test
    fun registrationMovedToItsOwnCreateYourAccountScreen() {
        val signUp = sourceFile("com/tablemaster25/app/ui/screens/CloudSignUpScreen.kt")
        val profile = sourceFile("com/tablemaster25/app/ui/screens/ProgressShopAndSettingsScreens.kt")
        assertNotNull("Registration screen must exist", signUp)
        assertNotNull(profile)
        val signUpSrc = signUp!!.readText()
        val profileSrc = profile!!.readText()

        listOf(
            "CREATE YOUR ACCOUNT",
            "Email Address",
            "Create Password",
            "Confirm Password",
            "CREATE ACCOUNT",
            "BACK TO SIGN IN",
            "confirmPasswordError",
            "registerAccount"
        ).forEach { required ->
            assertTrue("Registration screen must contain \"$required\"", signUpSrc.contains(required))
        }
        assertTrue(
            "Password visibility toggle is required",
            signUpSrc.contains("VisibilityOff") && signUpSrc.contains("passwordVisible")
        )
        assertTrue(
            "Exact confirmation wording is required",
            signUpSrc.contains("Account created successfully. Please verify your email before signing in.")
        )
        assertTrue(
            "The player card must navigate to the registration screen instead of registering inline",
            profileSrc.contains("onOpenSignUp")
        )
        assertFalse(
            "Registration must not be submitted from the Account & Sync card",
            profileSrc.contains("vm.registerAccount")
        )
        assertTrue(
            "Social sign-in must be offered on the Account & Sync screen",
            profileSrc.contains("CONTINUE WITH GOOGLE") && profileSrc.contains("CONTINUE WITH FACEBOOK")
        )
        assertTrue(
            "Cloud Account & Sync must stay optional for players",
            profileSrc.contains("Cloud Account & Sync")
        )
    }

    @Test
    fun backendUsageMonitorIsRemovedFromPlayerProfileAndPresentInAdminPortal() {
        val profile = sourceFile("com/tablemaster25/app/ui/screens/ProgressShopAndSettingsScreens.kt")
        val admin = sourceFile("com/tablemaster25/app/ui/screens/AdminMonitoringScreen.kt")
        assertNotNull("Profile & Settings source must be locatable", profile)
        assertNotNull("Admin Portal source must be locatable", admin)

        val profileSrc = profile!!.readText()
        val adminSrc = admin!!.readText()

        assertFalse(
            "Normal players must never see backend usage stats in Profile & Settings",
            profileSrc.contains("Backend Usage & Free-Plan Monitor")
        )
        assertFalse(
            "The old admin-monitor shortcut must be gone from the player screen",
            profileSrc.contains("onOpenAdminMonitor")
        )
        assertFalse(
            "Free-plan alert thresholds must not be editable by players",
            profileSrc.contains("Egress Warn (MB)")
        )
        assertTrue(
            "Cloud Account & Sync must stay optional and present for players",
            profileSrc.contains("Cloud Account & Sync")
        )

        assertTrue(adminSrc.contains("Backend Usage & Free-Plan Monitor"))
        assertTrue(adminSrc.contains("Save Alerts"))
        assertTrue(adminSrc.contains("Reset Counters"))
        assertTrue(adminSrc.contains("Egress Warn (MB)"))
        assertTrue(adminSrc.contains("realtimeConnectionsOpened"))
        assertTrue(
            "Admin screen must label device counters as non-billing data",
            adminSrc.contains("NOT official Supabase billing usage")
        )
        assertTrue(
            "Admin screen must refuse access until the backend verifies the role",
            adminSrc.contains("ACCESS DENIED") && adminSrc.contains("is_current_user_admin")
        )
    }

    @Test
    fun noServiceRoleOrSecretKeyMaterialExistsInTheAndroidApp() {
        val mainSrc = listOf(File("app/src/main"), File("src/main"), File("../app/src/main"))
            .firstOrNull { it.exists() }
        assertNotNull("app/src/main must be locatable", mainSrc)

        // Matches real key usage (identifiers / injected config), not prose that warns against it.
        val forbidden = Regex("(?i)(service_role_key|serviceRoleKey|SUPABASE_SERVICE_ROLE|service_secret_key)")
        val offenders = mainSrc!!.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { forbidden.containsMatchIn(it.readText()) }
            .map { it.path }
            .toList()
        assertTrue("service_role/secret key material found in: $offenders", offenders.isEmpty())

        val buildFile = listOf(
            File("app/build.gradle.kts"),
            File("build.gradle.kts"),
            File("../app/build.gradle.kts")
        ).firstOrNull { it.exists() && it.readText().contains("buildConfigField") }
        assertNotNull("app/build.gradle.kts must be locatable", buildFile)

        val buildSrc = buildFile!!.readText()
        val injectedFields = buildSrc.lines()
            .filter { it.contains("buildConfigField") }
            .map { it.trim() }
        assertTrue("Supabase config must be injected", injectedFields.isNotEmpty())
        // The verification-website origin is public information - it is the same HTTPS URL the
        // player sees in every account email - so it may be compiled in. Nothing else may.
        val publicFields = listOf("SUPABASE_URL", "SUPABASE_ANON_KEY", "AUTH_SITE_URL")
        injectedFields.forEach { line ->
            assertTrue(
                "Only the project URL, the PUBLIC anon key and the public verification-website URL " +
                    "may be compiled into the app: $line",
                publicFields.any { line.contains(it) }
            )
        }
        assertFalse("Build must not inject a service role key", buildSrc.contains(Regex("(?i)service_role")))
    }
}
