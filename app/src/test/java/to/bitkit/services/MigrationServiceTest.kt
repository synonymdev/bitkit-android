package to.bitkit.services

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.ALL_ADDRESS_TYPE_STRINGS
import to.bitkit.models.DEFAULT_ADDRESS_TYPE_STRING
import to.bitkit.services.core.Bip39Service
import to.bitkit.test.BaseUnitTest
import to.bitkit.usecases.SaveWalletSeedUseCase
import to.bitkit.usecases.WalletAlreadyExists
import to.bitkit.utils.AppError
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.KeyStoreException
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MigrationServiceTest : BaseUnitTest() {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /** An earlier version set it once a node start took the channels of the files. */
    private val channelsTakenKey = stringPreferencesKey("rnLocalChannelDataConsumed")

    private val completedKey = stringPreferencesKey(MigrationService.RN_MIGRATION_COMPLETED_KEY)

    @Test
    fun `reset still warns after restart unless an earlier version took the local channels`() = test {
        withLegacyAppData { service, store, keyStore ->
            store.edit {
                it[stringPreferencesKey(MigrationService.RN_MIGRATION_COMPLETED_KEY)] = "true"
                it[stringPreferencesKey(MigrationService.RN_MIGRATION_CHECKED_KEY)] = "true"
            }
            assertTrue(service.shouldWarnAboutChannelsOnReset())

            val restarted = legacyService(store, keyStore)
            assertTrue(restarted.isMigrationChecked())
            assertTrue(restarted.shouldWarnAboutChannelsOnReset())

            store.edit { it[channelsTakenKey] = "true" }
            assertTrue(restarted.hasRNLdkData())
            val afterStart = legacyService(store, keyStore)
            assertFalse(withContext(Dispatchers.IO) { afterStart.shouldWarnAboutChannelsOnReset() })
        }
    }

    @Test
    fun `reset warns if evidence of a channel handoff is unreadable or stalls`() = test {
        withLegacyAppData { _, _, keyStore ->
            val store = mock<DataStore<Preferences>>()
            val service = legacyService(store, keyStore)
            whenever(store.data).thenReturn(flow { throw IOException() })
            assertTrue(service.shouldWarnAboutChannelsOnReset())
            whenever(store.data).thenReturn(flow { awaitCancellation() })
            assertTrue(service.shouldWarnAboutChannelsOnReset())
        }
    }

    @Test
    fun `reset does not warn on a fresh install without legacy channels`() = test {
        withLegacyAppData { service, _, _ ->
            assertTrue(rnLdkDir.deleteRecursively())
            assertFalse(service.shouldWarnAboutChannelsOnReset())
        }
    }

    @Test
    fun `wipe removes the legacy seed, app state and the channel files an earlier version took`() = test {
        withLegacyAppData { service, store, keyStore ->
            store.edit {
                it[stringPreferencesKey(MigrationService.RN_MIGRATION_COMPLETED_KEY)] = "true"
                it[channelsTakenKey] = "true"
            }

            assertTrue(service.removeLegacyAppData().isSuccess)

            listOf("wallet0", "wallet0passphrase", "pin").forEach { verify(keyStore).deleteEntry(it) }
            assertFalse(rnKeychainFile.exists())
            assertFalse(rnMmkvDir.exists())
            assertFalse(rnLdkDir.exists())
            assertNull(store.data.first()[channelsTakenKey])
        }
    }

    @Test
    fun `wipe fails while the legacy keystore keys remain, and still removes the app state`() = test {
        withLegacyAppData { service, _, keyStore ->
            whenever(keyStore.deleteEntry(any())).thenThrow(KeyStoreException("keystore unavailable"))

            val result = service.removeLegacyAppData()

            assertTrue(result.isFailure)
            assertFalse(rnMmkvDir.exists())
        }
    }

    @Test
    fun `wipe fails while the legacy keychain file remains`() = test {
        withLegacyAppData { service, _, _ ->
            // A read-only directory keeps its entries
            val keychainDir = requireNotNull(rnKeychainFile.parentFile)
            assertTrue(keychainDir.setWritable(false))

            val result = try {
                service.removeLegacyAppData()
            } finally {
                keychainDir.setWritable(true)
            }

            assertTrue(result.isFailure)
            assertTrue(rnKeychainFile.exists())
        }
    }

    @Test
    fun `wipe keeps the legacy channel files that no earlier version took`() = test {
        withLegacyAppData { service, store, keyStore ->
            // This version leaves the channel files unread, and an earlier one can have failed to load them
            store.edit { it[stringPreferencesKey(MigrationService.RN_MIGRATION_COMPLETED_KEY)] = "true" }

            service.removeLegacyAppData()

            verify(keyStore).deleteEntry("wallet0")
            assertFalse(rnKeychainFile.exists())
            assertFalse(rnMmkvDir.exists())
            assertTrue(rnLdkDir.exists())
        }
    }

    @Test
    fun `the old wallet is imported with its passphrase`() = test {
        listOf("secret", "", null).forEach { passphrase ->
            clearInvocations(saveWalletSeed)
            givenOldWallet { passphrase }
            withoutLegacyFiles { service -> service.migrateFromReactNative() }
            verify(saveWalletSeed).saveExisting("old words", passphrase)
        }
    }

    @Test
    fun `an old wallet whose passphrase cannot be read is not imported without it`() = test {
        givenOldWallet { error("no key") }

        withoutLegacyFiles { service ->
            assertFailsWith<LegacyPassphraseUnreadable> { service.migrateFromReactNative() }
            assertTrue(service.isMigrationChecked())
        }

        verifyNoInteractions(saveWalletSeed)
    }

    @Test
    fun `an import that a wipe ends is not marked as done, so a wipe that fails loses no old wallet`() = test {
        givenOldWallet { null }
        whenever { saveWalletSeed.saveExisting(any(), anyOrNull(), any(), any()) }.thenAnswer {
            throw CancellationException("Wallet wipe started")
        }

        withoutLegacyFiles { service ->
            assertFailsWith<CancellationException> { service.migrateFromReactNative() }
            assertFalse(service.isMigrationChecked())
        }
    }

    @Test
    fun `the import looks at every address type, noted before the seed`() = test {
        givenOldWallet { null }
        whenever { saveWalletSeed.saveExisting(any(), anyOrNull(), any(), any()) }.thenAnswer {
            assertEquals(ALL_ADDRESS_TYPE_STRINGS, settings.value.addressTypesToMonitor)
            assertEquals(DEFAULT_ADDRESS_TYPE_STRING, settings.value.selectedAddressType)
            assertTrue(settings.value.pendingRestoreAddressTypePrune)
            Unit
        }

        withoutLegacyFiles { service -> service.migrateFromReactNative() }

        verify(saveWalletSeed).saveExisting("old words", null)
    }

    @Test
    fun `the old PIN is imported and turned on`() = test {
        givenOldWallet { null }
        whenever { rnKeychain.load(RNKeychainKey.PIN) }.thenReturn("1234")

        withoutLegacyFiles { service ->
            service.migrateFromReactNative()
            assertTrue(service.isPinImported.value)
        }

        verify(keychain).upsertString(Keychain.Key.PIN.name, "1234")
        assertTrue(settings.value.isPinEnabled)
    }

    @Test
    fun `an import that died between the words and the PIN gets its PIN at the next start, once`() = test {
        givenOldWallet { null }
        whenever { rnKeychain.load(RNKeychainKey.PIN) }.thenReturn("1234")
        // As a death there: nothing after it runs
        whenever { keychain.upsertString(any(), any()) }.thenAnswer {
            pinWriteError?.let { error -> throw error }
            Unit
        }
        pinWriteError = CancellationException("died")

        withoutLegacyFiles { service, store ->
            assertFailsWith<CancellationException> { service.migrateFromReactNative() }
            assertFalse(service.isMigrationChecked())
            assertFalse(settings.value.isPinEnabled)

            pinWriteError = null
            service.finishInterruptedImport()
            assertEquals("true", store.data.first()[completedKey])
            assertTrue(settings.value.isPinEnabled)
            assertTrue(service.isPinImported.value)

            service.markMigrationChecked()
            settings.value = SettingsData()
            service.finishInterruptedImport()
            assertFalse(settings.value.isPinEnabled)
        }
    }

    @Test
    fun `a wallet that was not imported gets no PIN of the old app`() = test {
        whenever { rnKeychain.load(RNKeychainKey.PIN) }.thenReturn("1234")

        withoutLegacyFiles { service -> service.finishInterruptedImport() }

        verifyNoInteractions(keychain)
        assertFalse(settings.value.isPinEnabled)
    }

    @Test
    fun `an old PIN that cannot be stored does not hold the wallet up`() = test {
        givenOldWallet { null }
        whenever { rnKeychain.load(RNKeychainKey.PIN) }.thenReturn("1234")
        whenever { keychain.upsertString(any(), any()) }.thenAnswer {
            pinWriteError?.let { error -> throw error }
            Unit
        }
        pinWriteError = CancellationException("died")

        withoutLegacyFiles { service ->
            assertFailsWith<CancellationException> { service.migrateFromReactNative() }
            pinWriteError = IOException("disk full")

            service.finishInterruptedImport()
        }

        assertFalse(settings.value.isPinEnabled)
    }

    @Test
    fun `an old PIN that cannot be read is a failed import and not an old app without a PIN`() = test {
        givenOldWallet { null }
        whenever { rnKeychain.load(RNKeychainKey.PIN) }.thenAnswer { throw IOException("no key") }

        withoutLegacyFiles { service, store ->
            assertFailsWith<IOException> { service.migrateFromReactNative() }

            // The words are stored, and the wallet opens without its PIN
            verify(saveWalletSeed).saveExisting("old words", null)
            assertTrue(service.isMigrationChecked())
            assertNull(store.data.first()[completedKey])
            assertFalse(service.isPinImported.value)
        }

        verifyNoInteractions(keychain)
        assertFalse(settings.value.isPinEnabled)
    }

    @Test
    fun `a keychain that cannot be read is no answer, and the PIN is still imported once it can be`() = test {
        givenOldWallet { null }
        whenever { rnKeychain.load(RNKeychainKey.PIN) }.thenReturn("1234")
        var readError: Throwable? = null
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenAnswer {
            readError?.let { error -> throw error }
            true
        }
        whenever { keychain.upsertString(any(), any()) }.thenAnswer {
            pinWriteError?.let { error -> throw error }
            Unit
        }
        listOf(false, true).forEach { hasDied ->
            withoutLegacyFiles { service ->
                if (hasDied) {
                    pinWriteError = CancellationException("died")
                    assertFailsWith<CancellationException> { service.migrateFromReactNative() }
                    pinWriteError = null
                }
                readError = IOException("locked")
                assertFailsWith<IOException> { service.hasNativeWalletData() }
                assertFalse(service.isMigrationChecked())

                readError = null
                assertTrue(service.hasNativeWalletData())
                service.finishInterruptedImport()
                assertEquals(hasDied, service.isPinImported.value)
                assertEquals(hasDied, settings.value.isPinEnabled)
            }
        }
    }

    @Test
    fun `an import that finds a wallet changes none of its settings`() = test {
        givenOldWallet { null }
        whenever { rnKeychain.load(RNKeychainKey.PIN) }.thenReturn("1234")
        whenever(saveWalletSeed.requireNoSeed()).thenAnswer { throw WalletAlreadyExists() }

        withoutLegacyFiles { service -> assertFailsWith<AppError> { service.migrateFromReactNative() } }

        assertEquals(SettingsData(), settings.value)
        verifyNoInteractions(keychain)
    }

    @Test
    fun `an import that stores no words leaves no clean-up of address types and no PIN behind`() = test {
        givenOldWallet { null }
        whenever { rnKeychain.load(RNKeychainKey.PIN) }.thenReturn("1234")
        whenever { saveWalletSeed.saveExisting(any(), anyOrNull(), any(), any()) }.thenAnswer {
            throw IOException("disk full")
        }

        withoutLegacyFiles { service ->
            assertFailsWith<AppError> { service.migrateFromReactNative() }
            // The next start finds the wallet the user restored by hand
            service.finishInterruptedImport()
        }

        assertFalse(settings.value.pendingRestoreAddressTypePrune)
        assertFalse(settings.value.isPinEnabled)
        verifyNoInteractions(keychain)
    }

    @Test
    fun `no PIN is turned on without a valid old one`() = test {
        givenOldWallet { null }
        listOf(null, "", "12", "12a4").forEach { pin ->
            whenever { rnKeychain.load(RNKeychainKey.PIN) }.thenReturn(pin)

            withoutLegacyFiles { service ->
                service.migrateFromReactNative()
                assertFalse(service.isPinImported.value)
            }
        }

        verify(keychain, never()).upsertString(any(), any())
        assertFalse(settings.value.isPinEnabled)
    }

    @Test
    fun `the import leaves the files of the old app as they are`() = test {
        givenOldWallet { null }

        withLegacyAppData { service, _, keyStore ->
            service.migrateFromReactNative()

            verify(keyStore, never()).deleteEntry(any())
            assertEquals("ciphertext", rnKeychainFile.readText())
            assertEquals("state", File(rnMmkvDir, "mmkv.default").readText())
            assertTrue(service.hasRNLdkData())
            assertTrue(service.shouldWarnAboutChannelsOnReset())
        }
    }

    @Test
    fun `what an earlier version left to do after its import holds nothing up and goes with a wipe`() = test {
        withLegacyAppData { service, store, _ ->
            val obsolete = listOf(
                "rnNeedsPostMigrationSync", "rnPendingBlocktankOrderIds", "rnPendingPaidOrders", "rnPendingMetadata",
                "rnMigrationRetrySchedule", "rnPendingTransfers", "rnPendingBoosts", "rnChannelRecoveryChecked",
                "rnDidAttemptMigrationPeerRecovery",
            ).map(::stringPreferencesKey)
            store.edit { preferences ->
                obsolete.forEach { preferences[it] = "true" }
                preferences[stringPreferencesKey(MigrationService.RN_MIGRATION_COMPLETED_KEY)] = "true"
                preferences[stringPreferencesKey(MigrationService.RN_MIGRATION_CHECKED_KEY)] = "true"
            }
            assertTrue(service.isMigrationChecked())
            assertFalse(service.isPinImported.value)

            service.clearObsoleteMigrationData()

            assertEquals(emptyList(), obsolete.filter { it in store.data.first() })
            assertTrue(service.isMigrationChecked())
        }
    }

    private fun givenOldWallet(passphrase: () -> String?) {
        whenever { rnKeychain.load(RNKeychainKey.MNEMONIC) }.thenReturn("old words")
        whenever { rnKeychain.load(RNKeychainKey.PASSPHRASE) }.thenAnswer { passphrase() }
        whenever { bip39Service.validateMnemonic(any()) }.thenReturn(Result.success(Unit))
    }

    private suspend fun withoutLegacyFiles(block: suspend (MigrationService) -> Unit) =
        withoutLegacyFiles { service, _ -> block(service) }

    private suspend fun withoutLegacyFiles(block: suspend (MigrationService, DataStore<Preferences>) -> Unit) {
        val job = SupervisorJob()
        val file = File(temporaryFolder.root, "rn_migration_${UUID.randomUUID()}.preferences_pb")
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { file }
        try {
            block(legacyService(store, mock()), store)
        } finally {
            job.cancelAndJoin()
        }
    }

    private val keychain = mock<Keychain>()
    private var pinWriteError: Throwable? = null
    private val settings = MutableStateFlow(SettingsData())
    private val settingsStore = mock<SettingsStore> {
        on { data } doReturn settings
        onBlocking { update(any()) } doAnswer {
            settings.update(it.getArgument<(SettingsData) -> SettingsData>(0))
        }
    }
    private val bip39Service = mock<Bip39Service>()
    private val saveWalletSeed = mock<SaveWalletSeedUseCase>()
    private val rnKeychain = mock<RNKeychain>()

    private val rnKeychainFile get() = File(temporaryFolder.root, "datastore/RN_KEYCHAIN.preferences_pb")
    private val rnMmkvDir get() = File(temporaryFolder.root, "mmkv")
    private val rnLdkDir get() = File(temporaryFolder.root, "ldk")

    private suspend fun withLegacyAppData(
        block: suspend (MigrationService, DataStore<Preferences>, KeyStore) -> Unit,
    ) {
        rnKeychainFile.apply { parentFile?.mkdirs() }.writeText("ciphertext")
        File(rnMmkvDir, "mmkv.default").apply { parentFile?.mkdirs() }.writeText("state")
        File(rnLdkDir, "wallet0bitcoinRegtestldkaccountv3/channel_manager.bin").apply { parentFile?.mkdirs() }
            .writeText("manager")
        val keyStore = mock<KeyStore>()
        whenever(keyStore.containsAlias(any())).thenReturn(true)
        val storeFile = File(temporaryFolder.root, "rn_migration.preferences_pb")
        val job = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { storeFile }
        try {
            block(legacyService(store, keyStore), store, keyStore)
        } finally {
            job.cancelAndJoin()
        }
    }

    private fun legacyService(
        store: DataStore<Preferences>,
        keyStore: KeyStore,
    ): MigrationService {
        val context = mock<Context>()
        whenever(context.applicationContext).thenReturn(context)
        whenever(context.filesDir).thenReturn(temporaryFolder.root)
        return MigrationService(
            context = context,
            keychain = keychain,
            settingsStore = settingsStore,
            bip39Service = bip39Service,
            saveWalletSeed = saveWalletSeed,
            rnMigrationStore = store,
            androidKeyStore = { keyStore },
            rnKeychain = rnKeychain,
        )
    }
}
