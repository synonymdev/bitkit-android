package to.bitkit.data.backup

import com.synonym.vssclient.vssDeriveStoreId
import to.bitkit.data.keychain.Keychain
import to.bitkit.env.Env
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.TimeSource

@Singleton
class VssStoreIdProvider internal constructor(
    private val keychain: Keychain,
    private val deriveStoreId: (prefix: String, mnemonic: String, passphrase: String?) -> String,
) {
    @Inject
    constructor(keychain: Keychain) : this(
        keychain = keychain,
        deriveStoreId = { prefix, mnemonic, passphrase -> vssDeriveStoreId(prefix, mnemonic, passphrase) },
    )

    private val cacheMap: MutableMap<Int, CachedStoreId> = ConcurrentHashMap()

    private val digestSalt = ByteArray(DIGEST_SALT_SIZE).also { SecureRandom().nextBytes(it) }

    /**
     * Returns the store id of [mnemonic] and [passphrase], which the caller read from the keychain and goes on to
     * use: the store then always belongs to those secrets. A cached id is returned only for the secrets it was
     * derived from, so an id cached for a wallet that was since wiped, restored or replaced is never returned for
     * another one. Callers that arrive together derive once.
     */
    fun getVssStoreId(walletIndex: Int, mnemonic: String, passphrase: String?): String {
        val secretsDigest = secretsDigest(mnemonic, passphrase)
        synchronized(this) {
            cacheMap[walletIndex]?.takeIf { it.isFor(secretsDigest) }?.let { return it.storeId }

            val start = TimeSource.Monotonic.markNow()
            val storeId = deriveStoreId(Env.vssStoreIdPrefix, mnemonic, passphrase)
            val deriveMs = start.elapsedNow().inWholeMilliseconds
            cacheMap[walletIndex] = CachedStoreId(secretsDigest, storeId)
            Logger.info("Derived VSS store id for wallet[$walletIndex] in '${deriveMs}ms'", context = TAG)
            return storeId
        }
    }

    /** Throws unless the wallet stored under [walletIndex] is the current one. */
    fun getBackupWalletBinding(walletIndex: Int): String {
        val mnemonic = keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name, walletIndex)
            ?: throw ServiceError.MnemonicNotFound()
        val passphrase = keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name, walletIndex)
        if (walletIndex != keychain.currentWalletIndex()) {
            val currentMnemonic = keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)
                ?: throw ServiceError.MnemonicNotFound()
            val currentPassphrase = keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)
            val isCurrentWallet = MessageDigest.isEqual(
                secretsDigest(mnemonic, passphrase),
                secretsDigest(currentMnemonic, currentPassphrase),
            )
            check(isCurrentWallet) { "Backup namespace does not match original indexed wallet" }
        }
        val storeId = getVssStoreId(walletIndex, mnemonic, passphrase)
        return MessageDigest.getInstance("SHA-256").digest(storeId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** Waits for a derivation in flight, so the id it caches is cleared too. */
    fun clearCache() {
        synchronized(this) { cacheMap.clear() }
    }

    private fun secretsDigest(mnemonic: String, passphrase: String?): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val mnemonicBytes = mnemonic.toByteArray(Charsets.UTF_8)
        val passphraseBytes = passphrase?.toByteArray(Charsets.UTF_8)
        try {
            digest.update(digestSalt)
            digest.update(mnemonicBytes.size.toString().toByteArray(Charsets.UTF_8))
            digest.update(SEPARATOR)
            digest.update(mnemonicBytes)
            digest.update(if (passphraseBytes == null) PASSPHRASE_ABSENT else PASSPHRASE_PRESENT)
            passphraseBytes?.let { digest.update(it) }
            return digest.digest()
        } finally {
            mnemonicBytes.fill(0)
            passphraseBytes?.fill(0)
        }
    }

    private class CachedStoreId(private val secretsDigest: ByteArray, val storeId: String) {
        fun isFor(secretsDigest: ByteArray): Boolean = MessageDigest.isEqual(this.secretsDigest, secretsDigest)
    }

    companion object {
        private const val TAG = "VssStoreIdProvider"
        private const val DIGEST_SALT_SIZE = 32
        private const val SEPARATOR: Byte = 0x3A
        private const val PASSPHRASE_ABSENT: Byte = 0
        private const val PASSPHRASE_PRESENT: Byte = 1
    }
}
