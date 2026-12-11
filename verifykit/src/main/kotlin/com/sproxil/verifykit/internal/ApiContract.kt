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
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString

/**
 * The one place that knows what the service's endpoints look like. If an endpoint
 * changes, this is the only file that needs to change.
 *
 * Every reply is JSON of the form `{"successful": bool, "message": "...", "status": "..."}`,
 * with extra fields where noted.
 *
 * ## Verifying with an API key
 *
 *     POST {baseUrl}/verifySdk
 *     X-API-Key: <api key>
 *
 *     {"pin": "ABC123"}
 *
 *     -> {"successful": true, "message": "...", "status": "GENUINE" | "FAKE" | "USED" | "UNKNOWN"}
 *     -> {"successful": false, "message": "...", "status": "USER_ERROR"}      (code not recognised)
 *     -> HTTP 401 {"successful": false, "message": "...", "status": "UNAUTHORIZED"}
 *
 * ## Verifying with a device key
 *
 * The same endpoint and body, with these headers in place of `X-API-Key`:
 *
 *     X-Device-Id:  <id returned by registration>
 *     X-Timestamp:  <seconds since 1970, service time>
 *     X-Nonce:      <32 hex characters, new for every request>
 *     X-Signature:  <base64 of the DER-encoded SHA256withECDSA signature>
 *
 * The signature covers these five lines joined by `\n`, as UTF-8:
 *
 *     VerifyKit-v1
 *     <X-Device-Id>
 *     <X-Timestamp>
 *     <X-Nonce>
 *     <lower-case hex SHA-256 of the exact request body bytes>
 *
 * The service looks the device up, checks the signature against its stored public
 * key, rejects a timestamp too far from its own clock (the allowed difference must be
 * at least two minutes) and rejects a nonce it has already seen. On top of the replies
 * above it can answer:
 *
 *     -> HTTP 401 {"status": "DEVICE_UNKNOWN"}          (SDK registers again and re-sends once)
 *     -> HTTP 401 {"status": "TIMESTAMP_OUT_OF_RANGE"}  (SDK corrects its clock from the
 *                                                        Date header and re-sends once)
 *     -> HTTP 401 / 403 with any other status           (signature wrong, device blocked, ...)
 *
 * ## Registering a device
 *
 * Both requests carry `X-API-Key` when the app was given one.
 *
 *     POST {baseUrl}/device/challenge
 *     {}
 *     -> {"successful": true, "challenge": "<opaque text, single use, short-lived>"}
 *
 *     POST {baseUrl}/device/register
 *     {"challenge": "<the same text>", "certificateChain": ["<base64 DER>", ...]}
 *     -> {"successful": true, "deviceId": "<id>"}
 *     -> HTTP 403 {"status": "DEVICE_NOT_SUPPORTED"}    (proof is not hardware-backed / not trusted)
 *     -> HTTP 403 {"status": "APP_NOT_REGISTERED"}      (package name unknown, or its signing
 *                                                        certificate is not approved)
 *
 * `certificateChain` is the Android Key Attestation chain, the new key's certificate
 * first. The attestation challenge inside it is the UTF-8 bytes of `challenge`. The
 * service takes the app's package name and signing-certificate digest from the
 * attestation, never from anything the app sends separately.
 *
 * A package the service has not seen before is registered under the company whose
 * API key the request carries, while that company is allowed another app.
 *
 * A signing certificate the service has not seen before for a package is approved on
 * the spot when the request carries a valid API key of the company that owns the
 * package and that key still has room: a production key approves the first few
 * certificates of an app, a development key approves test certificates. Otherwise
 * the certificate waits for manual approval and the reply is `APP_NOT_REGISTERED`.
 */
internal object ApiContract {
    const val DEFAULT_BASE_URL = "https://7b18ijg6ll.execute-api.us-east-1.amazonaws.com/prod/"

    const val STATUS_DEVICE_UNKNOWN = "DEVICE_UNKNOWN"
    const val STATUS_TIMESTAMP_OUT_OF_RANGE = "TIMESTAMP_OUT_OF_RANGE"
    const val STATUS_DEVICE_NOT_SUPPORTED = "DEVICE_NOT_SUPPORTED"

    private const val VERIFY_PATH = "verifySdk"
    private const val CHALLENGE_PATH = "device/challenge"
    private const val REGISTER_PATH = "device/register"

    private const val API_KEY_HEADER = "X-API-Key"
    private const val DEVICE_ID_HEADER = "X-Device-Id"
    private const val TIMESTAMP_HEADER = "X-Timestamp"
    private const val NONCE_HEADER = "X-Nonce"
    private const val SIGNATURE_HEADER = "X-Signature"
    private const val SIGNATURE_VERSION = "VerifyKit-v1"

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Serializable
    private data class VerifyRequestDto(val pin: String)

    @Serializable
    private data class RegisterRequestDto(val challenge: String, val certificateChain: List<String>)

    @Serializable
    private data class ReplyDto(
        val successful: Boolean? = null,
        val message: String? = null,
        val status: String? = null,
        val challenge: String? = null,
        val deviceId: String? = null,
    )

    /** A response from the service, read into memory. */
    class Reply(
        val httpCode: Int,
        /** False when the body was not JSON of the expected shape. */
        val isJson: Boolean,
        val successful: Boolean?,
        val message: String?,
        val status: String?,
        val challenge: String?,
        val deviceId: String?,
        val retryAfterSeconds: Long?,
        /** The service's clock when it answered, from the `Date` header. */
        val serverTimeMillis: Long?,
    ) {
        val isHttpSuccess: Boolean get() = httpCode in 200..299
    }

    fun verifyRequest(baseUrl: HttpUrl, code: String, apiKey: String): Request =
        post(baseUrl, VERIFY_PATH, verifyBody(code))
            .header(API_KEY_HEADER, apiKey)
            .build()

    /** A verification signed by this installation's device key. See the class comment. */
    @Throws(DeviceKeyException::class)
    fun signedVerifyRequest(
        baseUrl: HttpUrl,
        code: String,
        deviceId: String,
        timestampSeconds: Long,
        nonce: String,
        sign: (ByteArray) -> ByteArray,
    ): Request {
        val body = verifyBody(code)
        val bodyHash = body.encodeUtf8().sha256().hex()
        val toSign = listOf(SIGNATURE_VERSION, deviceId, timestampSeconds.toString(), nonce, bodyHash)
            .joinToString("\n")
        val signature = sign(toSign.toByteArray(Charsets.UTF_8)).toByteString().base64()

        return post(baseUrl, VERIFY_PATH, body)
            .header(DEVICE_ID_HEADER, deviceId)
            .header(TIMESTAMP_HEADER, timestampSeconds.toString())
            .header(NONCE_HEADER, nonce)
            .header(SIGNATURE_HEADER, signature)
            .build()
    }

    fun challengeRequest(baseUrl: HttpUrl, apiKey: String?): Request =
        post(baseUrl, CHALLENGE_PATH, "{}").withApiKey(apiKey).build()

    fun registerRequest(
        baseUrl: HttpUrl,
        apiKey: String?,
        challenge: String,
        certificateChain: List<ByteArray>,
    ): Request {
        val dto = RegisterRequestDto(challenge, certificateChain.map { it.toByteString().base64() })
        return post(baseUrl, REGISTER_PATH, json.encodeToString(RegisterRequestDto.serializer(), dto))
            .withApiKey(apiKey)
            .build()
    }

    private fun Request.Builder.withApiKey(apiKey: String?): Request.Builder =
        apply { if (apiKey != null) header(API_KEY_HEADER, apiKey) }

    /** Reads [response] into memory. Does not judge it; see [verdict] and [error]. */
    fun read(response: Response): Reply {
        val body = response.body?.string().orEmpty()
        val dto = try {
            json.decodeFromString(ReplyDto.serializer(), body)
        } catch (_: IllegalArgumentException) {
            null
        }
        return Reply(
            httpCode = response.code,
            isJson = dto != null,
            successful = dto?.successful,
            message = dto?.message?.takeIf { it.isNotBlank() },
            status = dto?.status?.trim()?.uppercase()?.takeIf { it.isNotEmpty() },
            challenge = dto?.challenge?.takeIf { it.isNotBlank() },
            deviceId = dto?.deviceId?.takeIf { it.isNotBlank() },
            retryAfterSeconds = response.header("Retry-After")?.trim()?.toLongOrNull(),
            serverTimeMillis = response.headers.getDate("Date")?.time,
        )
    }

    /** Turns the reply to a verification into a result, or throws the matching [VerifyKitException]. */
    fun verdict(code: String, reply: Reply): VerificationResult {
        requireUsable(reply, "verification")
        if (reply.status == null) {
            // No verdict. If the server says the request itself failed, surface its message.
            if (reply.successful == false) throw VerifyKitException.Server(reply.httpCode, reply.message)
            throw VerifyKitException.InvalidResponse("The verification response had no status.")
        }
        return VerificationResult(code = code, status = mapStatus(reply.status), message = reply.message)
    }

    /** The challenge from the reply to [challengeRequest], or throws. */
    fun challenge(reply: Reply): String {
        requireUsable(reply, "registration")
        return reply.challenge ?: throw incomplete(reply, "The registration response had no challenge.")
    }

    /** The device ID from the reply to [registerRequest], or throws. */
    fun deviceId(reply: Reply): String {
        requireUsable(reply, "registration")
        return reply.deviceId ?: throw incomplete(reply, "The registration response had no device ID.")
    }

    private fun requireUsable(reply: Reply, what: String) {
        if (!reply.isHttpSuccess) throw error(reply)
        if (!reply.isJson) throw VerifyKitException.InvalidResponse("The $what response was not valid JSON.")
    }

    private fun incomplete(reply: Reply, description: String): VerifyKitException =
        if (reply.successful == false) {
            VerifyKitException.Server(reply.httpCode, reply.message)
        } else {
            VerifyKitException.InvalidResponse(description)
        }

    /** The exception for a reply whose HTTP status reports a failure. */
    fun error(reply: Reply): VerifyKitException = when (reply.httpCode) {
        401, 403 -> VerifyKitException.Unauthorized(reply.httpCode, reply.message)
        429 -> VerifyKitException.RateLimited(reply.retryAfterSeconds, reply.message)
        else -> VerifyKitException.Server(reply.httpCode, reply.message)
    }

    // Anything unrecognised (including the server's own "UNKNOWN") maps to UNKNOWN, so a
    // status added on the server later does not crash apps on an older SDK.
    private fun mapStatus(status: String): VerificationStatus = when (status) {
        "GENUINE" -> VerificationStatus.GENUINE
        "FAKE" -> VerificationStatus.FAKE
        "USED" -> VerificationStatus.USED
        "USER_ERROR" -> VerificationStatus.INVALID_CODE
        else -> VerificationStatus.UNKNOWN
    }

    private fun verifyBody(code: String): String =
        json.encodeToString(VerifyRequestDto.serializer(), VerifyRequestDto(code))

    private fun post(baseUrl: HttpUrl, path: String, body: String): Request.Builder =
        Request.Builder()
            .url(baseUrl.newBuilder().addPathSegments(path).build())
            .header("Accept", "application/json")
            .header("User-Agent", "VerifyKit-Android/${BuildConfig.SDK_VERSION}")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
}
