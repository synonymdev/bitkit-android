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
import to.bitkit.data.WalletSession
import to.bitkit.data.WalletSessionEnded
import to.bitkit.data.boundToWallet
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.fromBase64
import to.bitkit.ext.toBase64
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.EmptyCoroutineContext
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

        /** Marks values encrypted with the large-value key; base64 never contains ':'. */
        internal const val LARGE_VALUE_PREFIX = "tee:"
        internal const val LARGE_VALUE_ALIAS = "keychain_large_values"

        /**
         * Fixed key of the wipe-pending flag. Indexed key names read the wallet index from the database that
         * a wipe clears, so the flag must not depend on it.
         */
        private val WIPE_PENDING = stringPreferencesKey("WIPE_PENDING")
    }

    private val keyStore by lazy { AndroidKeyStore(alias = "keychain") }

    private val largeValueKeyStore by lazy {
        AndroidKeyStore(alias = LARGE_VALUE_ALIAS, isStrongBoxPreferred = false, createsKeyOnInit = false)
    }

    private val largeValueKeys = setOf(
        Key.PAYKIT_RECOVERY_BACKUP.name,
        Key.PAYKIT_PENDING_BACKUP_RESTORE.name,
        Key.USDT_PENDING_BACKUP_RESTORE.name,
        Key.PAYKIT_IMPORTED_ALLOWANCE_HISTORY.name,
    )

    private fun encrypt(key: String, value: ByteArray, prefs: Preferences): String {
        if (key !in largeValueKeys) return keyStore.encrypt(value).toBase64()
        val canCreateKey = !hasLargeValueEntries(prefs)
        return runCatching {
            if (canCreateKey) largeValueKeyStore.createKeyIfMissing()
            LARGE_VALUE_PREFIX + largeValueKeyStore.encrypt(value).toBase64()
        }.getOrElse {
            if (it !is Exception || it is CancellationException) throw it
            Logger.warn("Failed to encrypt '$key' with the large-value key, using the main key", it, context = TAG)
            keyStore.encrypt(value).toBase64()
        }
    }

    private fun hasLargeValueEntries(prefs: Preferences): Boolean =
        prefs.asMap().values.any { it is String && it.startsWith(LARGE_VALUE_PREFIX) }

    private fun decrypt(key: String, stored: String): ByteArray {
        if (!stored.startsWith(LARGE_VALUE_PREFIX)) return keyStore.decrypt(stored.fromBase64())
        check(key in largeValueKeys) { "Unexpected large-value entry for '$key'" }
        return largeValueKeyStore.decrypt(stored.removePrefix(LARGE_VALUE_PREFIX).fromBase64())
    }

    @Suppress("MemberNameEqualsClassName")
    private val keychain = context.keychainDataStore.boundToWallet()

    private val profileCredentials by lazy {
        ProfileCredentialStore(
            keychain,
            walletIndex = { db.configDao().getAll().first().firstOrNull()?.walletIndex ?: 0 },
            decrypt = { keyStore.decrypt(it.fromBase64()) },
        )
    }

    internal suspend fun captureProfileCredentials(requireCurrent: () -> Unit): ProfileCredentials =
        profileCredentials.capture(requireCurrent)

    internal suspend fun eraseProfileCredentials(target: ProfileCredentials, requireCurrent: () -> Unit) =
        profileCredentials.erase(target, requireCurrent)

    internal suspend fun eraseProfileCredentialsAfterLocalConfirmation(
        target: ProfileCredentials,
        requireCurrent: () -> Unit,
    ) = profileCredentials.eraseAfterLocalConfirmation(target, requireCurrent)

    internal suspend fun validateProfileCredentials(target: ProfileCredentials, requireCurrent: () -> Unit) =
        profileCredentials.validate(target, requireCurrent)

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
            return snapshot[indexedKey]?.let { decrypt(key, it) }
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
                return blockingSnapshot[key.indexedBlocking]?.let { decrypt(key, it) }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                emitLoadDiagnosticsOnce(key, t)
                throw KeychainError.FailedToLoad(key, cause = t)
            }
        }

        fun upsert(key: String, value: ByteArray) {
            try {
                val encryptedValue = encrypt(key, value, blockingSnapshot)
                runBlocking(WalletSession.ofCaller ?: EmptyCoroutineContext) {
                    keychain.edit { it[key.indexedBlocking] = encryptedValue }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: WalletSessionEnded) {
                throw e
            } catch (t: Throwable) {
                throw KeychainError.FailedToSave(key, cause = t)
            }
            Logger.info("Upserted value for key '$key'", context = TAG)
        }

        fun delete(key: String) {
            try {
                runBlocking(WalletSession.ofCaller ?: EmptyCoroutineContext) {
                    keychain.edit { it.remove(key.indexedBlocking) }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: WalletSessionEnded) {
                throw e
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
            val encryptedValue = encrypt(key, value, keychain.data.first())
            keychain.edit { it[key.indexed] = encryptedValue }
        } catch (c: CancellationException) {
            throw c
        } catch (e: WalletSessionEnded) {
            throw e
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
            val encryptedValue = encrypt(key, value.toByteArray(), keychain.data.first())
            keychain.edit { it[indexedKey] = encryptedValue }
        } catch (c: CancellationException) {
            throw c
        } catch (e: WalletSessionEnded) {
            throw e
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
        } catch (e: WalletSessionEnded) {
            throw e
        } catch (t: Throwable) {
            throw KeychainError.FailedToDelete(key, cause = t)
        }
        Logger.debug("Deleted value for key '$key'", context = TAG)
    }

    fun exists(key: String): Boolean {
        return snapshot.contains(key.indexed)
    }

    /**
     * Deletes every entry except the [retaining] keys and the wipe-pending flag, which only
     * [deleteWipePending] removes. The encryption key is kept, so retained entries stay readable.
     */
    suspend fun wipe(retaining: Set<Key> = emptySet()) {
        val retained = retaining.map { it.name.indexed }.toSet() + WIPE_PENDING
        var count = 0
        keychain.edit { prefs ->
            val keys = prefs.asMap().keys.filterNot { it in retained }
            keys.forEach { prefs.remove(it) }
            count = keys.size
        }
        if (retaining.none { it.name in largeValueKeys }) largeValueKeyStore.deleteKey()
        if (retaining.isEmpty()) keyStore.resetEncryptionKey()

        Logger.info("Deleted '$count' keychain entries, retained '${retaining.joinToString()}'", context = TAG)
    }

    fun resetEncryptionKey() {
        keyStore.resetEncryptionKey()
        Logger.info("Reset keychain encryption key", context = TAG)
    }

    /**
     * Returns the stored wipe intent, or null when no wipe is pending. Its presence alone marks a wipe as
     * requested. The value holds no secret, so it is stored in plain text and stays readable after
     * [resetEncryptionKey].
     */
    @Suppress("TooGenericExceptionCaught")
    fun loadWipePending(): String? {
        try {
            return snapshot[WIPE_PENDING]
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            throw KeychainError.FailedToLoad(WIPE_PENDING.name, cause = t)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun saveWipePending(intent: String) {
        try {
            keychain.edit { it[WIPE_PENDING] = intent }
        } catch (c: CancellationException) {
            throw c
        } catch (e: WalletSessionEnded) {
            throw e
        } catch (t: Throwable) {
            throw KeychainError.FailedToSave(WIPE_PENDING.name, cause = t)
        }
        Logger.info("Saved value for key '${WIPE_PENDING.name}'", context = TAG)
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun deleteWipePending() {
        try {
            keychain.edit { it.remove(WIPE_PENDING) }
        } catch (c: CancellationException) {
            throw c
        } catch (e: WalletSessionEnded) {
            throw e
        } catch (t: Throwable) {
            throw KeychainError.FailedToDelete(WIPE_PENDING.name, cause = t)
        }
        Logger.info("Deleted value for key '${WIPE_PENDING.name}'", context = TAG)
    }

    /** The wallet index the entries read and written without one belong to. */
    fun currentWalletIndex(): Int =
        (runBlocking { db.configDao().getAll().first() }.firstOrNull()?.walletIndex ?: 0L).toInt()

    private val String.indexed: Preferences.Key<String>
        get() = "${this}_${currentWalletIndex()}".let(::stringPreferencesKey)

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
            .map { decodePinAttemptsRemaining(it) }
    }

    private fun emitLoadDiagnosticsOnce(
        key: String,
        cause: Throwable,
        preferenceKey: () -> Preferences.Key<String> = { key.indexed },
    ) {
        if (!loadDiagnosticsEmitted.add(key)) return

        val aliasPresent = probe {
            val isLargeValue = snapshot[preferenceKey()]?.startsWith(LARGE_VALUE_PREFIX) == true
            if (isLargeValue) AndroidKeyStore.containsAlias(LARGE_VALUE_ALIAS) else keyStore.containsAlias()
        }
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
        PAYKIT_IMPORTED_ALLOWANCE_HISTORY,
        PUBKY_SECRET_KEY,
        SHARED_PUBKY_SOURCE,
        HW_RETAINED_SEND,
        WAKE_CREDENTIALS,
        WAKE_REGISTRATION,
    }
}

/** Background starts and backups must stay blocked when the wipe intent cannot be read. */
internal fun Keychain.isWipePendingOrUnreadable(): Boolean =
    runCatching { loadWipePending() != null }.getOrDefault(true)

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
