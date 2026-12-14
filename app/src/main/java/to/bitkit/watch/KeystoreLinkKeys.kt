package to.bitkit.watch

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import dagger.hilt.android.qualifiers.ApplicationContext
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.LinkKeyStore
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The link keys as AES-256-GCM keys imported into AndroidKeyStore: StrongBox when the phone has one that takes the
 * key (Android 12 and later), else the trusted execution environment. Once imported a key cannot be read back.
 * Unlike the seed key they are not bound to an unlocked phone, so the watch's status can be read while it is locked;
 * they protect settings and commands, never funds. The watch app's `KeystoreLinkKeys` is the same class but for
 * that API check.
 */
@Singleton
class KeystoreLinkKeys @Inject constructor(
    @ApplicationContext private val context: Context,
) : LinkKeyStore {
    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val ALIAS_PREFIX = "wearlink."
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }

    private val keyStore: KeyStore by lazy { KeyStore.getInstance(KEYSTORE).apply { load(null) } }

    override fun import(alias: String, key: ByteArray) = guarded {
        val entry = KeyStore.SecretKeyEntry(SecretKeySpec(key, KeyProperties.KEY_ALGORITHM_AES))
        // Importing into StrongBox needs API 31; an older phone keeps the keys in the trusted environment.
        val hasStrongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        if (hasStrongBox && runCatching { keyStore.setEntry(alias, entry, protection(isStrongBox = true)) }.isSuccess) {
            return@guarded
        }
        keyStore.setEntry(alias, entry, protection(isStrongBox = false))
    }

    override fun encrypt(alias: String, plaintext: ByteArray, aad: ByteArray): ByteArray = guarded {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(alias))
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintext)
        check(cipher.iv.size == IV_BYTES) { "Unexpected IV size" }
        cipher.iv + ciphertext
    }

    override fun decrypt(alias: String, blob: ByteArray, aad: ByteArray): ByteArray = guarded {
        if (blob.size <= IV_BYTES) throw LinkError.Rejected("too short")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(alias), GCMParameterSpec(TAG_BITS, blob, 0, IV_BYTES))
        cipher.updateAAD(aad)
        cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES)
    }

    override fun delete(alias: String) = guarded { keyStore.deleteEntry(alias) }

    override fun clear() = guarded {
        keyStore.aliases().toList().filter { it.startsWith(ALIAS_PREFIX) }.forEach(keyStore::deleteEntry)
    }

    private fun key(alias: String): SecretKey =
        keyStore.getKey(alias, null) as? SecretKey ?: throw LinkError.KeyFailure()

    private fun protection(isStrongBox: Boolean) =
        KeyProtection.Builder(KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setIsStrongBoxBacked(isStrongBox) }
            .build()

    private inline fun <T> guarded(block: () -> T): T = runCatching(block).getOrElse {
        val causes = generateSequence(it) { error -> error.cause }.take(MAX_CAUSE_DEPTH)
        throw when {
            it is LinkError -> it
            causes.any { cause -> cause is AEADBadTagException } -> LinkError.Rejected("not authentic")
            else -> LinkError.KeyFailure(it)
        }
    }
}

private const val MAX_CAUSE_DEPTH = 8
