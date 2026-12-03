package to.bitkit.data.keychain

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class AndroidKeyStore(
    private val alias: String,
    private val password: CharArray? = null,
    private val isStrongBoxPreferred: Boolean = true,
) {
    companion object {
        private const val TYPE = "AndroidKeyStore"

        private fun load() = KeyStore.getInstance(TYPE).apply { load(null) }

        fun containsAlias(alias: String): Boolean = load().containsAlias(alias)
    }

    private val algorithm = KeyProperties.KEY_ALGORITHM_AES
    private val blockMode = KeyProperties.BLOCK_MODE_GCM
    private val padding = KeyProperties.ENCRYPTION_PADDING_NONE
    private val transformation = "$algorithm/$blockMode/$padding"

    private val ivLength = 12 // GCM typically uses a 12-byte IV

    private val keyStore get() = load()

    private fun generateKey() {
        try {
            generate(isStrongboxBacked = isStrongBoxPreferred)
        } catch (_: StrongBoxUnavailableException) {
            generate(isStrongboxBacked = false)
        }
    }

    private fun generate(isStrongboxBacked: Boolean) {
        val generator = KeyGenerator.getInstance(algorithm, TYPE)
        generator.init(buildSpec(isStrongboxBacked))
        generator.generateKey()
    }

    private fun buildSpec(isStrongboxBacked: Boolean): KeyGenParameterSpec {
        val spec = KeyGenParameterSpec
            .Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(blockMode)
            .setEncryptionPaddings(padding)
            .setRandomizedEncryptionRequired(true)
            .setKeySize(256)
            .setIsStrongBoxBacked(isStrongboxBacked)
            .build()
        return spec
    }

    @Synchronized
    fun encrypt(data: ByteArray): ByteArray {
        // A freshly loaded keystore returns null only for a missing key: containsAlias also reports false on lookup
        // errors, and a cached instance keeps a dead binder after a keystore restart on API 28-30
        val secretKey = keyStore.getKey(alias, password) as SecretKey?
            ?: run {
                generateKey()
                keyStore.getKey(alias, password) as SecretKey
            }

        val cipher = Cipher.getInstance(transformation).apply { init(Cipher.ENCRYPT_MODE, secretKey) }
        val ciphertext = cipher.doFinal(data)

        val iv = cipher.iv
        check(iv.size == ivLength) { "Unexpected IV length: ${iv.size} ≠ $ivLength" }

        // Combine the IV and encrypted data into a single byte array
        return iv + ciphertext
    }

    @Synchronized
    fun decrypt(data: ByteArray): ByteArray {
        val secretKey = checkNotNull(keyStore.getKey(alias, password) as SecretKey?) { "Missing key '$alias'" }

        // Extract the IV from the beginning of the blob
        val iv = data.sliceArray(0 until ivLength)
        val actualEncryptedData = data.sliceArray(ivLength until data.size)

        val spec = GCMParameterSpec(128, iv)
        val cipher = Cipher.getInstance(transformation).apply { init(Cipher.DECRYPT_MODE, secretKey, spec) }

        val decryptedDataBytes = cipher.doFinal(actualEncryptedData)
        return decryptedDataBytes
    }

    @Synchronized
    fun resetEncryptionKey() {
        if (keyStore.containsAlias(alias)) {
            keyStore.deleteEntry(alias)
        }
        generateKey()
    }

    @Synchronized
    fun deleteKey() {
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
    }

    @Synchronized
    fun containsAlias(): Boolean = keyStore.containsAlias(alias)
}
