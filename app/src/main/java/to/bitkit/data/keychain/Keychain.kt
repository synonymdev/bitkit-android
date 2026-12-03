package to.bitkit.data.keychain

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import to.bitkit.async.BaseCoroutineScope
import to.bitkit.data.AppDb
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.fromBase64
import to.bitkit.ext.toBase64
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

@VisibleForTesting
internal val Context.keychainDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "keychain"
)

@Singleton
class Keychain @Inject constructor(
    private val db: AppDb,
    @ApplicationContext private val context: Context,
    @IoDispatcher private val dispatcher: CoroutineDispatcher,
) : BaseCoroutineScope(dispatcher, TAG) {
    companion object {
        private const val TAG = "Keychain"
        private const val CAUSE_CHAIN_DEPTH = 4
    }

    private val keyStore by lazy { AndroidKeyStore(alias = "keychain") }

    /** Holds the multi-MB restore entries off StrongBox, whose ~65 KB/s AES made each pass take ~35 s. */
    private val largeValueKeyStore by lazy {
        AndroidKeyStore(alias = "keychain_large_values", isStrongBoxPreferred = false)
    }

    private val largeValueKeys = setOf(
        Key.PAYKIT_RECOVERY_BACKUP.name,
        Key.PAYKIT_PENDING_BACKUP_RESTORE.name,
        Key.USDT_PENDING_BACKUP_RESTORE.name,
    )

    private fun encrypt(key: String, value: ByteArray): ByteArray =
        if (key in largeValueKeys) largeValueKeyStore.encrypt(value) else keyStore.encrypt(value)

    private fun decrypt(key: String, value: ByteArray): ByteArray {
        if (key !in largeValueKeys) return keyStore.decrypt(value)
        // Entries written before the move to the large-value key still decrypt with the main key.
        return runCatching { largeValueKeyStore.decrypt(value) }.getOrElse {
            if (it !is AEADBadTagException) throw it
            keyStore.decrypt(value)
        }
    }

    @Suppress("MemberNameEqualsClassName")
    private val keychain = context.keychainDataStore

    private val loadDiagnosticsEmitted: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    val snapshot get() = runBlocking(this.coroutineContext) { keychain.data.first() }

    fun loadString(key: String): String? = load(key)?.decodeToString()

    fun loadString(key: String, walletIndex: Int): String? =
        loadIndexed(key, stringPreferencesKey("${key}_$walletIndex"))?.decodeToString()

    /** Reads an entry that belongs to [scope], such as one hardware wallet, whatever the current wallet index is. */
    fun loadScopedString(key: String, scope: String): String? =
        loadIndexed(key, scopedKey(key, scope))?.decodeToString()

    fun load(key: String): ByteArray? = loadIndexed(key, key.indexed)

    private fun loadIndexed(key: String, indexedKey: Preferences.Key<String>): ByteArray? {
        try {
            return snapshot[indexedKey]?.fromBase64()?.let {
                decrypt(key, it)
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            emitLoadDiagnosticsOnce(key, t) { indexedKey }
            throw KeychainError.FailedToLoad(key, cause = t)
        }
    }

    internal fun <T> accessBlocking(block: BlockingAccess.() -> T): T =
        BlockingAccess().block()

    internal inner class BlockingAccess {
        fun load(key: String): ByteArray? {
            try {
                return blockingSnapshot[key.indexedBlocking]?.fromBase64()?.let {
                    decrypt(key, it)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                emitLoadDiagnosticsOnce(key, t)
                throw KeychainError.FailedToLoad(key, cause = t)
            }
        }

        fun upsert(key: String, value: ByteArray) {
            try {
                val encryptedValue = encrypt(key, value)
                runBlocking {
                    keychain.edit { it[key.indexedBlocking] = encryptedValue.toBase64() }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                throw KeychainError.FailedToSave(key, cause = t)
            }
            Logger.info("Upserted value for key '$key'", context = TAG)
        }

        fun delete(key: String) {
            try {
                runBlocking {
                    keychain.edit { it.remove(key.indexedBlocking) }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                throw KeychainError.FailedToDelete(key, cause = t)
            }
            Logger.debug("Deleted value for key '$key'", context = TAG)
        }
    }

    suspend fun saveString(key: String, value: String) = save(key, value.toByteArray())

    suspend fun save(key: String, value: ByteArray) {
        if (exists(key)) throw KeychainError.FailedToSaveAlreadyExists(key)

        try {
            val encryptedValue = encrypt(key, value)
            keychain.edit { it[key.indexed] = encryptedValue.toBase64() }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            throw KeychainError.FailedToSave(key, cause = t)
        }
        Logger.info("Saved value for key '$key'", context = TAG)
    }

    suspend fun upsertString(key: String, value: String) = upsertIndexed(key, value, key.indexed)

    suspend fun upsertString(key: String, value: String, walletIndex: Int) =
        upsertIndexed(key, value, stringPreferencesKey("${key}_$walletIndex"))

    suspend fun upsertScopedString(key: String, value: String, scope: String) =
        upsertIndexed(key, value, scopedKey(key, scope))

    private suspend fun upsertIndexed(key: String, value: String, indexedKey: Preferences.Key<String>) {
        try {
            val encryptedValue = encrypt(key, value.toByteArray())
            keychain.edit { it[indexedKey] = encryptedValue.toBase64() }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            throw KeychainError.FailedToSave(key, cause = t)
        }
        Logger.info("Upserted value for key '$key'", context = TAG)
    }

    suspend fun delete(key: String) = deleteIndexed(key, key.indexed)

    suspend fun delete(key: String, walletIndex: Int) = deleteIndexed(key, stringPreferencesKey("${key}_$walletIndex"))

    suspend fun deleteScoped(key: String, scope: String) = deleteIndexed(key, scopedKey(key, scope))

    private fun scopedKey(key: String, scope: String) = stringPreferencesKey("${key}_$scope")

    private suspend fun deleteIndexed(key: String, indexedKey: Preferences.Key<String>) {
        try {
            keychain.edit { it.remove(indexedKey) }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            throw KeychainError.FailedToDelete(key, cause = t)
        }
        Logger.debug("Deleted value for key '$key'", context = TAG)
    }

    fun exists(key: String): Boolean {
        return snapshot.contains(key.indexed)
    }

    suspend fun wipe() {
        val keys = snapshot.asMap().keys
        keychain.edit { it.clear() }
        keyStore.resetEncryptionKey()
        largeValueKeyStore.resetEncryptionKey()
        val count = keys.size

        Logger.info("Reset keychain encryption key and deleted all '$count' entries", context = TAG)
    }

    private val String.indexed: Preferences.Key<String>
        get() {
            val walletIndex = runBlocking { db.configDao().getAll().first() }.firstOrNull()?.walletIndex ?: 0
            return "${this}_$walletIndex".let(::stringPreferencesKey)
        }

    private val blockingSnapshot: Preferences
        get() = runBlocking { keychain.data.first() }

    private val String.indexedBlocking: Preferences.Key<String>
        get() {
            val walletIndex = runBlocking {
                db.configDao().getAll().first()
            }.firstOrNull()?.walletIndex ?: 0
            return "${this}_$walletIndex".let(::stringPreferencesKey)
        }

    fun pinAttemptsRemaining(): Flow<Int?> {
        return keychain.data
            .map { it[Key.PIN_ATTEMPTS_REMAINING.name.indexed] }
            .distinctUntilChanged()
            .map { encrypted ->
                encrypted?.fromBase64()?.let { bytes ->
                    keyStore.decrypt(bytes).decodeToString()
                }
            }
            .map { string -> string?.toIntOrNull() }
    }

    private fun emitLoadDiagnosticsOnce(
        key: String,
        cause: Throwable,
        preferenceKey: () -> Preferences.Key<String> = { key.indexed },
    ) {
        if (!loadDiagnosticsEmitted.add(key)) return

        val aliasPresent = probe { keyStore.containsAlias() }
        val entryPresent = probe { snapshot.contains(preferenceKey()) }
        val walletIndex = probe {
            runBlocking { db.configDao().getAll().first() }.firstOrNull()?.walletIndex ?: 0L
        }
        val causeChain = generateSequence(cause) { it.cause }
            .take(CAUSE_CHAIN_DEPTH)
            .joinToString(separator = " <- ") { it.javaClass.simpleName }

        Logger.warn(
            "Decrypt failed for key='$key' walletIndex='$walletIndex' " +
                "aliasPresent='$aliasPresent' entryPresent='$entryPresent' " +
                "causeChain='$causeChain'",
            context = TAG,
        )
    }

    private inline fun <T> probe(block: () -> T): String =
        runCatching(block).fold(
            onSuccess = { it.toString() },
            onFailure = { "error:${it.javaClass.simpleName}" },
        )

    enum class Key {
        PUSH_NOTIFICATION_TOKEN,
        BIP39_MNEMONIC,
        BIP39_PASSPHRASE,
        PIN,
        PIN_ATTEMPTS_REMAINING,
        PAYKIT_SESSION,
        PAYKIT_KEY_GENERATION,
        PAYKIT_RECOVERY_BACKUP,
        PAYKIT_PENDING_BACKUP_RESTORE,
        PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE,
        USDT_PENDING_BACKUP_RESTORE,
        PAYKIT_PENDING_PAYMENT_PROOFS,
        ONCHAIN_SEND_ATTEMPT,
        PAYKIT_ACCEPTED_PAYMENT_REQUESTS,
        PAYKIT_USDT_PAYMENTS,
        PAYKIT_PRESENTED_PAYMENT_REQUESTS,
        PAYKIT_ALLOWANCE_STATE,
        PAYKIT_ALLOWANCE_RESTORE_PAUSE,
        PUBKY_SECRET_KEY,
        SHARED_PUBKY_SOURCE,
        HW_RETAINED_SEND,
        WAKE_CREDENTIALS,
        WAKE_REGISTRATION,
    }
}

sealed class KeychainError(message: String, cause: Throwable? = null) : AppError(message, cause) {
    class FailedToDelete(key: String, cause: Throwable? = null) :
        KeychainError("Failed to delete $key from keychain${cause.causeSuffix()}", cause)

    class FailedToLoad(val key: String, cause: Throwable? = null) :
        KeychainError("Failed to load $key from keychain${cause.causeSuffix()}", cause)

    class FailedToSave(key: String, cause: Throwable? = null) :
        KeychainError("Failed to save to $key keychain${cause.causeSuffix()}", cause)

    class FailedToSaveAlreadyExists(key: String) :
        KeychainError("Key $key already exists in keychain. Explicitly delete key before attempting to update value.")
}

private fun Throwable?.causeSuffix(): String =
    this?.let { " (cause='${it.javaClass.simpleName}')" } ?: "."
