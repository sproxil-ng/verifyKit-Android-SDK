package com.sproxil.verifykit

import com.sproxil.verifykit.internal.DeviceKeyException
import com.sproxil.verifykit.internal.DeviceKeyStore
import com.sproxil.verifykit.internal.DeviceStateStore
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs

class DeviceKeyTest {
    private lateinit var server: MockWebServer
    private val keys = FakeDeviceKeyStore()
    private val state = FakeDeviceStateStore()
    private var now = System.currentTimeMillis()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun verifyKit(key: String? = null): VerifyKit =
        VerifyKit.Builder(keys, state)
            .baseUrl(server.url("/").toString())
            .callbackExecutor { it.run() }
            .clock { now }
            .apply { if (key != null) apiKey(key) }
            .build()

    private fun enqueueRegistration(deviceId: String = "device-1", challenge: String = "challenge-1") {
        server.enqueue(MockResponse().setBody("""{"successful":true,"challenge":"$challenge"}"""))
        server.enqueue(MockResponse().setBody("""{"successful":true,"deviceId":"$deviceId"}"""))
    }

    private fun enqueueVerdict(status: String = "GENUINE") {
        server.enqueue(MockResponse().setBody("""{"successful":true,"message":"","status":"$status"}"""))
    }

    private fun rejection(httpCode: Int, status: String): MockResponse =
        MockResponse().setResponseCode(httpCode).setBody("""{"successful":false,"message":"no","status":"$status"}""")

    /** The form of the `Date` header every web server sends. */
    private fun httpDate(millis: Long): String =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }
            .format(Date(millis))

    /** Checks the signature the way the service does, with the device's public key. */
    private fun assertSignedBy(keyPair: KeyPair, request: RecordedRequest, body: String) {
        val signed = listOf(
            "VerifyKit-v1",
            request.getHeader("X-Device-Id"),
            request.getHeader("X-Timestamp"),
            request.getHeader("X-Nonce"),
            body.encodeUtf8().sha256().hex(),
        ).joinToString("\n")
        val signature = requireNotNull(request.getHeader("X-Signature")?.decodeBase64()).toByteArray()

        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(keyPair.public)
        verifier.update(signed.toByteArray())
        assertTrue("signature does not match the request", verifier.verify(signature))
    }

    @Test
    fun `the first verification registers the device and then sends a signed request`() = runBlocking {
        enqueueRegistration(deviceId = "device-1", challenge = "challenge-1")
        enqueueVerdict("GENUINE")

        val result = verifyKit().verify("ABC123")

        assertEquals(VerificationStatus.GENUINE, result.status)

        val challengeRequest = server.takeRequest()
        assertEquals("/device/challenge", challengeRequest.path)
        assertEquals("POST", challengeRequest.method)
        assertNull(challengeRequest.getHeader("X-API-Key"))

        val registerRequest = server.takeRequest()
        assertEquals("/device/register", registerRequest.path)
        assertNull(registerRequest.getHeader("X-API-Key"))
        val publicKey = keys.keyPair!!.public.encoded.toByteString().base64()
        val root = "fake-root".encodeUtf8().base64()
        assertEquals(
            """{"challenge":"challenge-1","certificateChain":["$publicKey","$root"]}""",
            registerRequest.body.readUtf8(),
        )
        assertEquals("challenge-1", keys.lastChallenge)

        val verifyRequest = server.takeRequest()
        val body = verifyRequest.body.readUtf8()
        assertEquals("/verifySdk", verifyRequest.path)
        assertEquals("""{"pin":"ABC123"}""", body)
        assertEquals("device-1", verifyRequest.getHeader("X-Device-Id"))
        assertEquals((now / 1000).toString(), verifyRequest.getHeader("X-Timestamp"))
        assertEquals(32, verifyRequest.getHeader("X-Nonce")!!.length)
        assertNull(verifyRequest.getHeader("X-API-Key"))
        assertSignedBy(keys.keyPair!!, verifyRequest, body)
        assertEquals("device-1", state.deviceId)
    }

    @Test
    fun `the api key goes with registration but not with signed verifications`() {
        enqueueRegistration()
        enqueueVerdict()

        verifyKit(key = "  app-key  ").verifyBlocking("ABC123")

        assertEquals("app-key", server.takeRequest().getHeader("X-API-Key"))
        assertEquals("app-key", server.takeRequest().getHeader("X-API-Key"))
        val verifyRequest = server.takeRequest()
        assertNull(verifyRequest.getHeader("X-API-Key"))
        assertEquals("device-1", verifyRequest.getHeader("X-Device-Id"))
    }

    @Test
    fun `a registered device does not register again and uses a new nonce each time`() {
        enqueueRegistration()
        enqueueVerdict()
        enqueueVerdict()
        val verifyKit = verifyKit()

        verifyKit.verifyBlocking("ABC123")
        verifyKit.verifyBlocking("ABC123")

        assertEquals(4, server.requestCount)
        server.takeRequest()
        server.takeRequest()
        val first = server.takeRequest()
        val second = server.takeRequest()
        assertEquals("/verifySdk", second.path)
        assertNotEquals(first.getHeader("X-Nonce"), second.getHeader("X-Nonce"))
        assertNotEquals(first.getHeader("X-Signature"), second.getHeader("X-Signature"))
    }

    @Test
    fun `a registration saved by an earlier launch is reused`() {
        keys.generate("earlier".toByteArray())
        state.deviceId = "device-from-last-launch"
        enqueueVerdict()

        verifyKit().verifyBlocking("ABC123")

        assertEquals(1, server.requestCount)
        assertEquals("device-from-last-launch", server.takeRequest().getHeader("X-Device-Id"))
    }

    @Test
    fun `verifications started together register the device only once`() {
        enqueueRegistration()
        repeat(4) { enqueueVerdict() }
        val verifyKit = verifyKit()
        val done = CountDownLatch(4)

        repeat(4) {
            thread {
                verifyKit.verifyBlocking("ABC123")
                done.countDown()
            }
        }

        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertEquals(6, server.requestCount)
        assertEquals(1, keys.generateCount)
    }

    @Test
    fun `a device the service no longer knows registers again and re-sends once`() {
        keys.generate("earlier".toByteArray())
        state.deviceId = "forgotten"
        server.enqueue(rejection(401, "DEVICE_UNKNOWN"))
        enqueueRegistration(deviceId = "device-2")
        enqueueVerdict("USED")

        val result = verifyKit().verifyBlocking("ABC123")

        assertEquals(VerificationStatus.USED, result.status)
        assertEquals(4, server.requestCount)
        assertEquals("forgotten", server.takeRequest().getHeader("X-Device-Id"))
        server.takeRequest()
        server.takeRequest()
        val resent = server.takeRequest()
        assertEquals("device-2", resent.getHeader("X-Device-Id"))
        assertSignedBy(keys.keyPair!!, resent, resent.body.readUtf8())
    }

    @Test
    fun `a second refusal after registering again is reported, not repeated`() {
        keys.generate("earlier".toByteArray())
        state.deviceId = "forgotten"
        server.enqueue(rejection(401, "DEVICE_UNKNOWN"))
        enqueueRegistration(deviceId = "device-2")
        server.enqueue(rejection(401, "DEVICE_UNKNOWN"))

        assertThrows(VerifyKitException.Unauthorized::class.java) { verifyKit().verifyBlocking("ABC123") }
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `a missing key, as after restoring a backup on another phone, registers again`() {
        state.deviceId = "from-the-old-phone"
        enqueueRegistration(deviceId = "device-new")
        enqueueVerdict()

        verifyKit().verifyBlocking("ABC123")

        assertEquals(3, server.requestCount)
        server.takeRequest()
        server.takeRequest()
        assertEquals("device-new", server.takeRequest().getHeader("X-Device-Id"))
    }

    @Test
    fun `a wrong device clock is corrected from the service and the request re-sent once`() {
        keys.generate("earlier".toByteArray())
        state.deviceId = "device-1"
        val twoHours = TimeUnit.HOURS.toMillis(2)
        val serviceTime = now + twoHours
        server.enqueue(rejection(401, "TIMESTAMP_OUT_OF_RANGE").setHeader("Date", httpDate(serviceTime)))
        enqueueVerdict()

        val result = verifyKit().verifyBlocking("ABC123")

        assertEquals(VerificationStatus.GENUINE, result.status)
        assertEquals(2, server.requestCount)
        assertEquals((now / 1000).toString(), server.takeRequest().getHeader("X-Timestamp"))
        val corrected = server.takeRequest().getHeader("X-Timestamp")!!.toLong()
        assertTrue("timestamp $corrected", abs(corrected - serviceTime / 1000) <= 1)
        assertTrue(abs(state.clockOffsetMillis - twoHours) <= 1000)
    }

    @Test
    fun `a timestamp refusal that the clock cannot explain is reported, not repeated`() {
        keys.generate("earlier".toByteArray())
        state.deviceId = "device-1"
        server.enqueue(rejection(401, "TIMESTAMP_OUT_OF_RANGE").setHeader("Date", httpDate(now)))

        assertThrows(VerifyKitException.Unauthorized::class.java) { verifyKit().verifyBlocking("ABC123") }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `any other refusal of a signed request is reported, not repeated`() {
        keys.generate("earlier".toByteArray())
        state.deviceId = "device-1"
        server.enqueue(rejection(403, "DEVICE_BLOCKED"))

        val error = assertThrows(VerifyKitException.Unauthorized::class.java) { verifyKit().verifyBlocking("ABC123") }

        assertEquals(403, error.httpCode)
        assertEquals(1, server.requestCount)
        assertEquals("device-1", state.deviceId)
    }

    @Test
    fun `a signed request that fails after being sent is not sent again`() {
        keys.generate("earlier".toByteArray())
        state.deviceId = "device-1"
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        enqueueVerdict()

        assertThrows(VerifyKitException.Network::class.java) { verifyKit().verifyBlocking("ABC123") }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `an app the service does not know is Unauthorized and nothing is verified`() {
        server.enqueue(MockResponse().setBody("""{"successful":true,"challenge":"challenge-1"}"""))
        server.enqueue(rejection(403, "APP_NOT_REGISTERED"))

        assertThrows(VerifyKitException.Unauthorized::class.java) {
            verifyKit(key = "app-key").verifyBlocking("ABC123")
        }
        assertEquals(2, server.requestCount)
        assertNull(state.deviceId)
        assertEquals(0L, state.unsupportedUntilMillis)
    }

    @Test
    fun `a device too old for device keys uses the api key`() {
        keys.isSupported = false
        enqueueVerdict()

        verifyKit(key = "app-key").verifyBlocking("ABC123")

        assertEquals(1, server.requestCount)
        val request = server.takeRequest()
        assertEquals("/verifySdk", request.path)
        assertEquals("app-key", request.getHeader("X-API-Key"))
        assertNull(request.getHeader("X-Device-Id"))
        assertNull(request.getHeader("X-Signature"))
    }

    @Test
    fun `a device that cannot use device keys and has no api key throws DeviceNotSupported`() {
        keys.isSupported = false

        assertThrows(VerifyKitException.DeviceNotSupported::class.java) { verifyKit().verifyBlocking("ABC123") }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a device whose hardware cannot create the key falls back and is not asked again for a day`() {
        keys.failToGenerate = true
        server.enqueue(MockResponse().setBody("""{"successful":true,"challenge":"challenge-1"}"""))
        enqueueVerdict()
        enqueueVerdict()
        val verifyKit = verifyKit(key = "app-key")

        verifyKit.verifyBlocking("ABC123")
        verifyKit.verifyBlocking("ABC123")

        assertEquals(3, server.requestCount)
        assertEquals("/device/challenge", server.takeRequest().path)
        assertEquals("app-key", server.takeRequest().getHeader("X-API-Key"))
        assertEquals("app-key", server.takeRequest().getHeader("X-API-Key"))

        // A day later the device gets another chance.
        keys.failToGenerate = false
        now += TimeUnit.HOURS.toMillis(25)
        enqueueRegistration()
        enqueueVerdict()

        verifyKit.verifyBlocking("ABC123")

        assertEquals(6, server.requestCount)
        assertEquals("device-1", state.deviceId)
    }

    @Test
    fun `a device whose proof the service does not accept falls back to the api key`() {
        server.enqueue(MockResponse().setBody("""{"successful":true,"challenge":"challenge-1"}"""))
        server.enqueue(rejection(403, "DEVICE_NOT_SUPPORTED"))
        enqueueVerdict()

        verifyKit(key = "app-key").verifyBlocking("ABC123")

        assertEquals(3, server.requestCount)
        server.takeRequest()
        server.takeRequest()
        assertEquals("app-key", server.takeRequest().getHeader("X-API-Key"))
        assertNull(keys.keyPair)
        assertTrue(state.unsupportedUntilMillis > now)
    }

    @Test
    fun `a key certificate with no chain behind it is treated as unsupported`() {
        keys.selfSignedOnly = true
        server.enqueue(MockResponse().setBody("""{"successful":true,"challenge":"challenge-1"}"""))

        assertThrows(VerifyKitException.DeviceNotSupported::class.java) { verifyKit().verifyBlocking("ABC123") }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a failed registration leaves nothing behind and the next call starts over`() {
        server.enqueue(MockResponse().setResponseCode(503))
        enqueueRegistration()
        enqueueVerdict()
        val verifyKit = verifyKit()

        assertThrows(VerifyKitException.Server::class.java) { verifyKit.verifyBlocking("ABC123") }
        assertNull(state.deviceId)

        assertEquals(VerificationStatus.GENUINE, verifyKit.verifyBlocking("ABC123").status)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `the callback form reports the verdict for device keys too`() {
        enqueueRegistration()
        enqueueVerdict("FAKE")
        val done = CountDownLatch(1)
        var status: VerificationStatus? = null

        verifyKit().verify(
            "ABC123",
            object : VerifyCallback {
                override fun onSuccess(result: VerificationResult) {
                    status = result.status
                    done.countDown()
                }

                override fun onError(error: VerifyKitException) {
                    done.countDown()
                }
            },
        )

        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertEquals(VerificationStatus.FAKE, status)
    }

    @Test
    fun `a second api key cannot be set on an api key builder`() {
        assertThrows(IllegalStateException::class.java) { VerifyKit.Builder("key").apiKey("other") }
    }

    @Test
    fun `a blank api key is rejected`() {
        assertThrows(IllegalArgumentException::class.java) { verifyKit(key = "  ") }
        assertNotNull(verifyKit())
    }
}

/** Stands in for the phone's secure hardware: an ordinary key pair kept in memory. */
private class FakeDeviceKeyStore : DeviceKeyStore {
    override var isSupported = true
    var failToGenerate = false
    var selfSignedOnly = false
    var keyPair: KeyPair? = null
    var lastChallenge: String? = null
    var generateCount = 0

    override fun generate(challenge: ByteArray): List<ByteArray> {
        if (failToGenerate) throw DeviceKeyException("no secure hardware")
        generateCount++
        lastChallenge = String(challenge)
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        keyPair = pair
        val leaf = pair.public.encoded
        return if (selfSignedOnly) listOf(leaf) else listOf(leaf, "fake-root".toByteArray())
    }

    override fun sign(data: ByteArray): ByteArray {
        val pair = keyPair ?: throw DeviceKeyException("no key")
        return Signature.getInstance("SHA256withECDSA").run {
            initSign(pair.private)
            update(data)
            sign()
        }
    }

    override fun delete() {
        keyPair = null
    }
}

private class FakeDeviceStateStore : DeviceStateStore {
    @Volatile
    override var deviceId: String? = null

    @Volatile
    override var unsupportedUntilMillis: Long = 0

    @Volatile
    override var clockOffsetMillis: Long = 0
}
