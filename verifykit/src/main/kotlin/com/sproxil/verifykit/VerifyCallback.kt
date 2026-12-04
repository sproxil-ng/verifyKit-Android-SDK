package com.sproxil.verifykit

/**
 * Receives the outcome of [VerifyKit.verify] when called from Java (or from Kotlin
 * code that does not use coroutines). Exactly one method is called, on the main
 * thread unless a different executor was set on the builder.
 */
public interface VerifyCallback {
    public fun onSuccess(result: VerificationResult)

    public fun onError(error: VerifyKitException)
}

/** Handle for an in-flight verification started with a [VerifyCallback]. */
public interface Cancellable {
    /** Stops the request. The callback will not be invoked after this returns. */
    public fun cancel()

    public val isCancelled: Boolean
}


