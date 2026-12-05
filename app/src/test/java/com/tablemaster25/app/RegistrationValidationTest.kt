package com.tablemaster25.app

import com.tablemaster25.app.data.remote.AuthValidator
import org.junit.Assert.*
import org.junit.Test

/**
 * Validation for the CREATE YOUR ACCOUNT screen. Every rule runs before a request is sent, so an
 * invalid form answers instantly instead of looking like a dead button.
 */
class RegistrationValidationTest {

    @Test
    fun matchingValidRegistrationProducesNoErrors() {
        val errors = AuthValidator.validateRegistration("aarav@gmail.com", "secret123", "secret123")
        assertTrue(errors.isValid)
        assertNull(errors.emailError)
        assertNull(errors.passwordError)
        assertNull(errors.confirmPasswordError)
    }

    @Test
    fun emptyFieldsAreAllReportedAtOnce() {
        val errors = AuthValidator.validateRegistration("", "", "")
        assertFalse(errors.isValid)
        assertEquals("Email is required.", errors.emailError)
        assertEquals("Password is required.", errors.passwordError)
        assertEquals("Please confirm your password.", errors.confirmPasswordError)
    }

    @Test
    fun invalidEmailFormatsAreRejected() {
        listOf("aarav", "aarav@", "@gmail.com", "aarav@github", "aarav @gmail.com").forEach { bad ->
            val errors = AuthValidator.validateRegistration(bad, "secret123", "secret123")
            assertFalse("'$bad' must be rejected", errors.isValid)
            assertNotNull(errors.emailError)
            assertNull(errors.passwordError)
            assertNull(errors.confirmPasswordError)
        }
    }

    @Test
    fun mismatchedConfirmationIsReportedOnTheConfirmField() {
        val errors = AuthValidator.validateRegistration("aarav@gmail.com", "secret123", "secret124")
        assertFalse(errors.isValid)
        assertNull("The password itself is valid", errors.passwordError)
        assertEquals("Passwords do not match.", errors.confirmPasswordError)
    }

    @Test
    fun confirmationIsCaseAndSpaceSensitive() {
        assertEquals(
            "Passwords do not match.",
            AuthValidator.validateConfirmPassword("Secret123", "secret123")
        )
        assertEquals(
            "Passwords do not match.",
            AuthValidator.validateConfirmPassword("secret123", "secret123 ")
        )
        assertNull(AuthValidator.validateConfirmPassword("secret123", "secret123"))
    }

    @Test
    fun shortPasswordIsRejectedWithItsLength() {
        val errors = AuthValidator.validateRegistration("aarav@gmail.com", "12345", "12345")
        assertFalse(errors.isValid)
        assertEquals("Password must be at least 6 characters (currently 5).", errors.passwordError)
        assertNull("Matching confirmation is not a second error", errors.confirmPasswordError)
    }

    @Test
    fun passwordAtTheSupabaseDefaultMinimumIsAccepted() {
        assertEquals(6, AuthValidator.MIN_PASSWORD_LENGTH)
        val errors = AuthValidator.validateRegistration("aarav@gmail.com", "secret", "secret")
        assertTrue(errors.isValid)
    }

    @Test
    fun overlongPasswordIsRejected() {
        val long = "a".repeat(AuthValidator.MAX_PASSWORD_LENGTH + 1)
        val errors = AuthValidator.validateRegistration("aarav@gmail.com", long, long)
        assertFalse(errors.isValid)
        assertEquals("Password is too long.", errors.passwordError)
    }

    @Test
    fun signInValidationStillIgnoresTheConfirmField() {
        // The Account & Sync card only has email + password.
        val errors = AuthValidator.validateCredentials("aarav@gmail.com", "secret123")
        assertTrue(errors.isValid)
        val bad = AuthValidator.validateCredentials("aarav@gmail.com", "123")
        assertFalse(bad.isValid)
        assertNotNull(bad.passwordError)
    }
}
