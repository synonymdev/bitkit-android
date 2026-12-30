package to.bitkit.services

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.data.SettingsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.ALL_ADDRESS_TYPE_STRINGS
import to.bitkit.models.DEFAULT_ADDRESS_TYPE_STRING
import to.bitkit.models.Network
import to.bitkit.services.core.Bip39Service
import to.bitkit.usecases.SaveWalletSeedUseCase
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.io.File
import java.security.KeyStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

/**
 * Imports the wallet of the old React Native app: its recovery phrase, passphrase and PIN, and nothing else. The import
 * reads the old app's data and never changes or deletes it; only a wipe removes it.
 */
@Singleton
class MigrationService internal constructor(
    @ApplicationContext private val context: Context,
    private val keychain: Keychain,
    private val settingsStore: SettingsStore,
    private val bip39Service: Bip39Service,
    private val saveWalletSeed: SaveWalletSeedUseCase,
    private val rnMigrationStore: DataStore<Preferences>,
    private val androidKeyStore: () -> KeyStore = { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } },
    private val rnKeychain: RNKeychain = RNKeychain(context, androidKeyStore),
) {
    companion object {
        private const val TAG = "Migration"
        const val RN_MIGRATION_COMPLETED_KEY = "rnMigrationCompleted"
        const val RN_MIGRATION_CHECKED_KEY = "rnMigrationChecked"

        /** Set by earlier versions once a node start took the RN app's channels: its files are not their only copy. */
        private const val RN_LOCAL_CHANNEL_DATA_CONSUMED_KEY = "rnLocalChannelDataConsumed"

        /** Set before the words are stored: a wallet that is found with it was imported without its PIN. */
        private const val RN_PIN_IMPORT_OWED_KEY = "rnPinImportOwed"

        /**
         * What earlier versions kept for work after their import. Nothing reads these, so an import that such a version
         * left unfinished holds nothing up; a wipe removes them.
         */
        private val OBSOLETE_KEYS = listOf(
            "rnNeedsPostMigrationSync",
            "rnPendingBlocktankOrderIds",
            "rnPendingPaidOrders",
            "rnPendingMetadata",
            "rnMigrationRetrySchedule",
            "rnPendingTransfers",
            "rnPendingBoosts",
            "rnChannelRecoveryChecked",
            "rnDidAttemptMigrationPeerRecovery",
        )

        /** Show the warning if the migration store cannot confirm the handoff in time. */
        private val CHANNEL_CHECK_TIMEOUT = 3.seconds

        private const val RN_WALLET_NAME = "wallet0"
    }

    @Inject
    constructor(
        @ApplicationContext context: Context,
        keychain: Keychain,
        settingsStore: SettingsStore,
        bip39Service: Bip39Service,
        saveWalletSeed: SaveWalletSeedUseCase,
    ) : this(
        context,
        keychain,
        settingsStore,
        bip39Service,
        saveWalletSeed,
        context.rnMigrationDataStore,
    )

    private val _isPinImported = MutableStateFlow(false)

    /** Whether this process imported a PIN: the app was open without one, so it has to lock. */
    val isPinImported: StateFlow<Boolean> = _isPinImported.asStateFlow()

    suspend fun shouldWarnAboutChannelsOnReset(): Boolean {
        if (!hasRNLdkData()) return false
        return withTimeoutOrNull(CHANNEL_CHECK_TIMEOUT) { !hasTakenLocalChannels() } ?: true
    }

    private fun buildRnLdkAccountPath(): File = run {
        val rnNetworkString = when (Env.network) {
            Network.BITCOIN -> "bitcoin"
            Network.REGTEST -> "bitcoinRegtest"
            Network.TESTNET -> "bitcoinTestnet"
            Network.SIGNET -> "signet"
        }
        val rnLdkBasePath = File(context.filesDir, "ldk")

        @Suppress("SpellCheckingInspection")
        val accountName = buildString {
            append(RN_WALLET_NAME)
            append(rnNetworkString)
            append("ldkaccountv3")
        }

        return File(rnLdkBasePath, accountName)
    }

    private fun getRnMmkvPath(): File = File(context.filesDir, "mmkv/mmkv.default")

    suspend fun isMigrationChecked(): Boolean {
        val key = stringPreferencesKey(RN_MIGRATION_CHECKED_KEY)
        return rnMigrationStore.data.first()[key] == "true"
    }

    suspend fun markMigrationChecked() {
        rnMigrationStore.edit {
            it[stringPreferencesKey(RN_MIGRATION_CHECKED_KEY)] = "true"
            it.remove(stringPreferencesKey(RN_PIN_IMPORT_OWED_KEY))
        }
    }

    suspend fun hasRNWalletData(): Boolean {
        val mnemonic = loadStringFromRNKeychain(RNKeychainKey.MNEMONIC)
        if (mnemonic?.isNotEmpty() == true) return true

        return hasRNMmkvData() || hasRNLdkData()
    }

    /** Throws when the keychain cannot be read: that is not known to be a phone without a wallet. */
    fun hasNativeWalletData(): Boolean = keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)
    fun hasRNLdkData() = File(buildRnLdkAccountPath(), "channel_manager.bin").exists()
    fun hasRNMmkvData() = getRnMmkvPath().exists()

    /** Null also for a value that cannot be read, so not for the passphrase and the PIN. */
    private suspend fun loadStringFromRNKeychain(key: RNKeychainKey): String? =
        runSuspendCatching { rnKeychain.load(key) }
            .onFailure { Logger.error("Failed to read '$key' from the old keychain", it, context = TAG) }
            .getOrNull()

    /** A cancelled import has not failed: it is not marked as done, and the next start tries again. */
    suspend fun migrateFromReactNative() = runSuspendCatching {
        runSuspendCatching { migrateSeed() }.onFailure {
            if (it is LegacyPassphraseUnreadable) throw it
            Logger.warn("Could not migrate mnemonic: $it. User will need to manually restore.", context = TAG)
            throw AppError("Migration data unavailable. Please restore your wallet using your recovery phrase.")
        }
        migratePin()

        rnMigrationStore.edit {
            it[stringPreferencesKey(RN_MIGRATION_COMPLETED_KEY)] = "true"
            it[stringPreferencesKey(RN_MIGRATION_CHECKED_KEY)] = "true"
            it.remove(stringPreferencesKey(RN_PIN_IMPORT_OWED_KEY))
        }
        Logger.info("RN local migration completed", context = TAG)
    }.onFailure {
        Logger.error("RN migration failed: $it", it, context = TAG)
        markMigrationChecked()
    }.getOrThrow()

    /**
     * Imports the PIN when the process died between the words and the PIN. To be called for a wallet that is there
     * before the migration was checked. A PIN that cannot be read or stored does not keep the user from the wallet.
     */
    suspend fun finishInterruptedImport() {
        runSuspendCatching {
            val isOwed = stringPreferencesKey(RN_PIN_IMPORT_OWED_KEY) in rnMigrationStore.data.first()
            if (!isOwed) return@runSuspendCatching
            migratePin()
            rnMigrationStore.edit { it[stringPreferencesKey(RN_MIGRATION_COMPLETED_KEY)] = "true" }
        }.onFailure { Logger.error("Failed to import the PIN of the old app", it, context = TAG) }
    }

    private suspend fun migrateSeed() {
        val mnemonic = loadStringFromRNKeychain(RNKeychainKey.MNEMONIC)

        if (mnemonic.isNullOrEmpty()) {
            throw AppError("Migration data unavailable. Please restore your wallet using your recovery phrase.")
        }

        bip39Service.validateMnemonic(mnemonic).onFailure {
            throw AppError(
                "Recovery phrase is invalid. Please use your 12 or 24 word recovery phrase to restore manually."
            )
        }

        // Before anything is written: without its passphrase it would be another, empty wallet
        val passphrase = runSuspendCatching { rnKeychain.load(RNKeychainKey.PASSPHRASE) }
            .getOrElse { throw LegacyPassphraseUnreadable(it) }
        // The settings and the PIN of a wallet that is here stay as they are
        saveWalletSeed.requireNoSeed()
        rnMigrationStore.edit { it[stringPreferencesKey(RN_PIN_IMPORT_OWED_KEY)] = "true" }
        // Before the seed, as a restore does: the old app's settings are not read, so its funds can be on any type
        settingsStore.update {
            it.copy(
                selectedAddressType = DEFAULT_ADDRESS_TYPE_STRING,
                addressTypesToMonitor = ALL_ADDRESS_TYPE_STRINGS,
                pendingRestoreAddressTypePrune = true,
            )
        }
        runSuspendCatching { saveWalletSeed.saveExisting(mnemonic, passphrase) }.onFailure {
            // The words are the last write, so there is no wallet: a restore by hand decides this for itself
            settingsStore.update { settings -> settings.copy(pendingRestoreAddressTypePrune = false) }
        }.getOrThrow()
    }

    private suspend fun migratePin() {
        // An error must not pass for an old app without a PIN
        val pin = rnKeychain.load(RNKeychainKey.PIN)
        if (pin.isNullOrEmpty()) return

        if (pin.length != Env.PIN_LENGTH) {
            Logger.warn(
                "Invalid PIN length during migration: ${pin.length}, expected: ${Env.PIN_LENGTH}",
                context = TAG,
            )
            return
        }

        if (!pin.all { it.isDigit() }) {
            Logger.warn("Invalid PIN format during migration: contains non-numeric characters", context = TAG)
            return
        }

        keychain.upsertString(Keychain.Key.PIN.name, pin)
        settingsStore.update { it.copy(isPinEnabled = true) }
        _isPinImported.update { true }
    }

    /**
     * Removes the RN app's seed, passphrase and PIN, and its app state, for a wipe, after which nothing reads them.
     * Fails when its keystore keys or keychain file remain, as they hold the seed; the rest is best effort. Its channel
     * files go only on evidence that a node start of an earlier version took their channels. Without it they may be the
     * only copy of the channel monitors: this version leaves them unread.
     */
    suspend fun removeLegacyAppData(): Result<Unit> {
        val secretsRemoved = runSuspendCatching {
            val keyStore = androidKeyStore()
            RNKeychainKey.entries.map { it.service }.filter(keyStore::containsAlias).forEach(keyStore::deleteEntry)
            val keychainFile = File(context.filesDir, "datastore/RN_KEYCHAIN.preferences_pb")
            check(deleteLegacyFile(keychainFile)) { "Failed to delete the RN keychain file" }
        }
        deleteLegacyFile(File(context.filesDir, "mmkv"))
        removeTakenLegacyChannelFiles()
        return secretsRemoved
    }

    private suspend fun hasTakenLocalChannels(): Boolean = runSuspendCatching {
        val preferences = rnMigrationStore.data.first()
        preferences[stringPreferencesKey(RN_MIGRATION_COMPLETED_KEY)] == "true" &&
            preferences[stringPreferencesKey(RN_LOCAL_CHANNEL_DATA_CONSUMED_KEY)] == "true"
    }.getOrDefault(false)

    private suspend fun removeTakenLegacyChannelFiles() {
        // A store that cannot be read holds no evidence, so it keeps the files too
        val rnLdkDir = File(context.filesDir, "ldk")
        if (!hasTakenLocalChannels()) {
            if (rnLdkDir.exists()) Logger.warn("Kept the RN channel files, which no node start took", context = TAG)
            return
        }
        if (!deleteLegacyFile(rnLdkDir)) return
        runSuspendCatching {
            rnMigrationStore.edit { it.remove(stringPreferencesKey(RN_LOCAL_CHANNEL_DATA_CONSUMED_KEY)) }
        }.onFailure { Logger.warn("Failed to clear the record of the taken RN channel files", it, context = TAG) }
    }

    private fun deleteLegacyFile(file: File): Boolean {
        if (!file.exists() || file.deleteRecursively()) return true
        Logger.error("Failed to delete RN app data at '${file.name}'", context = TAG)
        return false
    }

    /** Removes what earlier versions kept for work after their import, for a wipe. */
    suspend fun clearObsoleteMigrationData() {
        rnMigrationStore.edit { preferences ->
            OBSOLETE_KEYS.forEach { preferences.remove(stringPreferencesKey(it)) }
        }
    }
}

/** The old app has a passphrase that cannot be read. Its wallet is not imported without it. */
class LegacyPassphraseUnreadable(cause: Throwable) : AppError("Failed to read the passphrase of the old app", cause)

private val Context.rnMigrationDataStore: DataStore<Preferences> by preferencesDataStore("rn_migration")
