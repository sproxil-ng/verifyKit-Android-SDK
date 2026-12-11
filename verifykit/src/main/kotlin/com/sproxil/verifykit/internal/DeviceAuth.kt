package com.sproxil.verifykit.internal

import okhttp3.HttpUrl
import okhttp3.Request
import okio.ByteString.Companion.toByteString
import java.security.SecureRandom
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs

/**
 * Registers this installation with the service and signs its verifications.
 *
 * Registration happens once, the first time a code is verified after the app is
 * installed: the service issues a challenge, the device's secure hardware creates
 * a key pair bound to it, and the service checks the hardware's proof and stores
 * the public key. From then on every verification is signed with the private key,
 * which never leaves the device.
 */
internal class DeviceAuth(
    private val keys: DeviceKeyStore,
    private val state: DeviceStateStore,
    private val baseUrl: HttpUrl,
    /** Sent with registration, where it lets the service approve a new build of the app. */
    private val apiKey: String?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    // One registration at a time: verifications started together wait for the first
    // one to finish registering instead of each registering on its own.
    private val lock = ReentrantLock()
    private val random = SecureRandom()

    /**
     * Returns this installation's device ID, registering first if it has none.
     * Returns null when the device cannot prove itself to the service.
     *
     * @param http sends a request and returns the reply; used only when registering.
     */
    fun deviceId(http: (Request) -> ApiContract.Reply): String? = lock.withLock {
        state.deviceId?.let { return it }
        if (!keys.isSupported || clock() < state.unsupportedUntilMillis) return null
        register(http)
    }

    private fun register(http: (Request) -> ApiContract.Reply): String? {
        val challengeReply = http(ApiContract.challengeRequest(baseUrl, apiKey))
        observeServerTime(challengeReply)
        val challenge = ApiContract.challenge(challengeReply)

        val chain = try {
            keys.generate(challenge.toByteArray(Charsets.UTF_8))
        } catch (_: DeviceKeyException) {
            return unsupported()
        }
        // A lone self-signed certificate carries no proof from the hardware maker.
        if (chain.size < 2) return unsupported()

        val reply = http(ApiContract.registerRequest(baseUrl, apiKey, challenge, chain))
        if (reply.status == ApiContract.STATUS_DEVICE_NOT_SUPPORTED) return unsupported()

        return ApiContract.deviceId(reply).also { state.deviceId = it }
    }

    private fun unsupported(): String? {
        markUnsupported()
        return null
    }

    /**
     * Stops registration attempts for a while. Not for ever: a system update, or a
     * change on the service, can make a device acceptable later.
     */
    fun markUnsupported() = lock.withLock {
        keys.delete()
        state.deviceId = null
        state.unsupportedUntilMillis = clock() + UNSUPPORTED_RECHECK_MILLIS
    }

    /** Builds a verification of [code] signed as [deviceId]. */
    @Throws(DeviceKeyException::class)
    fun signedVerifyRequest(code: String, deviceId: String): Request {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes).toByteString().hex()
        val serviceTimeSeconds = (clock() + state.clockOffsetMillis) / 1000
        return ApiContract.signedVerifyRequest(baseUrl, code, deviceId, serviceTimeSeconds, nonce, keys::sign)
    }

    /**
     * Drops the registration of [deviceId] so the next call to [deviceId] registers
     * again. Does nothing if another thread has already replaced it.
     */
    fun forget(deviceId: String) = lock.withLock {
        if (state.deviceId == deviceId) {
            state.deviceId = null
            keys.delete()
        }
    }

    /**
     * Learns how far the device clock is from the service's, so signed timestamps
     * are accepted on a device whose clock is wrong. Returns true if the correction
     * changed.
     */
    fun observeServerTime(reply: ApiContract.Reply): Boolean {
        val serverTime = reply.serverTimeMillis ?: return false
        val difference = serverTime - clock()
        // The Date header is in whole seconds and the reply took time to arrive, so
        // a small difference says nothing about the device clock.
        val offset = if (abs(difference) < CLOCK_TOLERANCE_MILLIS) 0 else difference
        if (abs(offset - state.clockOffsetMillis) < CLOCK_TOLERANCE_MILLIS) return false
        state.clockOffsetMillis = offset
        return true
    }

    private companion object {
        const val NONCE_BYTES = 16
        const val CLOCK_TOLERANCE_MILLIS = 30_000L
        const val UNSUPPORTED_RECHECK_MILLIS = 24 * 60 * 60 * 1000L
    }
}
