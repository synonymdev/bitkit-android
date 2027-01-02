package to.bitkit.data.backup

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.requireWalletRestoreComplete
import to.bitkit.models.ActiveOnchainAttemptBackup
import to.bitkit.models.PaykitLegacyBackup
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the Paykit v0.1 wallet backup fields this build no longer reads, so each upload writes them back unchanged.
 * Null until the first restore or upload captures them; the wallet wipe clears it with the keychain.
 */
@Singleton
class PaykitLegacyBackupStore @Inject constructor(
    private val keychain: Keychain,
    private val json: Json,
) {
    private val mutex = Mutex()

    /** Runs [change], which reads these fields or the records they are taken from and saves them, one at a time. */
    suspend fun <T> exclusively(change: suspend () -> T): T = mutex.withLock { change() }

    fun load(): PaykitLegacyBackup? = keychain.loadString(Keychain.Key.PAYKIT_LEGACY_BACKUP.name)
        ?.let { json.decodeFromString<PaykitLegacyBackup>(it) }

    suspend fun save(backup: PaykitLegacyBackup) =
        keychain.upsertString(Keychain.Key.PAYKIT_LEGACY_BACKUP.name, json.encodeToString(backup))

    /**
     * The settlement IDs of all USDT transfers v0.1 recorded, also of those that came too late, too early or with too
     * little to pay their request: v0.1 sent a signed receipt for late and short ones too.
     *
     * While the fields hold no USDT payments, what v0.1 kept on this phone tells: it is there before they are captured,
     * and a record that can't be read is left out of them. It also tells once the fields are damaged, as nothing
     * repairs those. A wallet with neither has none, unless its restore is unfinished. Fails then, and while neither
     * place tells, as nobody knows.
     */
    fun recordedUsdtTransfers(): Set<String> {
        // First, as a restore keeps the fields before it ends.
        keychain.requireWalletRestoreComplete()
        val kept = try {
            load()?.paymentState?.usdt?.takeIf { it !is JsonNull }?.let { settlementIds(it) }
        } catch (e: SerializationException) {
            // Without the error, which would quote the fields.
            Logger.warn("Failed to read the kept Paykit v0.1 USDT payments", context = TAG)
            return localUsdtTransfers() ?: throw e
        }
        return kept ?: localUsdtTransfers().orEmpty()
    }

    private fun localUsdtTransfers(): Set<String>? =
        keychain.loadString(Keychain.Key.PAYKIT_USDT_PAYMENTS.name)?.let { settlementIds(json.parseToJsonElement(it)) }

    private fun settlementIds(usdt: JsonElement): Set<String> =
        json.decodeFromJsonElement<LegacyUsdtPayments>(usdt).receipts.orEmpty()
            .mapTo(mutableSetOf()) { it.paymentId.lowercase() }

    /**
     * Marks the proof of the v0.1 request [accepted] paid as settled. Until the first upload after an update captures
     * these fields, that proof is still where v0.1 kept it.
     */
    suspend fun settleProof(accepted: OnchainSendAttempt) = exclusively {
        fun settled(proofs: List<JsonElement>) =
            ActiveOnchainAttemptBackup.legacyProofsSettledBy(accepted, proofs, json)
        val stored = keychain.loadString(Keychain.Key.PAYKIT_LEGACY_BACKUP.name)
        if (stored != null) {
            val captured = decodeOrNull { json.decodeFromString<PaykitLegacyBackup>(stored) }
            val state = captured?.paymentState ?: return@exclusively
            val proofs = settled(state.pendingProofs)
            if (proofs != state.pendingProofs) save(captured.copy(paymentState = state.copy(pendingProofs = proofs)))
            return@exclusively
        }
        val key = Keychain.Key.PAYKIT_PENDING_PAYMENT_PROOFS.name
        val records = keychain.loadString(key)
            ?.let { decodeOrNull { json.parseToJsonElement(it).jsonObject } } ?: return@exclusively
        val proofs = records["proofs"] as? JsonArray ?: return@exclusively
        val updated = JsonArray(settled(proofs))
        if (updated != proofs) keychain.upsertString(key, JsonObject(records + ("proofs" to updated)).toString())
    }

    // What can't be decoded can't be backed up either, so it never holds up the payment.
    // The error isn't logged, because it would quote the value.
    private fun <T> decodeOrNull(decode: () -> T): T? = runCatching { decode() }
        .onFailure { Logger.warn("Failed to decode the kept Paykit v0.1 proofs", context = TAG) }
        .getOrNull()

    private companion object {
        const val TAG = "PaykitLegacyBackupStore"
    }
}

@Serializable
private class LegacyUsdtPayments(val receipts: List<Receipt>? = null) {
    @Serializable
    class Receipt(val paymentId: String)
}
