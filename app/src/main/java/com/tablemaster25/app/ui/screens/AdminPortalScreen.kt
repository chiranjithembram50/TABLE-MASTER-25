package com.tablemaster25.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tablemaster25.app.data.remote.BackendDiagnostics
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.AuthState
import com.tablemaster25.app.ui.AuthStatus
import com.tablemaster25.app.ui.MainUiState
import com.tablemaster25.app.ui.NavigationPolicy
import com.tablemaster25.app.ui.components.GameTopBar
import com.tablemaster25.app.ui.components.MathyMood
import com.tablemaster25.app.ui.components.MathyRobotAvatar
import kotlinx.coroutines.launch

/**
 * ADMIN PORTAL — the only place in the app where an email/password sign-in is asked for.
 *
 * Players never see this flow: the app opens straight into the original welcome / player-name
 * screen and the player dashboard. The portal is reached from a discreet entry in
 * Profile & Settings. Access is decided ONLY by the backend (`is_current_user_admin()` RPC);
 * the player name or any local setting can never grant admin.
 */
@Composable
fun AdminPortalScreen(
    state: MainUiState,
    auth: AuthState,
    vm: AppViewModel,
    onOpenAdminDashboard: () -> Unit,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf<String?>(null) }
    var connectionStatus by remember { mutableStateOf<String?>(null) }

    val busy = auth.busy || auth.status == AuthStatus.CHECKING

    // As soon as the backend confirms the admin role, continue into the dashboard.
    LaunchedEffect(auth.isVerifiedAdmin) {
        if (auth.isVerifiedAdmin) onOpenAdminDashboard()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
    ) {
        GameTopBar(title = "Admin Portal", onBack = onBack)

        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            MathyRobotAvatar(
                mood = if (auth.isVerifiedAdmin) MathyMood.CELEBRATE else MathyMood.BOSS_ALERT,
                skinId = state.profile.robotSkinId,
                size = 96.dp
            )

            when {
                // ---- Already verified admin ------------------------------------------------------
                auth.isVerifiedAdmin -> {
                    Card(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Admin role verified by the backend", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, color = Color(0xFF06D6A0))
                            Text("Signed in as ${auth.email}", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Button(onClick = onOpenAdminDashboard, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                                Text("OPEN ADMIN DASHBOARD", fontWeight = FontWeight.ExtraBold)
                            }
                            OutlinedButton(onClick = { vm.signOut() }, modifier = Modifier.fillMaxWidth()) {
                                Text("Sign out", color = Color(0xFFFF6B6B))
                            }
                        }
                    }
                }

                // ---- Session check in progress ---------------------------------------------------
                auth.status == AuthStatus.CHECKING -> {
                    CircularProgressIndicator()
                    Text("Checking account…", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                // ---- Signed in, but the backend did not confirm the admin role ------------------
                auth.status == AuthStatus.SIGNED_IN -> {
                    AccessDeniedCard(
                        title = if (auth.roleVerified) "Not an admin account" else "Admin role not verified",
                        reason = NavigationPolicy.adminDenialReason(auth),
                        signedInAs = auth.email,
                        onRetry = { vm.verifyRole() },
                        onSignOut = { vm.signOut() }
                    )
                }

                // ---- Not signed in: admin authentication ----------------------------------------
                else -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(22.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Restricted to authorized administrators", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                        Text(
                            "Sign in with the TABLE MASTER 25 admin account. The role is verified against the backend — " +
                                "players cannot access this area, and a player name never grants admin.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(
                            value = email,
                            onValueChange = { email = it },
                            label = { Text("Admin Email") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text("Password") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth()
                        )
                        localError?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                        auth.error?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                        auth.notice?.let { Text(it, color = Color(0xFF06D6A0), fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                        Button(
                            onClick = {
                                localError = null
                                vm.clearAuthMessages()
                                if (!email.trim().contains('@')) {
                                    localError = "Please enter the admin email address."
                                } else if (password.isBlank()) {
                                    localError = "Please enter the password."
                                } else {
                                    vm.signIn(email.trim(), password)
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth().height(52.dp),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Text("ADMIN SIGN IN", fontWeight = FontWeight.ExtraBold)
                        }
                        TextButton(
                            onClick = { vm.clearAuthMessages(); vm.recoverPassword(email) },
                            enabled = email.isNotBlank() && !busy
                        ) { Text("Forgot password?", fontSize = 12.sp) }
                    }
                }
            }

            // ---- Backend connection status (no secrets shown) -----------------------------------
            Card(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Backend Connection Status", fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                    Text(
                        text = if (vm.repo.backend.isConfigured) "Backend configured in this build (project root URL baked in)."
                        else "This build has no backend configuration — install the official APK.",
                        fontSize = 12.sp,
                        color = if (vm.repo.backend.isConfigured) MaterialTheme.colorScheme.onSurfaceVariant else Color(0xFFFF6B6B)
                    )
                    TextButton(onClick = {
                        scope.launch {
                            connectionStatus = "Testing…"
                            connectionStatus = vm.repo.backend.backendHealthCheck()
                                .fold(
                                    onSuccess = { "Auth service reachable (GET /auth/v1/health -> 200): ${it.take(120)}" },
                                    onFailure = { err ->
                                        // Scrubbed diagnostics line (method + endpoint path + HTTP code + message); never the raw exception text.
                                        val last = BackendDiagnostics.recent.value.lastOrNull()
                                        "Auth service NOT reachable: " + (
                                            last?.let { "${it.method} ${it.endpoint} -> HTTP ${it.httpCode}: ${it.message}" }
                                                ?: err.javaClass.simpleName
                                            )
                                    }
                                )
                        }
                    }) { Text("Test connection (GET /auth/v1/health)") }
                    connectionStatus?.let { Text(it, fontSize = 12.sp) }
                }
            }
        }
    }
}

@Composable
private fun AccessDeniedCard(
    title: String,
    reason: String,
    signedInAs: String,
    onRetry: () -> Unit,
    onSignOut: () -> Unit
) {
    Card(shape = RoundedCornerShape(20.dp)) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("🔒 $title", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, color = Color(0xFFFF6B6B))
            Text(reason, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (signedInAs.isNotBlank()) {
                Text("Signed in as $signedInAs", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onRetry) { Text("Re-check role") }
                Button(onClick = onSignOut) { Text("Sign out & use admin account") }
            }
        }
    }
}

/** Shown while the local profile is loaded and the cloud session (if any) is restored. */
@Composable
fun LoadingScreen() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF0D132B), Color(0xFF1A2552), Color(0xFF0D132B)))),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            MathyRobotAvatar(mood = MathyMood.HAPPY, size = 96.dp)
            Spacer(Modifier.height(16.dp))
            Text("TABLE MASTER 25", fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, color = Color(0xFF4CC9F0))
            Spacer(Modifier.height(14.dp))
            CircularProgressIndicator(color = Color(0xFF06D6A0))
        }
    }
}

/** Rendered instead of any admin screen when the backend has not verified the admin role. */
@Composable
fun AccessDeniedScreen(reason: String, onBack: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(48.dp))
        MathyRobotAvatar(mood = MathyMood.BOSS_ALERT, size = 110.dp)
        Spacer(Modifier.height(16.dp))
        Text("🔒 Admin access only", fontWeight = FontWeight.ExtraBold, fontSize = 20.sp)
        Spacer(Modifier.height(8.dp))
        Text(
            text = reason,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 32.dp)
        )
        Spacer(Modifier.height(20.dp))
        Button(onClick = onBack) { Text("Back to Player Dashboard") }
    }
}
