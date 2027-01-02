package to.bitkit.data.backup

import com.synonym.bitkitcore.UsdtException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import to.bitkit.di.json
import java.security.MessageDigest
import java.util.Locale

@Serializable
data class UsdtRecoveryBackupV1(
    val version: Int,
    val usdtWallet: String,
    /** Paykit v0.1's USDT payments, written empty now: 3.2.0 reads the field as required, so it is still there. */
    val paykitUsdtState: JsonObject = EMPTY_PAYKIT_USDT_STATE,
)

private val EMPTY_PAYKIT_USDT_STATE = buildJsonObject {
    put("attempts", JsonArray(emptyList()))
    put("receipts", JsonArray(emptyList()))
}

/**
 * Immutable encrypted VSS records preserve concurrent writers' signed operations. Retrying a lost
 * acknowledgement writes the same content-addressed record. Pruning needs a compaction protocol that
 * proves every writer's recovery data remains acknowledged; an unconditional VSS replacement cannot.
 */
class UsdtRecoveryBackupStore(
    private val put: suspend (String, ByteArray) -> Unit,
    private val keys: suspend () -> List<String>,
    private val get: suspend (String) -> ByteArray?,
) {
    constructor(client: VssBackupClient) : this(
        put = { key, data ->
            client.ensureSetupForUpload()
            client.putObject(key, data).getOrThrow()
        },
        keys = {
            client.setup().getOrThrow()
            client.listKeys().getOrThrow().map { it.key }
        },
        get = { key -> client.getObject(key).getOrThrow()?.value },
    )

    suspend fun persist(snapshot: String) {
        val data = json.encodeToString(UsdtRecoveryBackupV1(1, snapshot)).encodeToByteArray()
        put(recoveryKey(data), data)
    }

    suspend fun snapshots(): List<UsdtRecoveryBackupV1> = keys().filter { it.startsWith(PREFIX) }.sorted().map { key ->
        currentCoroutineContext().ensureActive()
        if (!key.startsWith(VERSION_PREFIX)) throw UsdtException.InvalidBackup()
        val data = get(key) ?: throw UsdtException.InvalidBackup()
        if (recoveryKey(data) != key) throw UsdtException.InvalidBackup()
        json.decodeFromString<UsdtRecoveryBackupV1>(data.decodeToString()).also {
            if (it.version != 1) throw UsdtException.InvalidBackup()
        }
    }

    /** Restores every record's wallet. Returns the Paykit v0.1 USDT payments 3.2 recorded beside them. */
    suspend fun restore(legacyWallet: String?, restoreWallet: suspend (String) -> Unit): List<JsonObject> {
        val records = snapshots()
        legacyWallet?.let { restoreWallet(it) }
        records.forEach { restoreWallet(it.usdtWallet) }
        return records.map { it.paykitUsdtState }.filter { it != EMPTY_PAYKIT_USDT_STATE }
    }

    private fun recoveryKey(data: ByteArray) = VERSION_PREFIX + MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { "%02x".format(Locale.ROOT, it) }

    companion object {
        /** Filter decrypted names locally: VSS obfuscates whole keys, not their path segments. */
        const val PREFIX = "USDT_RECOVERY_"
        private const val VERSION_PREFIX = "${PREFIX}V1_"
    }
}
