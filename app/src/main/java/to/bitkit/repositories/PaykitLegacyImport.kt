package to.bitkit.repositories

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.LegacyPaykitBackup
import com.synonym.bitkitcore.LegacyPaykitBackupException
import com.synonym.bitkitcore.LegacyPaykitReceipt
import com.synonym.bitkitcore.PaymentType
import dagger.Lazy
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitLegacyBackup
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.LegacyPaykitImportState
import to.bitkit.services.paykit.LegacyPaykitPayment
import to.bitkit.services.paykit.LegacyPaykitReader
import to.bitkit.services.paykit.PaykitReceipts
import to.bitkit.services.paykit.PaykitUsdtContacts
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.PaykitWalletService.Companion.describe
import to.bitkit.services.paykit.hadSubscription
import to.bitkit.services.paykit.isRefusedForGood
import to.bitkit.services.paykit.occasionKey
import to.bitkit.services.paykit.payments
import to.bitkit.services.paykit.paymentsIn
import to.bitkit.utils.Logger
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/**
 * Takes over the contacts Bitkit 3.2 kept with Paykit v0.1, their names, the people deleted there, which it blocked,
 * the payments for the requests' history, and which received ones a receipt was sent for. They come from the
 * homeserver, or from the wallet backup when the homeserver has or tells nothing. Whom the user added, deleted or
 * blocked since stays so, and who is in is skipped, so an import cut short just runs again. The backup's copy is older:
 * while the homeserver may still answer, it blocks nobody, as the user can have added someone back on 3.2 after it.
 * What still can't be read [WAIT_LIMIT] after the first try is left to the next start, and what is there counts, so
 * nothing waits for it for ever. What the homeserver held is kept until all is in, so the backup's older copy never
 * counts once that was read.
 */
@Singleton
class PaykitLegacyImport @Inject constructor(
    private val reader: LegacyPaykitReader,
    private val wallet: PaykitWalletService,
    private val walletBackup: PaykitWalletBackupStore,
    private val usdtContacts: PaykitUsdtContacts,
    private val sentReceipts: PaykitReceipts,
    private val activityRepo: Lazy<ActivityRepo>,
    private val requests: Lazy<PaykitWalletRequests>,
    private val backupRepo: Lazy<BackupRepo>,
    private val connectivityRepo: ConnectivityRepo,
    private val keychain: Keychain,
    private val json: Json,
    private val clock: Clock,
) {
    companion object {
        private const val TAG = "PaykitLegacyImport"

        /** People saved in one go, for which a contact change of the user has to wait. */
        private const val BATCH_SIZE = 10
        private val WAIT_LIMIT = 1.days
    }

    /** The signed-in identity's contact list. Its calls fail once that identity signed out. */
    interface ContactList {
        /** The identity, as `pubky` and z32. */
        val publicKey: String

        /** Fails once the identity signed out. */
        fun requireCurrent()

        /** Null when Pubky Ring holds the key and doesn't share it. Fails while Ring can't be read. */
        suspend fun secretKey(): String?

        /** The contacts the user deleted since, here or on another device. */
        suspend fun deleted(): Set<String>

        /** [takenOver] is asked while no contact change of the user can come in between. */
        suspend fun block(publicKeys: List<String>, takenOver: () -> Set<String>)
        suspend fun add(publicKeys: List<String>)

        /** False when the contacts couldn't be read. */
        suspend fun reload(): Boolean
    }

    /**
     * What 3.2 kept for [publicKey]. It [isOutdated] while the homeserver's newer state can't be read, and it [isNew]
     * when it was read there just now.
     */
    private class Source(
        val state: LegacyPaykitImportState?,
        publicKey: String,
        val isComplete: Boolean,
        /** None with the state the homeserver had when it was last read. */
        val receipts: List<LegacyPaykitReceipt> = emptyList(),
        val isOutdated: Boolean = false,
        val isNew: Boolean = false,
    ) {
        /** The contacts with their names, `""` for one without. */
        val contacts = state?.contacts.orEmpty() - publicKey
        val blocked = if (isOutdated) emptyList() else state?.blocked.orEmpty() - publicKey
        val payments = state?.payments.orEmpty()
        val hadSubscription = state?.hadSubscription == true
        val isEmpty = contacts.isEmpty() && blocked.isEmpty() && payments.isEmpty()
    }

    /** The update ended subscriptions or allowances of [publicKey], whose user has to be told. */
    class EndedPlans internal constructor(val publicKey: String, internal val isAllElseIn: Boolean)

    private val _endedPlans = MutableStateFlow<EndedPlans?>(null)

    /** Set until [tellEndedPlans], so an app closed before finds it due again at its next start. */
    val endedPlans: StateFlow<EndedPlans?> = _endedPlans.asStateFlow()

    private val mutex = Mutex()
    private val saving = Mutex()

    // The wallet's open token once the blocks and the names were in, and once no other try was needed.
    @Volatile
    private var blockedOpen = 0L
    private var finishedOpen = 0L

    // The wallet's open token once no try can read what 3.2 left, and once the last one couldn't reach it.
    @Volatile
    private var unreadableOpen = 0L
    private val unreachedOpen = MutableStateFlow(0L)

    /** Whether the last try for the open wallet couldn't reach what it needs. Also while it is tried again. */
    val isUnreached: Flow<Boolean> = combine(wallet.openToken, unreachedOpen) { open, unreached ->
        open != 0L && open == unreached
    }

    /**
     * Whether the people deleted on 3.2 are blocked and the contacts' names are saved. Until then a Shop import could
     * bring the first back, and take the names from the others.
     */
    fun areBlocksIn(): Boolean = blockedOpen != 0L && blockedOpen == wallet.openToken.value

    /** The names the contacts taken over for [publicKey] had on 3.2, `""` for none. */
    fun names(publicKey: String): Map<String, String> = runCatching {
        PubkyPublicKeyFormat.toBytes(publicKey)?.let { savedParts()?.legacyNames(it) }.orEmpty()
    }.onFailure {
        Logger.warn("Failed to read the names from 3.2: '${describe(it)}'", context = TAG)
    }.getOrDefault(emptyMap())

    /**
     * Once the wallet is closed for a wipe, waits for what an import is saving and forgets the rest. An import still
     * under way saves nothing after that, so the wiped wallet leaves nothing for the next one.
     */
    suspend fun resetForWipe() = saving.withLock {
        _endedPlans.value = null
    }

    // Runs [save] unless the wallet [open] closed: the user signed out, or the app is being wiped.
    private suspend fun whileOpen(open: Long, save: suspend () -> Unit) = saving.withLock {
        check(wallet.openToken.value == open) { "Paykit wallet closed during the import from 3.2" }
        save()
    }

    /**
     * The user of [publicKey] adds [contacts], so they are none of 3.2 any more: no import blocks them, or shows the
     * names they had there. Called before they are saved, so nothing that ends in between leaves them as contacts of
     * 3.2, and while no import can block anyone. Fails while that can't be saved, and then nobody may be added.
     */
    suspend fun forget(publicKey: String, contacts: Set<String>) = changeAdded(publicKey) { saved, identity ->
        val isDone = saved.isLegacyImportDone(identity)
        val added = if (isDone) contacts intersect saved.legacyNames(identity).keys else contacts
        saved.withLegacyAdded(identity, added)
    }

    /** The [contacts] the user of [publicKey] was adding could not be saved, so they stay what they were on 3.2. */
    suspend fun remember(publicKey: String, contacts: Set<String>) {
        runSuspendCatching {
            changeAdded(publicKey) { saved, identity -> saved.withoutLegacyAdded(identity, contacts) }
        }.onFailure {
            Logger.warn("Failed to save whom the user couldn't add: '${describe(it)}'", context = TAG)
        }
    }

    /**
     * The Shop import added [sellers] while nobody knew whom the user of [publicKey] deleted on 3.2. They count as
     * taken over from there, so the import still blocks those. Fails as [forget] does.
     */
    suspend fun noteSellers(publicKey: String, sellers: Set<String>) = changeAdded(publicKey) { saved, identity ->
        if (saved.isLegacyImportDone(identity)) return@changeAdded saved
        saved.withLegacyNames(identity, sellers.associateWith { "" }, blocked = emptySet())
    }

    private suspend fun changeAdded(
        publicKey: String,
        change: (PaykitWalletBackup, ByteArray) -> PaykitWalletBackup,
    ) = saving.withLock {
        // A closed wallet may be one that is being wiped, for which nothing is saved any more.
        if (wallet.openToken.value == 0L) return@withLock
        val identity = requireNotNull(PubkyPublicKeyFormat.toBytes(publicKey)) { "Invalid Pubky public key" }
        try {
            walletBackup.update { change(it, identity) }
        } catch (e: SerializationException) {
            // No later try reads what is saved, and without it an import blocks no contact.
            Logger.warn("Failed to decode whom the user added: '${describe(e)}'", context = TAG)
        }
    }

    /**
     * The payments [publicKey] made and received on 3.2 by their IDs, but for failed ones and people blocked now. Two
     * copies of the old state can have one payment under two IDs: of two paid ones the earlier one counts, and a paid
     * one over a pending one. Asks no server; null while there are some and the open wallet doesn't know yet who is
     * blocked, and while there are none and the import, unless it [isLeftOut], can still bring some. The request lists
     * are told to reload when that ends, also when only the time for it is over.
     */
    suspend fun payments(publicKey: String, isLeftOut: Boolean = false): Map<String, LegacyPaykitPayment>? {
        val identity = PubkyPublicKeyFormat.toBytes(publicKey) ?: return emptyMap()
        // Before the payments it can bring.
        val isDue = !isLeftOut && isDue(identity)
        val payments = savedParts()?.legacyRows(identity).orEmpty()
            .mapNotNull { (id, row) -> payment(row)?.let { id to it } }
            .filter { (_, payment) -> payment.kind != LegacyPaykitPayment.Kind.FAILED }
        val blocked = if (payments.isEmpty()) emptySet() else wallet.blockedPeers() ?: return null
        val listed = payments.filter { (_, payment) -> payment.contact !in blocked }
            .sortedWith(compareBy({ (_, payment) -> payment.at }, { (id, _) -> id }))
        val paid = listed.filter { (_, payment) -> payment.kind == LegacyPaykitPayment.Kind.PAID }
            .mapNotNull { (_, payment) -> payment.occasion }.toSet()
        val shown = listed
            .filterNot { (_, payment) -> payment.kind == LegacyPaykitPayment.Kind.PENDING && payment.occasion in paid }
            .distinctBy { (id, payment) -> payment.occasion?.takeIf { it in paid } ?: id }
            .toMap()
        if (shown.isNotEmpty() || !isDue) return shown
        val since = savedParts()?.legacyImportWaitingSince(identity) ?: clock.nowMs()
        requests.get().reloadAt(since + WAIT_LIMIT.inWholeMilliseconds)
        return null
    }

    private fun isDue(identity: ByteArray): Boolean {
        val open = wallet.openToken.value
        if (open == 0L || open == blockedOpen || open == unreadableOpen) return false
        val saved = savedParts() ?: return false
        return !saved.isLegacyImportDone(identity) && !saved.isWaitOver(identity)
    }

    private fun PaykitWalletBackup.isWaitOver(identity: ByteArray) =
        legacyImportWaitingSince(identity)?.let { clock.nowMs() - it >= WAIT_LIMIT.inWholeMilliseconds } == true

    // Null for a kind of payment this version doesn't know.
    private fun payment(row: JsonElement): LegacyPaykitPayment? = try {
        json.decodeFromJsonElement<LegacyPaykitPayment>(row)
    } catch (_: SerializationException) {
        null
    }

    /**
     * Calls [show] for [plans] unless it was before, and saves that with whether the import is done. [show] returns
     * once the user sees it, which can take a while; when it is canceled, or a wipe comes first, nothing is saved.
     */
    suspend fun tellEndedPlans(plans: EndedPlans, show: suspend () -> Unit) {
        if (_endedPlans.value !== plans) return
        val identity = requireNotNull(PubkyPublicKeyFormat.toBytes(plans.publicKey)) { "Invalid Pubky public key" }
        // The wallet's other phone may have shown it since, which its backup says. While that can't be read it
        // stays due.
        if (savedParts()?.isLegacyNoticeShown(identity) != true) show()
        withContext(NonCancellable) {
            saving.withLock {
                if (_endedPlans.value !== plans) return@withLock
                _endedPlans.value = null
                walletBackup.update {
                    val told = it.withLegacyNoticeShown(identity)
                    if (plans.isAllElseIn) told.withLegacyImportDone(identity) else told
                }
            }
        }
    }

    /** Runs at most once for each time the wallet opens. False, or an error, when it has to be tried again. */
    suspend fun run(contacts: ContactList): Boolean = mutex.withLock {
        val open = wallet.openToken.value
        if (open == 0L) return@withLock false
        // The wallet open now can be the next identity's already, for which this import doesn't count.
        contacts.requireCurrent()
        if (open == finishedOpen) return@withLock true
        try {
            runSuspendCatching { importAll(contacts, open) }.onFailure { noteWaiting(contacts, open) }.getOrThrow()
        } finally {
            unreachedOpen.value = if (open == blockedOpen || open == unreadableOpen) 0L else open
        }
    }

    // Whatever keeps the payments out, nothing waits for them longer than [WAIT_LIMIT] after the first failure.
    private suspend fun noteWaiting(contacts: ContactList, open: Long) {
        if (open == blockedOpen || open == unreadableOpen || !isOnline()) return
        runSuspendCatching {
            contacts.requireCurrent()
            val identity = requireNotNull(PubkyPublicKeyFormat.toBytes(contacts.publicKey)) { "Invalid key" }
            whileOpen(open) { walletBackup.update { it.withLegacyImportWaiting(identity, clock.nowMs()) } }
        }.onFailure {
            Logger.warn("Failed to save since when the import from 3.2 waits: '${describe(it)}'", context = TAG)
        }
    }

    private suspend fun importAll(contacts: ContactList, open: Long): Boolean {
        val identity = requireNotNull(PubkyPublicKeyFormat.toBytes(contacts.publicKey)) { "Invalid Pubky public key" }
        val saved = savedParts()
        if (saved?.isLegacyImportDone(identity) != true) {
            if (!isOnline()) return false
            val isOver = saved?.isWaitOver(identity) == true
            val kept = backupRepo.get().keepPaykitLegacyBackup()
            val lastRead = saved?.legacyState(identity)?.let(::decodeState)
            val old = runSuspendCatching { read(contacts, kept, lastRead, isOver) }
            val isMissing = kept.isFailure || old.getOrNull()?.isOutdated != false
            if (isMissing && !isOver && saved != null && isOnline()) {
                whileOpen(open) { walletBackup.update { it.withLegacyImportWaiting(identity, clock.nowMs()) } }
            }
            val source = old.onFailure { if (kept.isSuccess && it.isFinal()) endWait(open, isIn = false) }.getOrThrow()
            val receipts = sentReceipts(source, kept.getOrNull(), contacts.publicKey)
            if (source.isNew && saved != null) {
                val state = json.encodeToString(source.state)
                whileOpen(open) {
                    walletBackup.update {
                        it.withLegacyState(identity, state).withLegacyReceipts(identity, receipts)
                    }
                }
            }
            val isTakenOver =
                source.isEmpty || takeOver(source, contacts, identity, open, isSaving = saved != null)
            val isAllIn = isTakenOver && source.isComplete && kept.isSuccess
            val hadPlans = source.hadSubscription ||
                hasAcceptedSubscription(kept.getOrNull(), contacts.publicKey) ||
                hadAllowance(kept.getOrNull(), contacts.publicKey)
            val transfers = usdtPayments(kept.getOrNull(), contacts.publicKey)
            findReceiptedPayments(identity, open, receipts, transfers.keys)
            whileOpen(open) {
                if (transfers.isNotEmpty()) usdtContacts.restore(mapOf(identity.toHex() to transfers))
                // Read anew: the user can have closed the notice meanwhile.
                if (hadPlans && savedParts()?.isLegacyNoticeShown(identity) == false) {
                    _endedPlans.value = EndedPlans(contacts.publicKey, isAllIn)
                } else if (isAllIn && saved != null) {
                    walletBackup.update { it.withLegacyImportDone(identity) }
                }
            }
            if (!source.isOutdated) endWait(open)
            if (!isTakenOver || isMissing && !isOver) return false
        } else {
            // It can have been done by the wallet's other phone, whose backup came while a list waited.
            endWait(open, isDoneBefore = true)
            findReceiptedPayments(identity, open)
        }
        blockedOpen = open
        finishedOpen = open
        return true
    }

    // The payments are in, or no later try brings any, for which the request lists may have waited. An import that was
    // done before changes nothing in the wallet, so at a later launch the lists go by what they just read of it.
    private fun endWait(open: Long, isIn: Boolean = true, isDoneBefore: Boolean = false) {
        if (open == (if (isIn) blockedOpen else unreadableOpen)) return
        if (isIn) blockedOpen = open else unreadableOpen = open
        if (isDoneBefore) requests.get().reloadNow() else requests.get().notifyChanged()
    }

    // What the homeserver holds, else what it held when it was [lastRead], else the backup's copy. That one is older,
    // so an import from it is complete only when Ring doesn't share the key the homeserver's copy is read with. It is
    // outdated unless the homeserver's answer is final, or the wait [isOver]: then what can't be read counts as
    // nothing.
    private suspend fun read(
        contacts: ContactList,
        kept: Result<PaykitLegacyBackup>,
        lastRead: LegacyPaykitImportState?,
        isOver: Boolean,
    ): Source {
        val publicKey = contacts.publicKey
        val generation = keychain.loadString("${Keychain.Key.PAYKIT_KEY_GENERATION.name}:$publicKey")?.toULongOrNull()
        val secretKey = runSuspendCatching { contacts.secretKey() }
        val current = runSuspendCatching {
            secretKey.getOrThrow()?.let { reader.fetchLegacyPaykitState(publicKey, it, generation ?: 1uL) }
        }
        current.getOrNull()?.let {
            val state = importState(it)
            // A notice that was due stays due, however long it waited.
            val hadSubscription = state.hadSubscription || lastRead?.hadSubscription == true
            return Source(
                state.copy(hadSubscription = hadSubscription),
                publicKey,
                isComplete = true,
                receipts = it.receipts,
                isNew = true,
            )
        }
        current.onFailure {
            contacts.requireCurrent()
            if (!isOnline()) throw it
            Logger.warn("Failed to read the state of 3.2 from the homeserver: '${describe(it)}'", context = TAG)
        }
        val isUnshared = secretKey.isSuccess && secretKey.getOrNull() == null
        if (lastRead != null) return Source(lastRead, publicKey, isComplete = isUnshared)
        val export = kept.mapCatching { backup ->
            readExport(backup, publicKey)?.let { importState(it) to it.receipts }
        }
        val copy = export.getOrNull()
        if (!isOver && copy == null) {
            // Whether a later try can read it is up to the homeserver then, not to a damaged copy.
            current.getOrThrow()
            export.getOrThrow()
        }
        val hasNothing = current.isSuccess && copy == null && generation == null
        return Source(
            copy?.first,
            publicKey,
            isComplete = export.isSuccess && (isUnshared || hasNothing),
            receipts = copy?.second.orEmpty(),
            isOutdated = !isOver && current.exceptionOrNull()?.isFinal() == false,
        )
    }

    private fun importState(old: LegacyPaykitBackup): LegacyPaykitImportState {
        fun key(publicKey: String) =
            requireNotNull(PubkyPublicKeyFormat.canonicalizedStored(publicKey)) { "Invalid Pubky public key" }
        return LegacyPaykitImportState(
            contacts = old.contacts.associate { contact ->
                val name = listOf(contact.label, contact.displayName).firstOrNull { !it.isNullOrBlank() }
                key(contact.publicKey) to name.orEmpty()
            },
            blocked = old.blockedPublicKeys.map(::key),
            payments = old.payments(),
            hadSubscription = old.hadSubscription(Instant.ofEpochMilli(clock.nowMs())),
        )
    }

    private fun decodeState(saved: String): LegacyPaykitImportState? = try {
        json.decodeFromString<LegacyPaykitImportState>(saved)
    } catch (e: SerializationException) {
        Logger.warn("Failed to decode the state last read of 3.2: '${describe(e)}'", context = TAG)
        null
    }

    // It was there to read, in a state no later try reads.
    private fun Throwable.isFinal() = this is LegacyPaykitBackupException.InvalidBackup ||
        this is LegacyPaykitBackupException.IdentityMismatch ||
        this is LegacyPaykitBackupException.UnsupportedVersion || this is SerializationException

    // Null for another identity's export too: it never says anything about this one.
    private fun readExport(kept: PaykitLegacyBackup, publicKey: String): LegacyPaykitBackup? {
        val export = kept.paykitSdkBackupState?.let { json.decodeFromString<LegacyExport>(it) } ?: return null
        return try {
            reader.readLegacyPaykitBackup(export.sdkState, publicKey)
        } catch (_: LegacyPaykitBackupException.IdentityMismatch) {
            null
        }
    }

    /** True once everybody is in. Not [isSaving] the names when the ones saved before can't be read. */
    private suspend fun takeOver(
        source: Source,
        contacts: ContactList,
        identity: ByteArray,
        open: Long,
        isSaving: Boolean,
    ): Boolean {
        // Read anew each time: the user can add someone meanwhile.
        fun takenOver() = savedParts()?.legacyNames(identity)?.keys.orEmpty()
        source.blocked.chunked(BATCH_SIZE).forEach { contacts.block(it, ::takenOver) }

        val deleted = if (source.contacts.isEmpty()) emptySet() else contacts.deleted()
        val before = wallet.peers()
        val wanted = source.contacts - (before.contacts - takenOver()) - deleted
        whileOpen(open) {
            if (!isSaving) return@whileOpen
            val rows = source.payments.mapValues { json.encodeToJsonElement(it.value) }
            walletBackup.update {
                it.withLegacyNames(identity, wanted, blocked = before.blocked).withLegacyRows(identity, rows)
            }
            // Else the end of the wait below tells the lists.
            val isWaitToEnd = !source.isOutdated && open != blockedOpen
            if (rows.isNotEmpty() && !isWaitToEnd) requests.get().notifyChanged()
        }
        if (!source.isOutdated) endWait(open)
        contacts.reload()
        // One refused for good holds up nobody else, nor what comes after the contacts. After any other failure, or
        // while the contacts can't be read, the next ones would most likely fail too.
        (wanted.keys - before.contacts - before.blocked).chunked(BATCH_SIZE).forEach {
            val error = runSuspendCatching { contacts.add(it) }.exceptionOrNull()
            // Those saved before a failure show too.
            val isReloaded = contacts.reload()
            if (error != null && (!isReloaded || !error.isRefusedForGood())) throw error
            if (error != null) Logger.warn("Failed to add a contact from 3.2: '${describe(error)}'", context = TAG)
        }

        val after = wallet.peers()
        return after.missingBlocks(source.blocked, takenOver()).isEmpty() &&
            (after.contacts + after.blocked).containsAll(wanted.keys)
    }

    /** The receipts [publicKey] sent on 3.2, each one's [occasionKey] by its ID. */
    private fun sentReceipts(source: Source, kept: PaykitLegacyBackup?, publicKey: String): Map<String, String> {
        val sent = sentReceiptIds(kept, publicKey)
        return source.receipts.filter { it.preparedLocally && it.receiptId in sent }
            .associate { it.receiptId to it.occasionKey }
    }

    /**
     * Shows that a receipt was sent at the payments [identity] sent one for on 3.2: those in the activity and the USDT
     * [transfers]. After a restore the activity can still be empty, so each start looks for the rest, [sent] and those
     * left, until [WAIT_LIMIT] after the first look. This needs nothing else of 3.2, and no import waits for it.
     */
    private suspend fun findReceiptedPayments(
        identity: ByteArray,
        open: Long,
        sent: Map<String, String> = emptyMap(),
        transfers: Set<String> = emptySet(),
    ) {
        val saved = savedParts()
        val receipts = sent + saved?.legacyReceipts(identity).orEmpty()
        if (receipts.isEmpty()) return
        val received = activityRepo.get().getActivities(txType = PaymentType.RECEIVED).onFailure {
            Logger.warn("Failed to read the payments receipts were sent for on 3.2: '${describe(it)}'", context = TAG)
        }.getOrDefault(emptyList()).map {
            when (it) {
                is Activity.Lightning -> it.v1.id
                is Activity.Onchain -> it.v1.txId
            }
        }
        val payments = receipts.paymentsIn(transfers + received)
        val now = clock.nowMs()
        val since = saved?.legacyReceiptsSince(identity) ?: now
        val over = if (now - since >= WAIT_LIMIT.inWholeMilliseconds) receipts.keys else payments.keys
        whileOpen(open) {
            if (payments.isNotEmpty()) sentReceipts.restore(payments.values.toList())
            if (saved != null) {
                walletBackup.update {
                    it.withLegacyReceipts(identity, sent).withLegacyReceiptsLookedFor(identity, over, now)
                }
            }
        }
    }

    private fun sentReceiptIds(kept: PaykitLegacyBackup?, publicKey: String): Set<String> {
        val sent = kept?.paymentState?.sentReceipts ?: return emptySet()
        return try {
            json.decodeFromJsonElement<Map<String, Set<String>>>(sent)
                .filterKeys { PubkyPublicKeyFormat.matches(it, publicKey) }.values.flatten().toSet()
        } catch (e: SerializationException) {
            Logger.warn("Failed to decode the receipts sent on 3.2: '${describe(e)}'", context = TAG)
            emptySet()
        }
    }

    /** Whom each USDT payment of [publicKey] on 3.2 went to or came from, by transfer. */
    private fun usdtPayments(kept: PaykitLegacyBackup?, publicKey: String): Map<String, String> {
        val payments = kept?.paymentState?.usdt ?: return emptyMap()
        val received = payments.entries<LegacyUsdtReceipt>("receipts").map {
            Triple(it.identity, it.transferId.lowercase(), it.requestId.counterparty)
        }
        val sent = payments.entries<LegacyUsdtAttempt>("attempts").map { Triple(it.identity, it.quoteId, it.contact) }
        return (received + sent).filter { PubkyPublicKeyFormat.matches(it.first, publicKey) }
            .mapNotNull { (_, transfer, contact) ->
                PubkyPublicKeyFormat.canonicalizedStored(contact)?.let { transfer to it }
            }.toMap()
    }

    // One that can't be decoded is left out.
    private inline fun <reified T> JsonElement.entries(name: String): List<T> =
        ((this as? JsonObject)?.get(name) as? JsonArray).orEmpty().mapNotNull {
            try {
                json.decodeFromJsonElement<T>(it)
            } catch (e: SerializationException) {
                Logger.warn("Failed to decode a USDT payment of 3.2: '${describe(e)}'", context = TAG)
                null
            }
        }

    /**
     * Whether [publicKey] had accepted a subscription, which no payment tells of before the first one. 3.2 also kept
     * the acceptance after a cancellation: better one notice too many than a subscription that ends unnoticed.
     */
    private fun hasAcceptedSubscription(kept: PaykitLegacyBackup?, publicKey: String): Boolean =
        kept?.paymentState?.subscriptions.orEmpty().any { (identity, subscriptions) ->
            val acceptances = (subscriptions as? JsonObject)?.get("acceptances") as? JsonArray
            PubkyPublicKeyFormat.matches(identity, publicKey) && !acceptances.isNullOrEmpty()
        }

    /** Whether [publicKey] had granted an allowance that hadn't ended. */
    private fun hadAllowance(kept: PaykitLegacyBackup?, publicKey: String): Boolean {
        val allowances = kept?.paymentState?.allowances ?: return false
        return try {
            json.decodeFromJsonElement<Map<String, JsonElement>>(allowances)
                .filterKeys { PubkyPublicKeyFormat.matches(it, publicKey) }
                .any { json.decodeFromJsonElement<LegacyAllowances>(it.value).isAnyLeft() }
        } catch (e: SerializationException) {
            Logger.warn("Failed to decode the allowances of 3.2: '${describe(e)}'", context = TAG)
            false
        }
    }

    // Null when it can't be decoded, which no later try changes. Any other error is thrown.
    private fun savedParts(): PaykitWalletBackup? = try {
        walletBackup.load()
    } catch (e: SerializationException) {
        Logger.warn("Failed to decode the Paykit part of the wallet backup: '${describe(e)}'", context = TAG)
        null
    }

    private fun isOnline() = connectivityRepo.isOnline.value == ConnectivityState.CONNECTED
}

@Serializable
private class LegacyExport(val sdkState: String)

/**
 * The allowances an identity granted: those it proposed are in a group, and one accepted at a payee's request is known
 * only by the payments it made. An ended one is named with its contact: `<pubky and z32>/<ID>`.
 */
@Serializable
private class LegacyAllowances(
    val groups: List<Group> = emptyList(),
    val automaticSpends: List<Spend> = emptyList(),
    val endedAllowanceIds: Set<String> = emptySet(),
) {
    @Serializable
    class Group(val counterparty: String, val allowanceIds: List<String> = emptyList())

    @Serializable
    class Spend(val counterparty: String, val allowanceId: String)

    fun isAnyLeft() = groups.any { group -> group.allowanceIds.any { isLeft(group.counterparty, it) } } ||
        automaticSpends.any { isLeft(it.counterparty, it.allowanceId) }

    private fun isLeft(counterparty: String, id: String) =
        "${PubkyPublicKeyFormat.normalizedStored(counterparty) ?: counterparty}/$id" !in endedAllowanceIds
}

/** A USDT payment an identity sent, named by its quote. */
@Serializable
private class LegacyUsdtAttempt(val identity: String, val quoteId: String, val contact: String)

/** A USDT payment an identity received, named by its transfer. */
@Serializable
private class LegacyUsdtReceipt(val identity: String, val transferId: String, val requestId: RequestId) {
    @Serializable
    class RequestId(val counterparty: String)
}
