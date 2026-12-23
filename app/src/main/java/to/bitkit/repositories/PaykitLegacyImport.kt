package to.bitkit.repositories

import com.synonym.bitkitcore.LegacyPaykitBackup
import com.synonym.bitkitcore.LegacyPaykitBackupException
import dagger.Lazy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PaykitLegacyBackup
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.LegacyPaykitReader
import to.bitkit.services.paykit.PaykitUsdtContacts
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.PaykitWalletService.Companion.describe
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Takes over the contacts Bitkit 3.2 kept with Paykit v0.1, their names, and the people deleted there, which it
 * blocked. They come from the homeserver, or from the wallet backup when the homeserver has or tells nothing. Whom the
 * user added, deleted or blocked since stays so, and who is in is skipped, so an import cut short just runs again. The
 * backup's copy is older: while the homeserver may still answer, it blocks nobody, as the user can have added someone
 * back on 3.2 after it.
 */
@Singleton
class PaykitLegacyImport @Inject constructor(
    private val reader: LegacyPaykitReader,
    private val wallet: PaykitWalletService,
    private val walletBackup: PaykitWalletBackupStore,
    private val usdtContacts: PaykitUsdtContacts,
    private val backupRepo: Lazy<BackupRepo>,
    private val connectivityRepo: ConnectivityRepo,
    private val keychain: Keychain,
    private val json: Json,
) {
    companion object {
        private const val TAG = "PaykitLegacyImport"

        /** People saved in one go, for which a contact change of the user has to wait. */
        private const val BATCH_SIZE = 10
    }

    /** The signed-in identity's contact list. Its calls fail once that identity signed out. */
    interface ContactList {
        /** The identity, as `pubky` and z32. */
        val publicKey: String

        /** Fails once the identity signed out. */
        fun requireCurrent()

        /** Null when Pubky Ring holds the key and doesn't share it. */
        suspend fun secretKey(): String?

        /** The contacts the user deleted since, here or on another device. */
        suspend fun deleted(): Set<String>

        /** [takenOver] is asked while no contact change of the user can come in between. */
        suspend fun block(publicKeys: List<String>, takenOver: () -> Set<String>)
        suspend fun add(publicKeys: List<String>)
        suspend fun reload()
    }

    /** What 3.2 kept for [publicKey]. It [isOutdated] while the homeserver's newer state can't be read. */
    private class Source(
        backup: LegacyPaykitBackup?,
        publicKey: String,
        val isComplete: Boolean,
        val isOutdated: Boolean = false,
    ) {
        /** The contacts with their names, `""` for one without. */
        val contacts = backup?.contacts.orEmpty().associate { contact ->
            val name = listOf(contact.label, contact.displayName).firstOrNull { !it.isNullOrBlank() }
            key(contact.publicKey) to name.orEmpty()
        } - publicKey
        val blocked = if (isOutdated) emptyList() else backup?.blockedPublicKeys.orEmpty().map(::key) - publicKey
        val isEmpty = contacts.isEmpty() && blocked.isEmpty()

        private fun key(publicKey: String) =
            requireNotNull(PubkyPublicKeyFormat.canonicalized(publicKey)) { "Invalid Pubky public key" }
    }

    private val mutex = Mutex()
    private val saving = Mutex()

    // The wallet's open token once the blocks and the names were in, and once no other try was needed.
    @Volatile
    private var blockedOpen = 0L
    private var finishedOpen = 0L

    // Whom each identity added itself since the app started, so an import under way doesn't take them for its own.
    private val addedHere = MutableStateFlow(emptySet<Pair<String, String>>())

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
        addedHere.update { emptySet() }
    }

    // Runs [save] unless the wallet [open] closed: the user signed out, or the app is being wiped.
    private suspend fun whileOpen(open: Long, save: suspend () -> Unit) = saving.withLock {
        check(wallet.openToken.value == open) { "Paykit wallet closed during the import from 3.2" }
        save()
    }

    /**
     * The user of [publicKey] added [contacts], so they are none of 3.2 any more: no import blocks them, or shows the
     * names they had there. Called once they are saved, before an import can block anyone else. A closed wallet may be
     * one that is being wiped, for which nothing is saved any more.
     */
    suspend fun forget(publicKey: String, contacts: Set<String>) = saving.withLock<Unit> {
        if (wallet.openToken.value == 0L) return@withLock
        addedHere.update { all -> all + contacts.map { publicKey to it } }
        runSuspendCatching {
            val identity = requireNotNull(PubkyPublicKeyFormat.toBytes(publicKey)) { "Invalid Pubky public key" }
            walletBackup.update { it.withLegacyNames(identity, emptyMap(), blocked = contacts) }
        }.onFailure {
            Logger.warn("Failed to forget contacts of 3.2: '${describe(it)}'", context = TAG)
        }
    }

    private fun addedHere(publicKey: String): Set<String> =
        addedHere.value.filter { it.first == publicKey }.mapTo(mutableSetOf()) { it.second }

    /** Runs at most once for each time the wallet opens. False, or an error, when it has to be tried again. */
    suspend fun run(contacts: ContactList): Boolean = mutex.withLock {
        val open = wallet.openToken.value
        if (open == 0L) return@withLock false
        // The wallet open now can be the next identity's already, for which this import doesn't count.
        contacts.requireCurrent()
        if (open == finishedOpen) return@withLock true
        val identity = requireNotNull(PubkyPublicKeyFormat.toBytes(contacts.publicKey)) { "Invalid Pubky public key" }
        val saved = savedParts()
        if (saved?.isLegacyImportDone(identity) != true) {
            if (!isOnline()) return@withLock false
            val kept = backupRepo.get().keepPaykitLegacyBackup()
            val source = read(contacts, kept)
            val isTakenOver =
                source.isEmpty || takeOver(source, contacts, identity, open, isSaving = saved != null)
            whileOpen(open) {
                kept.onSuccess { restoreUsdtContacts(it, contacts.publicKey) }
                if (isTakenOver && source.isComplete && kept.isSuccess && saved != null) {
                    walletBackup.update { it.withLegacyImportDone(identity) }
                }
            }
            if (!source.isOutdated) blockedOpen = open
            if (!isTakenOver || source.isOutdated || kept.isFailure) return@withLock false
        }
        blockedOpen = open
        finishedOpen = open
        true
    }

    // The backup is older than what the homeserver holds, so an import from it is complete only when Ring doesn't
    // share the key the homeserver's copy is read with. It is outdated unless the homeserver's answer is final.
    private suspend fun read(contacts: ContactList, kept: Result<PaykitLegacyBackup>): Source {
        val publicKey = contacts.publicKey
        val generation = keychain.loadString("${Keychain.Key.PAYKIT_KEY_GENERATION.name}:$publicKey")?.toULongOrNull()
        val current = contacts.secretKey()?.let {
            runSuspendCatching { reader.fetchLegacyPaykitState(publicKey, it, generation ?: 1uL) }
        }
        current?.getOrNull()?.let { return Source(it, publicKey, isComplete = true) }
        current?.onFailure {
            if (!isOnline()) throw it
            Logger.warn("Failed to read the state of 3.2 from the homeserver: '${describe(it)}'", context = TAG)
        }
        val exported = readExport(kept.getOrThrow(), publicKey)
        if (exported == null) current?.getOrThrow()
        return Source(
            exported,
            publicKey,
            isComplete = current == null || (exported == null && generation == null),
            isOutdated = current?.exceptionOrNull()?.isFinal() == false,
        )
    }

    // The homeserver answered, with a state no later try reads.
    private fun Throwable.isFinal() = this is LegacyPaykitBackupException.InvalidBackup ||
        this is LegacyPaykitBackupException.IdentityMismatch || this is LegacyPaykitBackupException.UnsupportedVersion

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
        fun takenOver() = savedParts()?.legacyNames(identity)?.keys.orEmpty() - addedHere(contacts.publicKey)
        source.blocked.chunked(BATCH_SIZE).forEach { contacts.block(it, ::takenOver) }

        val deleted = if (source.contacts.isEmpty()) emptySet() else contacts.deleted()
        val before = wallet.peers()
        val wanted = source.contacts - (before.contacts - takenOver()) - deleted
        whileOpen(open) {
            if (!isSaving) return@whileOpen
            walletBackup.update {
                it.withLegacyNames(identity, wanted - addedHere(contacts.publicKey), blocked = before.blocked)
            }
        }
        if (!source.isOutdated) blockedOpen = open
        contacts.reload()
        (wanted.keys - before.contacts - before.blocked).chunked(BATCH_SIZE).forEach {
            contacts.add(it)
            contacts.reload()
        }

        val after = wallet.peers()
        return after.missingBlocks(source.blocked, takenOver()).isEmpty() &&
            (after.contacts + after.blocked).containsAll(wanted.keys)
    }

    private fun restoreUsdtContacts(kept: PaykitLegacyBackup, publicKey: String) {
        val payments = kept.paymentState?.usdt ?: return
        val contacts = try {
            json.decodeFromJsonElement<LegacyUsdtPayments>(payments).contacts(publicKey)
        } catch (e: SerializationException) {
            Logger.warn("Failed to decode the USDT payments of 3.2: '${describe(e)}'", context = TAG)
            return
        }
        usdtContacts.restore(contacts)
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

/** The USDT payments of every identity: sent ones by their quote, received ones by their transfer. */
@Serializable
private class LegacyUsdtPayments(val attempts: List<Attempt> = emptyList(), val receipts: List<Receipt> = emptyList()) {
    @Serializable
    class Attempt(val identity: String, val quoteId: String, val contact: String)

    @Serializable
    class Receipt(val identity: String, val transferId: String, val requestId: RequestId)

    @Serializable
    class RequestId(val counterparty: String)

    /** Whom [publicKey] paid and was paid by, as [PaykitUsdtContacts] keeps them. */
    fun contacts(publicKey: String): Map<String, String> {
        fun isOwn(identity: String) = PubkyPublicKeyFormat.matches(identity, publicKey)
        val received = receipts.filter { isOwn(it.identity) }
            .map { it.transferId.lowercase() to it.requestId.counterparty }
        val sent = attempts.filter { isOwn(it.identity) }.map { it.quoteId to it.contact }
        return (received + sent)
            .mapNotNull { (transfer, contact) -> PubkyPublicKeyFormat.canonicalized(contact)?.let { transfer to it } }
            .toMap()
    }
}
