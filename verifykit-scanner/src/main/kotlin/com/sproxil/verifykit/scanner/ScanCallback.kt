package com.sproxil.verifykit.scanner

import com.sproxil.verifykit.VerifyCallback

/** Receives the outcome of [VerifyKitScanner.scan]. Called on the main thread. */
public interface ScanCallback {
    /** The user scanned a code. [code] is the text it contained. */
    public fun onCodeScanned(code: String)

    /** The user closed the scanner without scanning anything. */
    public fun onScanCancelled()

    /** The scanner could not be shown or could not read the code. */
    public fun onScanFailed(error: ScannerException)
}

/**
 * Receives the outcome of [VerifyKitScanner.scanAndVerify]: either one of the scan
 * outcomes below, or the verification outcome from [VerifyCallback].
 */
public interface ScanVerifyCallback : VerifyCallback {
    /** The user closed the scanner without scanning anything. */
    public fun onScanCancelled()

    /** The scanner could not be shown or could not read the code. */
    public fun onScanFailed(error: ScannerException)
}

/** The scanner screen failed, e.g. Google Play services is missing or out of date. */
public class ScannerException(message: String, cause: Throwable? = null) : Exception(message, cause)
