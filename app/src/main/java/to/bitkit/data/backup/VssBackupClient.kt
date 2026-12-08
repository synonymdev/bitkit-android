package to.bitkit.data.backup

import com.synonym.vssclient.ConditionalKeyValue
import com.synonym.vssclient.ConditionalWriteException
import com.synonym.vssclient.KeyVersion
import com.synonym.vssclient.VssException
import com.synonym.vssclient.VssItem
import com.synonym.vssclient.vssDelete
import com.synonym.vssclient.vssDeriveStoreId
import com.synonym.vssclient.vssGet
import com.synonym.vssclient.vssListKeys
import com.synonym.vssclient.vssNewClientWithLnurlAuth
import com.synonym.vssclient.vssPutConditional
import com.synonym.vssclient.vssStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds

class MnemonicNotAvailableException : Exception("Mnemonic not available")

internal class BackupClientSetupTimeout(cause: TimeoutCancellationException) :
    AppError("Backup client setup timed out", cause)

internal suspend fun VssBackupClient.ensureSetupForUpload() {
    val result = setup()
    currentCoroutineContext().ensureActive()
    val error = result.exceptionOrNull()
    if (error is TimeoutCancellationException) throw BackupClientSetupTimeout(error)
    result.getOrThrow()
}

class VssMergeConflict(key: String) : AppError("VSS '$key' kept changing while merging")

@Singleton
class VssBackupClient @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val coordinator: VssClientCoordinator,
    private val keychain: Keychain,
) {
    suspend fun setup(walletIndex: Int = 0): Result<Unit> = withContext(ioDispatcher) {
        runCatching {
            coordinator.setup(VssClientCoordinator.Domain.APP) {
                val mnemonic = keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)
                    ?: throw MnemonicNotAvailableException()

                withTimeout(30.seconds) {
                    Logger.debug("VSS client setting up…", context = TAG)
                    val vssUrl = Env.vssServerUrl
                    val lnurlAuthServerUrl = Env.lnurlAuthServerUrl
                    Logger.verbose("Building VSS client with vssUrl: '$vssUrl'", context = TAG)
                    Logger.verbose("Building VSS client with lnurlAuthServerUrl: '$lnurlAuthServerUrl'", context = TAG)
                    if (lnurlAuthServerUrl.isBlank()) {
                        throw ServiceError.VssAuthRequired()
                    }
                    val passphrase = keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)
                    val vssStoreId = vssDeriveStoreId(Env.vssStoreIdPrefix, mnemonic, passphrase)

                    vssNewClientWithLnurlAuth(
                        baseUrl = vssUrl,
                        storeId = vssStoreId,
                        mnemonic = mnemonic,
                        passphrase = passphrase,
                        lnurlAuthServerUrl = lnurlAuthServerUrl,
                        keyDomain = Env.lnurlAuthKeyDomain,
                    )
                    Logger.info("VSS client setup for wallet[$walletIndex] with server: '$vssUrl'", context = TAG)
                }
            }
        }.onFailure {
            currentCoroutineContext().ensureActive()
            if (it is CancellationException && it !is TimeoutCancellationException) throw it
            Logger.error("VSS client setup error", it, context = TAG)
        }
    }

    class SetupRetryLogger {
        var onSuccess: (attempt: Int) -> Unit = {}
        var onRetry: (attempt: Int, maxAttempts: Int, delayMs: Long) -> Unit = { _, _, _ -> }
        var onExhausted: (maxAttempts: Int) -> Unit = {}
    }

    suspend fun setupWithRetry(
        maxAttempts: Int = 10,
        baseDelayMs: Long = 1000L,
        logger: SetupRetryLogger.() -> Unit,
    ): Result<Unit> = withContext(ioDispatcher) {
        coordinator.withWallet {
            val log = SetupRetryLogger().apply(logger)
            var attempt = 0
            while (attempt < maxAttempts) {
                val result = setup()
                if (result.isSuccess) {
                    log.onSuccess(attempt + 1)
                    return@withWallet Result.success(Unit)
                }
                val exception = result.exceptionOrNull()
                if (exception != null && exception !is MnemonicNotAvailableException) {
                    return@withWallet result
                }
                attempt++
                if (attempt < maxAttempts) {
                    val delayMs = baseDelayMs * attempt
                    log.onRetry(attempt, maxAttempts, delayMs)
                    delay(delayMs)
                }
            }
            log.onExhausted(maxAttempts)
            Result.failure(MnemonicNotAvailableException())
        }
    }

    suspend fun putObject(
        key: String,
        data: ByteArray,
    ): Result<VssItem> = withContext(ioDispatcher) {
        Logger.verbose("VSS 'putObject' call for '$key'", context = TAG)
        runSuspendCatching {
            coordinator.withClient(VssClientCoordinator.Domain.APP) {
                vssStore(
                    key = key,
                    value = data,
                )
            }
        }.onSuccess {
            Logger.verbose("VSS 'putObject' success for '$key' at version: '${it.version}'", context = TAG)
        }.onFailure {
            Logger.verbose("VSS 'putObject' error for '$key'", it, context = TAG)
        }
    }

    /**
     * Uploads [key] only over the stored copy it has just read, so a copy another device on the same wallet stored in
     * the meantime is never replaced unseen. Each try reads the stored copy and, unless it is still at [seenVersion]
     * (the version this device last wrote or merged), hands it to [merge] to fold into local state first; then it
     * stores what [build] returns over that copy's version. A copy stored in between starts the next try. A copy this
     * build cannot read or decode is written over, so it never blocks the upload. Returns the version stored.
     */
    suspend fun putMerged(
        key: String,
        seenVersion: Long,
        merge: suspend (stored: ByteArray) -> Unit,
        build: suspend () -> ByteArray,
    ): Result<Long> = withContext(ioDispatcher) {
        runSuspendCatching {
            coordinator.withClient(VssClientCoordinator.Domain.APP) {
                putMergedAdmitted(key, seenVersion, merge, build)
            }
        }.onFailure {
            Logger.verbose("VSS 'putMerged' error for '$key'", it, context = TAG)
        }
    }

    private suspend fun putMergedAdmitted(
        key: String,
        seenVersion: Long,
        merge: suspend (stored: ByteArray) -> Unit,
        build: suspend () -> ByteArray,
    ): Long {
        repeat(MERGE_ATTEMPTS) { attempt ->
            val stored = readStored(key)
            val value = stored?.value
            val isOwnCopy = value != null && isSeen(key, value)
            val isNew = stored != null && (stored.version != seenVersion || stored.version == LEGACY_VERSION)
            if (value != null && !isOwnCopy && isNew) {
                runSuspendCatching { merge(value).also { markSeen(key, value) } }.onFailure {
                    if (it !is IllegalArgumentException) throw it
                    Logger.warn("Replacing stored '$key' that this build cannot decode", it, context = TAG)
                }
            }
            val item = ConditionalKeyValue(key = key, value = build(), expectedVersion = stored?.version ?: 0)
            markSeen(key, item.value)
            try {
                val version = vssPutConditional(listOf(item)).single().version
                Logger.verbose("VSS 'putMerged' success for '$key' at version: '$version'", context = TAG)
                return version
            } catch (_: ConditionalWriteException.Conflict) {
                Logger.debug(
                    "Retrying VSS 'putMerged' for '$key' after a concurrent write '${attempt + 1}'",
                    context = TAG,
                )
            }
        }
        throw VssMergeConflict(key)
    }

    private suspend fun readStored(key: String): StoredCopy? = try {
        vssGet(key = key)?.let { StoredCopy(it.version, it.value) }
    } catch (_: VssException.GetException) {
        // The version to replace is listed before a second read, so a copy another device writes meanwhile is either
        // read and merged or makes the conditional write conflict, never replaced unread.
        val listed = vssListKeys(prefix = key).firstOrNull { it.key == key }?.version
        try {
            vssGet(key = key)?.let { StoredCopy(it.version, it.value) }
        } catch (e: VssException.GetException) {
            Logger.warn("Replacing stored '$key' that this build cannot read", e, context = TAG)
            listed?.let { StoredCopy(it, value = null) }
        }
    }

    private val seenLock = Any()
    private var seenGeneration: Long? = null
    private val seenDigests = mutableMapOf<String, MutableSet<String>>()

    /** The copies seen under the current wallet owner; a new owner starts with none. */
    private fun <T> withSeen(block: (MutableMap<String, MutableSet<String>>) -> T): T = synchronized(seenLock) {
        val generation = coordinator.owners.value?.generation
        if (generation != null && generation != seenGeneration) {
            seenDigests.clear()
            seenGeneration = generation
        }
        block(seenDigests)
    }

    /** Whether [value] is a copy of [key] this device wrote, merged or restored since setup, so merging it again
     * would only undo what changed here since. */
    fun isSeen(key: String, value: ByteArray) = withSeen { it[key]?.contains(digest(value)) == true }

    fun clearSeen() = withSeen { it.clear() }

    fun markSeen(key: String, value: ByteArray) {
        withSeen { it.getOrPut(key) { mutableSetOf() }.add(digest(value)) }
    }

    private fun digest(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value).toHex()

    private class StoredCopy(val version: Long, val value: ByteArray?)

    suspend fun getObject(key: String): Result<VssItem?> = withContext(ioDispatcher) {
        Logger.verbose("VSS 'getObject' call for '$key'", context = TAG)
        runSuspendCatching {
            coordinator.withClient(VssClientCoordinator.Domain.APP) {
                vssGet(
                    key = key,
                )
            }
        }.onSuccess {
            if (it == null) {
                Logger.verbose("VSS 'getObject' success null for '$key'", context = TAG)
            } else {
                Logger.verbose("VSS 'getObject' success for '$key'", context = TAG)
            }
        }.onFailure {
            Logger.verbose("VSS 'getObject' error for '$key'", it, context = TAG)
        }
    }

    suspend fun listKeys(prefix: String? = null): Result<List<KeyVersion>> = withContext(ioDispatcher) {
        Logger.verbose("VSS 'listKeys' call with prefix: '$prefix'", context = TAG)
        runSuspendCatching {
            coordinator.withClient(VssClientCoordinator.Domain.APP) {
                vssListKeys(prefix = prefix)
            }
        }.onSuccess {
            Logger.verbose("VSS 'listKeys' success - found ${it.size} key(s)", context = TAG)
        }.onFailure {
            Logger.verbose("VSS 'listKeys' error", it, context = TAG)
        }
    }

    suspend fun deleteObject(key: String): Result<Boolean> = withContext(ioDispatcher) {
        Logger.verbose("VSS 'deleteObject' call for '$key'", context = TAG)
        runSuspendCatching {
            coordinator.withClient(VssClientCoordinator.Domain.APP) {
                vssDelete(key = key)
            }
        }.onSuccess { wasDeleted ->
            if (wasDeleted) {
                Logger.verbose("VSS 'deleteObject' success for '$key' - key was deleted", context = TAG)
            } else {
                Logger.verbose("VSS 'deleteObject' success for '$key' - key did not exist", context = TAG)
            }
        }.onFailure {
            Logger.verbose("VSS 'deleteObject' error for '$key'", it, context = TAG)
        }
    }

    suspend fun deleteAllKeys(): Result<Int> = withContext(ioDispatcher) {
        Logger.verbose("VSS 'deleteAllKeys' call", context = TAG)
        runSuspendCatching {
            coordinator.withClient(VssClientCoordinator.Domain.APP) {
                val keys = vssListKeys(prefix = null)
                var deletedCount = 0
                for (keyVersion in keys) {
                    val wasDeleted = vssDelete(key = keyVersion.key)
                    if (wasDeleted) deletedCount++
                }
                deletedCount
            }
        }.onSuccess {
            Logger.verbose("VSS 'deleteAllKeys' success - deleted $it key(s)", context = TAG)
        }.onFailure {
            Logger.verbose("VSS 'deleteAllKeys' error", it, context = TAG)
        }
    }

    companion object {
        private const val TAG = "VssBackupClient"
        private const val MERGE_ATTEMPTS = 5

        /**
         * The version an unconditional write resets a key to. An app version from before conditional writes stores
         * that way, so a copy at this version may hold another device's data even when this device last saw it.
         */
        internal const val LEGACY_VERSION = 1L
    }
}
