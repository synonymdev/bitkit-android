package to.bitkit.repositories

import com.synonym.bitkitcore.AddressType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import to.bitkit.data.CacheStore
import to.bitkit.data.PrivatePaykitReservationData
import to.bitkit.data.PrivatePaykitReservationStore
import to.bitkit.data.PrivatePaykitStoredAssignmentData
import to.bitkit.data.SettingsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.BackupCategory
import to.bitkit.models.BackupItemStatus
import to.bitkit.models.DEFAULT_ADDRESS_TYPE
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.addressTypeFromAddress
import to.bitkit.models.toAddressType
import to.bitkit.models.toSettingsString
import to.bitkit.onchain.OnchainAddress
import to.bitkit.onchain.OnchainReservedIndexesUnreadable
import to.bitkit.services.CoreService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

sealed class PrivatePaykitAddressReservationError(message: String) : AppError(message) {
    data object AddressReservationFailed : PrivatePaykitAddressReservationError(
        "Unable to reserve Paykit address",
    )

    data object PublicAddressRestorePending : PrivatePaykitAddressReservationError(
        "Public address restore is incomplete",
    )
}

@Singleton
class PrivatePaykitAddressReservationRepo @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val reservationStore: PrivatePaykitReservationStore,
    private val settingsStore: SettingsStore,
    private val coreService: CoreService,
    private val lightningRepo: LightningRepo,
    private val cacheStore: CacheStore,
    private val keychain: Keychain,
) {
    companion object {
        private const val TAG = "PrivatePaykitAddressReservationRepo"
    }

    private val mutex = Mutex()
    private val allocationMutex = Mutex()

    /** Counts the calls of [clear], so an address of the wallet before it is not written into the next one's ledger. */
    @Volatile
    private var clears = 0

    @Volatile
    internal var attributionVersion = 0L
        private set
    private var ledger: PrivatePaykitReservationData? = null
        set(value) {
            if (field != value) attributionVersion++
            field = value
        }

    private val _backupStateVersion = MutableStateFlow(0L)
    val backupStateVersion: StateFlow<Long> = _backupStateVersion.asStateFlow()

    /** Returns true when a captured metadata source must be recovered before restore can continue. */
    internal suspend fun preparePublicAddressRestore(): Boolean = withContext(ioDispatcher) {
        allocationMutex.withLock {
            when (val pending = loadPublicAddressRestore()) {
                is PendingPublicAddressRestore.Source -> return@withLock true
                is PendingPublicAddressRestore.Address -> {
                    quarantinePublicAddress(pending.address)
                    markPublicAddressBackupRequired()
                }
                PendingPublicAddressRestore.Reading -> return@withLock false
                null -> Unit
            }
            mutex.withLock {
                // Block address admission until the metadata read has been resolved.
                savePublicAddressRestore(PendingPublicAddressRestore.Reading)
            }
            false
        }
    }

    internal suspend fun capturePublicAddressRestoreSource(dataBytes: ByteArray) = withContext(ioDispatcher) {
        allocationMutex.withLock {
            val fingerprint = MessageDigest.getInstance("SHA-256").digest(dataBytes).toHex()
            when (val pending = loadPublicAddressRestore()) {
                PendingPublicAddressRestore.Reading -> {
                    // Bind retries to these bytes before interpreting any address they contain.
                    savePublicAddressRestore(PendingPublicAddressRestore.Source(fingerprint))
                }
                is PendingPublicAddressRestore.Source -> check(pending.fingerprint == fingerprint) {
                    "Public address recovery requires the captured metadata source"
                }
                else -> throw PrivatePaykitAddressReservationError.PublicAddressRestorePending
            }
        }
    }

    internal suspend fun restorePublicAddress(address: String) = withContext(ioDispatcher) {
        allocationMutex.withLock {
            check(loadPublicAddressRestore() is PendingPublicAddressRestore.Source) {
                "Public address restore source was not captured"
            }
            if (address.isNotBlank()) savePublicAddressRestore(PendingPublicAddressRestore.Address(address))
            quarantinePublicAddress(address)
            if (address.isNotBlank()) markPublicAddressBackupRequired()
            keychain.delete(Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name)
        }
    }

    internal suspend fun finishPublicAddressRestoreWithoutMetadata() = withContext(ioDispatcher) {
        allocationMutex.withLock {
            check(loadPublicAddressRestore() == PendingPublicAddressRestore.Reading) {
                "Public address recovery must complete before clearing its guard"
            }
            keychain.delete(Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name)
        }
    }

    suspend fun backupSnapshot(): Result<Map<String, Int>?> = withContext(ioDispatcher) {
        runSuspendCatching {
            requireReadableLedger()
            ensurePublicAddressRestoreComplete()
            quarantineLegacyPublicAddress()
            val snapshot = locked { it.receiveIndexCeilings() }
            snapshot.takeIf { it.isNotEmpty() }
        }
    }

    suspend fun quarantinedPublicAddressesSnapshot(): Set<String> = withContext(ioDispatcher) {
        requireReadableLedger()
        ensurePublicAddressRestoreComplete()
        quarantineLegacyPublicAddress()
        locked { it.quarantinedPublicAddresses }
    }

    suspend fun restoreBackup(
        highestReservedReceiveIndexByAddressType: Map<String, Int>?,
        quarantinedPublicAddresses: Set<String> = emptySet(),
    ): Result<Unit> =
        withContext(ioDispatcher) {
            allocationMutex.withLock {
                runSuspendCatching {
                    ensurePublicAddressRestoreComplete()
                    quarantineLegacyPublicAddress()
                    locked { current ->
                        val restored = highestReservedReceiveIndexByAddressType
                            ?.filterValues { it >= 0 }
                            .orEmpty()
                        val previous = current.receiveIndexCeilings()
                        val ceilings = (restored.keys + previous.keys).associateWith {
                            maxOf(restored[it] ?: -1, previous[it] ?: -1)
                        }
                        val next = PrivatePaykitReservationData(
                            restoredReservedReceiveIndexCeilingsByAddressType = ceilings,
                            quarantinedPublicAddresses = current.quarantinedPublicAddresses +
                                quarantinedPublicAddresses,
                        )
                        persist(next)
                        ledger = next
                    }
                    notifyBackupStateChanged()
                }
            }.onFailure {
                Logger.error("Failed to restore Paykit reservations", it, context = TAG)
            }
        }

    /**
     * Raises the reserved index ceilings to another device's and adds its public address exclusions, keeping every
     * reservation of this device. Returns whether anything changed.
     */
    suspend fun restoredCeilings(): Map<String, Int> = withContext(ioDispatcher) {
        locked { it.restoredReservedReceiveIndexCeilingsByAddressType }
    }

    suspend fun mergeBackup(
        highestReservedReceiveIndexByAddressType: Map<String, Int>,
        quarantinedPublicAddresses: Set<String>,
    ): Result<Boolean> = withContext(ioDispatcher) {
        allocationMutex.withLock {
            runSuspendCatching {
                ensurePublicAddressRestoreComplete()
                quarantineLegacyPublicAddress()
                val changed = locked { current ->
                    val ceilings = current.restoredReservedReceiveIndexCeilingsByAddressType
                    val raised = highestReservedReceiveIndexByAddressType.filter { (type, index) ->
                        index > (ceilings[type] ?: -1)
                    }
                    val next = current.copy(
                        restoredReservedReceiveIndexCeilingsByAddressType =
                        current.restoredReservedReceiveIndexCeilingsByAddressType + raised,
                        quarantinedPublicAddresses = current.quarantinedPublicAddresses + quarantinedPublicAddresses,
                    )
                    if (next != current) {
                        persist(next)
                        ledger = next
                    }
                    next != current
                }
                if (changed) notifyBackupStateChanged()
                changed
            }
        }
    }

    suspend fun currentOrRotatedAddress(
        publicKey: String,
    ): Result<String> = withContext(ioDispatcher) {
        allocationMutex.withLock {
            runSuspendCatching {
                ensurePublicAddressRestoreComplete()
                quarantineLegacyPublicAddress()
                val assignmentKey = normalizedPublicKey(publicKey)
                val current = locked { it.contactAssignments[assignmentKey] }
                if (current != null && isAddressTypeMonitored(current.addressType)) {
                    val address = resolvedAddress(current).getOrThrow()
                    if (!isQuarantinedPublicAddress(address) && !isReservedAddressUsed(address, current)) {
                        return@runSuspendCatching address
                    }
                } else if (current != null) {
                    clearCurrentAssignment(assignmentKey)
                }

                allocateAddress(assignmentKey, isPublic = false).getOrThrow()
            }
        }.onFailure {
            Logger.warn(
                "Failed to get private Paykit address for '${redacted(publicKey)}'",
                it,
                context = TAG,
            )
        }
    }

    suspend fun currentOrRotatedPublicAddress(publicKey: String): Result<String> = withContext(ioDispatcher) {
        allocationMutex.withLock {
            runSuspendCatching {
                ensurePublicAddressRestoreComplete()
                quarantineLegacyPublicAddress()
                val assignmentKey = normalizedPublicKey(publicKey)
                val current = locked { it.publicAssignments[assignmentKey] }
                if (current != null && isAddressTypeMonitored(current.addressType)) {
                    val address = resolvedAddress(current).getOrThrow()
                    if (!isReservedAddressUsed(address, current)) return@runSuspendCatching address
                }
                allocateAddress(assignmentKey, isPublic = true).getOrThrow()
            }
        }
    }

    suspend fun needsPublicAddressRotation(publicKey: String): Result<Boolean> = withContext(ioDispatcher) {
        runSuspendCatching {
            ensurePublicAddressRestoreComplete()
            val current = locked { it.publicAssignments[normalizedPublicKey(publicKey)] }
                ?: return@runSuspendCatching false
            !isAddressTypeMonitored(current.addressType) ||
                isReservedAddressUsed(resolvedAddress(current).getOrThrow(), current)
        }
    }

    /** Keeps the read-only match stable through acknowledgement; the callback must not re-enter reservations. */
    internal suspend fun withPublicAddressMatch(
        publicKey: String,
        address: String,
        acknowledge: suspend (Boolean) -> Unit,
    ) = withContext(ioDispatcher) {
        locked {
            val matches = !keychain.exists(Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name) &&
                address.isNotBlank() &&
                it.publicAssignments[normalizedPublicKey(publicKey)]?.address == address
            acknowledge(matches)
        }
    }

    suspend fun nextReusableReceiveAddress(): Result<String> =
        nextReusableReceiveAddress(selectedAddressType())

    suspend fun nextReusableReceiveAddress(addressType: AddressType): Result<String> =
        withContext(ioDispatcher) {
            allocationMutex.withLock {
                runSuspendCatching {
                    ensurePublicAddressRestoreComplete()
                    quarantineLegacyPublicAddress()
                    val clearsBefore = clears
                    val issued = nextAvailableAddress(addressType)
                    locked { current ->
                        if (clears != clearsBefore) throw PrivatePaykitAddressReservationError.AddressReservationFailed
                        val next = current.copy(
                            lastReusableReceive = PrivatePaykitStoredAssignmentData(
                                addressType = addressType.toSettingsString(),
                                receiveIndex = issued.index.toInt(),
                                address = issued.address,
                            ),
                        )
                        persist(next)
                        ledger = next
                    }
                    issued.address
                }
            }.onFailure {
                Logger.error("Failed to create non-reserved receive address", it, context = TAG)
            }
        }

    suspend fun reconcileReservedIndexesWithLdk(): Result<Unit> = withContext(ioDispatcher) {
        runCatching {
            locked { it.receiveIndexCeilings() }.forEach { (addressTypeKey, highestReserved) ->
                val addressType = addressTypeKey.toAddressType() ?: return@forEach
                if (!isAddressTypeMonitored(addressTypeKey)) return@forEach
                reconcileAddressTypeWithLdk(addressType, highestReserved).getOrThrow()
            }
        }.onFailure {
            Logger.warn("Failed to reconcile Paykit address reservations", it, context = TAG)
        }
    }

    suspend fun isUnavailableForReusableReceive(address: String): Boolean = withContext(ioDispatcher) {
        allocationMutex.withLock {
            ensurePublicAddressRestoreComplete()
            quarantineLegacyPublicAddress()
            if (address.isBlank()) return@withLock false
            requireReadableLedger()
            if (isQuarantinedPublicAddress(address)) return@withLock true
            if (locked { current -> current.publicAssignments.values.any { it.address == address } }) {
                return@withLock true
            }
            // A ceiling another device's backup raised after this address was issued can cover it.
            val issued = locked { current -> current.lastReusableReceive?.takeIf { it.address == address } }
            if (issued != null && isUnavailableForReusableReceive(issued.receiveIndex, issued.addressType)) {
                return@withLock true
            }
            val addressType = address.addressTypeFromAddress()?.toAddressType() ?: return@withLock false
            isUnavailableForReusableReceive(address, addressType)
        }
    }

    suspend fun contactPublicKeyForReservedAddress(address: String): String? = withContext(ioDispatcher) {
        if (address.isBlank()) return@withContext null
        val addressType = address.addressTypeFromAddress() ?: return@withContext null

        val assignments = locked { ledger ->
            val current = ledger.contactAssignments.map { it.key to it.value }
            val history = ledger.contactAssignmentHistory.flatMap { (publicKey, assignments) ->
                assignments.map { publicKey to it }
            }
            (current + history).distinctBy { (_, assignment) -> assignment.assignmentKey() }
        }

        assignments.firstOrNull { (_, assignment) ->
            assignment.addressType == addressType &&
                (assignment.address == address || resolvedAddress(assignment).getOrThrow() == address)
        }?.first
    }

    internal suspend fun receiptAssignments(): ReceiptAssignments = locked { ledger ->
        check(ledger.receiptSourceReadable) { "Receipt reservation source is unavailable" }
        check(ledger.version == 1) { "Receipt reservation format is unsupported" }
        val assignments = (
            ledger.contactAssignments.map { it.key to it.value } +
                ledger.contactAssignmentHistory.flatMap { (publicKey, assignments) ->
                    assignments.map { publicKey to it }
                }
            ).distinct()
        ReceiptAssignments(assignments, attributionVersion)
    }

    internal data class ReceiptAssignments(
        val assignments: List<Pair<String, PrivatePaykitStoredAssignmentData>>,
        val revision: Long,
    )

    internal suspend fun contactsForReceipt(
        address: String,
        assignments: List<Pair<String, PrivatePaykitStoredAssignmentData>>,
    ): List<String> {
        val addressType = address.addressTypeFromAddress() ?: return emptyList()
        return assignments.mapNotNull { (publicKey, assignment) ->
            publicKey.takeIf {
                assignment.addressType == addressType &&
                    (assignment.address == address || resolvedAddress(assignment).getOrThrow() == address)
            }
        }
    }

    suspend fun currentContactPublicKeyForReservedAddress(address: String): String? = withContext(ioDispatcher) {
        if (address.isBlank()) return@withContext null
        val addressType = address.addressTypeFromAddress() ?: return@withContext null
        val assignments = locked { it.contactAssignments.entries.map { entry -> entry.key to entry.value } }
        assignments.firstOrNull { (_, assignment) ->
            assignment.addressType == addressType &&
                (assignment.address == address || resolvedAddress(assignment).getOrNull() == address)
        }?.first
    }

    suspend fun contactsWithUsedReservedAddresses(): List<String> = withContext(ioDispatcher) {
        val assignments = locked { it.contactAssignments.map { entry -> entry.key to entry.value } }
        val addresses = assignments.mapNotNull { (publicKey, assignment) ->
            val address = resolvedAddress(assignment).getOrNull() ?: return@mapNotNull null
            Triple(publicKey, address, assignment)
        }
        if (addresses.isEmpty()) return@withContext emptyList()
        val watched = lightningRepo.watchedReceiveIndexes()
        val coreUsage = coreService.getAddressUsage(addresses.map { it.second })
        addresses.mapNotNull { (publicKey, address, assignment) ->
            val isUsed = runSuspendCatching {
                coreUsage.getValue(address).getOrThrow() || hasUnseenPayment(address, assignment, watched)
            }
                .onFailure {
                    Logger.warn(
                        "Failed to check private Paykit address usage for " +
                            "'${redacted(publicKey)}'",
                        it,
                        context = TAG,
                    )
                }
                .getOrDefault(false)
            publicKey.takeIf { isUsed }
        }.distinct()
    }

    private suspend fun isReservedAddressUsed(address: String, assignment: PrivatePaykitStoredAssignmentData): Boolean {
        // Read before the stored transactions, so that they hold all that the wallet saw by then
        val watched = lightningRepo.watchedReceiveIndexes()
        if (coreService.isAddressUsed(address)) return true
        return hasUnseenPayment(address, assignment, watched)
    }

    /**
     * Whether an address without a stored payment was paid. For one the wallet watches the stored payments are all
     * there are. The server is asked only for the others: bitkit-core has no call for several addresses at once.
     * Without an answer it is not known, and the address is not given out again on a guess.
     */
    private suspend fun hasUnseenPayment(
        address: String,
        assignment: PrivatePaykitStoredAssignmentData,
        watched: Map<AddressType, UInt>,
    ): Boolean {
        val watchedTo = assignment.addressType.toAddressType()?.let { watched[it] }
        if (watchedTo != null && assignment.receiveIndex.toUInt() <= watchedTo) return false
        return lightningRepo.getAddressBalance(address).getOrThrow() > 0u
    }

    suspend fun clearContactAssignments(
        excludingPublicKeys: Collection<String>,
        isStillCurrent: (() -> Boolean)? = null,
    ) = withContext(ioDispatcher) {
        val savedKeys = excludingPublicKeys.mapNotNull { normalizedPublicKeyOrNull(it) }.toSet()
        locked { current ->
            if (isStillCurrent?.invoke() == false) return@locked
            val next = current.copy(
                contactAssignments = current.contactAssignments.filterKeys {
                    it in savedKeys
                },
                contactAssignmentHistory = current.contactAssignmentHistory.filterKeys {
                    it in savedKeys
                },
            )
            // Keep failed deletion hidden immediately, but retry the durable write even when
            // the filtered in-memory ledger already matches the requested cleanup.
            ledger = next
            persist(next)
            notifyBackupStateChanged()
        }
    }

    suspend fun removeContactAssignments(
        publicKeys: Collection<String>,
        isStillCurrent: (() -> Boolean)? = null,
    ) = withContext(ioDispatcher) {
        val removedKeys = publicKeys.mapNotNull { normalizedPublicKeyOrNull(it) }.toSet()
        locked { current ->
            if (isStillCurrent?.invoke() == false) return@locked
            val next = current.copy(
                contactAssignments = current.contactAssignments.filterKeys { it !in removedKeys },
                contactAssignmentHistory = current.contactAssignmentHistory.filterKeys { it !in removedKeys },
            )
            // Keep failed deletion hidden immediately, but retry the durable write even when
            // the filtered in-memory ledger already matches the requested cleanup.
            ledger = next
            persist(next)
            notifyBackupStateChanged()
        }
    }

    suspend fun clear() = withContext(ioDispatcher) {
        locked {
            clears++
            ledger = null
            reservationStore.reset()
            ledger = PrivatePaykitReservationData()
            notifyBackupStateChanged()
        }
    }

    private suspend fun allocateAddress(
        assignmentKey: String,
        isPublic: Boolean,
    ): Result<String> = withContext(ioDispatcher) {
        runSuspendCatching {
            val addressType = selectedAddressType()
            val addressTypeKey = addressType.toSettingsString()

            val ordinaryAddress = if (isPublic) cacheStore.data.first().onchainAddress else null
            val clearsBefore = clears
            val addressInfo = nextAvailableAddress(addressType, ordinaryAddress, isForContact = true)
            val receiveIndex = addressInfo.index.toInt()
            val assignment = PrivatePaykitStoredAssignmentData(
                addressType = addressTypeKey,
                receiveIndex = receiveIndex,
                address = addressInfo.address,
            )
            locked { current ->
                if (clears != clearsBefore) throw PrivatePaykitAddressReservationError.AddressReservationFailed
                val reserved = current.reservedReceiveIndexesByAddressType[addressTypeKey].orEmpty() + receiveIndex
                val history = current.contactAssignmentHistory[assignmentKey].orEmpty()
                    .let { if (assignment in it) it else it + assignment }
                val next = current.copy(
                    reservedReceiveIndexesByAddressType = current.reservedReceiveIndexesByAddressType +
                        (addressTypeKey to reserved),
                    publicAssignments = if (isPublic) {
                        current.publicAssignments + (assignmentKey to assignment)
                    } else {
                        current.publicAssignments
                    },
                    contactAssignments = if (isPublic) {
                        current.contactAssignments
                    } else {
                        current.contactAssignments + (assignmentKey to assignment)
                    },
                    contactAssignmentHistory = if (isPublic) {
                        current.contactAssignmentHistory
                    } else {
                        current.contactAssignmentHistory + (assignmentKey to history)
                    },
                )
                // A cancelled return can follow a committed write. Reload durable state on uncertainty.
                ledger = null
                try {
                    persist(next)
                    ledger = next
                } finally {
                    notifyBackupStateChanged()
                }
            }
            addressInfo.address
        }
    }

    private fun ensurePublicAddressRestoreComplete() {
        if (keychain.exists(Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name)) {
            throw PrivatePaykitAddressReservationError.PublicAddressRestorePending
        }
    }

    private fun loadPublicAddressRestore(): PendingPublicAddressRestore? {
        val stored = keychain.loadString(Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name) ?: return null
        // Strict decoding keeps unknown or malformed recovery obligations from being discarded.
        return Json.decodeFromString<PendingPublicAddressRestore>(stored).also {
            when (it) {
                is PendingPublicAddressRestore.Source -> check(it.fingerprint.matches(Regex("[0-9a-f]{64}")))
                is PendingPublicAddressRestore.Address -> check(it.address.isNotBlank())
                PendingPublicAddressRestore.Reading -> Unit
            }
        }
    }

    private suspend fun savePublicAddressRestore(pending: PendingPublicAddressRestore) {
        keychain.upsertString(Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name, Json.encodeToString(pending))
    }

    private suspend fun markPublicAddressBackupRequired() {
        cacheStore.update { cache ->
            val statuses = cache.backupStatuses.toMutableMap()
            for (category in listOf(BackupCategory.WALLET, BackupCategory.METADATA)) {
                val status = statuses[category] ?: BackupItemStatus()
                statuses[category] = status.copy(required = maxOf(status.required, status.synced) + 1)
            }
            cache.copy(backupStatuses = statuses)
        }
    }

    private suspend fun quarantineLegacyPublicAddress() {
        if (!settingsStore.data.first().legacyPublicAddressQuarantinePending) return
        val address = cacheStore.data.first().onchainAddress
        quarantinePublicAddress(address)
        settingsStore.update { it.copy(legacyPublicAddressQuarantinePending = false) }
    }

    suspend fun quarantinePublicAddress(address: String) = withContext(ioDispatcher) {
        if (address.isBlank()) return@withContext
        locked { current ->
            val next = current.copy(quarantinedPublicAddresses = current.quarantinedPublicAddresses + address)
            persist(next)
            ledger = next
        }
        notifyBackupStateChanged()
    }

    private suspend fun nextAvailableAddress(
        addressType: AddressType,
        ordinaryAddress: String? = null,
        isForContact: Boolean = false,
    ): OnchainAddress {
        requireReadableLedger()
        prepareReusableReceive(addressType).getOrThrow()
        val addressTypeKey = addressType.toSettingsString()
        var previousIndex = -1
        while (true) {
            val candidate = lightningRepo.newAddressInfoForType(addressType, isForContact).getOrThrow()
            val candidateIndex = candidate.index.toInt()
            if (candidateIndex <= previousIndex || isUnavailableForReusableReceive(candidateIndex, addressTypeKey)) {
                throw PrivatePaykitAddressReservationError.AddressReservationFailed
            }
            previousIndex = candidateIndex
            val quarantined = isQuarantinedPublicAddress(candidate.address)
            if (!quarantined && candidate.address != ordinaryAddress) return candidate
            if (quarantined) {
                locked { current ->
                    val reserved = current.reservedReceiveIndexesByAddressType[addressTypeKey].orEmpty() +
                        candidateIndex
                    val next = current.copy(
                        reservedReceiveIndexesByAddressType = current.reservedReceiveIndexesByAddressType +
                            (addressTypeKey to reserved),
                    )
                    persist(next)
                    ledger = next
                }
                notifyBackupStateChanged()
            }
            lightningRepo.revealReceiveAddresses(candidateIndex, addressType).getOrThrow()
        }
    }

    private suspend fun isQuarantinedPublicAddress(address: String): Boolean =
        locked { address in it.quarantinedPublicAddresses }

    private suspend fun selectedAddressType(): AddressType {
        val settings = settingsStore.data.first()
        return settings.selectedAddressType.toAddressType() ?: DEFAULT_ADDRESS_TYPE
    }

    private suspend fun isAddressTypeMonitored(addressType: String): Boolean {
        val settings = settingsStore.data.first()
        return addressType == settings.selectedAddressType || addressType in settings.addressTypesToMonitor
    }

    private suspend fun isUnavailableForReusableReceive(receiveIndex: Int, addressType: String): Boolean {
        val current = locked { it }
        if (receiveIndex in current.reservedReceiveIndexesByAddressType[addressType].orEmpty()) return true
        return receiveIndex <= (current.restoredReservedReceiveIndexCeilingsByAddressType[addressType] ?: -1)
    }

    private suspend fun prepareReusableReceive(addressType: AddressType): Result<Unit> = withContext(ioDispatcher) {
        runCatching {
            val addressTypeKey = addressType.toSettingsString()
            val highestReserved = locked { it.receiveIndexCeilings()[addressTypeKey] }
                ?: return@runCatching
            reconcileAddressTypeWithLdk(addressType, highestReserved).getOrThrow()
        }
    }

    private suspend fun reconcileAddressTypeWithLdk(addressType: AddressType, highestReserved: Int): Result<Unit> =
        lightningRepo.revealReceiveAddresses(toReceiveIndex = highestReserved, forType = addressType)

    private suspend fun isUnavailableForReusableReceive(address: String, addressType: AddressType): Boolean {
        val addressTypeKey = addressType.toSettingsString()
        val reservedIndexes = locked { it.reservedReceiveIndexesByAddressType[addressTypeKey].orEmpty() }
        return reservedIndexes.any { receiveIndex ->
            val reservedAddress = resolvedAddress(
                PrivatePaykitStoredAssignmentData(
                    addressType = addressTypeKey,
                    receiveIndex = receiveIndex,
                ),
            ).getOrThrow()
            reservedAddress == address
        }
    }

    private suspend fun clearCurrentAssignment(assignmentKey: String) {
        locked { current ->
            val next = current.copy(contactAssignments = current.contactAssignments - assignmentKey)
            ledger = next
            persist(next)
            notifyBackupStateChanged()
        }
    }

    private suspend fun resolvedAddress(assignment: PrivatePaykitStoredAssignmentData): Result<String> =
        withContext(ioDispatcher) {
            runCatching {
                assignment.address.takeIf { it.isNotBlank() } ?: lightningRepo.addressInfoForType(
                    addressType = assignment.addressType.toAddressType()
                        ?: throw PrivatePaykitAddressReservationError.AddressReservationFailed,
                    receiveIndex = assignment.receiveIndex,
                ).getOrThrow().address
            }
        }

    private suspend fun ensureLedger(): PrivatePaykitReservationData {
        ledger?.let { return it }
        return reservationStore.data.first().also { ledger = it }
    }

    private suspend fun <T> locked(block: suspend (PrivatePaykitReservationData) -> T): T {
        return mutex.withLock { block(ensureLedger()) }
    }

    /** An unreadable ledger may hold reserved or quarantined addresses: fail closed until a reset replaces it. */
    private suspend fun requireReadableLedger() = locked {
        if (!it.receiptSourceReadable) {
            throw OnchainReservedIndexesUnreadable(IllegalStateException("Address reservation ledger is unreadable"))
        }
    }

    private suspend fun persist(data: PrivatePaykitReservationData) {
        reservationStore.update { data }
    }

    private fun notifyBackupStateChanged() {
        _backupStateVersion.update { it + 1 }
    }

    private fun normalizedPublicKey(publicKey: String): String =
        normalizedPublicKeyOrNull(publicKey)
            ?: throw PrivatePaykitAddressReservationError.AddressReservationFailed

    private fun normalizedPublicKeyOrNull(publicKey: String): String? =
        PubkyPublicKeyFormat.normalized(publicKey)

    private fun redacted(publicKey: String): String =
        PubkyPublicKeyFormat.redacted(publicKey)

    private fun PrivatePaykitStoredAssignmentData.assignmentKey(): String = "$addressType:$receiveIndex"
}

@Serializable
private sealed interface PendingPublicAddressRestore {
    @Serializable
    @SerialName("reading")
    data object Reading : PendingPublicAddressRestore

    @Serializable
    @SerialName("source")
    data class Source(val fingerprint: String) : PendingPublicAddressRestore

    @Serializable
    @SerialName("address")
    data class Address(val address: String) : PendingPublicAddressRestore
}
