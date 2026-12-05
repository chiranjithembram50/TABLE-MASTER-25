package com.tablemaster25.app

import com.tablemaster25.app.data.remote.BackendUsageTracker
import com.tablemaster25.app.data.remote.InMemoryKeyValueStore
import com.tablemaster25.app.data.remote.SupabaseClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class SupabaseClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: SupabaseClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = SupabaseClient(
            sessionStore = InMemoryKeyValueStore(),
            usageTracker = BackendUsageTracker(InMemoryKeyValueStore())
        )
        client.clearSession()
        client.updateRuntimeConfig(server.url("/").toString().trimEnd('/'), "test-anon-key")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun signInAndSubmitMatchAnswerValidateServerResponses() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"tok123","refresh_token":"ref123","expires_in":3600,"user":{"id":"u1","email":"player@test.com"}}"""
            )
        )
        val login = client.signIn("player@test.com", "secret123")
        assertTrue(login.isSuccess)
        assertTrue(client.isSignedIn())

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"is_correct":true,"correct_answer":136,"points_awarded":18}"""
            )
        )
        val submit = client.submitMatchAnswer("match-1", 0, 136, 1200L)
        assertTrue(submit.isSuccess)
        assertEquals(true, submit.getOrNull()?.isCorrect)
        assertEquals(18, submit.getOrNull()?.pointsAwarded)
    }
}
