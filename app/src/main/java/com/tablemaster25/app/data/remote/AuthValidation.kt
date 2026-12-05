package com.tablemaster25.app.data.remote

/**
 * Pure-Kotlin validation + human friendly error mapping for the Cloud Account & Sync flows.
 *
 * Why this exists:
 *  - The Sign Up / Sign In buttons previously forwarded raw, unvalidated input straight to
 *    Supabase Auth and displayed the raw server string, so failures looked like a dead button.
 *  - Validation must run BEFORE any network call so the player gets instant, actionable feedback.
 *
 * No Android types are used here so the rules are covered by plain JVM unit tests.
 */
object AuthValidator {

    /** Supabase GoTrue default minimum password length. */
    const val MIN_PASSWORD_LENGTH = 6
    const val MAX_PASSWORD_LENGTH = 72
    const val MAX_EMAIL_LENGTH = 254

    private val EMAIL_PATTERN =
        Regex("^[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}$")

    fun isValidEmail(email: String): Boolean {
        val trimmed = email.trim()
        return trimmed.isNotEmpty() &&
            trimmed.length <= MAX_EMAIL_LENGTH &&
            !trimmed.contains(" ") &&
            EMAIL_PATTERN.matches(trimmed)
    }

    fun isValidPassword(password: String): Boolean =
        password.length in MIN_PASSWORD_LENGTH..MAX_PASSWORD_LENGTH

    /** Field level errors for a sign-up / sign-in attempt. `null` means the field is valid. */
    data class FieldErrors(
        val emailError: String? = null,
        val passwordError: String? = null
    ) {
        val isValid: Boolean get() = emailError == null && passwordError == null
    }

    fun validateEmail(email: String): String? = when {
        email.isBlank() -> "Email is required."
        email.trim().length > MAX_EMAIL_LENGTH -> "Email is too long."
        !email.trim().contains("@") -> "Enter a full email address, for example aarav@gmail.com."
        !isValidEmail(email) -> "That email address looks invalid. Please check the spelling."
        else -> null
    }

    fun validatePassword(password: String): String? = when {
        password.isEmpty() -> "Password is required."
        password.length < MIN_PASSWORD_LENGTH ->
            "Password must be at least $MIN_PASSWORD_LENGTH characters (currently ${password.length})."
        password.length > MAX_PASSWORD_LENGTH -> "Password is too long."
        else -> null
    }

    fun validateCredentials(email: String, password: String): FieldErrors = FieldErrors(
        emailError = validateEmail(email),
        passwordError = validatePassword(password)
    )

    /** Field errors for the CREATE YOUR ACCOUNT screen, including the confirm-password match. */
    data class RegistrationErrors(
        val emailError: String? = null,
        val passwordError: String? = null,
        val confirmPasswordError: String? = null
    ) {
        val isValid: Boolean get() = emailError == null && passwordError == null && confirmPasswordError == null
    }

    fun validateConfirmPassword(password: String, confirmPassword: String): String? = when {
        confirmPassword.isEmpty() -> "Please confirm your password."
        confirmPassword != password -> "Passwords do not match."
        else -> null
    }

    fun validateRegistration(
        email: String,
        password: String,
        confirmPassword: String
    ): RegistrationErrors = RegistrationErrors(
        emailError = validateEmail(email),
        // A mismatch is reported on the confirm field; the password field only reports its own rules.
        passwordError = validatePassword(password),
        confirmPasswordError = validateConfirmPassword(password, confirmPassword)
    )

    fun validateCloudEndpoint(url: String, anonKey: String): FieldErrors = FieldErrors(
        emailError = when {
            url.isBlank() -> "Supabase Project URL is required."
            !url.trim().startsWith("https://") -> "Supabase Project URL must start with https://"
            else -> null
        },
        passwordError = when {
            anonKey.isBlank() -> "Supabase anon (public) key is required."
            anonKey.trim().length < 20 -> "That anon key looks incomplete. Copy the full public key."
            else -> null
        }
    )
}

/**
 * Translates raw Supabase / network failure strings into messages a child (or parent) can act on.
 * The raw text is never shown on its own any more.
 */
object AuthErrorMapper {

    fun friendly(rawMessage: String?, httpCode: Int = 0): String {
        val raw = rawMessage.orEmpty()
        val lower = raw.lowercase()

        return when {
            raw.isBlank() && httpCode == 0 ->
                "No internet connection. Check your network and try again."
            lower.contains("invalid login credentials") || lower.contains("invalid credentials") ->
                "Incorrect email or password. Please try again."
            lower.contains("email not confirmed") ->
                "Your email address is not verified yet. Open the confirmation link we sent you, then Sign In."
            // GoTrue error codes returned by the verification / recovery endpoints. They are
            // terse machine codes, so they are translated instead of being shown verbatim.
            lower.contains("otp_expired") || lower.contains("token has expired") ||
                lower.contains("otp has expired") ->
                "This link has expired. Verification and reset links are single-use - open the newest email, or request a new link."
            lower.contains("refresh_token_already_used") || lower.contains("flow_state_already_used") ||
                lower.contains("already been used") ->
                "This link has already been used. Each verification and reset link works once - request a new one."
            lower.contains("session_expired") || lower.contains("flow_state_expired") ->
                "Your reset session expired. Request a new password reset email and open the newest link."
            lower.contains("over_email_send_rate_limit") || lower.contains("email rate limit") ->
                "Too many emails requested. Please wait a few minutes, then try again."
            lower.contains("same_password") ->
                "Your new password must be different from the current one."
            lower.contains("weak_password") ->
                "Password must be at least ${AuthValidator.MIN_PASSWORD_LENGTH} characters long."
            lower.contains("already registered") || lower.contains("already been registered") ->
                "This email is already registered. Use Sign In instead, or tap Forgot Password."
            lower.contains("password should be at least") || lower.contains("password is too weak") ->
                "Password must be at least ${AuthValidator.MIN_PASSWORD_LENGTH} characters long."
            lower.contains("unable to validate email") || lower.contains("invalid format") ||
                lower.contains("invalid email") ->
                "That email address looks invalid. Please check the spelling."
            lower.contains("rate limit") || lower.contains("security purposes") ||
                lower.contains("too many requests") ->
                "Too many attempts. Please wait about a minute and try again."
            lower.contains("new row violates row-level security") || lower.contains("row-level security") ->
                "The server blocked this request for your account's safety (Row Level Security)."
            // Administrator wording from the backend RPCs is kept verbatim - it is already clear
            // and it is what the Admin Portal ACCESS DENIED panel must show.
            lower.contains("admin role required") -> raw.trim()
            lower.contains("not authenticated") || lower.contains("jwt expired") ||
                lower.contains("invalid jwt") ->
                "Your cloud session expired. Please Sign In again."
            lower.contains("failed to connect") || lower.contains("unable to resolve host") ||
                lower.contains("unknownhost") || lower.contains("network is unreachable") ||
                lower.contains("timeout") || lower.contains("socket") ->
                "Could not reach Supabase. Check your internet connection and try again."
            lower.contains("forbidden") ->
                "Access denied by the Supabase project (403). Check the project URL and anon key."
            httpCode in 500..599 ->
                "Supabase server error ($httpCode). Your data is safe locally - please try again later."
            httpCode == 404 ->
                "Supabase endpoint not found (404). Check the Project URL in Cloud Account Connection."
            else -> {
                val trimmed = raw.trim().replace('\n', ' ')
                val shown = if (trimmed.length > 180) trimmed.take(177) + "..." else trimmed
                if (shown.isEmpty()) "Request failed. Please try again." else shown
            }
        }
    }
}
