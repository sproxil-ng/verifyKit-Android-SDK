package com.sproxil.verifykit

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class VerifyKitTest {
    private lateinit var server: MockWebServer
    private lateinit var verifyKit: VerifyKit

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        verifyKit = VerifyKit.Builder("test-key")
            .baseUrl(server.url("/").toString())
            .callbackExecutor { it.run() }
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `sends the code and api key to the verify endpoint`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"successful":true,"message":"","status":"GENUINE"}"""))

        verifyKit.verify("  ABC123  ")

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/verifySdk", request.path)
        assertEquals("test-key", request.getHeader("X-API-Key"))
        assertEquals("""{"pin":"ABC123"}""", request.body.readUtf8())
    }

    @Test
    fun `parses a genuine product`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "successful": true,
                  "message": "This product is authentic.",
                  "status": "GENUINE",
                  "someFieldAddedLater": 1
                }
                """.trimIndent(),
            ),
        )

        val result = verifyKit.verify("ABC123")

        assertEquals(VerificationStatus.GENUINE, result.status)
        assertTrue(result.isGenuine)
        assertEquals("ABC123", result.code)
        assertEquals("This product is authentic.", result.message)
    }

    @Test
    fun `a fake product is a result, not an error`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"successful":true,"message":"Do not use.","status":"FAKE"}"""))

        val result = verifyKit.verify("ABC123")

        assertEquals(VerificationStatus.FAKE, result.status)
        assertFalse(result.isGenuine)
        assertEquals("Do not use.", result.message)
    }

    @Test
    fun `an empty message is reported as no message`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"successful":true,"message":"","status":"USED"}"""))

        val result = verifyKit.verify("ABC123")

        assertEquals(VerificationStatus.USED, result.status)
        assertNull(result.message)
    }

    @Test
    fun `a code the server does not recognise is INVALID_CODE with the server message`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"successful":false,"message":"Attention: Is your PIN correct?\nYour PIN:ABC123","status":"USER_ERROR"}""",
            ),
        )

        val result = verifyKit.verify("ABC123")

        assertEquals(VerificationStatus.INVALID_CODE, result.status)
        assertFalse(result.isGenuine)
        assertEquals("Attention: Is your PIN correct?\nYour PIN:ABC123", result.message)
    }

    @Test
    fun `unknown and unrecognised statuses map to UNKNOWN`() = runBlocking {
        for (status in listOf("UNKNOWN", "UNKNOW", "QUARANTINED")) {
            server.enqueue(MockResponse().setBody("""{"successful":true,"status":"$status"}"""))

            assertEquals(status, VerificationStatus.UNKNOWN, verifyKit.verify("ABC123").status)
        }
    }

    @Test
    fun `an unsuccessful response without a verdict throws Server with its message`() {
        server.enqueue(MockResponse().setBody("""{"successful":false,"message":"Code is required"}"""))

        val error = assertThrows(VerifyKitException.Server::class.java) {
            runBlocking { verifyKit.verify("ABC123") }
        }
        assertEquals("Code is required", error.serverMessage)
    }

    @Test
    fun `a rejected api key throws Unauthorized`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"successful":false,"message":"Bad key"}"""))

        val error = assertThrows(VerifyKitException.Unauthorized::class.java) {
            runBlocking { verifyKit.verify("ABC123") }
        }
        assertEquals(401, error.httpCode)
        assertEquals("Bad key", error.serverMessage)
    }

    @Test
    fun `too many requests throws RateLimited with the retry delay`() {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "12"))

        val error = assertThrows(VerifyKitException.RateLimited::class.java) {
            runBlocking { verifyKit.verify("ABC123") }
        }
        assertEquals(12L, error.retryAfterSeconds)
    }

    @Test
    fun `a server failure throws Server even when the body is not json`() {
        server.enqueue(MockResponse().setResponseCode(503).setBody("<html>Bad gateway</html>"))

        val error = assertThrows(VerifyKitException.Server::class.java) {
            runBlocking { verifyKit.verify("ABC123") }
        }
        assertEquals(503, error.httpCode)
    }

    @Test
    fun `a successful response that is not json throws InvalidResponse`() {
        server.enqueue(MockResponse().setBody("not json"))

        assertThrows(VerifyKitException.InvalidResponse::class.java) {
            runBlocking { verifyKit.verify("ABC123") }
        }
    }

    @Test
    fun `a successful response without a status throws InvalidResponse`() {
        server.enqueue(MockResponse().setBody("""{"successful":true,"message":"hello"}"""))

        assertThrows(VerifyKitException.InvalidResponse::class.java) {
            runBlocking { verifyKit.verify("ABC123") }
        }
    }

    @Test
    fun `a dropped connection throws Network`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))

        assertThrows(VerifyKitException.Network::class.java) {
            runBlocking { verifyKit.verify("ABC123") }
        }
    }

    @Test
    fun `verifyBlocking returns the same verdict`() {
        server.enqueue(MockResponse().setBody("""{"successful":true,"status":"USED"}"""))

        assertEquals(VerificationStatus.USED, verifyKit.verifyBlocking("ABC123").status)
    }

    @Test
    fun `a reply slower than ten seconds still arrives when the timeout allows it`() {
        val patient = VerifyKit.Builder("test-key")
            .baseUrl(server.url("/").toString())
            .timeoutSeconds(14)
            .build()
        server.enqueue(
            MockResponse()
                .setHeadersDelay(11, TimeUnit.SECONDS)
                .setBody("""{"successful":true,"status":"GENUINE"}"""),
        )

        assertEquals(VerificationStatus.GENUINE, patient.verifyBlocking("ABC123").status)
    }

    @Test
    fun `the timeout setting cuts off a reply that is too slow`() {
        val impatient = VerifyKit.Builder("test-key")
            .baseUrl(server.url("/").toString())
            .timeoutSeconds(1)
            .build()
        server.enqueue(
            MockResponse()
                .setHeadersDelay(3, TimeUnit.SECONDS)
                .setBody("""{"successful":true,"status":"GENUINE"}"""),
        )

        val started = System.nanoTime()
        assertThrows(VerifyKitException.Network::class.java) { impatient.verifyBlocking("ABC123") }
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertTrue("gave up after $elapsedMillis ms", elapsedMillis < 2_500)
    }

    @Test
    fun `a request that fails after being sent is not sent again`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setBody("""{"successful":true,"status":"GENUINE"}"""))

        assertThrows(VerifyKitException.Network::class.java) { verifyKit.verifyBlocking("ABC123") }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a redirect is not followed`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(307)
                .setHeader("Location", server.url("/elsewhere").toString()),
        )
        server.enqueue(MockResponse().setBody("""{"successful":true,"status":"GENUINE"}"""))

        val error = assertThrows(VerifyKitException.Server::class.java) { verifyKit.verifyBlocking("ABC123") }
        assertEquals(307, error.httpCode)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a blank code is rejected before any request is made`() {
        assertThrows(IllegalArgumentException::class.java) { verifyKit.verifyBlocking("   ") }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a blank api key is rejected`() {
        assertThrows(IllegalArgumentException::class.java) { VerifyKit.create(" ") }
    }
}
