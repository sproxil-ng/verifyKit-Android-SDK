package com.sproxil.verifykit

import java.io.IOException

/**
 * Everything that can go wrong while verifying a code.
 *
 * A code that is fake, used, invalid or unknown is **not** an error: that is reported as a
 * [VerificationResult]. These exceptions mean no verdict could be obtained.
 */
public sealed class VerifyKitException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {

    /** The request never got a response: no connection, timeout, DNS failure. */
    public class Network(cause: IOException) :
        VerifyKitException("Could not reach the verification service: ${cause.message}", cause)

    /**
     * The service refused the caller (HTTP 401/403): the API key is missing, wrong or
     * revoked, or, when device keys are used, the app is not registered with the
     * service or this device has been blocked.
     */
    public class Unauthorized(public val httpCode: Int, public val serverMessage: String?) :
        VerifyKitException(serverMessage ?: "The verification service refused this app (HTTP $httpCode).")

    /**
     * Device keys are in use and this device cannot prove itself to the service: it
     * runs Android older than 7.0, has no certified secure hardware, or has been
     * modified. Only thrown when the app was given no API key to use instead.
     */
    public class DeviceNotSupported :
        VerifyKitException("This device cannot prove its identity to the verification service.")

    /** Too many requests for this API key (HTTP 429). */
    public class RateLimited(
        /** Seconds to wait before retrying, when the server says so. */
        public val retryAfterSeconds: Long?,
        public val serverMessage: String?,
    ) : VerifyKitException(serverMessage ?: "Rate limit exceeded.")

    /**
     * The service reported a failure: any other error status, or a response marked
     * `"successful": false` that carries no verdict.
     */
    public class Server(public val httpCode: Int, public val serverMessage: String?) :
        VerifyKitException(serverMessage ?: "The verification service reported a failure (HTTP $httpCode).")

    /** The service answered successfully but the body could not be understood. */
    public class InvalidResponse(message: String, cause: Throwable? = null) :
        VerifyKitException(message, cause)
}
