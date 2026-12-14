package com.sproxil.verifykit

import android.content.Context
import com.sproxil.verifykit.internal.AndroidDeviceKeyStore
import com.sproxil.verifykit.internal.ApiContract
import com.sproxil.verifykit.internal.DeviceAuth
import com.sproxil.verifykit.internal.DeviceKeyException
import com.sproxil.verifykit.internal.DeviceKeyStore
import com.sproxil.verifykit.internal.DeviceStateStore
import com.sproxil.verifykit.internal.MainThreadExecutor
import com.sproxil.verifykit.internal.PrefsDeviceStateStore
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.encodeUtf8
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Entry point of the SDK. Create one instance and reuse it for every verification.
 *
 * There are two ways for an app to identify itself to the verification service.
 *
 * **Device keys.** The first time a code is verified, the device's secure hardware
 * creates a key pair and proves to the service which app it belongs to; every
 * verification after that is signed with it. The API key is sent only when an
 * installation registers. On a device that cannot use device keys, the API key is
 * sent with every verification instead.
 *
 * ```
 * val verifyKit = VerifyKit.create(context, "YOUR_API_KEY")
 * ```
 *
 * **API key only.** The app sends the key issued by Sproxil with every verification.
 *
 * ```
 * val verifyKit = VerifyKit.create("YOUR_API_KEY")
 * ```
 *
 * Either way, verifying looks the same:
 *
 * ```
 * val result = verifyKit.verify(scannedCode)                       // Kotlin, suspend
 * verifyKit.verify(scannedCode, new VerifyCallback() { ... });     // Java
 * ```
 *
 * Each call asks the service for a verdict exactly once. The SDK never repeats a
 * request the service may have acted on, and apps should not retry automatically
 * either: if a request fails after it was sent, the service may already have
 * counted the check.
 */
public class VerifyKit private constructor(
    private val baseUrl: HttpUrl,
    private val apiKey: String?,
    private val device: DeviceAuth?,
    private val httpClient: OkHttpClient,
    private val callbackExecutor: Executor,
) {

    /**
     * Verifies [code] and returns the verdict. For Kotlin coroutines; safe to call
     * from the main thread. Cancelling the coroutine cancels the request.
     *
     * @throws VerifyKitException if no verdict could be obtained.
     */
    @JvmSynthetic
    public suspend fun verify(code: String): VerificationResult {
        val operation = Operation(requireCode(code))
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { operation.cancel() }
            runInBackground { continuation.resumeWith(runCatching { operation.run() }) }
        }
    }

    /**
     * Verifies [code] and reports the outcome to [callback]. For Java and
     * non-coroutine Kotlin; returns immediately.
     *
     * @return a handle that can cancel the request, e.g. when the screen closes.
     */
    public fun verify(code: String, callback: VerifyCallback): Cancellable {
        val operation = Operation(requireCode(code))
        runInBackground {
            val outcome = runCatching { operation.run() }
            callbackExecutor.execute {
                if (!operation.isCancelled) {
                    outcome.fold(
                        onSuccess = callback::onSuccess,
                        onFailure = { callback.onError(it as? VerifyKitException ?: throw it) },
                    )
                }
            }
        }
        return operation
    }

    /**
     * Verifies [code] and blocks until the verdict arrives. Only for code that is
     * already on a background thread; Android forbids network calls on the main thread.
     *
     * @throws VerifyKitException if no verdict could be obtained.
     */
    @Throws(VerifyKitException::class)
    public fun verifyBlocking(code: String): VerificationResult = Operation(requireCode(code)).run()

    private fun requireCode(code: String): String {
        val cleanCode = code.trim()
        require(cleanCode.isNotEmpty()) { "code must not be blank" }
        return cleanCode
    }

    // OkHttp's own pool of background threads, so the SDK does not start a second one.
    private fun runInBackground(block: () -> Unit) = httpClient.dispatcher.executorService.execute(block)

    /** One call to `verify`: every request it sends, and the means to cancel them. */
    private inner class Operation(private val code: String) : Cancellable {
        @Volatile
        private var call: Call? = null

        @Volatile
        private var cancelled = false

        override val isCancelled: Boolean
            get() = cancelled

        override fun cancel() {
            cancelled = true
            call?.cancel()
        }

        /** Obtains the verdict. Throws nothing but [VerifyKitException]. */
        fun run(): VerificationResult =
            try {
                if (device == null) verifyWithApiKey(checkNotNull(apiKey)) else verifyWithDeviceKey(device)
            } catch (e: VerifyKitException) {
                throw e
            } catch (e: Exception) {
                throw VerifyKitException.InvalidResponse("Could not read the verification response.", e)
            }

        private fun verifyWithApiKey(apiKey: String): VerificationResult =
            ApiContract.verdict(code, send(ApiContract.verifyRequest(baseUrl, code, apiKey)))

        /**
         * Signs the verification with this installation's device key, registering the
         * device first when it has not been registered yet.
         *
         * The verification is sent a second time in one situation only: the service
         * refused the first one before looking at the code, for a reason the SDK can
         * put right (it no longer knows this device, or the device clock was wrong).
         * That happens at most once per call and never after the code was checked.
         */
        private fun verifyWithDeviceKey(device: DeviceAuth): VerificationResult {
            var putRight = false
            while (true) {
                val deviceId = device.deviceId(::send)
                    ?: return verifyWithApiKey(apiKey ?: throw VerifyKitException.DeviceNotSupported())

                val request = try {
                    device.signedVerifyRequest(code, deviceId)
                } catch (_: DeviceKeyException) {
                    // The key is gone (the app's data was restored on to another phone)
                    // or unusable. Register afresh once; after that, stop trying.
                    if (putRight) device.markUnsupported() else device.forget(deviceId)
                    putRight = true
                    continue
                }

                val reply = send(request)
                val clockCorrected = device.observeServerTime(reply)
                if (!putRight && reply.httpCode == 401) {
                    when (reply.status) {
                        ApiContract.STATUS_DEVICE_UNKNOWN -> {
                            device.forget(deviceId)
                            putRight = true
                            continue
                        }
                        ApiContract.STATUS_TIMESTAMP_OUT_OF_RANGE -> if (clockCorrected) {
                            putRight = true
                            continue
                        }
                    }
                }
                return ApiContract.verdict(code, reply)
            }
        }

        private fun send(request: Request): ApiContract.Reply {
            val call = httpClient.newCall(request)
            this.call = call
            if (cancelled) call.cancel()
            try {
                return call.execute().use(ApiContract::read)
            } catch (e: IOException) {
                throw VerifyKitException.Network(e)
            }
        }
    }

    /**
     * Configures and creates a [VerifyKit].
     *
     * `Builder(context)` identifies the app with device keys; `Builder(apiKey)`
     * identifies it with an API key. See [VerifyKit].
     */
    public class Builder private constructor(
        private val context: Context?,
        private var apiKey: String?,
        private val deviceKeys: DeviceKeyStore?,
        private val deviceState: DeviceStateStore?,
    ) {
        private val usesDeviceKeys = context != null || deviceKeys != null
        private var baseUrl: String = ApiContract.DEFAULT_BASE_URL
        private var timeoutSeconds: Long = 20
        private var callbackExecutor: Executor? = null
        private var clock: () -> Long = System::currentTimeMillis

        /** Identifies the app to the service with [apiKey]. */
        public constructor(apiKey: String) : this(null, apiKey, null, null)

        /**
         * Identifies the app to the service with a key held in this device's secure
         * hardware. Add the app's API key with [apiKey]: the first verification
         * uses it to register the app and this build of it with the service.
         *
         * Any [context] will do; only the application context is kept.
         */
        public constructor(context: Context) : this(context.applicationContext, null, null, null)

        /** For tests: device keys without Android. */
        internal constructor(deviceKeys: DeviceKeyStore, deviceState: DeviceStateStore) :
            this(null, null, deviceKeys, deviceState)

        /**
         * The API key issued by Sproxil, for a builder created with a `Context`. With
         * device keys it does two jobs:
         *
         *  - it is sent when a device registers, which lets the service accept a
         *    build of the app it has not seen before. Use the development key in
         *    debug builds and the production key in release builds;
         *  - it identifies the app on devices that cannot use device keys: Android
         *    older than 7.0, and devices without certified secure hardware, which
         *    includes some dedicated scanner devices. Without a key, verifying on
         *    such a device throws [VerifyKitException.DeviceNotSupported].
         *
         * Signed verifications do not carry it.
         */
        public fun apiKey(apiKey: String): Builder = apply {
            check(usesDeviceKeys) { "The API key of this Builder was already given to its constructor" }
            this.apiKey = apiKey
        }

        /** Points the SDK at another environment, e.g. staging. */
        public fun baseUrl(baseUrl: String): Builder = apply { this.baseUrl = baseUrl }

        /**
         * How long to wait for a verification before giving up. The limit covers
         * connecting, sending and waiting for the reply. Default 20 seconds.
         *
         * The verification service gives up after 15 seconds on its side. Keep this
         * value above that, so the app never stops waiting before the service has
         * answered.
         *
         * With device keys, the very first verification after the app is installed
         * also registers the device, which is two short requests with the same limit
         * each.
         */
        public fun timeoutSeconds(timeoutSeconds: Long): Builder =
            apply { this.timeoutSeconds = timeoutSeconds }

        /** Where [VerifyCallback] methods run. Default: the Android main thread. */
        public fun callbackExecutor(executor: Executor): Builder =
            apply { this.callbackExecutor = executor }

        /** For tests: the device clock, in epoch milliseconds. */
        internal fun clock(clock: () -> Long): Builder = apply { this.clock = clock }

        public fun build(): VerifyKit {
            val apiKey = apiKey?.trim()
            require(apiKey == null || apiKey.isNotEmpty()) { "apiKey must not be blank" }
            require(timeoutSeconds > 0) { "timeoutSeconds must be greater than zero" }
            val url = requireNotNull(baseUrl.toHttpUrlOrNull()) { "baseUrl is not a valid http(s) URL: $baseUrl" }

            // One limit for every phase of the request. Without the per-phase values
            // OkHttp applies its own 10-second defaults and cuts a slower reply short.
            //
            // A request is sent exactly once: no automatic re-send on a connection
            // failure and no following of redirects. A repeated verification could be
            // counted by the service as a second check of the same code.
            val client = OkHttpClient.Builder()
                .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()

            return VerifyKit(
                baseUrl = url,
                apiKey = apiKey,
                device = deviceAuth(url, apiKey),
                httpClient = client,
                callbackExecutor = callbackExecutor ?: MainThreadExecutor(),
            )
        }

        private fun deviceAuth(url: HttpUrl, apiKey: String?): DeviceAuth? {
            if (deviceKeys != null && deviceState != null) {
                return DeviceAuth(deviceKeys, deviceState, url, apiKey, clock)
            }
            if (context == null) return null
            // A device registers separately with each environment, so its key and
            // its saved state are named after the address they belong to.
            val scope = url.toString().encodeUtf8().sha256().hex().take(16)
            return DeviceAuth(
                keys = AndroidDeviceKeyStore("com.sproxil.verifykit.device.$scope"),
                state = PrefsDeviceStateStore(context, scope),
                baseUrl = url,
                apiKey = apiKey,
                clock = clock,
            )
        }
    }

    public companion object {
        /** Creates a [VerifyKit] that identifies the app with [apiKey] alone. */
        @JvmStatic
        public fun create(apiKey: String): VerifyKit = Builder(apiKey).build()

        /**
         * Creates a [VerifyKit] that identifies the app with a key held in this
         * device's secure hardware, and uses [apiKey] to enrol the app and on devices
         * that cannot use device keys. See [Builder.apiKey].
         */
        @JvmStatic
        public fun create(context: Context, apiKey: String): VerifyKit =
            Builder(context).apiKey(apiKey).build()

        /**
         * Creates a [VerifyKit] that identifies the app with a key held in this
         * device's secure hardware and carries no API key at all. Works only for
         * builds of the app that Sproxil has already approved, and only on devices
         * that can use device keys.
         */
        @JvmStatic
        public fun create(context: Context): VerifyKit = Builder(context).build()
    }
}
