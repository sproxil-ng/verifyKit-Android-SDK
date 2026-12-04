package com.sproxil.verifykit

/** The outcome of verifying one scanned code. */
public data class VerificationResult(
    /** The code that was sent for verification. */
    val code: String,
    /** What the server concluded about the code. */
    val status: VerificationStatus,
    /** Human-readable message from the server, suitable for showing to the user. */
    val message: String?,
) {
    /** `true` only when the product was confirmed genuine. */
    val isGenuine: Boolean
        get() = status == VerificationStatus.GENUINE
}

public enum class VerificationStatus {
    /** The code is valid and the product is authentic. */
    GENUINE,

    /** The code belongs to a counterfeit product. */
    FAKE,

    /** The code is real but has already been verified before. */
    USED,

    /**
     * The code is not one the server recognises, usually because it was mistyped
     * or misread. Ask the user to check it and try again.
     */
    INVALID_CODE,

    /**
     * The server could not say what the code is, or returned a status this SDK
     * version does not recognise.
     */
    UNKNOWN,
}
