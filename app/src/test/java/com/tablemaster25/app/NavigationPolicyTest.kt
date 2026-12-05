package com.tablemaster25.app

import com.tablemaster25.app.ui.AuthState
import com.tablemaster25.app.ui.AuthStatus
import com.tablemaster25.app.ui.NavigationPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ORIGINAL player entry flow (restored from git history) — no login gate:
 *   start → LOADING (local profile + background session restore) → ONBOARDING | DASHBOARD
 * Admin access is granted only when the backend verified the role in this session
 * (checked exclusively inside the Admin Portal; the player name never grants admin).
 */
class NavigationPolicyTest {

    @Test
    fun appAlwaysOpensOnPlayerEntryNeverOnLogin() {
        // First run → Onboarding (player name); returning player → Dashboard. Never a login gate.
        assertEquals(NavigationPolicy.Destination.ONBOARDING, NavigationPolicy.destinationFor(ready = true, onboardingCompleted = false))
        assertEquals(NavigationPolicy.Destination.DASHBOARD, NavigationPolicy.destinationFor(ready = true, onboardingCompleted = true))
    }

    @Test
    fun loadingUntilLocalProfileAndSessionCheckFinished() {
        assertEquals(NavigationPolicy.Destination.LOADING, NavigationPolicy.destinationFor(ready = false, onboardingCompleted = false))
        assertEquals(NavigationPolicy.Destination.LOADING, NavigationPolicy.destinationFor(ready = false, onboardingCompleted = true))
    }

    @Test
    fun adminNavigationRequiresBackendVerifiedAdminRole() {
        val verifiedAdmin = AuthState(status = AuthStatus.SIGNED_IN, email = "admin@test.com", isAdmin = true, roleVerified = true)
        val unverifiedAdminFlag = AuthState(status = AuthStatus.SIGNED_IN, email = "admin@test.com", isAdmin = true, roleVerified = false)
        val verifiedPlayer = AuthState(status = AuthStatus.SIGNED_IN, email = "player@test.com", isAdmin = false, roleVerified = true)
        val signedOut = AuthState(status = AuthStatus.SIGNED_OUT, isAdmin = true, roleVerified = true)

        assertTrue(NavigationPolicy.canAccessAdmin(verifiedAdmin))
        assertFalse("A role that could not be verified against the backend must never unlock admin UI", NavigationPolicy.canAccessAdmin(unverifiedAdminFlag))
        assertFalse(NavigationPolicy.canAccessAdmin(verifiedPlayer))
        assertFalse("Local admin flag without a session must never unlock admin UI", NavigationPolicy.canAccessAdmin(signedOut))
    }

    @Test
    fun denialReasonsExplainWhyAdminIsBlocked() {
        val player = AuthState(status = AuthStatus.SIGNED_IN, isAdmin = false, roleVerified = true)
        val offline = AuthState(status = AuthStatus.SIGNED_IN, isAdmin = false, roleVerified = false)
        val signedOut = AuthState(status = AuthStatus.SIGNED_OUT)

        assertTrue(NavigationPolicy.adminDenialReason(player).contains("admin role"))
        assertTrue(NavigationPolicy.adminDenialReason(offline).contains("could not be verified"))
        assertTrue(NavigationPolicy.adminDenialReason(signedOut).contains("Sign in"))
    }
}
