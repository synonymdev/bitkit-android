package to.bitkit.repositories

import com.synonym.bitkitcore.AddressType
import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import to.bitkit.data.CacheStore
import to.bitkit.data.PaykitGivenAddress
import to.bitkit.data.PrivatePaykitReservationData
import to.bitkit.data.PrivatePaykitReservationStore
import to.bitkit.data.PrivatePaykitStoredAssignmentData
import to.bitkit.data.SettingsStore
import to.bitkit.data.highestIndexes
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.comparableAddress
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.BackupCategory
import to.bitkit.models.BackupItemStatus
import to.bitkit.models.DEFAULT_ADDRESS_TYPE
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.addressTypeFromAddress
import to.bitkit.models.toAddressType
import to.bitkit.models.toSettingsString
import to.bitkit.services.AddressDerivationInfo
import to.bitkit.services.CoreService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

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
    private val backupRepo: Lazy<BackupRepo>,
) {
    companion object {
        private const val TAG = "PrivatePaykitAddressReservationRepo"
        private val SAVINGS_IMPORT_WAIT = 2.seconds
        private val SAVINGS_ADDRESS_WAIT = 3.seconds
    }

    private val mutex = Mutex()
    private val allocationMutex = Mutex()

    @Volatile
    internal var attributionVersion = 0L
        private set
    private var ledger: PrivatePaykitReservationData? = null
        set(value) {
            if (field != value) attributionVersion++
            field = value
        }

    // Moved on by each wipe, so what was worked out before one isn't kept for the next wallet.
    private var wipes = 0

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
            val snapshot = locked { reservationCeilings(it) }
            snapshot.takeIf { it.isNotEmpty() }
        }
    }

    suspend fun quarantinedPublicAddressesSnapshot(): Set<String> = withContext(ioDispatcher) {
        requireReadableLedger()
        ensurePublicAddressRestoreComplete()
        quarantineLegacyPublicAddress()
        locked { it.quarantinedPublicAddresses }
    }

    suspend fun givenAddressesSnapshot(): Map<String, List<PaykitGivenAddress>>? = withContext(ioDispatcher) {
        requireReadableLedger()
        locked { it.givenAddresses() }.takeIf { it.isNotEmpty() }
    }

    /** Raises the reserved index ceilings and adds the given addresses to those recorded here, forgetting neither. */
    suspend fun restoreBackup(
        highestReservedReceiveIndexByAddressType: Map<String, Int>?,
        quarantinedPublicAddresses: Set<String> = emptySet(),
        givenAddresses: Map<String, List<PaykitGivenAddress>> = emptyMap(),
    ): Result<Unit> =
        withContext(ioDispatcher) {
            allocationMutex.withLock {
                runSuspendCatching {
                    ensurePublicAddressRestoreComplete()
                    quarantineLegacyPublicAddress()
                    locked { current ->
                        val history = current.givenAddresses().joinedWith(givenAddresses)
                        val ceilings = listOf(
                            highestReservedReceiveIndexByAddressType.orEmpty(),
                            reservationCeilings(current),
                            history.highestIndexes(),
                        ).flatMap { it.entries }
                            .groupBy({ it.key }, { it.value })
                            .mapValues { (_, indexes) -> indexes.max() }
                            .filterValues { it >= 0 }
                        val next = PrivatePaykitReservationData(
                            contactAssignmentHistory = history,
                            restoredReservedReceiveIndexCeilingsByAddressType = ceilings,
                            quarantinedPublicAddresses = current.quarantinedPublicAddresses +
                                quarantinedPublicAddresses,
                        )
                        persist(next)
                    }
                    notifyBackupStateChanged()
                }
            }.onFailure {
                Logger.error("Failed to restore Paykit reservations", it, context = TAG)
            }
        }

    /**
     * Whether [contact]'s list with [address] may go out, which counts as theirs for good from then on. False when
     * another phone on this wallet took the address too. It is above every index another copy reserved when it is
     * given, so one that reaches it later says so. Once it [isBackedUp], the other phone counts it among its own, and
     * only a contact that phone gave it to tells.
     */
    suspend fun startSending(contact: String, address: String, isBackedUp: Boolean): Boolean =
        startSending(mapOf(contact to (address to isBackedUp))).contains(contact)

    /**
     * Batch version of [startSending]: checks each contact's `(address, isBackedUp)` pair under one lock, persists
     * all newly sending addresses in a single store write, and returns the contacts whose list may go out.
     */
    suspend fun startSending(contacts: Map<String, Pair<String, Boolean>>): Set<String> = withContext(ioDispatcher) {
        if (contacts.isEmpty()) return@withContext emptySet()
        locked { current ->
            val theirs = mutableSetOf<String>()
            val sent = mutableSetOf<String>()
            contacts.forEach { (contact, entry) ->
                val (address, isBackedUp) = entry
                if (!current.isTakenElsewhere(normalizedPublicKey(contact), address, isBackedUp)) {
                    theirs += contact
                    if (address in current.unsentAddresses) sent += address
                }
            }
            if (sent.isNotEmpty()) {
                val next = current.copy(
                    unsentAddresses = current.unsentAddresses - sent,
                    uncheckedAddresses = current.uncheckedAddresses - sent,
                )
                persist(next)
            }
            theirs
        }
    }

    private fun PrivatePaykitReservationData.isTakenElsewhere(
        contactKey: String,
        address: String,
        isBackedUp: Boolean,
    ): Boolean {
        val given = contactAssignmentHistory[contactKey]?.lastOrNull { it.address == address } ?: return true
        val ceiling = restoredReservedReceiveIndexCeilingsByAddressType[given.addressType] ?: -1
        val isGivenToAnother = (contactAssignmentHistory - contactKey).values.flatten()
            .any { it.assignmentKey() == given.assignmentKey() }
        return address in quarantinedPublicAddresses || isGivenToAnother ||
            (!isBackedUp && given.receiveIndex <= ceiling)
    }

    // One the other device reserved or showed in public too is never sent to the contact here, so it is the other
    // device's alone. Whose it is from then on, only that device's copies say.
    private fun PrivatePaykitReservationData.withoutUnsentTakenElsewhere(
        ceilings: Map<String, Int>,
        publicAddresses: Set<String>,
    ): PrivatePaykitReservationData {
        val reservedElsewhere = contactAssignmentHistory.values.flatten()
            .filter { it.address in unsentAddresses || it.address in unsentRequestAddresses }
            .filter { it.address in publicAddresses || it.receiveIndex <= (ceilings[it.addressType] ?: -1) }
            .toSet()
        val addresses = reservedElsewhere.mapNotNull { it.address }.toSet()
        return copy(
            contactAssignmentHistory = contactAssignmentHistory
                .mapValues { (_, given) -> given - reservedElsewhere }
                .filterValues { it.isNotEmpty() },
            unsentAddresses = unsentAddresses - addresses,
            uncheckedAddresses = uncheckedAddresses - addresses,
            unsentRequestAddresses = unsentRequestAddresses - addresses,
        )
    }

    /** The highest index per address type that another copy of this wallet reserved. */
    suspend fun restoredCeilings(): Map<String, Int> = withContext(ioDispatcher) {
        locked { it.restoredReservedReceiveIndexCeilingsByAddressType }
    }

    /**
     * Raises the reserved index ceilings to another device's and adds its public address exclusions and the addresses
     * it gave contacts, keeping every reservation of this device, but not whose an address is that it reserved too and
     * that never went out here. Every type with a raised ceiling or a new exclusion is watched from then on, which a
     * node already running needs [LightningRepo.watchMonitoredTypes] for. Returns whether anything changed.
     */
    suspend fun mergeBackup(
        highestReservedReceiveIndexByAddressType: Map<String, Int>,
        quarantinedPublicAddresses: Set<String>,
        givenAddresses: Map<String, List<PaykitGivenAddress>>,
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
                    val publicAddresses = current.quarantinedPublicAddresses + quarantinedPublicAddresses
                    val own = current.withoutUnsentTakenElsewhere(
                        highestReservedReceiveIndexByAddressType,
                        publicAddresses,
                    )
                    val next = own.copy(
                        contactAssignmentHistory = own.contactAssignmentHistory.joinedWith(givenAddresses),
                        restoredReservedReceiveIndexCeilingsByAddressType =
                        current.restoredReservedReceiveIndexCeilingsByAddressType + raised,
                        quarantinedPublicAddresses = publicAddresses,
                    )
                    // Before the ceilings, so a merge cut short leaves no addresses of a type unwatched for good.
                    val exposed = publicAddresses - current.quarantinedPublicAddresses
                    val newTypes = raised.keys + exposed.mapNotNull { it.addressTypeFromAddress() }
                    if (newTypes.isNotEmpty()) monitorAddressTypes(newTypes)
                    if (next != current) {
                        persist(next)
                    }
                    next != current
                }
                if (changed) notifyBackupStateChanged()
                changed
            }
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
                    if (!isReservedAddressUsed(address)) return@runSuspendCatching address
                }
                allocatePublicAddress(assignmentKey)
            }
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
                    val wipesBefore = locked { wipes }
                    val issued = nextAvailableAddress(addressType, wipesBefore)
                    persistUnlessWiped(wipesBefore) { current ->
                        current.copy(
                            lastReusableReceive = PrivatePaykitStoredAssignmentData(
                                addressType = addressType.toSettingsString(),
                                receiveIndex = issued.index,
                                address = issued.address,
                            ),
                        )
                    }
                    issued.address
                }
            }.onFailure {
                Logger.error("Failed to create non-reserved receive address", it, context = TAG)
            }
        }

    /**
     * An address for [contact]'s next payment list or a request to them, reserved for good and recorded as theirs
     * before the caller can send it: they keep it, paid or not, so neither Receive nor another list or request ever
     * offers it again. One [isForList] is told to nobody before [startSending]. It can have been paid before, which the
     * caller looks up for many at once: a payment to it is the contact's only from [confirmUnpaid] on.
     */
    suspend fun newContactAddress(contact: String, isForList: Boolean = false): Result<String> =
        giveAddress(contact, isForList = isForList)

    /**
     * As [newContactAddress] for each of [contacts], with one reveal and one store write for all. It ends at the first
     * failure, once [shouldContinue] says no or when it is cancelled, and saves the addresses made until then. None is
     * returned unsaved.
     *
     * The node hands out all addresses before they are saved together. So when the app ends or the save fails in
     * between, those addresses aren't noted anywhere. Nobody was given them, and the node goes on with the ones after
     * them.
     */
    suspend fun newContactAddresses(
        contacts: List<String>,
        isForList: Boolean = false,
        shouldContinue: () -> Boolean = { true },
    ): Map<String, Result<String>> = withContext(ioDispatcher) {
        val unique = contacts.distinct()
        if (unique.isEmpty() || !shouldContinue()) return@withContext emptyMap()
        allocationMutex.withLock {
            if (!shouldContinue()) return@withLock emptyMap()
            allocateContactBatch(unique, isForList, shouldContinue)
        }
    }

    private suspend fun allocateContactBatch(
        contacts: List<String>,
        isForList: Boolean,
        shouldContinue: () -> Boolean,
    ): Map<String, Result<String>> {
        val setup = runSuspendCatching {
            ensurePublicAddressRestoreComplete()
            quarantineLegacyPublicAddress()
            val wipesBefore = locked { wipes }
            val addressType = selectedAddressType()
            val ordinaryAddress = cacheStore.data.first().onchainAddress
            requireReadableLedger()
            prepareReusableReceive(addressType).getOrThrow()
            BatchDerivationSetup(wipesBefore, addressType, addressType.toSettingsString(), ordinaryAddress)
        }.getOrElse { error ->
            Logger.warn("Failed to give '${redacted(contacts.first())}' a new address", error, context = TAG)
            return mapOf(contacts.first() to Result.failure(error))
        }
        return deriveAndPersistContactBatch(contacts, isForList, setup, shouldContinue)
    }

    private class BatchDerivationSetup(
        val wipesBefore: Int,
        val addressType: AddressType,
        val addressTypeKey: String,
        val ordinaryAddress: String?,
    )

    private suspend fun deriveAndPersistContactBatch(
        contacts: List<String>,
        isForList: Boolean,
        setup: BatchDerivationSetup,
        shouldContinue: () -> Boolean,
    ): Map<String, Result<String>> {
        val results = LinkedHashMap<String, Result<String>>(contacts.size)
        val allocated = mutableListOf<Pair<String, PaykitGivenAddress>>()
        val allocatedIndexes = mutableSetOf<Int>()
        var previousIndex = -1
        var failure: Pair<String, Throwable>? = null
        val iterator = contacts.iterator()
        while (iterator.hasNext() && failure == null && shouldContinue()) {
            val contact = iterator.next()
            val derived = runCatching {
                val contactKey = normalizedPublicKey(contact)
                val info = nextAvailableAddressPrepared(
                    addressType = setup.addressType,
                    addressTypeKey = setup.addressTypeKey,
                    wipesBefore = setup.wipesBefore,
                    ordinaryAddress = setup.ordinaryAddress,
                    skipsUsed = !isForList,
                    initialPreviousIndex = previousIndex,
                    reservedInBatch = allocatedIndexes,
                )
                contactKey to info
            }
            derived.onSuccess { (contactKey, info) ->
                previousIndex = info.index
                allocatedIndexes += info.index
                allocated += contactKey to PaykitGivenAddress(setup.addressTypeKey, info.index, info.address)
                results[contact] = Result.success(info.address)
            }.onFailure { error ->
                if (error !is CancellationException) {
                    Logger.warn("Failed to give '${redacted(contact)}' a new address", error, context = TAG)
                }
                failure = contact to error
            }
        }
        if (allocated.isNotEmpty()) {
            // Also once cancelled: a restore only looks a limited number of addresses past the last one noted.
            val persisted = withContext(NonCancellable) {
                runSuspendCatching { persistContactBatch(setup.wipesBefore, allocated, isForList) }
            }
            persisted.onFailure { error ->
                Logger.warn("Failed to persist reserved contact addresses", error, context = TAG)
                (failure?.second as? CancellationException)?.let { throw it }
                return mapOf(contacts.first() to Result.failure(error))
            }
        }
        failure?.let { (contact, error) ->
            if (error is CancellationException) throw error
            results[contact] = Result.failure(error)
        }
        return results
    }

    private suspend fun persistContactBatch(
        wipesBefore: Int,
        allocated: List<Pair<String, PaykitGivenAddress>>,
        isForList: Boolean,
    ) = persistAllocation(wipesBefore) { current ->
        val reservedByType = current.reservedReceiveIndexesByAddressType.mapValues { it.value.toMutableSet() }
            .toMutableMap()
        val history = current.contactAssignmentHistory.mapValues { it.value.toMutableList() }.toMutableMap()
        val unsent = current.unsentAddresses.toMutableSet()
        val unchecked = current.uncheckedAddresses.toMutableSet()
        allocated.forEach { (contactKey, given) ->
            reservedByType.getOrPut(given.addressType) { mutableSetOf() }.add(given.receiveIndex)
            history.getOrPut(contactKey) { mutableListOf() }.add(given)
            if (isForList) {
                val address = checkNotNull(given.address)
                unsent += address
                unchecked += address
            }
        }
        current.copy(
            reservedReceiveIndexesByAddressType = reservedByType.mapValues { it.value.toSet() },
            contactAssignmentHistory = history.mapValues { it.value.toList() },
            unsentAddresses = unsent.toSet(),
            uncheckedAddresses = unchecked.toSet(),
        )
    }

    /** Nobody paid to these [addresses] of payment lists so far. */
    suspend fun confirmUnpaid(addresses: Collection<String>) = withContext(ioDispatcher) {
        locked { current ->
            val unchecked = current.uncheckedAddresses - addresses.toSet()
            if (unchecked == current.uncheckedAddresses) return@locked
            try {
                persist(current.copy(uncheckedAddresses = unchecked))
            } finally {
                notifyBackupStateChanged()
            }
        }
    }

    /**
     * The address for the next request to [contact], of the selected type and made as [newContactAddress] does. It
     * stays the same until [takeRequestAddress], however often the user starts a request and leaves. One found paid
     * before that stays reserved, but is no longer theirs.
     */
    suspend fun prepareRequestAddress(contact: String): Result<String> = giveAddress(contact, isForRequest = true)

    /**
     * Whether a request may go out with [address], which no other request gets from then on, whatever becomes of this
     * one. False when another request took it, or when another phone on this wallet reserved it too.
     */
    suspend fun takeRequestAddress(address: String): Boolean = withContext(ioDispatcher) {
        locked { current ->
            if (address !in current.unsentRequestAddresses) return@locked false
            persist(current.copy(unsentRequestAddresses = current.unsentRequestAddresses - address))
            true
        }
    }

    private fun PrivatePaykitReservationData.unsentRequestAddress(
        contactKey: String,
        addressType: AddressType,
    ): String? = contactAssignmentHistory[contactKey].orEmpty()
        .firstOrNull { it.addressType == addressType.toSettingsString() && it.address in unsentRequestAddresses }
        ?.address

    private suspend fun giveAddress(
        contact: String,
        isForList: Boolean = false,
        isForRequest: Boolean = false,
    ): Result<String> = withContext(ioDispatcher) {
        allocationMutex.withLock {
            runSuspendCatching {
                ensurePublicAddressRestoreComplete()
                quarantineLegacyPublicAddress()
                val contactKey = normalizedPublicKey(contact)
                val wipesBefore = locked { wipes }
                val addressType = selectedAddressType()
                val unsent = locked { it.unsentRequestAddress(contactKey, addressType) }.takeIf { isForRequest }
                // Another phone on this wallet may have given it out too, and been paid at it.
                if (unsent != null && !coreService.isAddressUsed(unsent)) return@runSuspendCatching unsent
                val info = nextAvailableAddress(
                    addressType = addressType,
                    wipesBefore = wipesBefore,
                    ordinaryAddress = cacheStore.data.first().onchainAddress,
                    skipsUsed = !isForList,
                )
                val given = PaykitGivenAddress(addressType.toSettingsString(), info.index, info.address)
                persistAllocation(wipesBefore) { current ->
                    // The contact never got one that is still unsent: whoever another phone gave it to paid it.
                    val paidByAnother = unsent?.takeIf { it in current.unsentRequestAddresses }
                    val known = current.contactAssignmentHistory[contactKey].orEmpty()
                        .filter { paidByAnother == null || it.address != paidByAnother }
                    current.reserving(given.receiveIndex, given.addressType).copy(
                        contactAssignmentHistory = current.contactAssignmentHistory + (contactKey to known + given),
                        unsentAddresses = current.unsentAddresses + listOfNotNull(info.address.takeIf { isForList }),
                        uncheckedAddresses = current.uncheckedAddresses +
                            listOfNotNull(info.address.takeIf { isForList }),
                        unsentRequestAddresses = current.unsentRequestAddresses - setOfNotNull(unsent) +
                            listOfNotNull(info.address.takeIf { isForRequest }),
                    )
                }
                info.address
            }
        }.onFailure {
            Logger.warn("Failed to give '${redacted(contact)}' a new address", it, context = TAG)
        }
    }

    /**
     * A fresh address for this wallet's own money, never one a contact holds, where it would look like their payment.
     * Reserved, so another phone on this wallet gives it to nobody while the money is on its way. The money has to
     * arrive whatever happens here, so after an error or [SAVINGS_ADDRESS_WAIT] it goes to the node's next address.
     * What another phone reserved is waited for before that, at most [SAVINGS_IMPORT_WAIT].
     */
    suspend fun nextSavingsAddress(): Result<String> {
        withTimeoutOrNull(SAVINGS_IMPORT_WAIT) { backupRepo.get().awaitReservationImport() }
        withTimeoutOrNull(SAVINGS_ADDRESS_WAIT) { reservedSavingsAddress().getOrNull() }
            ?.let { return Result.success(it) }
        Logger.warn("Took the node's next address for Savings, as none was reserved in time", context = TAG)
        return lightningRepo.newAddress()
    }

    private suspend fun reservedSavingsAddress(): Result<String> = withContext(ioDispatcher) {
        allocationMutex.withLock {
            runSuspendCatching {
                ensurePublicAddressRestoreComplete()
                quarantineLegacyPublicAddress()
                val wipesBefore = locked { wipes }
                val addressType = selectedAddressType()
                val info = nextAvailableAddress(
                    addressType = addressType,
                    wipesBefore = wipesBefore,
                    ordinaryAddress = cacheStore.data.first().onchainAddress,
                )
                persistAllocation(wipesBefore) { it.reserving(info.index, addressType.toSettingsString()) }
                info.address
            }
        }.onFailure {
            Logger.warn("Failed to reserve an address for Savings", it, context = TAG)
        }
    }

    /**
     * The contact who got these addresses, all paid by one transaction, in a list or a request. Null when none did, and
     * when more than one did.
     */
    suspend fun contact(forAddresses: Collection<String>): String? = contacts(forAddresses).singleOrNull()

    /** Every contact who got one of these addresses. Two phones on one wallet can each give one to a contact. */
    suspend fun contacts(forAddresses: Collection<String>): Set<String> = withContext(ioDispatcher) {
        fillInAddresses()
        val paid = forAddresses.mapTo(mutableSetOf()) { it.comparableAddress() }
        val history = locked { it.givenAddresses() }
        val paidKeys = history.values.flatten()
            .filter { given -> given.address?.comparableAddress() in paid }
            .mapTo(mutableSetOf()) { it.assignmentKey() }
        history.filterValues { given -> given.any { it.assignmentKey() in paidKeys } }.keys
    }

    private suspend fun fillInAddresses() {
        val (missing, wipesBefore) = locked { current ->
            current.contactAssignmentHistory.values.flatten().filter { it.address == null }.distinct() to wipes
        }
        if (missing.isEmpty() || !lightningRepo.lightningState.value.nodeLifecycleState.isRunning()) return
        // One the node can't give now, such as one of a type it doesn't watch, is tried again at the next call.
        val resolved = missing.mapNotNull { given ->
            derivedAddress(given.addressType, given.receiveIndex).getOrNull()?.let { given.assignmentKey() to it }
        }.toMap()
        if (resolved.isEmpty()) return
        val isFilledIn = locked { current ->
            // The next wallet's addresses are its own.
            if (wipes != wipesBefore) return@locked false
            persist(
                current.copy(
                    contactAssignmentHistory = current.contactAssignmentHistory.mapValues { (_, given) ->
                        given.map { it.copy(address = it.address ?: resolved[it.assignmentKey()]) }
                    },
                ),
            )
            true
        }
        if (isFilledIn) notifyBackupStateChanged()
    }

    /** The address types with an address someone else holds, who can still pay it. */
    suspend fun reservedAddressTypes(): Set<String> = withContext(ioDispatcher) {
        requireReadableLedger()
        locked { reservedTypes(it) }
    }

    /** After a restore, watches every type someone holds an address of, whatever the backed up settings say. */
    suspend fun monitorReservedAddressTypes() = withContext(ioDispatcher) {
        monitorAddressTypes(reservedAddressTypes())
    }

    private suspend fun monitorAddressTypes(types: Set<String>) {
        val known = types.filter { it.toAddressType() != null }
        settingsStore.update { it.copy(addressTypesToMonitor = (it.addressTypesToMonitor + known).distinct()) }
    }

    /**
     * Stops watching those of [types] nobody else holds an address of. A merge turns on the types it brings under the
     * same lock, so neither comes between the steps of the other.
     */
    suspend fun stopWatching(types: Set<String>) = withContext(ioDispatcher) {
        requireReadableLedger()
        locked { current ->
            val unused = types - reservedTypes(current)
            settingsStore.update { settings ->
                val left = settings.addressTypesToMonitor.filter {
                    it !in unused || it == settings.selectedAddressType
                }
                settings.copy(addressTypesToMonitor = left)
            }
        }
    }

    /**
     * Reveals each watched address type up to its highest reserved index, so the node sees a payment to any address
     * someone else holds, however far ahead. Each node start does this, so it is skipped while the node doesn't run.
     */
    suspend fun reconcileReservedIndexesWithLdk() = withContext(ioDispatcher) {
        if (!lightningRepo.lightningState.value.nodeLifecycleState.isRunning()) return@withContext
        val ceilings = runSuspendCatching { locked { reservationCeilings(it) } }
            .onFailure { Logger.warn("Failed to read reserved addresses", it, context = TAG) }
            .getOrDefault(emptyMap())
        for ((addressTypeKey, highestReserved) in ceilings) {
            val addressType = addressTypeKey.toAddressType()?.takeIf { isAddressTypeMonitored(addressTypeKey) }
                ?: continue
            reconcileAddressTypeWithLdk(addressType, highestReserved).onFailure {
                Logger.warn("Failed to reveal reserved '$addressTypeKey' addresses", it, context = TAG)
            }
        }
    }

    suspend fun isUnavailableForReusableReceive(address: String): Boolean = withContext(ioDispatcher) {
        allocationMutex.withLock {
            ensurePublicAddressRestoreComplete()
            quarantineLegacyPublicAddress()
            if (address.isBlank()) return@withLock false
            requireReadableLedger()
            if (isQuarantinedPublicAddress(address)) return@withLock true
            // Kept as text, so the many addresses given over the years are compared without working each out again.
            if (locked { current -> current.handedOut().any { it.address == address } }) return@withLock true
            // A ceiling another device's backup raised after this address was issued can cover it.
            val issued = locked { current -> current.lastReusableReceive?.takeIf { it.address == address } }
            if (issued != null) {
                return@withLock isUnavailableForReusableReceive(issued.receiveIndex, issued.addressType)
            }
            val addressType = address.addressTypeFromAddress()?.toAddressType() ?: return@withLock false
            isUnavailableForReusableReceive(address, addressType)
        }
    }

    /**
     * Whether a payment came to each of [addresses], an unconfirmed one too, as the synced activities know it, without
     * asking the server. Those that can't be checked now are left out.
     */
    suspend fun areUsed(addresses: Collection<String>): Map<String, Boolean> = withContext(ioDispatcher) {
        if (addresses.isEmpty()) return@withContext emptyMap()
        coreService.getAddressUsage(addresses)
            .mapNotNull { (address, usage) -> usage.getOrNull()?.let { address to it } }.toMap()
    }

    /**
     * Whether [address] holds money now, as the server tells, or null when it can't be asked. That takes a request, so
     * it's not for every sync, but it finds a payment whose event the app lost, which [areUsed] doesn't. The node also
     * says no when the server doesn't answer.
     */
    suspend fun isFunded(address: String): Boolean? = withContext(ioDispatcher) {
        addressBalance(address)?.let { it > 0u }
    }

    /** Those of [addresses] of a type the node no longer watches, which would miss a payment to them. */
    suspend fun unwatchedAddresses(addresses: Collection<String>): Set<String> = withContext(ioDispatcher) {
        val unwatched = addresses.mapNotNull { it.addressTypeFromAddress() }.distinct()
            .filterNot { isAddressTypeMonitored(it) }
        addresses.filterTo(mutableSetOf()) { it.addressTypeFromAddress() in unwatched }
    }

    private suspend fun isReservedAddressUsed(address: String): Boolean {
        if (coreService.isAddressUsed(address)) return true
        return (addressBalance(address) ?: 0u) > 0u
    }

    // Null while the node can't ask the server.
    private suspend fun addressBalance(address: String): ULong? {
        if (!lightningRepo.lightningState.value.nodeLifecycleState.isRunning()) return null
        return lightningRepo.getAddressBalance(address).getOrNull()
    }

    suspend fun clear() = withContext(ioDispatcher) {
        locked {
            wipes++
            ledger = null
            reservationStore.reset()
            ledger = PrivatePaykitReservationData()
            notifyBackupStateChanged()
        }
    }

    private suspend fun allocatePublicAddress(assignmentKey: String): String {
        val wipesBefore = locked { wipes }
        val addressType = selectedAddressType()
        val info = nextAvailableAddress(
            addressType = addressType,
            wipesBefore = wipesBefore,
            ordinaryAddress = cacheStore.data.first().onchainAddress,
        )
        val assignment = PrivatePaykitStoredAssignmentData(
            addressType = addressType.toSettingsString(),
            receiveIndex = info.index,
            address = info.address,
        )
        persistAllocation(wipesBefore) { current ->
            current.reserving(assignment.receiveIndex, assignment.addressType)
                .copy(publicAssignments = current.publicAssignments + (assignmentKey to assignment))
        }
        return info.address
    }

    private suspend fun persistAllocation(
        wipesBefore: Int,
        change: (PrivatePaykitReservationData) -> PrivatePaykitReservationData,
    ) = locked { current ->
        checkNotWiped(wipesBefore)
        try {
            persist(change(current))
        } finally {
            notifyBackupStateChanged()
        }
    }

    private suspend fun persistUnlessWiped(
        wipesBefore: Int,
        change: (PrivatePaykitReservationData) -> PrivatePaykitReservationData,
    ) = locked { current ->
        checkNotWiped(wipesBefore)
        persist(change(current))
    }

    // What was worked out for a wallet wiped since is an error, and neither kept nor backed up for the next one.
    private fun checkNotWiped(wipesBefore: Int) = check(wipes == wipesBefore) { "Wallet wiped" }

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
        }
        notifyBackupStateChanged()
    }

    private suspend fun nextAvailableAddress(
        addressType: AddressType,
        wipesBefore: Int,
        ordinaryAddress: String? = null,
        skipsUsed: Boolean = false,
    ): AddressDerivationInfo {
        requireReadableLedger()
        prepareReusableReceive(addressType).getOrThrow()
        return nextAvailableAddressPrepared(
            addressType = addressType,
            addressTypeKey = addressType.toSettingsString(),
            wipesBefore = wipesBefore,
            ordinaryAddress = ordinaryAddress,
            skipsUsed = skipsUsed,
        )
    }

    @Suppress("LongParameterList")
    private suspend fun nextAvailableAddressPrepared(
        addressType: AddressType,
        addressTypeKey: String,
        wipesBefore: Int,
        ordinaryAddress: String? = null,
        skipsUsed: Boolean = false,
        initialPreviousIndex: Int = -1,
        reservedInBatch: Set<Int> = emptySet(),
    ): AddressDerivationInfo {
        var previousIndex = initialPreviousIndex
        while (true) {
            val candidate = lightningRepo.newAddressInfoForType(addressType).getOrThrow()
            if (
                candidate.index <= previousIndex ||
                candidate.index in reservedInBatch ||
                isUnavailableForReusableReceive(candidate.index, addressTypeKey)
            ) {
                throw PrivatePaykitAddressReservationError.AddressReservationFailed
            }
            previousIndex = candidate.index
            val quarantined = isQuarantinedPublicAddress(candidate.address)
            // A restore can bring back payments to addresses past every reserved index, so a used one is skipped.
            val isTaken = quarantined || candidate.address == ordinaryAddress ||
                (skipsUsed && isReservedAddressUsed(candidate.address))
            if (!isTaken) return candidate
            if (quarantined) persistAllocation(wipesBefore) { it.reserving(candidate.index, addressTypeKey) }
            lightningRepo.revealReceiveAddresses(candidate.index, addressType).getOrThrow()
        }
    }

    private fun PrivatePaykitReservationData.reserving(receiveIndex: Int, addressTypeKey: String) = copy(
        reservedReceiveIndexesByAddressType = reservedReceiveIndexesByAddressType +
            (addressTypeKey to reservedReceiveIndexesByAddressType[addressTypeKey].orEmpty() + receiveIndex),
    )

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
            val highestReserved = locked { reservationCeilings(it)[addressTypeKey] }
                ?: return@runCatching
            reconcileAddressTypeWithLdk(addressType, highestReserved).getOrThrow()
        }
    }

    private suspend fun reconcileAddressTypeWithLdk(addressType: AddressType, highestReserved: Int): Result<Unit> =
        lightningRepo.revealReceiveAddresses(toReceiveIndex = highestReserved, forType = addressType)

    private suspend fun isUnavailableForReusableReceive(address: String, addressType: AddressType): Boolean {
        val addressTypeKey = addressType.toSettingsString()
        val unknownIndexes = locked { current ->
            val known = current.handedOut()
                .filter { it.addressType == addressTypeKey && it.address != null }
                .mapTo(mutableSetOf()) { it.receiveIndex }
            current.reservedReceiveIndexesByAddressType[addressTypeKey].orEmpty() - known
        }
        return unknownIndexes.any { derivedAddress(addressTypeKey, it).getOrThrow() == address }
    }

    private suspend fun resolvedAddress(assignment: PrivatePaykitStoredAssignmentData): Result<String> =
        assignment.address.takeIf { it.isNotBlank() }?.let { Result.success(it) }
            ?: derivedAddress(assignment.addressType, assignment.receiveIndex)

    private suspend fun derivedAddress(addressType: String, receiveIndex: Int): Result<String> = runSuspendCatching {
        lightningRepo.addressInfoForType(
            addressType = addressType.toAddressType()
                ?: throw PrivatePaykitAddressReservationError.AddressReservationFailed,
            receiveIndex = receiveIndex,
        ).getOrThrow().address
    }

    // Without those of lists that can have been paid before.
    private fun PrivatePaykitReservationData.givenAddresses(): Map<String, List<PaykitGivenAddress>> =
        contactAssignmentHistory.mapValues { (_, given) -> given.filter { it.address !in uncheckedAddresses } }
            .filterValues { it.isNotEmpty() }

    private fun PrivatePaykitReservationData.handedOut(): List<PaykitGivenAddress> =
        contactAssignmentHistory.values.flatten() + publicAssignments.values.map {
            PaykitGivenAddress(it.addressType, it.receiveIndex, it.address.takeIf(String::isNotBlank))
        }

    private fun Map<String, List<PaykitGivenAddress>>.joinedWith(
        other: Map<String, List<PaykitGivenAddress>>,
    ): Map<String, List<PaykitGivenAddress>> =
        (entries + other.entries)
            // A key this version can't read still holds its addresses, which are never free again.
            .groupBy({ normalizedPublicKeyOrNull(it.key) ?: it.key }, { it.value })
            .mapValues { (_, given) ->
                given.flatten().groupBy { it.copy(address = null) }.map { (entry, copies) ->
                    entry.copy(address = copies.firstNotNullOfOrNull { it.address })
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
        check(it.receiptSourceReadable) { "Address reservation ledger is unreadable" }
    }

    private suspend fun persist(data: PrivatePaykitReservationData) {
        // A cancelled return can follow a committed write. Reload durable state on uncertainty.
        ledger = null
        reservationStore.update { data }
        ledger = data
    }

    private fun reservationCeilings(
        ledger: PrivatePaykitReservationData,
    ): Map<String, Int> {
        val reserved = ledger.reservedReceiveIndexesByAddressType
            .mapValues { (_, indexes) -> indexes.maxOrNull() ?: -1 }
            .filterValues { it >= 0 }
        return (reserved.keys + ledger.restoredReservedReceiveIndexCeilingsByAddressType.keys)
            .associateWith {
                maxOf(
                    reserved[it] ?: -1,
                    ledger.restoredReservedReceiveIndexCeilingsByAddressType[it] ?: -1,
                )
            }
            .filterValues { it >= 0 }
    }

    // An address shown in public before is kept without its index, so only the address tells its type.
    private fun reservedTypes(ledger: PrivatePaykitReservationData): Set<String> {
        val exposed = ledger.quarantinedPublicAddresses.mapNotNull { it.addressTypeFromAddress() }
        return (reservationCeilings(ledger).keys + exposed).filterTo(mutableSetOf()) { it.toAddressType() != null }
    }

    private fun notifyBackupStateChanged() {
        _backupStateVersion.update { it + 1 }
    }

    private fun normalizedPublicKey(publicKey: String): String =
        normalizedPublicKeyOrNull(publicKey)
            ?: throw PrivatePaykitAddressReservationError.AddressReservationFailed

    private fun normalizedPublicKeyOrNull(publicKey: String): String? =
        PubkyPublicKeyFormat.normalizedStored(publicKey)

    private fun redacted(publicKey: String): String =
        PubkyPublicKeyFormat.redacted(publicKey)

    private fun PaykitGivenAddress.assignmentKey(): String = "$addressType:$receiveIndex"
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
