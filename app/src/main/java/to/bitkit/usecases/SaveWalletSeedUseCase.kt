package to.bitkit.usecases

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import to.bitkit.data.CacheStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.onchain.OnchainCreatedMark
import to.bitkit.onchain.OnchainWalletService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Stores the seed of a wallet that is created, restored or imported. The caller holds the turn of
 * [to.bitkit.data.WalletConnectionRecovery.withIdentityChange].
 *
 * A stored seed is what makes a wallet exist, so it is written last: an app that dies on the way has no wallet, and
 * the next try starts over. Everything before it touches only files of bitkit-core's on-chain wallet, the passphrase,
 * the marker of an owed restore and the cache. Nothing here deletes ldk-node's files, the remote backup or a file of
 * the old app.
 */
@Singleton
class SaveWalletSeedUseCase @Inject constructor(
    private val keychain: Keychain,
    private val onchainWallet: OnchainWalletService,
    private val createdMark: OnchainCreatedMark,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val cacheStore: CacheStore,
) {
    private companion object {
        const val TAG = "SaveWalletSeedUseCase"
    }

    /** Throws [WalletAlreadyExists] when a seed is stored, and the keychain's own error when that cannot be read. */
    fun requireNoSeed() {
        if (keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)) throw WalletAlreadyExists()
    }

    /**
     * For words that were just made up, which no other phone can have used. The mark that says so goes first: a seed
     * without it owes a scan of a wallet that has nothing.
     */
    suspend fun saveCreated(mnemonic: String, passphrase: String?) {
        requireNoSeed()
        onchainWallet.stopForSeed()
        withContext(ioDispatcher) {
            runSuspendCatching { createdMark.write(walletIndex = 0, mnemonic, passphrase) }
                .onFailure { Logger.warn("Failed to mark the wallet as created here", it, context = TAG) }
        }
        save(mnemonic, passphrase) {
            // Left by a restore that died before its seed was stored. No backup can exist for words made up here
            keychain.delete(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)
        }
    }

    /**
     * For words the user had before. An on-chain store that is still here could be out of date for them. With
     * [isRestored] the user entered them; without it they come from the React Native app on this phone, and only the
     * limit of the wait and the marker are different, see [OnchainWalletService.wipeForSeed].
     *
     * The marker says that the backup of the words is still to be read, as the restore itself writes it when it
     * begins. An app that dies between the seed and the restore would else open the wallet as one without a backup,
     * and upload over it. For words of the old app it stays as it is: no restore follows their import.
     */
    suspend fun saveExisting(mnemonic: String, passphrase: String?, walletIndex: Int = 0, isRestored: Boolean = false) {
        requireNoSeed()
        onchainWallet.wipeForSeed(walletIndex, isRestored)
        save(mnemonic, passphrase) {
            if (isRestored) keychain.upsertString(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name, "")
        }
    }

    /** [mark] ends on disk or throws, and then no seed is stored. */
    private suspend fun save(mnemonic: String, passphrase: String?, mark: suspend () -> Unit) {
        // On a phone set up from a backup they are of another wallet
        cacheStore.update {
            it.resetBip21().copy(
                balance = null,
                usdtDisplayBalance = null,
                lastShownOnchainAddress = "",
                toldOnchainReceipts = emptyList(),
                openPayments = emptyList(),
                isOpenPaymentsRead = false,
                heldRequests = emptyList(),
                replacedRequests = emptyList(),
                sparkSentDeposits = emptyMap(),
            )
        }
        // Nobody asks for a passphrase that is there without a seed, and the words alone would not restore the wallet
        keychain.delete(Keychain.Key.BIP39_PASSPHRASE.name)
        if (!passphrase.isNullOrEmpty()) keychain.saveString(Keychain.Key.BIP39_PASSPHRASE.name, passphrase)
        mark()
        keychain.saveString(Keychain.Key.BIP39_MNEMONIC.name, mnemonic)
    }
}

class WalletAlreadyExists : AppError("There is already a wallet on this phone.")
