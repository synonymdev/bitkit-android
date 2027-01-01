package to.bitkit.onchain

import android.content.Context
import com.synonym.bitkitcore.AddressType
import com.synonym.vssclient.LdkOnchainIndexState
import com.synonym.vssclient.LdkOnchainRevealIndex
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.data.backup.VssBackupClientLdk
import to.bitkit.env.Env
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration

/** What the store of ldk-node says about one account. */
enum class OnchainLdkIndexState {
    /** The account's wallet data was read. Without an index in it, ldk-node revealed nothing of the account. */
    READ,

    /** The store holds no wallet data of the account: ldk-node never loaded it. */
    ABSENT,

    /** The account's wallet data cannot be decrypted or decoded, now or later. What it revealed is not known. */
    UNREADABLE,
}

/**
 * How far ldk-node went on one account's receive addresses, read from the wallet data it keeps in VSS.
 *
 * @property storageSuffix The account as ldk-node names its storage, see [ldkStorageSuffix].
 * @property receiveIndex The last receive index ldk-node revealed, the index itself and not the next one. Null when it
 * revealed none.
 * @property unidentifiedIndex The last index of a keychain that is neither receive nor change. ldk-node writes no such
 * entry; one that is there counts as a receive index, because too many revealed addresses are safe and too few are not.
 * @property state Whether the indexes are what the store holds. Without [OnchainLdkIndexState.READ] there are none.
 */
data class OnchainLdkRevealIndex(
    val storageSuffix: String,
    val receiveIndex: UInt?,
    val unidentifiedIndex: UInt? = null,
    val state: OnchainLdkIndexState = OnchainLdkIndexState.READ,
) {
    companion object {
        fun absent(storageSuffix: String) =
            OnchainLdkRevealIndex(storageSuffix, null, null, OnchainLdkIndexState.ABSENT)

        fun unreadable(storageSuffix: String) =
            OnchainLdkRevealIndex(storageSuffix, null, null, OnchainLdkIndexState.UNREADABLE)
    }

    val storedIndexes: List<UInt> get() = listOfNotNull(receiveIndex, unidentifiedIndex)

    /**
     * The index the account's receive addresses are revealed to. The change index is not needed: bitkit-core picks the
     * lowest change address no transaction pays, and a scan finds the paid ones.
     */
    val revealIndex: UInt? get() = storedIndexes.maxOrNull()
}

sealed class OnchainLdkImportError(message: String) : AppError(message) {
    /** No answer within the time the import waits for the VSS server. */
    class TimedOut : OnchainLdkImportError("No answer from VSS in time")

    /** The answer is not about exactly the accounts that were asked for, each once. */
    class UnexpectedAnswer : OnchainLdkImportError("VSS answered about other accounts than were asked for")

    /**
     * The store holds wallet data of none of the accounts. A store that ldk-node never wrote to and a store that is
     * not this wallet's look the same.
     */
    class EmptyStore : OnchainLdkImportError("VSS holds no wallet data of ldk-node")

    /** The app reads ldk-node's store of wallet 0 only. */
    class UnsupportedWallet : OnchainLdkImportError("Only wallet 0 has a store of ldk-node")

    /**
     * The keychain holds another mnemonic or passphrase than the wallet was opened with. Its store says nothing about
     * this wallet, so nothing is read.
     */
    class SeedChanged : OnchainLdkImportError("The stored seed is not the one of the open wallet")

    /**
     * True for an answer that will be the same at every later try. Such an answer does not keep the import pending:
     * the recovery scan stands in for it.
     */
    val isFinal: Boolean get() = this !is TimedOut && this !is SeedChanged
}

/**
 * The secondary namespace ldk-node keeps the account's wallet data under: the address type for account 0, and
 * `<type>_<n>` for account `n` from 1 (ldk-node `src/config.rs`).
 */
val OnchainAccount.ldkStorageSuffix: String
    get() {
        val type = when (addressType) {
            AddressType.P2PKH -> "legacy"
            AddressType.P2SH -> "nested_segwit"
            AddressType.P2WPKH -> "native_segwit"
            AddressType.P2TR -> "taproot"
            else -> throw AppError("Unsupported address type '$addressType'")
        }
        return if (accountIndex == 0u) type else "${type}_$accountIndex"
    }

/** The parts of the index import that need no open wallet. [OnchainWalletService.importLdkIndexes] applies them. */
object OnchainLdkIndexImport {
    /**
     * Account 0 of every address type, loaded or not: a type the user turned off may have handed out addresses.
     *
     * They are asked for at every read, also when they were imported before. Native segwit has to be: a wallet from
     * before ldk-node had address types keeps its index under a key the reader only looks at for that account. And
     * with all four an answer without any account says the same about the store whichever account is still pending.
     */
    val mainAccounts: List<OnchainAccount> =
        listOf(AddressType.P2WPKH, AddressType.P2TR, AddressType.P2SH, AddressType.P2PKH).map { OnchainAccount(it) }

    /** The suffixes to ask for [accounts], each once. */
    fun storageSuffixes(accounts: List<OnchainAccount>): List<String> =
        (mainAccounts + accounts).map { it.ldkStorageSuffix }.distinct()

    /**
     * The answer by suffix. The reader answers about each account that was asked for, once. An answer that leaves one
     * out, names another or names one twice is not understood, and nothing of it is used. An answer in which every
     * account is absent is a store with nothing of ldk-node in it.
     */
    fun bySuffix(answer: List<OnchainLdkRevealIndex>, asked: List<String>): Map<String, OnchainLdkRevealIndex> {
        val bySuffix = answer.associateBy { it.storageSuffix }
        if (bySuffix.size != answer.size || bySuffix.keys != asked.toSet()) {
            throw OnchainLdkImportError.UnexpectedAnswer()
        }
        if (answer.all { it.state == OnchainLdkIndexState.ABSENT }) throw OnchainLdkImportError.EmptyStore()
        return bySuffix
    }

    /**
     * Whether [directory], the one ldk-node was given for a wallet, holds anything. A missing directory and an empty
     * one hold nothing. One that cannot be listed is not a sign that ldk-node never ran.
     */
    fun ldkNodeLeftFiles(directory: File): Boolean {
        if (!directory.exists()) return false
        return directory.list()?.isNotEmpty() ?: true
    }

    /**
     * Runs [operation] in [scope] and stops waiting for it after [timeout], with [OnchainLdkImportError.TimedOut].
     * The calls behind the reader may not end when they are cancelled, so the operation is left to finish on its own
     * and its late answer is dropped. A caller that is cancelled stops waiting at once.
     */
    suspend fun <T> withDeadline(timeout: Duration, scope: CoroutineScope, operation: suspend () -> T): T {
        val work = scope.async { runCatching { operation() } }
        val result = try {
            withTimeoutOrNull(timeout) { work.await() }
        } finally {
            // Asked to stop, and not waited for
            work.cancel()
        }
        return (result ?: throw OnchainLdkImportError.TimedOut()).getOrElse {
            // A cancellation inside the operation is its own failure: the caller of this was not cancelled
            throw if (it is CancellationException) OnchainLdkReadInterrupted(it) else it
        }
    }
}

/** The read was stopped from inside, as when the VSS clients are shut down for another wallet. It can be retried. */
class OnchainLdkReadInterrupted(cause: Throwable) : AppError("The read of ldk-node's indexes was interrupted", cause)

/** What the import needs from outside the wallet: the VSS read, and whether ldk-node left files on the device. */
@Singleton
class OnchainLdkIndexReader @Inject constructor(
    @ApplicationContext private val context: Context,
    private val vssBackupClientLdk: VssBackupClientLdk,
) {
    private companion object {
        const val TAG = "OnchainLdkIndexReader"
        const val LDK_DIRECTORY = "ldk"
    }

    /**
     * Reads the indexes of the accounts named by [storageSuffixes] for the wallet of [mnemonic], which is the app's
     * wallet number [walletIndex]. It writes nothing. The answer has one entry for each account. A failure of the
     * whole read throws and can pass; an account whose data cannot be read is an entry that says so.
     */
    suspend fun read(
        walletIndex: Int,
        storageSuffixes: List<String>,
        mnemonic: String,
        passphrase: String?,
    ): List<OnchainLdkRevealIndex> {
        // The client's LDK store is the one of wallet 0
        if (walletIndex != 0) throw OnchainLdkImportError.UnsupportedWallet()
        return vssBackupClientLdk.ldkOnchainRevealIndexes(storageSuffixes, mnemonic, passphrase)
            .getOrThrow()
            .map { it.toRevealIndex() }
    }

    // The reason of the client is for the log only. Nothing is decided by its text.
    private fun LdkOnchainRevealIndex.toRevealIndex(): OnchainLdkRevealIndex = when (val state = state) {
        is LdkOnchainIndexState.Read ->
            OnchainLdkRevealIndex(storageSuffix, state.receiveIndex, state.unidentifiedIndex)

        is LdkOnchainIndexState.Absent -> OnchainLdkRevealIndex.absent(storageSuffix)

        is LdkOnchainIndexState.Unreadable -> {
            Logger.error(
                "Failed to read what ldk-node stored for '$storageSuffix': ${redacted(state.reason)}",
                context = TAG,
            )
            OnchainLdkRevealIndex.unreadable(storageSuffix)
        }
    }

    /**
     * Whether anything on the device says that ldk-node ran this wallet: its storage directory holds a file. A wallet
     * wipe removes the directory, and nothing creates it.
     */
    fun ldkNodeRan(walletIndex: Int): Boolean =
        OnchainLdkIndexImport.ldkNodeLeftFiles(ldkDirectory(walletIndex))

    /**
     * Deletes what ldk-node left on this phone for the wallet, for a wipe. Its data in VSS stays. A directory that is
     * missing is as good as deleted; one that cannot be deleted throws [LdkFilesNotDeleted].
     */
    fun deleteLdkFiles(walletIndex: Int) {
        val directory = ldkDirectory(walletIndex)
        if (directory.exists() && !directory.deleteRecursively()) throw LdkFilesNotDeleted()
    }

    private fun ldkDirectory(walletIndex: Int) =
        File(context.filesDir, "${Env.network.name.lowercase()}/wallet$walletIndex/$LDK_DIRECTORY")
}

/** With files of ldk-node still there, a new wallet would look like one that ldk-node ran. */
class LdkFilesNotDeleted : AppError("Failed to delete the files of ldk-node")
