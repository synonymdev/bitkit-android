package to.bitkit.services

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.ext.create
import to.bitkit.repositories.ActivityRepo
import to.bitkit.services.core.Bip39Service
import to.bitkit.test.BaseUnitTest
import to.bitkit.usecases.SaveWalletSeedUseCase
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

    @Test
    fun `reset still warns after restart until a node takes the local channels`() = test {
        withLegacyAppData { service, store, keyStore ->
            service.migrateLdkData().getOrThrow()
            store.edit {
                it[stringPreferencesKey(MigrationService.RN_MIGRATION_COMPLETED_KEY)] = "true"
                it[stringPreferencesKey(MigrationService.RN_MIGRATION_CHECKED_KEY)] = "true"
            }
            assertTrue(service.shouldWarnAboutChannelsOnReset())

            val restarted = legacyService(store, keyStore)
            assertTrue(restarted.isMigrationChecked())
            assertNull(restarted.peekPendingChannelMigration())
            assertTrue(restarted.shouldWarnAboutChannelsOnReset())
            assertNull(restarted.peekPendingChannelMigration())

            restarted.migrateLdkData().getOrThrow()
            restarted.consumePendingChannelMigration()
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
    fun `wipe removes the legacy seed, app state and the channel files a node start took`() = test {
        withLegacyAppData { service, store, keyStore ->
            store.edit { it[stringPreferencesKey(MigrationService.RN_MIGRATION_COMPLETED_KEY)] = "true" }
            service.migrateLdkData().getOrThrow()
            service.consumePendingChannelMigration()

            assertTrue(service.removeLegacyAppData().isSuccess)

            listOf("wallet0", "wallet0passphrase", "pin").forEach { verify(keyStore).deleteEntry(it) }
            assertFalse(rnKeychainFile.exists())
            assertFalse(rnMmkvDir.exists())
            assertFalse(rnLdkDir.exists())
            assertNull(store.data.first()[stringPreferencesKey("rnLocalChannelDataConsumed")])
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
    fun `wipe keeps the legacy channel files that no node start took`() = test {
        withLegacyAppData { service, store, keyStore ->
            // The migration completed in an earlier process, or failed to load its channel files, and left no evidence
            store.edit { it[stringPreferencesKey(MigrationService.RN_MIGRATION_COMPLETED_KEY)] = "true" }

            service.removeLegacyAppData()

            verify(keyStore).deleteEntry("wallet0")
            assertFalse(rnKeychainFile.exists())
            assertFalse(rnMmkvDir.exists())
            assertTrue(rnLdkDir.exists())

            // Loaded, but the node start that takes them has not run
            service.migrateLdkData().getOrThrow()
            service.removeLegacyAppData()
            assertTrue(rnLdkDir.exists())
        }
    }

    @Test
    fun `missing transfer markers remain pending until their activity exists`() = test {
        val activityRepo = mock<ActivityRepo>()
        val service = createService(activityRepo)
        val markers = mapOf("transfer" to "channel")

        val pending = service.applyRemoteTransfers(markers)
        assertEquals(markers, pending)
        verify(activityRepo, never()).updateActivity(any(), any(), any())

        val activity = onchain("transfer")
        whenever(activityRepo.getOnchainActivityByTxId("transfer")).thenReturn(activity)
        whenever(activityRepo.updateActivity(any(), any(), any())).thenReturn(Result.success(Unit))
        assertTrue(service.applyRemoteTransfers(pending).isEmpty())
        verify(activityRepo).updateActivity(
            "transfer",
            Activity.Onchain(activity.copy(isTransfer = true, channelId = "channel")),
        )
    }

    @Test
    fun `missing boost markers remain pending until their activities exist`() = test {
        val activityRepo = mock<ActivityRepo>()
        val service = createService(activityRepo)
        val markers = mapOf("parent" to "child")
        val pending = service.applyBoostTransactions(markers)
        assertEquals(markers, pending)

        whenever(activityRepo.getOnchainActivityByTxId("parent")).thenReturn(onchain("parent"))
        whenever(activityRepo.getOnchainActivityByTxId("child")).thenReturn(onchain("child"))
        whenever(activityRepo.updateActivity(any(), any(), any())).thenReturn(Result.success(Unit))
        assertTrue(service.applyBoostTransactions(pending).isEmpty())
    }

    @Test
    fun `failed transfer and boost writes remain pending`() = test {
        val activityRepo = mock<ActivityRepo>()
        val service = createService(activityRepo)
        whenever(activityRepo.getOnchainActivityByTxId(any(), any())).thenReturn(onchain("activity"))
        whenever(activityRepo.updateActivity(any(), any(), any())).thenReturn(Result.failure(AppError("write failed")))

        val transfer = mapOf("transfer" to "channel")
        val boost = mapOf("parent" to "child")
        assertEquals(transfer, service.applyRemoteTransfers(transfer))
        assertEquals(boost, service.applyBoostTransactions(boost))
    }

    private fun createService(activityRepo: ActivityRepo): MigrationService {
        val context = mock<Context>()
        whenever(context.applicationContext).thenReturn(context)
        return MigrationService(context, mock(), mock(), mock(), mock(), activityRepo, mock(), mock(), mock(), mock())
    }

    private fun onchain(id: String) = OnchainActivity.create(
        walletId = "wallet0",
        id = id,
        txType = PaymentType.SENT,
        txId = id,
        value = 1000uL,
        fee = 100uL,
        feeRate = 1uL,
        address = "address",
        timestamp = 1uL,
    )

    @Test
    fun `unapplied metadata keeps only tags whose activity is missing`() {
        val metadata = RNMetadata(
            tags = mapOf("known" to listOf("sent"), "missing" to listOf("received")),
            lastUsedTags = listOf("sent"),
        )

        val remaining = unappliedRnMetadata(metadata, setOf("missing"))

        assertEquals(mapOf("missing" to listOf("received")), remaining?.tags)
        assertEquals(null, remaining?.lastUsedTags)
    }

    @Test
    fun `unapplied metadata is dropped when every tag was applied`() {
        val metadata = RNMetadata(tags = mapOf("known" to listOf("sent")), lastUsedTags = listOf("sent"))

        assertEquals(null, unappliedRnMetadata(metadata, emptySet()))
    }

    @Test
    fun `unapplied metadata is dropped when there are no tags`() {
        val metadata = RNMetadata(tags = null, lastUsedTags = listOf("sent"))

        assertEquals(null, unappliedRnMetadata(metadata, setOf("missing")))
    }

    @Test
    fun `the old wallet is imported with its passphrase`() = test {
        listOf("secret", "", null).forEach { passphrase ->
            clearInvocations(saveWalletSeed)
            givenOldWallet { passphrase }
            withoutLegacyFiles { it.migrateFromReactNative() }
            verify(saveWalletSeed).saveExisting("old words", passphrase)
        }
    }

    @Test
    fun `an old wallet whose passphrase cannot be read is not imported without it`() = test {
        givenOldWallet { error("no key") }

        withoutLegacyFiles { service ->
            assertFailsWith<LegacyPassphraseUnreadable> { service.migrateFromReactNative() }
            assertTrue(service.isMigrationChecked())
            assertFalse(service.isShowingMigrationLoading.value)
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

    private fun givenOldWallet(passphrase: () -> String?) {
        whenever { rnKeychain.load(RNKeychainKey.MNEMONIC) }.thenReturn("old words")
        whenever { rnKeychain.load(RNKeychainKey.PASSPHRASE) }.thenAnswer { passphrase() }
        whenever { bip39Service.validateMnemonic(any()) }.thenReturn(Result.success(Unit))
    }

    private suspend fun withoutLegacyFiles(block: suspend (MigrationService) -> Unit) {
        val job = SupervisorJob()
        val file = File(temporaryFolder.root, "rn_migration_${UUID.randomUUID()}.preferences_pb")
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { file }
        try {
            block(legacyService(store, mock()))
        } finally {
            job.cancelAndJoin()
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

    @Test
    fun `a remote restore that fails or is cancelled takes its flag back`() = test {
        withLegacyAppData { _, store, keyStore ->
            listOf(IOException("offline"), CancellationException("left")).forEach { error ->
                var wasSet = false
                val client = mock<RNBackupClient>()
                val service = legacyService(store, keyStore, client)
                whenever { client.listFiles(anyOrNull()) }.thenAnswer {
                    wasSet = service.isRestoringFromRNRemoteBackup.value
                    throw error
                }

                assertTrue(runCatching { service.restoreFromRNRemoteBackup() }.isFailure)

                assertTrue(wasSet)
                assertFalse(service.isRestoringFromRNRemoteBackup.value)
            }
        }
    }

    private fun legacyService(
        store: DataStore<Preferences>,
        keyStore: KeyStore,
        rnBackupClient: RNBackupClient = mock(),
    ): MigrationService {
        val context = mock<Context>()
        whenever(context.applicationContext).thenReturn(context)
        whenever(context.filesDir).thenReturn(temporaryFolder.root)
        return MigrationService(
            context, mock(), mock(), mock(), mock(), mock(), mock(),
            rnBackupClient = rnBackupClient,
            bip39Service = bip39Service,
            saveWalletSeed = saveWalletSeed,
            rnMigrationStore = store,
            androidKeyStore = { keyStore },
            rnKeychain = rnKeychain,
        )
    }
}
