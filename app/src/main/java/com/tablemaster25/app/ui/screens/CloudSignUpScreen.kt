package com.tablemaster25.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MarkEmailRead
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tablemaster25.app.data.remote.AuthValidator
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.components.GameTopBar
import com.tablemaster25.app.ui.components.MathyBanner
import com.tablemaster25.app.ui.components.MathyMood

/**
 * CREATE YOUR ACCOUNT — the dedicated registration screen.
 *
 * Registration fields no longer live inside the Account & Sync card. This screen keeps the same
 * visual language as the rest of the app (surface cards, 20dp rounded corners, theme colours) and
 * reports only what Supabase actually answered:
 *  - email confirmation required  -> "Account created successfully. Please verify your email
 *    before signing in." (never presented as a signed-in account),
 *  - valid session returned       -> registration succeeded and the player is signed in,
 *  - duplicate email / weak password / offline -> an understandable inline error.
 */
@Composable
fun CloudSignUpScreen(
    vm: AppViewModel,
    onBackToSignIn: () -> Unit
) {
    val auth by vm.cloudAuth.collectAsState()

    var email by remember(auth.email) { mutableStateOf(auth.email) }
    var password by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var confirmVisible by remember { mutableStateOf(false) }

    val busy = auth.busy && auth.busyLabel == "Create Account"
    val emailError = auth.emailError
    val passwordError = auth.passwordError
    val confirmError = auth.confirmPasswordError
    val visualTransformation: VisualTransformation =
        if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation()
    val confirmTransformation: VisualTransformation =
        if (confirmVisible) VisualTransformation.None else PasswordVisualTransformation()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        GameTopBar(title = "CREATE YOUR ACCOUNT", onBack = onBackToSignIn)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Card(shape = RoundedCornerShape(20.dp)) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Create your cloud account",
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 16.sp,
                            modifier = Modifier.weight(1f)
                        )
                        if (auth.busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    Text(
                        "Optional. You can keep playing with just your player name — an account is " +
                            "only needed for cloud sync, cross-device restore, online multiplayer and " +
                            "authenticated leaderboards.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OutlinedTextField(
                        value = email,
                        onValueChange = {
                            email = it
                            if (auth.emailError != null) vm.clearAuthFeedback()
                        },
                        label = { Text("Email Address") },
                        singleLine = true,
                        isError = emailError != null,
                        supportingText = if (emailError != null) {
                            { Text(emailError, color = Color(0xFFFF6B6B), fontSize = 11.sp) }
                        } else {
                            null
                        },
                        enabled = !auth.busy,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = password,
                        onValueChange = {
                            password = it
                            if (auth.passwordError != null || auth.confirmPasswordError != null) vm.clearAuthFeedback()
                        },
                        label = { Text("Create Password") },
                        singleLine = true,
                        visualTransformation = visualTransformation,
                        isError = passwordError != null,
                        supportingText = {
                            Text(
                                passwordError ?: "At least ${AuthValidator.MIN_PASSWORD_LENGTH} characters " +
                                    "(the minimum configured for this Supabase project).",
                                color = if (passwordError != null) Color(0xFFFF6B6B) else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.sp
                            )
                        },
                        trailingIcon = {
                            IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                Icon(
                                    if (passwordVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (passwordVisible) "Hide password" else "Show password"
                                )
                            }
                        },
                        enabled = !auth.busy,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = confirmPassword,
                        onValueChange = {
                            confirmPassword = it
                            if (auth.confirmPasswordError != null) vm.clearAuthFeedback()
                        },
                        label = { Text("Confirm Password") },
                        singleLine = true,
                        visualTransformation = confirmTransformation,
                        isError = confirmError != null,
                        supportingText = if (confirmError != null) {
                            { Text(confirmError, color = Color(0xFFFF6B6B), fontSize = 11.sp) }
                        } else {
                            null
                        },
                        trailingIcon = {
                            IconButton(onClick = { confirmVisible = !confirmVisible }) {
                                Icon(
                                    if (confirmVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (confirmVisible) "Hide password" else "Show password"
                                )
                            }
                        },
                        enabled = !auth.busy,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Button(
                        // Taps are ignored by the ViewModel while a request is in flight, so a
                        // double tap can never create two accounts.
                        onClick = { vm.registerAccount(email, password, confirmPassword) },
                        enabled = !auth.busy,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (busy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary
                                )
                                Text("Creating account…", fontWeight = FontWeight.ExtraBold)
                            } else {
                                Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                                Text("CREATE ACCOUNT", fontWeight = FontWeight.ExtraBold)
                            }
                        }
                    }

                    OutlinedButton(
                        onClick = onBackToSignIn,
                        enabled = !auth.busy,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("BACK TO SIGN IN", fontWeight = FontWeight.Bold) }

                    auth.message?.let { msg ->
                        Text(
                            msg,
                            fontSize = 12.sp,
                            color = Color(0xFF06D6A0),
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    auth.error?.let { err ->
                        Text(
                            err,
                            fontSize = 12.sp,
                            color = Color(0xFFFF6B6B),
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            // ------------------------------------------------------------------
            // Verification states. Registration is only ever reported from what
            // Supabase really answered, and the pending state offers a resend that
            // is rate limited by Supabase itself.
            // ------------------------------------------------------------------
            if (auth.emailVerified && !auth.signedIn) {
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Icons.Default.VerifiedUser,
                                contentDescription = null,
                                tint = Color(0xFF06D6A0),
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                "EMAIL VERIFIED SUCCESSFULLY",
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 14.sp,
                                color = Color(0xFF06D6A0)
                            )
                        }
                        Text(
                            "Your TABLE MASTER 25 account is now ready. Sign in with your email and " +
                                "password to activate cloud sync.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(
                            onClick = onBackToSignIn,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("SIGN IN NOW", fontWeight = FontWeight.ExtraBold) }
                    }
                }
            } else if (auth.registrationSucceeded) {
                val pending = auth.emailVerificationRequired
                val resending = auth.busy && auth.busyLabel == "Resend Verification Email"
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                if (pending) Icons.Default.MarkEmailRead else Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = if (pending) Color(0xFFFFD166) else Color(0xFF06D6A0),
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                if (pending) "VERIFY YOUR EMAIL" else "You are signed in",
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 14.sp,
                                color = if (pending) Color(0xFFFFD166) else Color(0xFF06D6A0)
                            )
                        }
                        if (pending) {
                            // Required verification-pending wording, always shown while the
                            // confirmation link has not been opened yet.
                            Text(
                                "Please check your email to verify your TABLE MASTER 25 account.",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Text(
                            auth.message ?: if (pending) {
                                "Account created successfully. Please verify your email before signing in."
                            } else {
                                "Registration complete. Cloud sync is active for this device."
                            },
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (pending) {
                            val pendingEmail = auth.email.ifBlank { email }
                            if (pendingEmail.isNotBlank()) {
                                Text(
                                    "Sent to $pendingEmail. The button in that email opens the TABLE MASTER 25 " +
                                        "verification page - no other website is involved.",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Text(
                                "Can't find it? Check Spam or Promotions. The link works once and expires " +
                                    "24 hours after it was sent.",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = { vm.resendVerificationEmail(pendingEmail) },
                                enabled = !auth.busy && pendingEmail.isNotBlank(),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (resending) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.onPrimary
                                        )
                                        Text("SENDING…", fontWeight = FontWeight.ExtraBold)
                                    } else {
                                        Icon(
                                            Icons.Default.Send,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Text("RESEND VERIFICATION EMAIL", fontWeight = FontWeight.ExtraBold)
                                    }
                                }
                            }
                        }
                        OutlinedButton(
                            onClick = onBackToSignIn,
                            enabled = !auth.busy,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                if (pending) "RETURN TO SIGN IN" else "CONTINUE",
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            } else {
                MathyBanner(
                    message = "I never pretend a sign-up worked! I only show success when Supabase really " +
                        "created your account.",
                    mood = MathyMood.HAPPY
                )
            }
        }
    }
}
