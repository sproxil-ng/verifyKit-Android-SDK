package com.sproxil.verifykit

import com.sproxil.verifykit.internal.ApiContract
import com.sproxil.verifykit.internal.MainThreadExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/**
 * Entry point of the SDK. Create one instance and reuse it for every verification.
 *
 * Each call sends the code to the verification service exactly once. The SDK never
 * retries on its own, and apps should not retry automatically either: if a request
 * fails after it was sent, the service may already have counted the check.
 *
 * Kotlin:
 * ```
 * val verifyKit = VerifyKit.create("YOUR_API_KEY")
 * val result = verifyKit.verify(scannedCode)          // suspend
 * ```
 *
 * Java:
 * ```
 * VerifyKit verifyKit = VerifyKit.create("YOUR_API_KEY");
 * verifyKit.verify(scannedCode, new VerifyCallback() { ... });
 * ```
 */
public class VerifyKit private constructor(
    private val apiKey: String,
    private val verifyUrl: HttpUrl,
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
        val cleanCode = requireCode(code)
        val call = newCall(cleanCode)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(VerifyKitException.Network(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching { readResponse(cleanCode, response) })
                }
            })
        }
    }

    /**
     * Verifies [code] and reports the outcome to [callback]. For Java and
     * non-coroutine Kotlin; returns immediately.
     *
     * @return a handle that can cancel the request, e.g. when the screen closes.
     */
    public fun verify(code: String, callback: VerifyCallback): Cancellable {
        val cleanCode = requireCode(code)
        val call = newCall(cleanCode)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                deliver(call) { callback.onError(VerifyKitException.Network(e)) }
            }

            override fun onResponse(call: Call, response: Response) {
                val outcome = runCatching { readResponse(cleanCode, response) }
                deliver(call) {
                    outcome.fold(
                        onSuccess = callback::onSuccess,
                        onFailure = { callback.onError(it.asVerifyKitException()) },
                    )
                }
            }
        })
        return CallCancellable(call)
    }

    /**
     * Verifies [code] and blocks until the verdict arrives. Only for code that is
     * already on a background thread; Android forbids network calls on the main thread.
     *
     * @throws VerifyKitException if no verdict could be obtained.
     */
    @Throws(VerifyKitException::class)
    public fun verifyBlocking(code: String): VerificationResult {
        val cleanCode = requireCode(code)
        val response = try {
            newCall(cleanCode).execute()
        } catch (e: IOException) {
            throw VerifyKitException.Network(e)
        }
        return readResponse(cleanCode, response)
    }

    private fun requireCode(code: String): String {
        val cleanCode = code.trim()
        require(cleanCode.isNotEmpty()) { "code must not be blank" }
        return cleanCode
    }

    private fun newCall(code: String): Call =
        httpClient.newCall(ApiContract.buildRequest(verifyUrl, apiKey, code))

    private fun readResponse(code: String, response: Response): VerificationResult =
        response.use {
            try {
                ApiContract.parseResponse(code, it)
            } catch (e: VerifyKitException) {
                throw e
            } catch (e: IOException) {
                throw VerifyKitException.Network(e)
            } catch (e: Exception) {
                throw VerifyKitException.InvalidResponse("Could not read the verification response.", e)
            }
        }

    private fun deliver(call: Call, block: () -> Unit) {
        callbackExecutor.execute {
            if (!call.isCanceled()) block()
        }
    }

    private fun Throwable.asVerifyKitException(): VerifyKitException =
        this as? VerifyKitException
            ?: VerifyKitException.InvalidResponse("Could not read the verification response.", this)

    private class CallCancellable(private val call: Call) : Cancellable {
        override fun cancel() = call.cancel()

        override val isCancelled: Boolean
            get() = call.isCanceled()
    }

    /** Configures and creates a [VerifyKit]. */
    public class Builder(private val apiKey: String) {
        private var baseUrl: String = ApiContract.DEFAULT_BASE_URL
        private var timeoutSeconds: Long = 20
        private var callbackExecutor: Executor? = null

        /** Points the SDK at another environment, e.g. staging. */
        public fun baseUrl(baseUrl: String): Builder = apply { this.baseUrl = baseUrl }

        /**
         * How long to wait for a verification before giving up. The limit covers
         * connecting, sending and waiting for the reply. Default 20 seconds.
         *
         * The verification service gives up after 15 seconds on its side. Keep this
         * value above that, so the app never stops waiting before the service has
         * answered.
         */
        public fun timeoutSeconds(timeoutSeconds: Long): Builder =
            apply { this.timeoutSeconds = timeoutSeconds }

        /** Where [VerifyCallback] methods run. Default: the Android main thread. */
        public fun callbackExecutor(executor: Executor): Builder =
            apply { this.callbackExecutor = executor }

        public fun build(): VerifyKit {
            require(apiKey.isNotBlank()) { "apiKey must not be blank" }
            require(timeoutSeconds > 0) { "timeoutSeconds must be greater than zero" }
            val url = requireNotNull(baseUrl.toHttpUrlOrNull()) { "baseUrl is not a valid http(s) URL: $baseUrl" }

            // One limit for every phase of the request. Without the per-phase values
            // OkHttp applies its own 10-second defaults and cuts a slower reply short.
            //
            // A verification is sent exactly once: no automatic re-send on a connection
            // failure and no following of redirects. A repeated request could be counted
            // by the service as a second check of the same code.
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
                apiKey = apiKey.trim(),
                verifyUrl = ApiContract.verifyUrl(url),
                httpClient = client,
                callbackExecutor = callbackExecutor ?: MainThreadExecutor(),
            )
        }
    }

    public companion object {
        /** Creates a [VerifyKit] with default settings. */
        @JvmStatic
        public fun create(apiKey: String): VerifyKit = Builder(apiKey).build()
    }
}
