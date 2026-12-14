package to.bitkit.wear.ui.screens.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.wear.data.SettingsStore
import to.bitkit.wear.data.WatchSettings
import to.bitkit.wear.repositories.PhoneLinkRepo
import to.bitkit.wear.repositories.SettingsSyncRepo
import to.bitkit.wear.repositories.WalletRepo
import to.bitkit.wear.services.SparkError
import to.bitkit.wear.test.BaseUnitTest
import to.bitkit.wearlink.LinkRecord
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsViewModelTest : BaseUnitTest() {
    private val walletRepo = mock<WalletRepo>()
    private val settingsSyncRepo = mock<SettingsSyncRepo>()
    private val settingsStore = mock<SettingsStore>()
    private val phoneLinkRepo = mock<PhoneLinkRepo>()
    private val linkRecord = MutableStateFlow<LinkRecord?>(null)
    private val settings = MutableStateFlow(WatchSettings())

    private lateinit var sut: SettingsViewModel

    @Before
    fun setUp() {
        whenever(settingsStore.data).thenReturn(settings)
        whenever(phoneLinkRepo.record).thenReturn(linkRecord)
        whenever { phoneLinkRepo.unpair() }.thenReturn(Result.success(Unit))
        sut = SettingsViewModel(walletRepo, settingsSyncRepo, phoneLinkRepo, settingsStore)
    }

    @Test
    fun `the row shows when the phone's settings were last imported`() = test {
        assertNull(sut.uiState.value.phoneSyncedAtMs)

        settings.update { it.copy(phoneSyncedAtMs = 1_000L) }

        assertEquals(1_000L, sut.uiState.value.phoneSyncedAtMs)
    }

    @Test
    fun `a tap on the row imports the phone's settings once at a time`() = test {
        val gate = CompletableDeferred<Result<Unit>>()
        whenever { settingsSyncRepo.sync(isForced = true) }.doSuspendableAnswer { gate.await() }

        sut.onSyncClick()
        sut.onSyncClick()

        assertTrue(sut.uiState.value.isSyncing)
        verify(settingsSyncRepo, times(1)).sync(isForced = true)

        gate.complete(Result.success(Unit))

        assertFalse(sut.uiState.value.isSyncing)
        assertFalse(sut.uiState.value.isSyncFailed)
    }

    @Test
    fun `a tapped import that fails shows the failure until the next tap`() = test {
        whenever { settingsSyncRepo.sync(isForced = true) }.thenReturn(Result.failure(SparkError.WipeInProgress()))

        sut.onSyncClick()

        assertTrue(sut.uiState.value.isSyncFailed)
        assertFalse(sut.uiState.value.isSyncing)

        whenever { settingsSyncRepo.sync(isForced = true) }.thenReturn(Result.success(Unit))
        sut.onSyncClick()

        assertFalse(sut.uiState.value.isSyncFailed)
    }

    @Test
    fun `removing the wallet asks first and wipes only on confirm`() = test {
        whenever(walletRepo.wipe()).thenReturn(Result.success(Unit))

        sut.onRemoveClick()
        assertTrue(sut.uiState.value.isRemoveDialogVisible)
        verify(walletRepo, never()).wipe()

        sut.onRemoveConfirm()

        verify(walletRepo).wipe()
        assertFalse(sut.uiState.value.isRemoveDialogVisible)
        assertFalse(sut.uiState.value.isRemoving)
        assertFalse(sut.uiState.value.isRemoveFailed)
    }

    @Test
    fun `a failed removal stays on settings and shows the failure`() = test {
        whenever(walletRepo.wipe()).thenReturn(Result.failure(SparkError.WipeFailed("dir")))

        sut.onRemoveClick()
        sut.onRemoveConfirm()

        assertTrue(sut.uiState.value.isRemoveFailed)
        assertFalse(sut.uiState.value.isRemoving)
    }

    @Test
    fun `removing the wallet tells the paired phone before the wipe takes the link`() = test {
        whenever(walletRepo.wipe()).thenReturn(Result.success(Unit))

        sut.onRemoveConfirm()

        inOrder(phoneLinkRepo, walletRepo) {
            verify(phoneLinkRepo).unpair()
            verify(walletRepo).wipe()
        }
    }

    @Test
    fun `the row shows the paired phone and unpairs only on confirm`() = test {
        linkRecord.update { LinkRecord("0102030405060708", "aa", "node", "Pixel 9", pairedAtMs = 1) }
        assertEquals("Pixel 9", sut.uiState.value.pairedPhone)

        sut.onUnpairClick()
        assertTrue(sut.uiState.value.isUnpairDialogVisible)
        verify(phoneLinkRepo, never()).unpair()

        sut.onUnpairConfirm()

        verify(phoneLinkRepo).unpair()
        assertFalse(sut.uiState.value.isUnpairDialogVisible)
        assertFalse(sut.uiState.value.isUnpairFailed)
    }

    @Test
    fun `an unpair that fails shows the failure until the next try`() = test {
        linkRecord.update { LinkRecord("0102030405060708", "aa", "node", "Pixel 9", pairedAtMs = 1) }
        whenever { phoneLinkRepo.unpair() }.thenReturn(Result.failure(IllegalStateException("no store")))
        sut.onUnpairClick()

        sut.onUnpairConfirm()

        assertTrue(sut.uiState.value.isUnpairFailed)
        assertFalse(sut.uiState.value.isUnpairing)

        sut.onUnpairClick()
        assertFalse(sut.uiState.value.isUnpairFailed)
    }

    @Test
    fun `an unpair failure goes once the pairing ends some other way`() = test {
        linkRecord.update { LinkRecord("0102030405060708", "aa", "node", "Pixel 9", pairedAtMs = 1) }
        whenever { phoneLinkRepo.unpair() }.thenReturn(Result.failure(IllegalStateException("no store")))
        sut.onUnpairConfirm()
        assertTrue(sut.uiState.value.isUnpairFailed)

        linkRecord.update { null }

        assertNull(sut.uiState.value.pairedPhone)
        assertFalse(sut.uiState.value.isUnpairFailed)
    }
}
