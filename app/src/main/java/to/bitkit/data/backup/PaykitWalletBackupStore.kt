package to.bitkit.data.backup

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import to.bitkit.data.keychain.Keychain
import to.bitkit.ext.withWipeLock
import to.bitkit.models.PaykitWalletBackup
import javax.inject.Inject
import javax.inject.Singleton

/** Keeps the wallet backup's `paykitWallet` on this device. The wallet wipe clears it with the keychain. */
@Singleton
class PaykitWalletBackupStore @Inject constructor(
    private val keychain: Keychain,
    private val json: Json,
) {
    private val mutex = Mutex()
    private val _backupStateVersion = MutableStateFlow(0L)

    /** Moves on with every change, which the next wallet backup has to carry. */
    val backupStateVersion: StateFlow<Long> = _backupStateVersion.asStateFlow()

    fun load(): PaykitWalletBackup = keychain.loadString(Keychain.Key.PAYKIT_WALLET_BACKUP.name)
        ?.let { json.decodeFromString<PaykitWalletBackup>(it) }
        ?: PaykitWalletBackup()

    /** Asks for a wallet backup for a record that is kept elsewhere on this device. */
    fun onRecordsChanged() = _backupStateVersion.update { it + 1 }

    /** Moves on with every wipe, so what was begun before one can tell, within [update], that its wallet is gone. */
    @Volatile
    var wipes = 0
        private set

    /** Called before the keychain is wiped. Waits for an update under way, which would bring back what it read. */
    suspend fun beginWipe() = mutex.withWipeLock { wipes += 1 }

    /** Saves what [change] makes of it, and asks for a wallet backup, only when that changes something. */
    suspend fun update(change: (PaykitWalletBackup) -> PaykitWalletBackup) = mutex.withLock {
        val saved = load()
        val changed = change(saved)
        if (changed == saved) return@withLock
        keychain.upsertString(Keychain.Key.PAYKIT_WALLET_BACKUP.name, json.encodeToString(changed))
        onRecordsChanged()
    }
}
