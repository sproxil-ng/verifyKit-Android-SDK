package com.sproxil.verifykit.internal

import android.annotation.TargetApi
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/** The device's secure hardware could not create or use the key. */
internal class DeviceKeyException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The key pair that identifies this installation. The private key is created inside
 * the device's secure hardware and can never be read out, only asked to sign.
 */
internal interface DeviceKeyStore {
    /** False on devices that cannot produce a hardware-backed proof at all. */
    val isSupported: Boolean

    /**
     * Creates a new key pair, replacing any earlier one, and returns the certificate
     * chain that proves where it was created: the key's own certificate first, each
     * one DER-encoded. [challenge] is embedded in that proof.
     */
    @Throws(DeviceKeyException::class)
    fun generate(challenge: ByteArray): List<ByteArray>

    /** Signs [data] with SHA256withECDSA. The signature is DER-encoded. */
    @Throws(DeviceKeyException::class)
    fun sign(data: ByteArray): ByteArray

    /** Removes the key pair. Does nothing if there is none. */
    fun delete()
}

/** [DeviceKeyStore] backed by the Android Keystore. Key attestation needs Android 7.0. */
internal class AndroidDeviceKeyStore(private val alias: String) : DeviceKeyStore {

    override val isSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N

    override fun generate(challenge: ByteArray): List<ByteArray> {
        if (!isSupported) throw DeviceKeyException("Key attestation needs Android 7.0 or newer.")
        return guarded("create") { generateAttested(challenge) }
    }

    @TargetApi(Build.VERSION_CODES.N)
    private fun generateAttested(challenge: ByteArray): List<ByteArray> {
        val keyStore = keyStore()
        keyStore.deleteEntry(alias)

        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setAttestationChallenge(challenge)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run {
            initialize(spec)
            generateKeyPair()
        }

        val chain = keyStore.getCertificateChain(alias)
            ?: throw DeviceKeyException("The device returned no certificate chain for the key.")
        return chain.map { it.encoded }
    }

    override fun sign(data: ByteArray): ByteArray = guarded("use") {
        val key = keyStore().getKey(alias, null) as? PrivateKey
            ?: throw DeviceKeyException("This installation has no device key.")
        Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(data)
            sign()
        }
    }

    override fun delete() {
        try {
            keyStore().deleteEntry(alias)
        } catch (_: Exception) {
            // Nothing useful to do: the next registration replaces the entry anyway.
        }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    // The Keystore reports trouble through checked exceptions, IOExceptions and, on
    // some devices, bare runtime exceptions. All of them mean the same thing here.
    private inline fun <T> guarded(action: String, block: () -> T): T =
        try {
            block()
        } catch (e: DeviceKeyException) {
            throw e
        } catch (e: Exception) {
            throw DeviceKeyException("The device could not $action its key: ${e.message}", e)
        }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
    }
}
