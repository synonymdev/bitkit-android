package to.bitkit.data.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.PaykitWalletBackup
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The latest Paykit v0.2 wallet backup: what the last upload or restore held, so an upload taken while the wallet is
 * closed writes it back unchanged, and whether a restore still waits to install it. The wallet wipe clears it.
 */
@Singleton
class PaykitWalletBackupStore @Inject constructor(
    private val keychain: Keychain,
    private val json: Json,
) {
    fun load(): PaykitWalletBackupRecord? = keychain.loadString(Keychain.Key.PAYKIT_WALLET_BACKUP.name)
        ?.let { json.decodeFromString<PaykitWalletBackupRecord>(it) }

    suspend fun save(record: PaykitWalletBackupRecord) =
        keychain.upsertString(Keychain.Key.PAYKIT_WALLET_BACKUP.name, json.encodeToString(record))

    /** The stored upload held no wallet backup, so it isn't read again for one until the identity goes. */
    fun isNoneStored(): Boolean = keychain.exists(Keychain.Key.PAYKIT_WALLET_BACKUP_NONE_STORED.name)

    suspend fun markNoneStored() = keychain.upsertString(Keychain.Key.PAYKIT_WALLET_BACKUP_NONE_STORED.name, "")

    /** The identity leaving this device takes its wallet backup with it. */
    suspend fun clear() {
        keychain.delete(Keychain.Key.PAYKIT_WALLET_BACKUP.name)
        keychain.delete(Keychain.Key.PAYKIT_WALLET_BACKUP_NONE_STORED.name)
    }
}

@Serializable
data class PaykitWalletBackupRecord(
    val backup: PaykitWalletBackup,
    /** Set by a wallet restore; the wallet is restored from [backup] once the user says who has the old device. */
    val restorePending: Boolean = false,
)
