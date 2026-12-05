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
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.AuthStatus
import com.tablemaster25.app.ui.components.MathyMood
import com.tablemaster25.app.ui.components.MathyRobotAvatar

/**
 * Mandatory entry gate: every install starts here unless a valid Supabase session is restored.
 * Login / Register only — there is deliberately NO field for a backend URL or API key;
 * the backend endpoint is baked into the APK at build time from GitHub Actions secrets.
 */
@Composable
fun AuthScreen(vm: AppViewModel) {
    val auth by vm.authState.collectAsState()
    var mode by remember { mutableIntStateOf(0) } // 0 = log in, 1 = register
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf<String?>(null) }

    val busy = auth.busy || auth.status == AuthStatus.CHECKING

    fun submit() {
        localError = null
        vm.clearAuthMessages()
        val trimmedEmail = email.trim()
        if (!trimmedEmail.contains('@') || !trimmedEmail.contains('.')) {
            localError = "Please enter a valid email address."
            return
        }
        if (password.length < 6) {
            localError = "Password must be at least 6 characters."
            return
        }
        if (mode == 1 && password != confirm) {
            localError = "Passwords do not match."
            return
        }
        if (mode == 0) vm.signIn(trimmedEmail, password) else vm.signUp(trimmedEmail, password)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF0D132B), Color(0xFF1A2552), Color(0xFF0D132B))
                )
            )
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(24.dp))
        MathyRobotAvatar(
            mood = if (auth.error != null) MathyMood.THINKING else MathyMood.HAPPY,
            size = 104.dp
        )
        Spacer(Modifier.height(12.dp))
        Text("TABLE MASTER 25", fontSize = 26.sp, fontWeight = FontWeight.ExtraBold, color = Color(0xFF4CC9F0))
        Text(
            text = if (mode == 0) "Welcome back! Log in to keep playing." else "Create your player account and start playing.",
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = Color(0xFFFFD166)
        )
        Spacer(Modifier.height(18.dp))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            TabRow(selectedTabIndex = mode) {
                Tab(
                    selected = mode == 0,
                    onClick = { mode = 0; localError = null; vm.clearAuthMessages() },
                    text = { Text("Log In") }
                )
                Tab(
                    selected = mode == 1,
                    onClick = { mode = 1; localError = null; vm.clearAuthMessages() },
                    text = { Text("Register") }
                )
            }

            if (busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            OutlinedTextField(
                value = email,
                onValueChange = { email = it },
                label = { Text("Email") },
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
            if (mode == 1) {
                OutlinedTextField(
                    value = confirm,
                    onValueChange = { confirm = it },
                    label = { Text("Confirm Password") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            localError?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
            auth.error?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
            auth.notice?.let { Text(it, color = Color(0xFF06D6A0), fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }

            Button(
                onClick = { submit() },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF06D6A0), contentColor = Color(0xFF051B14))
            ) {
                Text(if (mode == 0) "LOG IN" else "CREATE ACCOUNT", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
            }

            if (mode == 0) {
                TextButton(
                    onClick = { localError = null; vm.clearAuthMessages(); vm.recoverPassword(email) },
                    enabled = email.isNotBlank() && !busy
                ) {
                    Text("Forgot password?", fontSize = 12.sp)
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        Text(
            text = "Connected to the TABLE MASTER 25 cloud • Progress, achievements & multiplayer sync automatically",
            fontSize = 11.sp,
            color = Color.White.copy(alpha = 0.7f)
        )
    }
}

/** Shown while the persisted session is being restored and the role verified. */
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
            Spacer(Modifier.height(10.dp))
            Text("Connecting to your account…", fontSize = 12.sp, color = Color(0xFFFFD166))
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
