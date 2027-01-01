package to.bitkit.data.backup

import com.synonym.vssclient.KeyVersion
import com.synonym.vssclient.VssItem
import com.synonym.vssclient.VssMergeException
import com.synonym.vssclient.VssMergeHandler
import com.synonym.vssclient.VssMergeHandlerException
import com.synonym.vssclient.vssDelete
import com.synonym.vssclient.vssDeriveStoreId
import com.synonym.vssclient.vssGet
import com.synonym.vssclient.vssListKeys
import com.synonym.vssclient.vssMarkSeen
import com.synonym.vssclient.vssMergeJson
import com.synonym.vssclient.vssMergeStored
import com.synonym.vssclient.vssNewClientWithLnurlAuth
import com.synonym.vssclient.vssPutMerged
import com.synonym.vssclient.vssStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.fromHex
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.BackupCategory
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

class VssKeyNotDeletable(key: String) : AppError("VSS '$key' is not one of the backup keys that can be deleted")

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
     * the meantime is never replaced unseen. The client hands a stored copy this device does not hold to [merge] to
     * fold into local state first, then stores what [build] returns over that copy's version, retrying when another
     * device writes in between. [seen] is the copy this device last wrote or merged: its digest tells this device's
     * own copy from another device's at the same version. A copy this build cannot read or decode is written over,
     * so it never blocks the upload. Returns the copy stored, to save as the next [seen].
     */
    suspend fun putMerged(
        key: String,
        seen: MergedCopy,
        merge: suspend (stored: ByteArray) -> Unit,
        build: suspend () -> ByteArray,
    ): Result<MergedCopy> = withContext(ioDispatcher) {
        runSuspendCatching {
            coordinator.withClient(VssClientCoordinator.Domain.APP) {
                withMergeHandler(key, merge, build, isWrite = true) {
                    vssPutMerged(
                        key = key,
                        seenVersion = seen.version,
                        seenDigest = seen.digest?.fromHex(),
                        handler = it,
                    )
                        .let { stored -> MergedCopy(stored.version, stored.digest.toHex()) }
                }
            }
        }.onSuccess {
            Logger.verbose("VSS 'putMerged' success for '$key' at version: '${it.version}'", context = TAG)
        }.onFailure {
            Logger.verbose("VSS 'putMerged' error for '$key'", it, context = TAG)
        }
    }

    /**
     * Hands [merge] the stored copy of [key] when this device does not hold it, without writing. [seen] is the copy
     * this device last wrote or merged. Returns the stored copy to save as the next [seen], or null when nothing new
     * is stored.
     */
    suspend fun mergeStored(
        key: String,
        seen: MergedCopy,
        merge: suspend (stored: ByteArray) -> Unit,
    ): Result<MergedCopy?> = withContext(ioDispatcher) {
        runSuspendCatching {
            coordinator.withClient(VssClientCoordinator.Domain.APP) {
                withMergeHandler(key, merge, build = { error("Merging '$key' builds no value") }, isWrite = false) {
                    vssMergeStored(
                        key = key,
                        seenVersion = seen.version,
                        seenDigest = seen.digest?.fromHex(),
                        handler = it,
                    )
                        ?.let { stored -> MergedCopy(stored.version, stored.digest.toHex()) }
                }
            }
        }.onFailure {
            Logger.verbose("VSS 'mergeStored' error for '$key'", it, context = TAG)
        }
    }

    /** Records [value] as a copy of [key] this device holds, such as a restored one, so merges skip it. */
    suspend fun markSeen(key: String, value: ByteArray) = withContext(ioDispatcher) {
        runSuspendCatching {
            coordinator.withClient(VssClientCoordinator.Domain.APP) { vssMarkSeen(key = key, value = value) }
        }.onFailure {
            Logger.warn("Failed to mark '$key' seen", it, context = TAG)
        }
        Unit
    }

    /**
     * Merges another device's [stored] copy of [key] into this device's [local] one by the client's field rules, and
     * returns the merged copy. A stored copy the rules can't read throws [VssMergeHandlerException.Undecodable].
     */
    fun mergeJson(key: String, local: ByteArray, stored: ByteArray): ByteArray = vssMergeJson(key, local, stored)

    private suspend fun <T> withMergeHandler(
        key: String,
        merge: suspend (ByteArray) -> Unit,
        build: suspend () -> ByteArray,
        isWrite: Boolean,
        call: (VssMergeHandler) -> T,
    ): T {
        val handler = MergeHandler(key, isWrite, currentCoroutineContext().job, merge, build)
        return runCatching { call(handler) }.getOrElse {
            throw when (it) {
                is VssMergeException.Handler -> handler.failure ?: it
                is VssMergeException.Conflict -> VssMergeConflict(key)
                else -> it
            }
        }
    }

    suspend fun getObject(key: String): Result<VssItem?> = limited { readObject(key) }

    /** A read that waits longer than [VssReadLimit] fails with [VssReadTimedOut]. */
    private suspend fun <T> limited(read: suspend () -> Result<T>): Result<T> {
        val limit = currentCoroutineContext()[VssReadLimit]?.limit ?: return read()
        return withTimeoutOrNull(limit) { read() } ?: Result.failure(VssReadTimedOut(limit))
    }

    private suspend fun readObject(key: String): Result<VssItem?> = withContext(ioDispatcher) {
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

    suspend fun listKeys(prefix: String? = null): Result<List<KeyVersion>> = limited { readKeys(prefix) }

    private suspend fun readKeys(prefix: String?): Result<List<KeyVersion>> = withContext(ioDispatcher) {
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

    /** Deletes [key], which has to be one of [DELETABLE_KEYS]. */
    suspend fun deleteObject(key: String): Result<Boolean> = withContext(ioDispatcher) {
        Logger.verbose("VSS 'deleteObject' call for '$key'", context = TAG)
        runSuspendCatching {
            if (key !in DELETABLE_KEYS) throw VssKeyNotDeletable(key)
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

    /** Deletes [DELETABLE_KEYS] by name. It never lists the store, which holds more than Bitkit's own backups. */
    suspend fun deleteAllKeys(): Result<Int> = withContext(ioDispatcher) {
        Logger.verbose("VSS 'deleteAllKeys' call", context = TAG)
        runSuspendCatching {
            coordinator.withClient(VssClientCoordinator.Domain.APP) {
                DELETABLE_KEYS.count { vssDelete(key = it) }
            }
        }.onSuccess {
            Logger.verbose("VSS 'deleteAllKeys' success - deleted $it key(s)", context = TAG)
        }.onFailure {
            Logger.verbose("VSS 'deleteAllKeys' error", it, context = TAG)
        }
    }

    companion object {
        private const val TAG = "VssBackupClient"

        /**
         * The backups a debug delete may take away. The Lightning node's data is in the same store and can be the only
         * way back to money of a closed channel. USDT recovery operations and Spark exit data, the current one and the
         * set-aside ones, can be needed to get money back as well. While an exit runs its data is not uploaded again.
         */
        val DELETABLE_KEYS: Set<String> = setOf(
            BackupCategory.ACTIVITY,
            BackupCategory.WALLET,
            BackupCategory.SETTINGS,
            BackupCategory.WIDGETS,
            BackupCategory.METADATA,
            BackupCategory.BLOCKTANK,
        ).map { it.name }.toSet()
    }

    private class MergeHandler(
        private val key: String,
        private val isWrite: Boolean,
        private val parent: Job,
        private val onMerge: suspend (ByteArray) -> Unit,
        private val onBuild: suspend () -> ByteArray,
    ) : VssMergeHandler {
        @Volatile
        var failure: Throwable? = null

        override fun merge(stored: ByteArray) = bridge(isMerge = true) { onMerge(stored) }

        override fun build(): ByteArray = bridge(isMerge = false) { onBuild() }

        private fun <T> bridge(isMerge: Boolean, block: suspend () -> T): T {
            val job = SupervisorJob(parent)
            return runCatching { runBlocking(job) { block() } }
                .also { job.complete() }
                .getOrElse {
                    failure = it
                    if (isMerge && (it is IllegalArgumentException || it is VssMergeHandlerException.Undecodable)) {
                        if (isWrite) {
                            Logger.warn("Replacing stored '$key' that this build cannot decode", it, context = TAG)
                        }
                        throw VssMergeHandlerException.Undecodable(it.toString())
                    }
                    throw VssMergeHandlerException.Failed(it.toString())
                }
        }
    }
}

/**
 * A stored copy of a key this device holds: its VSS [version] and the SHA-256 [digest] of its bytes in hex, null when
 * unknown, as before the first write that saves it.
 */
data class MergedCopy(val version: Long, val digest: String? = null) {
    companion object {
        fun of(value: ByteArray, version: Long) =
            MergedCopy(version, MessageDigest.getInstance("SHA-256").digest(value).toHex())
    }
}
