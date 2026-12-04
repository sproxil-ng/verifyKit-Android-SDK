package com.sproxil.verifykit.scanner

import android.content.Context
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.sproxil.verifykit.VerificationResult
import com.sproxil.verifykit.VerifyKit
import com.sproxil.verifykit.VerifyKitException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Optional ready-made scanner screen. Apps that already have their own scanner do
 * not need this module: they pass the scanned text straight to [VerifyKit.verify].
 *
 * The screen is provided by Google Play services, so the host app needs no camera
 * permission and no camera code. It reads QR codes and all common barcode formats.
 *
 * Kotlin:
 * ```
 * val result = VerifyKitScanner.scanAndVerify(context, verifyKit)   // null if cancelled
 * ```
 *
 * Java:
 * ```
 * VerifyKitScanner.scanAndVerify(context, verifyKit, new ScanVerifyCallback() { ... });
 * ```
 */
public object VerifyKitScanner {

    /** Opens the scanner and reports the scanned text to [callback]. Does not verify it. */
    @JvmStatic
    public fun scan(context: Context, callback: ScanCallback) {
        val options = GmsBarcodeScannerOptions.Builder()
            .enableAutoZoom()
            .build()

        GmsBarcodeScanning.getClient(context, options)
            .startScan()
            .addOnSuccessListener { barcode ->
                val code = barcode.rawValue?.trim()
                if (code.isNullOrEmpty()) {
                    callback.onScanFailed(ScannerException("The scanned code contained no readable text."))
                } else {
                    callback.onCodeScanned(code)
                }
            }
            .addOnCanceledListener { callback.onScanCancelled() }
            .addOnFailureListener { error ->
                callback.onScanFailed(ScannerException("The scanner could not be started: ${error.message}", error))
            }
    }

    /** Opens the scanner, then verifies whatever was scanned and reports to [callback]. */
    @JvmStatic
    public fun scanAndVerify(context: Context, verifyKit: VerifyKit, callback: ScanVerifyCallback) {
        scan(context, object : ScanCallback {
            override fun onCodeScanned(code: String) {
                verifyKit.verify(code, callback)
            }

            override fun onScanCancelled() = callback.onScanCancelled()

            override fun onScanFailed(error: ScannerException) = callback.onScanFailed(error)
        })
    }

    /**
     * Opens the scanner and returns the scanned text, or `null` if the user closed it.
     *
     * @throws ScannerException if the scanner could not be shown.
     */
    @JvmSynthetic
    public suspend fun scan(context: Context): String? =
        suspendCancellableCoroutine { continuation ->
            scan(context, object : ScanCallback {
                override fun onCodeScanned(code: String) = continuation.resume(code)

                override fun onScanCancelled() = continuation.resume(null)

                override fun onScanFailed(error: ScannerException) =
                    continuation.resumeWithException(error)
            })
        }

    /**
     * Opens the scanner, verifies what was scanned and returns the verdict, or
     * `null` if the user closed the scanner.
     *
     * @throws ScannerException if the scanner could not be shown.
     * @throws VerifyKitException if the code was scanned but no verdict could be obtained.
     */
    @JvmSynthetic
    public suspend fun scanAndVerify(context: Context, verifyKit: VerifyKit): VerificationResult? {
        val code = scan(context) ?: return null
        return verifyKit.verify(code)
    }
}
