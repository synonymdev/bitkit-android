package to.bitkit.data

import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.backup.VssStoreIdProvider
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.hasPendingWalletRestore
import to.bitkit.env.Env
import to.bitkit.models.SettingsBackupV1
import to.bitkit.utils.AppError
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/** Local connection choices made while recovering a wallet, never included in a remote backup. */
@Singleton
class WalletConnectionRecovery @Inject constructor(
    private val keychain: Keychain,
    private val db: AppDb,
    private val storeIdProvider: VssStoreIdProvider,
    private val settingsStore: SettingsStore,
    private val vssClients: VssClientCoordinator,
) {
    companion object {
        internal const val KEY = "WALLET_CONNECTION_RECOVERY"
    }

    private val stateLock = Any()
    private val operationMutex = Mutex()
    private val settingsMutex = Mutex()
    private val lifecycleMutex = Mutex()
    private var generation = 0L
    private var wiping = false
    private val jobs = mutableSetOf<Job>()

    /** The create, restore or import that has its turn. A wipe is not in here: nothing ends it. */
    private var identityChange: Job? = null

    /** Wipes that wait for the change that runs. No other change starts before them. */
    private var takeOversWaiting = 0
    private val json = Json { encodeDefaults = true }

    class Owner internal constructor(val walletIndex: Int, internal val binding: String?, internal val generation: Long)

    suspend fun captureOwner(): Owner = captureOwner(bindToCredentials = true)

    internal suspend fun captureRuntimeOwner(): Owner = captureOwner(bindToCredentials = false)

    private suspend fun captureOwner(bindToCredentials: Boolean): Owner {
        val capturedGeneration = admittedGeneration()
        return lifecycleMutex.withLock {
            checkGeneration(capturedGeneration)
            val index = db.configDao().getAll().first().firstOrNull()?.walletIndex ?: 0L
            require(index in 0..Int.MAX_VALUE.toLong())
            val binding = if (bindToCredentials) storeIdProvider.getBackupWalletBinding(index.toInt()) else null
            Owner(index.toInt(), binding, capturedGeneration).also { checkOwner(it) }
        }
    }

    /** A queued UI intent remains bound to its original wallet, including same-seed replacement. */
    internal fun currentGeneration(): Long? = synchronized(stateLock) { generation.takeUnless { wiping } }

    internal fun isCurrentGeneration(expected: Long?): Boolean = synchronized(stateLock) {
        expected != null && !wiping && generation == expected
    }

    private fun admittedGeneration(): Long = synchronized(stateLock) {
        checkAdmission()
        generation
    }

    private fun checkGeneration(expected: Long) = synchronized(stateLock) {
        checkAdmission()
        if (generation != expected) throw CancellationException("Wallet recovery owner changed")
    }

    /** Callers pass this session to nested restore steps instead of reacquiring the operation mutex. */
    suspend fun <T> withOperation(owner: Owner, block: suspend (Session) -> T): T =
        withAdmission(owner, operationMutex, block)

    /** Returns once no create, restore, import or wipe runs. */
    suspend fun awaitIdentityChange() = lifecycleMutex.withLock { }

    /** For the start of the wallet, which a wipe cancels and waits for. It does not wait for other operations. */
    suspend fun <T> withStartup(owner: Owner, block: suspend (Session) -> T): T =
        withAdmission(owner, mutex = null, block)

    /** Historical receipt work drains with its wallet without serializing behind restoration. */
    internal suspend fun <T> withReceiptOperation(block: suspend (Session) -> T): T {
        check(currentCoroutineContext()[ReceiptOperation] == null) { "Receipt operation is already admitted" }
        val owner = captureRuntimeOwner()
        return withAdmission(owner, mutex = null) { session ->
            // Identity changes drain this admission before changing credentials. Validate the indexed
            // namespace once; individual receipts only need the captured generation and caller's Job.
            storeIdProvider.getBackupWalletBinding(owner.walletIndex)
            // ServiceQueue replaces the caller's Job. Keep admission until its actual worker returns.
            withContext(NonCancellable + ReceiptOperation()) {
                session.requireCurrent()
                block(session)
            }
        }
    }

    private class ReceiptOperation : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<ReceiptOperation>
    }

    private suspend fun <T> withAdmission(
        owner: Owner,
        mutex: Mutex?,
        block: suspend (Session) -> T,
    ): T = coroutineScope {
        val job = checkNotNull(currentCoroutineContext()[Job])
        synchronized(stateLock) {
            checkAdmission()
            if (owner.generation != generation) throw CancellationException("Wallet recovery owner changed")
            jobs.add(job)
        }
        try {
            val admitted: suspend () -> T = {
                checkOwner(owner)
                val session = Session(owner, job)
                try {
                    block(session)
                } finally {
                    session.active = false
                }
            }
            if (mutex == null) admitted() else mutex.withLock { admitted() }
        } finally {
            synchronized(stateLock) { jobs.remove(job) }
        }
    }

    /** Source selection must not add credential reads before the selected restore path arms its gate. */
    suspend fun <T> withCurrentWallet(block: suspend (Session) -> T): T =
        withOperation(captureRuntimeOwner(), block)

    /** Drains original owners before credentials, settings or the SDK wipe barrier can change. */
    suspend fun <T> withIdentityChange(
        isStillNeeded: suspend () -> Boolean = { true },
        beforeClientsSuspend: suspend () -> Unit = {},
        block: suspend () -> T,
    ): T {
        check(currentCoroutineContext()[ReceiptOperation] == null) { "Wallet replacement cannot drain itself" }
        val capturedGeneration = admittedGeneration()
        return lifecycleMutex.withLock {
            // In a job of its own, so that a wipe can end this change and not its caller
            coroutineScope {
                // Before anything is read: a wipe that comes now has to find the change it is to end
                val change = currentCoroutineContext()[Job]
                synchronized(stateLock) {
                    if (takeOversWaiting > 0) throw CancellationException("Wallet wipe started")
                    identityChange = change
                }
                try {
                    checkGeneration(capturedGeneration)
                    if (!isStillNeeded()) throw CancellationException("Wallet identity transition no longer needed")
                    replaceIdentity(beforeClientsSuspend, block)
                } finally {
                    synchronized(stateLock) { identityChange = null }
                }
            }
        }
    }

    private suspend fun <T> replaceIdentity(beforeClientsSuspend: suspend () -> Unit, block: suspend () -> T): T = try {
        currentCoroutineContext().ensureActive()
        val pending = beginWipe()
        withContext(NonCancellable) { pending.joinAll() }
        changeIdentity(beforeClientsSuspend, block)
    } finally {
        storeIdProvider.clearCache()
        endWipe()
    }

    /**
     * [withIdentityChange] for a wipe. It asks a create, a restore or an import that runs to stop, and waits for them
     * no longer than [limit]. What does not stop goes on, and the wipe fails with [WalletChangeStillRunning] before
     * [block], so nothing is deleted beside it.
     */
    suspend fun <T> takeOverIdentity(
        limit: Duration,
        isStillNeeded: suspend () -> Boolean = { true },
        beforeClientsSuspend: suspend () -> Unit = {},
        block: suspend () -> T,
    ): T {
        check(currentCoroutineContext()[ReceiptOperation] == null) { "Wallet replacement cannot drain itself" }
        var hasTurn = false
        var isClear = false
        try {
            withTimeoutOrNull(limit) {
                synchronized(stateLock) {
                    takeOversWaiting += 1
                    identityChange
                }?.cancel(CancellationException("Wallet wipe started"))
                try {
                    lifecycleMutex.lock()
                } finally {
                    synchronized(stateLock) { takeOversWaiting -= 1 }
                }
                hasTurn = true
                if (!isStillNeeded()) throw CancellationException("Wallet identity transition no longer needed")
                beginWipe().joinAll()
                isClear = true
            }
            currentCoroutineContext().ensureActive()
            if (!isClear) throw WalletChangeStillRunning()
            return changeIdentity(beforeClientsSuspend, block)
        } finally {
            if (hasTurn) {
                storeIdProvider.clearCache()
                endWipe()
                lifecycleMutex.unlock()
            }
        }
    }

    private suspend fun <T> changeIdentity(beforeClientsSuspend: suspend () -> Unit, block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        beforeClientsSuspend()
        currentCoroutineContext().ensureActive()
        return vssClients.withSuspendedClients { block() }
    }

    // Admits no operation any more and cancels those that run. The caller waits for their end.
    private fun beginWipe(): List<Job> {
        val pending = synchronized(stateLock) {
            check(!wiping) { "Connection recovery wipe already active" }
            wiping = true
            generation += 1
            jobs.toList()
        }
        pending.forEach { it.cancel(CancellationException("Wallet wipe started")) }
        return pending
    }

    private fun endWipe() {
        synchronized(stateLock) { wiping = false }
    }

    inner class Session internal constructor(private val owner: Owner, private val job: Job) {
        @Volatile
        internal var active = true

        private suspend fun checkCurrent(checkCancellation: Boolean = true) {
            if (checkCancellation) job.ensureActive()
            check(active) { "Connection recovery operation ended" }
            checkOwner(owner)
        }

        internal fun requireCurrent() {
            job.ensureActive()
            check(active) { "Receipt operation ended" }
            checkGeneration(owner.generation)
        }

        internal val receiptGeneration: Long get() = owner.generation

        internal val walletIndex: Int get() = owner.walletIndex

        /** Final receipt writes run on Core after all suspending lookups have completed. */
        internal fun <T> commitReceiptState(block: () -> T): T = synchronized(stateLock) {
            job.ensureActive()
            check(active) { "Receipt operation ended" }
            checkAdmission()
            if (owner.generation != generation) throw CancellationException("Receipt wallet changed")
            block()
        }

        /** Publish local UI state only while this original owner still holds admission. */
        internal suspend fun <T> commitCurrentState(block: () -> T): T {
            checkCurrent()
            return synchronized(stateLock) {
                job.ensureActive()
                check(active) { "Connection recovery operation ended" }
                checkAdmission()
                if (owner.generation != generation) throw CancellationException("Wallet recovery owner changed")
                block()
            }
        }

        private suspend fun read(): ConnectionChoices? {
            checkCurrent()
            val encoded = keychain.loadString(KEY, owner.walletIndex) ?: return null
            val record = json.decodeFromString<ConnectionChoices>(encoded)
            require(record.version == 1 && UUID.fromString(record.revision).toString() == record.revision)
            val binding = owner.binding ?: storeIdProvider.getBackupWalletBinding(owner.walletIndex)
            if (record.walletIndex != owner.walletIndex || record.binding != binding ||
                record.network != Env.network.name
            ) {
                return null
            }
            return record
        }

        suspend fun save(electrum: String): SettingsData = settingsMutex.withLock {
            checkCurrent()
            // Fails on a record it cannot read, such as one of a later version, and leaves it
            read()
            val record = ConnectionChoices(
                walletIndex = owner.walletIndex,
                binding = checkNotNull(owner.binding) { "Connection edits require a credential-bound owner" },
                network = Env.network.name,
                revision = UUID.randomUUID().toString(),
                electrum = electrum,
            )
            // Once the durable intent starts, view cancellation cannot interrupt its settings write.
            // Wipe invalidates this owner, then drains the owning job before erasing either store.
            withContext(NonCancellable) {
                checkCurrent()
                keychain.upsertString(KEY, json.encodeToString(record), owner.walletIndex)
                checkCurrent(checkCancellation = false)
                settingsStore.update { record.applyTo(it) }
                checkCurrent(checkCancellation = false)
                settingsStore.data.first().also {
                    require(record.matches(it))
                    checkCurrent(checkCancellation = false)
                }
            }
        }

        suspend fun restoreSettings(restored: SettingsBackupV1) = settingsMutex.withLock {
            val choices = read()
            settingsStore.restoreFromBackup(
                restored.copy(settings = choices?.applyTo(restored.settings) ?: restored.settings),
            ).getOrThrow()
            checkCurrent()
        }

        /** Required even when the optional remote SETTINGS record is missing or failed to restore. */
        suspend fun replay() = settingsMutex.withLock {
            val record = read() ?: return@withLock
            settingsStore.update { record.applyTo(it) }
            checkCurrent()
            require(record.matches(settingsStore.data.first()))
            checkCurrent()
        }

        /**
         * Deletes the record once no restore can replace the settings any more. The server need not have answered: a
         * record that stays would be written over each later choice of the user.
         */
        suspend fun complete() = settingsMutex.withLock {
            checkCurrent()
            if (keychain.hasPendingWalletRestore()) return@withLock
            val record = read() ?: return@withLock
            if (!record.matches(settingsStore.data.first())) return@withLock
            checkCurrent()
            keychain.delete(KEY, owner.walletIndex)
        }

        /**
         * Deletes the record when the user chose a server elsewhere, which it would undo. On purpose it does not read
         * first: a record this version cannot read goes too, as a later version could replay it over that choice.
         * While a restore is owed the record stays for it, also when that cannot be read.
         */
        suspend fun forget() = settingsMutex.withLock {
            checkCurrent()
            if (keychain.hasPendingWalletRestore()) return@withLock
            keychain.delete(KEY, owner.walletIndex)
        }
    }

    private fun checkAdmission() {
        if (wiping) throw CancellationException("Wallet wipe in progress")
    }

    private suspend fun checkOwner(owner: Owner) {
        synchronized(stateLock) {
            checkAdmission()
            if (owner.generation != generation) throw CancellationException("Wallet recovery owner changed")
        }
        val activeIndex = db.configDao().getAll().first().firstOrNull()?.walletIndex ?: 0L
        if (activeIndex != owner.walletIndex.toLong() ||
            (owner.binding != null && storeIdProvider.getBackupWalletBinding(owner.walletIndex) != owner.binding)
        ) {
            throw ConnectionRecoveryOwnerChanged()
        }
        synchronized(stateLock) {
            checkAdmission()
            if (owner.generation != generation) throw CancellationException("Wallet recovery owner changed")
        }
    }

    /** Read from records of earlier versions, never written and never applied. */
    @Serializable
    private data class RgsChoice(val value: String?)

    @Serializable
    private data class ConnectionChoices(
        val version: Int = 1,
        val walletIndex: Int,
        val binding: String,
        val network: String,
        val revision: String,
        val electrum: String? = null,
        val rgs: RgsChoice? = null,
    ) {
        // A record saved before a default server was retired holds that server; it applies and matches as the
        // current default, the same way settings read it.
        private val resolvedElectrum get() = electrum?.let(::replaceRetiredElectrumServer)

        fun applyTo(settings: SettingsData) =
            settings.copy(electrumServer = resolvedElectrum ?: settings.electrumServer)

        fun matches(settings: SettingsData) =
            resolvedElectrum == null || settings.electrumServer == resolvedElectrum
    }
}

class WalletChangeStillRunning : AppError("Another change of the wallet has not stopped. Nothing was deleted.")

class ConnectionRecoveryOwnerChanged : AppError("The wallet changed. Open connection recovery again.")
