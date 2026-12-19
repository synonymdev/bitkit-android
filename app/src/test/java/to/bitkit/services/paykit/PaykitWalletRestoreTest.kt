package to.bitkit.services.paykit

import com.synonym.paykit.HeldList
import com.synonym.paykit.ListVersion
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.WalletReconciliation
import com.synonym.paykit.WalletRestoreState
import dagger.Lazy
import kotlinx.coroutines.Dispatchers
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull

class PaykitWalletRestoreTest : BaseUnitTest() {
    private val wallet = mock<NativeWallet>()
    private val requests = mock<PaykitWalletRequests>()
    private val report = WalletReconciliation(resolved = emptyList(), doubtful = emptyList(), payerSkipped = false)

    private val sut = PaykitWalletRestore(Lazy { requests }, { wallet }, Dispatchers.Unconfined)

    @Before
    fun setUp() {
        whenever { wallet.heldLists() }.thenReturn(emptyList())
    }

    private fun restoreState(reconciling: Boolean, registrations: List<ULong> = emptyList()) =
        WalletRestoreState(reconciling = reconciling, cursor = null, registrations = registrations, alarm = null)

    @Test
    fun `an open registrations question is asked before the reconciliation runs`() = test {
        whenever(wallet.restoreState()).thenReturn(restoreState(reconciling = true, registrations = listOf(7uL)))

        sut.afterReceive(wallet)

        assertEquals(listOf(7uL), sut.registrations.value)
        assertNull(sut.reconciliation.value)
        verifyBlocking(wallet, never()) { reconcile() }
    }

    @Test
    fun `a reconciling wallet is reconciled once and ends only when the report was seen`() = test {
        whenever(wallet.restoreState()).thenReturn(restoreState(reconciling = true))
        whenever(wallet.reconcile()).thenReturn(report)

        sut.afterReceive(wallet)
        sut.afterReceive(wallet)

        assertEquals(report, sut.reconciliation.value)
        verifyBlocking(wallet, times(1)) { reconcile() }
        verifyBlocking(requests) { handleOutcomes(emptyList(), wallet) }
        verifyBlocking(wallet, never()) { endConfirmedReconciliation() }

        sut.endReconciliation()

        assertNull(sut.reconciliation.value)
        verifyBlocking(wallet) { endConfirmedReconciliation() }
    }

    @Test
    fun `a reconciliation the wallet ended leaves no report up`() = test {
        whenever(wallet.restoreState()).thenReturn(restoreState(reconciling = true), restoreState(reconciling = false))
        whenever(wallet.reconcile()).thenReturn(report)

        sut.afterReceive(wallet)
        sut.afterReceive(wallet)

        assertNull(sut.reconciliation.value)
    }

    @Test
    fun `an answer marks the backup changed`() = test {
        var changes = 0
        val sut = PaykitWalletRestore(Lazy { requests }, { wallet }, Dispatchers.Unconfined) { changes++ }
        whenever(wallet.restoreState()).thenReturn(restoreState(reconciling = false))

        sut.confirmRegistrations(listOf(7uL))

        assertEquals(1, changes)
    }

    @Test
    fun `an answer marks the backup changed even when the read after it fails`() = test {
        var changes = 0
        val sut = PaykitWalletRestore(Lazy { requests }, { wallet }, Dispatchers.Unconfined) { changes++ }
        whenever(wallet.restoreState()).thenAnswer { throw AppError("offline") }

        assertFails { sut.refuseRegistrations(listOf(7uL)) }

        assertEquals(1, changes)
        verifyBlocking(wallet) { refuseRestoredRegistrations(listOf(7uL)) }
    }

    @Test
    fun `a read that ends after its wallet closed shows nothing`() = test {
        var current: NativeWallet? = wallet
        val sut = PaykitWalletRestore(Lazy { requests }, { current }, Dispatchers.Unconfined)
        whenever(wallet.restoreState()).thenAnswer {
            current = null
            restoreState(reconciling = true, registrations = listOf(7uL))
        }

        sut.afterReceive(wallet)

        assertEquals(emptyList(), sut.registrations.value)
    }

    @Test
    fun `confirming the registrations shown goes on to the reconciliation`() = test {
        whenever(wallet.restoreState()).thenReturn(
            restoreState(reconciling = true, registrations = listOf(7uL)),
            restoreState(reconciling = true),
        )
        whenever(wallet.reconcile()).thenReturn(report)
        sut.afterReceive(wallet)

        sut.confirmRegistrations(listOf(7uL))

        verifyBlocking(wallet) { confirmRestoredRegistrations(listOf(7uL)) }
        assertEquals(emptyList(), sut.registrations.value)
        assertEquals(report, sut.reconciliation.value)
    }

    @Test
    fun `a held list is confirmed only as shown, then read again`() = test {
        val held = HeldList(byteArrayOf(1), byteArrayOf(2), ListVersion(1uL, 2uL), "msg")
        whenever(wallet.heldLists()).thenReturn(listOf(held), emptyList())
        whenever(wallet.restoreState()).thenReturn(restoreState(reconciling = false))
        sut.afterReceive(wallet)
        assertEquals(listOf(held), sut.heldLists.value)

        sut.confirmHeldList(held)

        verifyBlocking(wallet) { confirmHeldList(held) }
        assertEquals(emptyList(), sut.heldLists.value)
    }

    @Test
    fun `a confirmed held list marks the backup changed even when the read after it fails`() = test {
        var changes = 0
        val sut = PaykitWalletRestore(Lazy { requests }, { wallet }, Dispatchers.Unconfined) { changes++ }
        val held = HeldList(byteArrayOf(1), byteArrayOf(2), ListVersion(1uL, 2uL), "msg")
        whenever(wallet.heldLists()).thenAnswer { throw AppError("offline") }

        assertFails { sut.confirmHeldList(held) }

        assertEquals(1, changes)
    }

    @Test
    fun `a wallet that is not reconciling asks nothing`() = test {
        whenever(wallet.restoreState()).thenReturn(restoreState(reconciling = false))

        sut.afterReceive(wallet)

        assertNull(sut.reconciliation.value)
        verifyBlocking(wallet, never()) { reconcile() }
        verifyBlocking(requests, never()) { handleOutcomes(any(), any()) }
    }
}
