package to.bitkit.data.backup

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.ActiveOnchainAttemptBackup
import to.bitkit.models.PaykitLegacyBackup
import to.bitkit.repositories.OnchainSendAttempt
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
     * Marks the proof of the v0.1 request [accepted] paid as settled. Until the first upload after an update captures
     * these fields, that proof is still where v0.1 kept it.
     */
    suspend fun settleProof(accepted: OnchainSendAttempt) = exclusively {
        fun settled(proofs: List<JsonElement>) =
            ActiveOnchainAttemptBackup.legacyProofsSettledBy(accepted, proofs, json)
        val captured = load()
        if (captured != null) {
            val state = captured.paymentState ?: return@exclusively
            save(captured.copy(paymentState = state.copy(pendingProofs = settled(state.pendingProofs))))
            return@exclusively
        }
        val key = Keychain.Key.PAYKIT_PENDING_PAYMENT_PROOFS.name
        // A record that can't be read isn't captured either, so it never holds up the payment.
        val records = keychain.loadString(key)
            ?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() } ?: return@exclusively
        val proofs = records["proofs"] as? JsonArray ?: return@exclusively
        keychain.upsertString(key, JsonObject(records + ("proofs" to JsonArray(settled(proofs)))).toString())
    }
}
