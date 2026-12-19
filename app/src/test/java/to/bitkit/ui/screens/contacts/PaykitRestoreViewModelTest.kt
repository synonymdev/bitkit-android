package to.bitkit.ui.screens.contacts

import com.synonym.paykit.BackupDevice
import com.synonym.paykit.HeldList
import com.synonym.paykit.ListVersion
import com.synonym.paykit.WalletReconciliation
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.services.paykit.PaykitWalletRestore
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitRestoreViewModelTest : BaseUnitTest() {
    private val walletService = mock<PaykitWalletService>()
    private val restore = mock<PaykitWalletRestore>()
    private val isDeviceNeeded = MutableStateFlow(false)
    private val isNamingKeyRefused = MutableStateFlow(false)
    private val hasConflict = MutableStateFlow(false)
    private val registrations = MutableStateFlow<List<ULong>>(emptyList())
    private val reconciliation = MutableStateFlow<WalletReconciliation?>(null)
    private val heldLists = MutableStateFlow<List<HeldList>>(emptyList())
    private val held = HeldList(byteArrayOf(1), byteArrayOf(2), ListVersion(1uL, 2uL), "msg")

    @Before
    fun setUp() {
        whenever(walletService.restoreDeviceNeeded).thenReturn(isDeviceNeeded)
        whenever(walletService.isBackupNamingKeyRefused).thenReturn(isNamingKeyRefused)
        whenever(walletService.hasOwnRecordConflict).thenReturn(hasConflict)
        whenever(restore.registrations).thenReturn(registrations)
        whenever(restore.reconciliation).thenReturn(reconciliation)
        whenever(restore.heldLists).thenReturn(heldLists)
    }

    @Test
    fun `the restore asks one question at a time, in the order it needs the answers`() = test {
        val sut = PaykitRestoreViewModel(walletService, restore)
        backgroundScope.launch { sut.uiState.collect {} }
        isDeviceNeeded.value = true
        registrations.value = listOf(7uL)
        reconciliation.value = WalletReconciliation(emptyList(), emptyList(), payerSkipped = true)
        heldLists.value = listOf(held)
        hasConflict.value = true
        advanceUntilIdle()
        assertEquals(PaykitRestoreQuestion.Device, sut.uiState.value.question)

        isDeviceNeeded.value = false
        advanceUntilIdle()
        assertEquals(PaykitRestoreQuestion.Registrations(listOf(7uL).toImmutableList()), sut.uiState.value.question)

        registrations.value = emptyList()
        advanceUntilIdle()
        val reconciled = PaykitRestoreQuestion.Reconciled(hasDoubtful = false, isPayerSkipped = true)
        assertEquals(reconciled, sut.uiState.value.question)

        reconciliation.value = null
        advanceUntilIdle()
        assertEquals(PaykitRestoreQuestion.Held(held), sut.uiState.value.question)

        sut.dismissHeldList(held)
        advanceUntilIdle()
        assertEquals(PaykitRestoreQuestion.OwnRecordConflict, sut.uiState.value.question)

        hasConflict.value = false
        advanceUntilIdle()
        assertNull(sut.uiState.value.question)
    }

    @Test
    fun `a backup the server can't verify can be set up as new or put off`() = test {
        val sut = PaykitRestoreViewModel(walletService, restore)
        backgroundScope.launch { sut.uiState.collect {} }
        isNamingKeyRefused.value = true
        advanceUntilIdle()
        assertEquals(PaykitRestoreQuestion.NamingKey, sut.uiState.value.question)

        sut.dismissNamingKey()
        advanceUntilIdle()
        assertNull(sut.uiState.value.question)

        sut.clearDismissals()
        advanceUntilIdle()
        assertEquals(PaykitRestoreQuestion.NamingKey, sut.uiState.value.question)

        sut.answerDevice(BackupDevice.UNACCOUNTED_FOR)
        verify(walletService).answerRestoreDevice(BackupDevice.UNACCOUNTED_FOR)
    }
}
