package com.tablemaster25.app.ui

/** Coarse authentication status used for role-based navigation. */
enum class AuthStatus { CHECKING, SIGNED_OUT, SIGNED_IN }

/**
 * Snapshot of the signed-in account. [isAdmin] is only ever set from the backend
 * RPC `is_current_user_admin()` (migration 005) — never from local storage — and
 * only counts when [roleVerified] is true, i.e. the check succeeded in this session.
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
 * Pure, unit-tested decision table for the application flow:
 *
 *   start → init Supabase → session? ─ no → LOGIN / REGISTER
 *                                 └ yes → verify backend role ─ admin → ADMIN-capable dashboard
 *                                                                     └ player → player dashboard
 */
object NavigationPolicy {

    enum class Destination { LOADING, AUTH, ONBOARDING, DASHBOARD }

    fun destinationFor(status: AuthStatus, onboardingCompleted: Boolean): Destination = when (status) {
        AuthStatus.CHECKING -> Destination.LOADING
        AuthStatus.SIGNED_OUT -> Destination.AUTH
        AuthStatus.SIGNED_IN -> if (onboardingCompleted) Destination.DASHBOARD else Destination.ONBOARDING
    }

    /** Admin navigation/tiles/screens are shown only to backend-verified admins. */
    fun canAccessAdmin(auth: AuthState): Boolean = auth.isVerifiedAdmin

    /** Human readable reason shown on the Access-Denied screen. */
    fun adminDenialReason(auth: AuthState): String = when {
        auth.status == AuthStatus.SIGNED_OUT -> "Sign in with an authorized admin account to open the admin panel."
        auth.status == AuthStatus.SIGNED_IN && !auth.roleVerified -> "Admin role could not be verified with the backend. Check your connection and retry."
        else -> "This account does not have the admin role. Admin features are restricted to authorized administrators."
    }
}
