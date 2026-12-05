package com.tablemaster25.app.ui

/** Coarse authentication status of the OPTIONAL cloud account (never blocks the player entry). */
enum class AuthStatus { CHECKING, SIGNED_OUT, SIGNED_IN }

/**
 * Snapshot of the cloud account. [isAdmin] is only ever set from the backend RPC
 * `is_current_user_admin()` (migration 005) — never from local storage, never from the
 * player name — and only counts when [roleVerified] is true, i.e. the check succeeded in
 * this session.
 */
data class AuthState(
    val status: AuthStatus = AuthStatus.CHECKING,
    val email: String = "",
    val userId: String = "",
    val isAdmin: Boolean = false,
    val roleVerified: Boolean = false,
    val backendConfigured: Boolean = true,
    val busy: Boolean = false,
    val error: String? = null,
    val notice: String? = null
) {
    /** The ONLY thing admin navigation and admin screens trust. */
    val isVerifiedAdmin: Boolean
        get() = status == AuthStatus.SIGNED_IN && roleVerified && isAdmin
}

/**
 * Pure, unit-tested decision table for the ORIGINAL player entry flow (restored from the
 * pre-change implementation):
 *
 *   start → restore local player profile (+ cloud session in the background)
 *        → first run  → WELCOME / PLAYER NAME (Onboarding)
 *        → returning  → PLAYER DASHBOARD
 *
 * Cloud authentication is optional for players (Profile & Settings → Cloud Account) and is
 * only *required* inside the Admin Portal, where the backend-verified role decides access.
 */
object NavigationPolicy {

    enum class Destination { LOADING, ONBOARDING, DASHBOARD }

    /** [ready] = local profile loaded and the background session check finished. */
    fun destinationFor(ready: Boolean, onboardingCompleted: Boolean): Destination = when {
        !ready -> Destination.LOADING
        onboardingCompleted -> Destination.DASHBOARD
        else -> Destination.ONBOARDING
    }

    /** Admin navigation/tiles/screens are shown only to backend-verified admins. */
    fun canAccessAdmin(auth: AuthState): Boolean = auth.isVerifiedAdmin

    /** Human readable reason shown on the Access-Denied screen. */
    fun adminDenialReason(auth: AuthState): String = when {
        auth.status == AuthStatus.SIGNED_OUT -> "Sign in inside the Admin Portal with an authorized admin account."
        auth.status == AuthStatus.SIGNED_IN && !auth.roleVerified -> "Admin role could not be verified with the backend. Check your connection and retry."
        else -> "This account does not have the admin role. Admin features are restricted to authorized administrators."
    }
}
