package com.sproxil.verifykit.sample

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.sproxil.verifykit.VerificationResult
import com.sproxil.verifykit.VerificationStatus
import com.sproxil.verifykit.VerifyKit
import com.sproxil.verifykit.VerifyKitException
import com.sproxil.verifykit.scanner.ScannerException
import com.sproxil.verifykit.scanner.VerifyKitScanner
import kotlinx.coroutines.launch

/**
 * Shows the two ways an app uses the SDK:
 *  - it already has a code (typed here) and calls `verifyKit.verify(code)`;
 *  - it lets the optional scanner module scan and verify in one call.
 */
class MainActivity : ComponentActivity() {
    // All the setup an app needs: one VerifyKit, created once. The settings come from
    // local.properties at build time; the server address is built into the SDK.
    private val verifyKit: VerifyKit by lazy {
        if (BuildConfig.DEVICE_KEYS) {
            // The phone's secure hardware identifies the app. The API key, when there
            // is one, enrols this build and stands in on phones that cannot do that.
            VerifyKit.Builder(this)
                .apply { if (BuildConfig.API_KEY.isNotBlank()) apiKey(BuildConfig.API_KEY) }
                .build()
        } else {
            VerifyKit.create(BuildConfig.API_KEY)
        }
    }

    private lateinit var codeInput: EditText
    private lateinit var verifyButton: Button
    private lateinit var scanButton: Button
    private lateinit var progress: ProgressBar
    private lateinit var resultText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        codeInput = findViewById(R.id.codeInput)
        verifyButton = findViewById(R.id.verifyButton)
        scanButton = findViewById(R.id.scanButton)
        progress = findViewById(R.id.progress)
        resultText = findViewById(R.id.resultText)

        // Shows which way this build was set up, so a tester can tell builds apart.
        findViewById<TextView>(R.id.modeText).setText(
            when {
                !BuildConfig.DEVICE_KEYS -> R.string.mode_api_key
                BuildConfig.API_KEY.isBlank() -> R.string.mode_device_key
                else -> R.string.mode_device_key_with_api_key
            }
        )

        if (!BuildConfig.DEVICE_KEYS && BuildConfig.API_KEY.isBlank()) {
            resultText.setText(R.string.missing_api_key)
            verifyButton.isEnabled = false
            scanButton.isEnabled = false
            return
        }

        verifyButton.setOnClickListener {
            val code = codeInput.text.toString().trim()
            if (code.isEmpty()) {
                resultText.text = "Type a product code first."
            } else {
                runVerification { verifyKit.verify(code) }
            }
        }

        scanButton.setOnClickListener {
            runVerification { VerifyKitScanner.scanAndVerify(this@MainActivity, verifyKit) }
        }
    }

    /** Runs [verification] and shows whatever comes back. `null` means the scan was cancelled. */
    private fun runVerification(verification: suspend () -> VerificationResult?) {
        lifecycleScope.launch {
            setBusy(true)
            try {
                val result = verification()
                resultText.text = if (result == null) "Scan cancelled." else describe(result)
            } catch (e: VerifyKitException) {
                resultText.text = describe(e)
            } catch (e: ScannerException) {
                resultText.text = "Scanner problem: ${e.message}"
            } finally {
                setBusy(false)
            }
        }
    }

    private fun describe(result: VerificationResult): String {
        val verdict = when (result.status) {
            VerificationStatus.GENUINE -> "GENUINE: this product is authentic."
            VerificationStatus.FAKE -> "FAKE: do not use this product."
            VerificationStatus.USED -> "USED: this code has been verified before."
            VerificationStatus.INVALID_CODE -> "INVALID CODE: check the code and try again."
            VerificationStatus.UNKNOWN -> "UNKNOWN: the code could not be identified."
        }
        return listOfNotNull("Code: ${result.code}", verdict, result.message).joinToString("\n\n")
    }

    private fun describe(error: VerifyKitException): String = when (error) {
        is VerifyKitException.Network -> "No verdict: could not reach the server.\n\n${error.message}"
        is VerifyKitException.Unauthorized -> "No verdict: the server refused this app.\n\n${error.message}"
        is VerifyKitException.DeviceNotSupported -> "No verdict: this phone cannot identify itself to the server."
        is VerifyKitException.RateLimited -> "No verdict: too many requests, try again shortly."
        is VerifyKitException.Server -> "No verdict: the server reported a problem.\n\n${error.message}"
        is VerifyKitException.InvalidResponse -> "No verdict: the server's reply was not understood."
    }

    private fun setBusy(busy: Boolean) {
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        verifyButton.isEnabled = !busy
        scanButton.isEnabled = !busy
    }
}
