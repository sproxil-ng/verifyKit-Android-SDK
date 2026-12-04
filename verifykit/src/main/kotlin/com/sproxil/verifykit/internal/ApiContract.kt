package com.sproxil.verifykit.internal

import com.sproxil.verifykit.BuildConfig
import com.sproxil.verifykit.VerificationResult
import com.sproxil.verifykit.VerificationStatus
import com.sproxil.verifykit.VerifyKitException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * The one place that knows what the verification endpoint looks like.
 *
 * If the endpoint changes, this is the only file that needs to change.
 *
 *     POST {baseUrl}/verifySdk
 *     X-API-Key: <api key>
 *     Content-Type: application/json
 *
 *     {"pin": "ABC123"}
 *
 *     -> {"successful": true, "message": "...", "status": "GENUINE" | "FAKE" | "USED" | "UNKNOWN"}
 *     -> {"successful": false, "message": "...", "status": "USER_ERROR"}      (code not recognised)
 *     -> HTTP 401 {"successful": false, "message": "...", "status": "UNAUTHORIZED"}
 */
internal object ApiContract {
    const val DEFAULT_BASE_URL = "https://7b18ijg6ll.execute-api.us-east-1.amazonaws.com/prod/"
    private const val VERIFY_PATH = "verifySdk"
    private const val API_KEY_HEADER = "X-API-Key"

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Serializable
    private data class VerifyRequestDto(val pin: String)

    @Serializable
    private data class VerifyResponseDto(
        val successful: Boolean? = null,
        val message: String? = null,
        val status: String? = null,
    )

    fun verifyUrl(baseUrl: HttpUrl): HttpUrl =
        baseUrl.newBuilder().addPathSegments(VERIFY_PATH).build()

    fun buildRequest(verifyUrl: HttpUrl, apiKey: String, code: String): Request {
        val body = json.encodeToString(VerifyRequestDto.serializer(), VerifyRequestDto(code))
        return Request.Builder()
            .url(verifyUrl)
            .header(API_KEY_HEADER, apiKey)
            .header("Accept", "application/json")
            .header("User-Agent", "VerifyKit-Android/${BuildConfig.SDK_VERSION}")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    /** Turns an HTTP response into a result, or throws the matching [VerifyKitException]. */
    fun parseResponse(code: String, response: Response): VerificationResult {
        val body = response.body?.string().orEmpty()
        if (!response.isSuccessful) throw errorFor(response, body)

        val dto = try {
            json.decodeFromString(VerifyResponseDto.serializer(), body)
        } catch (e: IllegalArgumentException) {
            throw VerifyKitException.InvalidResponse("The verification response was not valid JSON.", e)
        }
        val status = dto.status?.takeIf { it.isNotBlank() }
        if (status == null) {
            // No verdict. If the server says the request itself failed, surface its message.
            if (dto.successful == false) throw VerifyKitException.Server(response.code, dto.message)
            throw VerifyKitException.InvalidResponse("The verification response had no status.")
        }

        return VerificationResult(
            code = code,
            status = mapStatus(status),
            message = dto.message?.takeIf { it.isNotBlank() },
        )
    }

    // Anything unrecognised (including the server's own "UNKNOWN") maps to UNKNOWN, so a
    // status added on the server later does not crash apps on an older SDK.
    private fun mapStatus(raw: String): VerificationStatus = when (raw.trim().uppercase()) {
        "GENUINE" -> VerificationStatus.GENUINE
        "FAKE" -> VerificationStatus.FAKE
        "USED" -> VerificationStatus.USED
        "USER_ERROR" -> VerificationStatus.INVALID_CODE
        else -> VerificationStatus.UNKNOWN
    }

    private fun errorFor(response: Response, body: String): VerifyKitException {
        val serverMessage = try {
            json.decodeFromString(VerifyResponseDto.serializer(), body).message?.takeIf { it.isNotBlank() }
        } catch (_: IllegalArgumentException) {
            null
        }
        return when (response.code) {
            401, 403 -> VerifyKitException.Unauthorized(response.code, serverMessage)
            429 -> VerifyKitException.RateLimited(
                retryAfterSeconds = response.header("Retry-After")?.trim()?.toLongOrNull(),
                serverMessage = serverMessage,
            )
            else -> VerifyKitException.Server(response.code, serverMessage)
        }
    }
}
