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

    /** The API key is missing, wrong, revoked or not allowed to verify (HTTP 401/403). */
    public class Unauthorized(public val httpCode: Int, public val serverMessage: String?) :
        VerifyKitException(serverMessage ?: "The API key was rejected (HTTP $httpCode).")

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
