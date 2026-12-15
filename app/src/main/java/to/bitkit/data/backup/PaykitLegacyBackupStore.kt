package to.bitkit.data.backup

import kotlinx.serialization.json.Json
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.PaykitLegacyBackup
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
    fun load(): PaykitLegacyBackup? = keychain.loadString(Keychain.Key.PAYKIT_LEGACY_BACKUP.name)
        ?.let { json.decodeFromString<PaykitLegacyBackup>(it) }

    suspend fun save(backup: PaykitLegacyBackup) =
        keychain.upsertString(Keychain.Key.PAYKIT_LEGACY_BACKUP.name, json.encodeToString(backup))
}
