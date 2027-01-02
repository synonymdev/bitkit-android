package to.bitkit.services.paykit

import com.synonym.paykit.AccountLoss
import com.synonym.paykit.AccountLossReason
import com.synonym.paykit.NativeWallet
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.services.paykit.PaykitAccountLoss.State
import to.bitkit.test.BaseUnitTest
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PaykitAccountLossTest : BaseUnitTest() {
    @get:Rule
    val folder = TemporaryFolder()

    private val loss = loss()
    private var writeFailure: Exception? = null
    private val sut by lazy { create() }

    @Test
    fun `a read tells how the account stands, but one from before a start ended doesn't count`() {
        sut.found(State.Lost(loss), sut.version)
        assertEquals(State.Lost(loss), sut.state.value)

        val before = sut.version
        val begun = assertNotNull(sut.begin())
        sut.found(State.None, sut.version)
        assertEquals<State>(State.Running(loss), sut.state.value)

        sut.ended(begun, State.None)
        sut.found(State.Lost(loss), before)
        assertEquals(State.None, sut.state.value)

        sut.found(State.Lost(loss), sut.version)
        sut.found(State.None, sut.version)
        assertEquals(State.None, sut.state.value)
    }

    @Test
    fun `one start runs at a time, and only for an account lost here`() {
        assertNull(sut.begin())

        sut.found(State.Lost(loss), sut.version)
        val begun = assertNotNull(sut.begin())
        assertNull(sut.begin())

        sut.ended(begun, State.Lost(loss))
        assertEquals(State.Running(loss), sut.begin())
    }

    @Test
    fun `a loss Paykit refused to end here stays with ring until a read finds another state`() {
        sut.found(State.Lost(loss), sut.version)
        val refused = State.InRing(loss, isRefused = true)
        sut.ended(assertNotNull(sut.begin()), refused)

        // Also as Ring comes to this phone and goes.
        for (found in listOf(State.Lost(loss), State.InRing(loss), State.Lost(loss))) {
            sut.found(found, sut.version)
            assertEquals<State>(refused, sut.state.value)
            assertNull(sut.begin())
        }

        val newer = loss(generation = 2uL)
        sut.found(State.Lost(newer), sut.version)
        assertEquals<State>(State.Lost(newer), sut.state.value)
    }

    @Test
    fun `what ring on this phone was to start again is offered here once ring is gone`() {
        sut.found(State.InRing(loss), sut.version)
        assertNull(sut.begin())
        assertTrue(sut.found(State.Lost(loss), sut.version))
        assertEquals<State>(State.Lost(loss), sut.offered.value)

        sut.reset()
        sut.signerFound(State.InRing(null), sut.version)
        sut.signerFound(State.Lost(null), sut.version)
        assertEquals<State>(State.Lost(null), sut.offered.value)
        assertNotNull(sut.begin())
    }

    @Test
    fun `a signer that stopped can be started again, though nothing is lost, until it signs again`() = test {
        sut.signerFound(State.Lost(null), sut.version)
        sut.found(State.None, sut.version)
        assertEquals(State.None, sut.state.value)
        assertEquals<State>(State.Lost(null), sut.offered.value)
        assertFalse(sut.asksUser())

        // A start that failed leaves it as it was.
        val failed = assertNotNull(sut.begin())
        assertEquals<State>(failed, sut.offered.value)
        assertNull(failed.loss)
        assertTrue(sut.ended(failed, failed.before, hasFailed = true))
        assertEquals(State.None, sut.state.value)
        assertEquals<State>(State.Lost(null), sut.offered.value)

        val before = sut.version
        sut.ended(assertNotNull(sut.begin()), State.None)
        sut.signerFound(State.Lost(null), before)
        assertEquals(State.None, sut.offered.value, "It stopped before the start")

        sut.signerFound(State.Lost(null), sut.version)
        sut.signerFound(State.None, sut.version)
        assertEquals(State.None, sut.offered.value)
        assertNull(sut.begin())
    }

    @Test
    fun `a stopped signer that can't be started again here leaves an account that wasn't lost as it is`() {
        sut.signerFound(State.Lost(null), sut.version)

        val refused = State.InRing(null, isRefused = true)
        assertTrue(sut.ended(assertNotNull(sut.begin()), refused))

        assertEquals(State.None, sut.state.value)
        assertEquals<State>(refused, sut.offered.value)
        assertNull(sut.begin())

        // It still doesn't sign, and Paykit already refused to start it again here.
        sut.signerFound(State.Lost(null), sut.version)
        assertEquals<State>(refused, sut.offered.value)
        assertNull(sut.begin())

        sut.signerFound(State.None, sut.version)
        assertEquals(State.None, sut.offered.value)
        sut.signerFound(State.Lost(null), sut.version)
        assertEquals<State>(State.Lost(null), sut.offered.value, "It signed in between")
    }

    @Test
    fun `that another app signs ends a signer's state, but not a start that was refused here for that`() {
        for (found in listOf(State.Lost(null), State.InRing(null))) {
            sut.signerFound(found, sut.version)
            sut.signedElsewhere(sut.version, keepsRefused = false)
            assertEquals(State.None, sut.offered.value, "$found")
        }

        sut.signerFound(State.Lost(null), sut.version)
        val refused = State.InRing(null, isRefused = true)
        sut.ended(assertNotNull(sut.begin()), refused)
        sut.signedElsewhere(sut.version, keepsRefused = true)
        assertEquals<State>(refused, sut.offered.value)

        sut.signerFound(State.None, sut.version)
        assertEquals(State.None, sut.offered.value)
    }

    @Test
    fun `a lost account is offered before a signer that stopped, which goes with the sign-in too`() {
        sut.signerFound(State.InRing(null), sut.version)
        assertEquals<State>(State.InRing(null), sut.offered.value)
        assertNull(sut.begin())

        sut.found(State.Lost(loss), sut.version)
        assertEquals<State>(State.Lost(loss), sut.offered.value)
        assertEquals(State.Running(loss), sut.begin())

        sut.reset()
        assertEquals(State.None, sut.offered.value)
    }

    @Test
    fun `a sign-in that ends takes the loss with it, also while a start runs`() {
        sut.found(State.Lost(loss), sut.version)
        val begun = assertNotNull(sut.begin())

        sut.reset()
        assertEquals(State.None, sut.state.value)
        sut.ended(begun, State.Lost(loss))
        assertEquals(State.None, sut.state.value)
    }

    @Test
    fun `the user is asked once for each loss, also after a restart, whoever has to start it again`() = test {
        assertFalse(sut.asksUser())

        sut.found(State.Lost(loss), sut.version)
        assertTrue(sut.asksUser())
        sut.onUserAsked()
        assertFalse(sut.asksUser())

        val restarted = create()
        restarted.found(State.InRing(loss.copy(reason = AccountLossReason.DATA_CONTRADICTS)), restarted.version)
        assertFalse(restarted.asksUser())
        restarted.found(State.InRing(loss(generation = 2uL)), restarted.version)
        assertTrue(restarted.asksUser())
        restarted.found(State.Lost(loss(origin = "https://other.example")), restarted.version)
        assertTrue(restarted.asksUser())
    }

    @Test
    fun `where the file can't be read or written the user is still asked, once until the next launch`() = test {
        val file = File(folder.root, "account-loss-asked.json").apply { writeText("") }
        writeFailure = IllegalStateException("deleted store")
        sut.found(State.Lost(loss), sut.version)
        assertTrue(sut.asksUser())

        sut.onUserAsked()
        assertFalse(sut.asksUser())
        sut.found(State.Lost(loss(generation = 2uL)), sut.version)
        assertTrue(sut.asksUser(), "Another loss")

        writeFailure = null
        val restarted = create()
        restarted.found(State.Lost(loss), restarted.version)
        assertTrue(restarted.asksUser())
        restarted.onUserAsked()
        assertTrue(file.length() > 0, "The file is written anew")
        val later = create()
        later.found(State.Lost(loss), later.version)
        assertFalse(later.asksUser())
    }

    @Test
    fun `nobody is asked for an account its server just doesn't know, nor while the start runs`() = test {
        sut.found(State.Lost(null), sut.version)
        assertFalse(sut.asksUser())
        sut.onUserAsked()

        sut.found(State.Lost(loss), sut.version)
        assertTrue(sut.asksUser())
        sut.begin()
        assertFalse(sut.asksUser())
    }

    @Test
    fun `the records count as reconciled for the account's present generation only, also after a restart`() = test {
        val wallet = mock<NativeWallet> { onBlocking { appId() } doReturn byteArrayOf(1, 2) }
        assertFalse(sut.isReconciled(wallet, 2uL))
        sut.onReconciled(wallet, 2uL)

        val restarted = create()
        assertTrue(restarted.isReconciled(wallet, 2uL))
        assertFalse(restarted.isReconciled(wallet, 3uL))
        restarted.onReconciled(wallet, PaykitAccountLoss.FIRST_GENERATION)
        assertFalse(restarted.isReconciled(wallet, PaykitAccountLoss.FIRST_GENERATION))
        assertTrue(restarted.isReconciled(wallet, 2uL))
    }

    private fun create(): PaykitAccountLoss {
        val store = mock<PaykitWalletStore> {
            on { file(any()) } doAnswer { File(folder.root, it.getArgument<String>(0)) }
            on { writeFile(any()) } doAnswer { call ->
                writeFailure?.let { throw it }
                call.getArgument<() -> Unit>(0)()
            }
            on { withFiles<Any?>(any()) } doAnswer { it.getArgument<() -> Any?>(0)() }
        }
        return PaykitAccountLoss(store, testDispatcher)
    }

    private fun loss(origin: String = "https://dispatch.example", generation: ULong = 1uL) =
        AccountLoss(origin, generation, AccountLossReason.DATA_LOST)
}
