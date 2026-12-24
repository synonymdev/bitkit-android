package to.bitkit.data.paykit

import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Seals the store's values with its own key in this process, as a call to the Keystore for each takes far longer. Takes
 * the key over and clears the bytes it was given in.
 */
internal class PaykitDataCipher(key: ByteArray) {
    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_LENGTH = 32
        private const val NONCE_LENGTH = 12
        private const val TAG_LENGTH = 16

        private val random = SecureRandom()

        /** Android's own AES. The app puts BouncyCastle before it, whose AES runs in Java and takes far longer. */
        private val provider: Provider? = Security.getProvider("AndroidOpenSSL")

        fun newKey(): ByteArray = randomBytes(KEY_LENGTH)

        private fun randomBytes(count: Int) = ByteArray(count).also { random.nextBytes(it) }
    }

    private val key = SecretKeySpec(key, "AES").also { key.fill(0) }

    fun seal(data: ByteArray): ByteArray {
        val nonce = randomBytes(NONCE_LENGTH)
        return nonce + cipher(Cipher.ENCRYPT_MODE, nonce).doFinal(data)
    }

    fun open(data: ByteArray): ByteArray {
        if (data.size < NONCE_LENGTH + TAG_LENGTH) throw AEADBadTagException()
        val nonce = data.copyOf(NONCE_LENGTH)
        return cipher(Cipher.DECRYPT_MODE, nonce).doFinal(data, NONCE_LENGTH, data.size - NONCE_LENGTH)
    }

    private fun cipher(mode: Int, nonce: ByteArray): Cipher {
        val cipher = provider?.let { Cipher.getInstance(TRANSFORMATION, it) } ?: Cipher.getInstance(TRANSFORMATION)
        return cipher.apply { init(mode, key, GCMParameterSpec(TAG_LENGTH * Byte.SIZE_BITS, nonce)) }
    }
}
