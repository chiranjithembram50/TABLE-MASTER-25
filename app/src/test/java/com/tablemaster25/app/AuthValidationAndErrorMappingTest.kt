package com.tablemaster25.app

import com.tablemaster25.app.data.remote.AuthErrorMapper
import com.tablemaster25.app.data.remote.AuthValidator
import org.junit.Assert.*
import org.junit.Test

/**
 * Field validation runs BEFORE any network request, which is what makes the Sign Up button feel
 * responsive: an invalid form now answers instantly instead of silently doing nothing.
 */
class AuthValidationAndErrorMappingTest {

    @Test
    fun validCredentialsProduceNoFieldErrors() {
        val errors = AuthValidator.validateCredentials("aarav@gmail.com", "secret123")
        assertTrue(errors.isValid)
        assertNull(errors.emailError)
        assertNull(errors.passwordError)
    }

    @Test
    fun blankEmailIsRejectedBeforeAnyNetworkCall() {
        val errors = AuthValidator.validateCredentials("   ", "secret123")
        assertFalse(errors.isValid)
        assertEquals("Email is required.", errors.emailError)
    }

    @Test
    fun malformedEmailsAreRejected() {
        listOf("aarav", "aarav@", "@gmail.com", "aarav@github", "aarav @gmail.com", "aarav@@gmail.com")
            .forEach { bad ->
                assertFalse("Expected '$bad' to be invalid", AuthValidator.isValidEmail(bad))
                assertNotNull(AuthValidator.validateEmail(bad))
            }
    }

    @Test
    fun realisticEmailsAreAccepted() {
        listOf(
            "aarav@gmail.com",
            "ananya.das+tm25@yahoo.co.in",
            "parent_1@outlook.com",
            "kid@school.edu"
        ).forEach { good ->
            assertTrue("Expected '$good' to be valid", AuthValidator.isValidEmail(good))
        }
    }

    @Test
    fun shortPasswordsAreRejectedWithLengthFeedback() {
        val errors = AuthValidator.validateCredentials("aarav@gmail.com", "123")
        assertFalse(errors.isValid)
        assertEquals("Password must be at least 6 characters (currently 3).", errors.passwordError)
    }

    @Test
    fun emptyPasswordIsRejected() {
        assertEquals("Password is required.", AuthValidator.validatePassword(""))
    }

    @Test
    fun sixCharacterPasswordIsAccepted() {
        assertTrue(AuthValidator.isValidPassword("secret"))
        assertNull(AuthValidator.validatePassword("secret"))
    }

    @Test
    fun cloudEndpointValidationRequiresHttpsUrlAndAnonKey() {
        val bad = AuthValidator.validateCloudEndpoint("http://insecure.supabase.co", "")
        assertFalse(bad.isValid)
        assertEquals("Supabase Project URL must start with https://", bad.emailError)
        assertEquals("Supabase anon (public) key is required.", bad.passwordError)

        val good = AuthValidator.validateCloudEndpoint(
            "https://abcdefgh.supabase.co",
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.public-anon-key"
        )
        assertTrue(good.isValid)
    }

    // ------------------------------------------------------------------
    // Error mapping - raw Supabase strings must never reach a child as-is
    // ------------------------------------------------------------------

    @Test
    fun invalidCredentialsAreMappedToActionableText() {
        assertEquals(
            "Incorrect email or password. Please try again.",
            AuthErrorMapper.friendly("Invalid login credentials")
        )
    }

    @Test
    fun unconfirmedEmailIsMappedToVerificationInstructions() {
        assertEquals(
            "Your email address is not verified yet. Open the confirmation link we sent you, then Sign In.",
            AuthErrorMapper.friendly("Email not confirmed")
        )
    }

    @Test
    fun rateLimitBecomesWaitAndRetryAdvice() {
        val friendly = AuthErrorMapper.friendly(
            "For security purposes, you can only request this after 60 seconds."
        )
        assertTrue(friendly.contains("Too many attempts"))
    }

    @Test
    fun expiredSessionBecomesSignInAgainAdvice() {
        assertEquals(
            "Your cloud session expired. Please Sign In again.",
            AuthErrorMapper.friendly("JWT expired")
        )
    }

    @Test
    fun rlsViolationIsExplainedWithoutLeakingSql() {
        val friendly = AuthErrorMapper.friendly("new row violates row-level security policy for table users")
        assertTrue(friendly.contains("Row Level Security"))
    }

    @Test
    fun serverErrorsAndBlankMessagesFallBackToSafeText() {
        assertTrue(AuthErrorMapper.friendly("Internal Server Error", 500).contains("Supabase server error (500)"))
        assertEquals("No internet connection. Check your network and try again.", AuthErrorMapper.friendly(null))
        assertEquals("Request failed. Please try again.", AuthErrorMapper.friendly("", 418))
    }

    @Test
    fun adminForbiddenMessageIsPreservedForAdministrators() {
        // The admin monitor still needs the precise backend wording for the ACCESS DENIED panel.
        val raw = "Forbidden: Admin role required to access backend monitoring metrics"
        assertEquals(raw, AuthErrorMapper.friendly(raw))
    }
}
