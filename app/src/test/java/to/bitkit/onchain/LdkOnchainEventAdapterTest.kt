package to.bitkit.onchain

import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.TransactionDetails
import org.lightningdevkit.ldknode.TxOutput
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.domain.commands.NotifyPaymentReceived
import to.bitkit.domain.commands.NotifyPaymentReceivedHandler
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.NewTransactionSheetDirection
import to.bitkit.models.NewTransactionSheetType
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.PrivatePaykitRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals

class LdkOnchainEventAdapterTest : BaseUnitTest() {
    private companion object {
        const val TXID = "aa"
    }

    /** What the adapter did, in order. */
    private val steps = mutableListOf<String>()
    private var isShown = true
    private var isClaimedHere = true
    private val commands = mutableListOf<NotifyPaymentReceived.Command.Onchain>()

    private val activityRepo = mock<ActivityRepo>()
    private val walletRepo = mock<WalletRepo>()
    private val privatePaykitRepo = mock<PrivatePaykitRepo>()
    private val handler = mock<NotifyPaymentReceivedHandler>()
    private val sut = LdkOnchainEventAdapter(activityRepo, walletRepo, privatePaykitRepo, handler) { command ->
        commands += command
        steps += "check"
        sheet(command).takeIf { isShown }
    }
    private val effects = OnchainEventEffects(
        listed = { transactions -> steps += "listed $transactions" },
        unlisted = { steps += "unlisted $it" },
        notice = { steps += "notice $it" },
        activitiesChanged = { steps += "changed $it" },
        incomingApplied = { steps += "incoming" },
    )

    @Before
    fun setUp() = runBlocking<Unit> {
        whenever(activityRepo.handleOnchainTransactionConfirmed(any(), any())).doSuspendableAnswer { step("confirmed") }
        whenever(activityRepo.handleOnchainTransactionReplaced(any(), any())).doSuspendableAnswer { step("replaced") }
        whenever(activityRepo.handleOnchainTransactionReorged(any())).doSuspendableAnswer { step("reorged") }
        whenever(activityRepo.handleOnchainTransactionEvicted(any())).doSuspendableAnswer { step("evicted") }
        whenever(activityRepo.isLocalRbfBoost(any())).thenReturn(false)
        whenever(activityRepo.isReceivedTransaction(any())).thenReturn(false)
        whenever(activityRepo.wasTransactionReplaced(any())).thenReturn(false)
        whenever(walletRepo.syncBalances()).doSuspendableAnswer { step("balance") }
        whenever(privatePaykitRepo.handleOnchainActivity(any())).doSuspendableAnswer {
            step("paykit")
            Result.success(Unit)
        }
        whenever(handler.present(any(), any(), any())).doSuspendableAnswer {
            if (isClaimedHere) it.getArgument<() -> Unit>(2).invoke()
            step("marked")
            isClaimedHere
        }
    }

    @Test
    fun `a received payment is told and marked before it is listed`() = test {
        sut.handle(received(), effects)

        assertEquals(
            listOf(
                "check",
                "notice ${OnchainEventNotice.Received(TXID, 1_000uL)}",
                "marked",
                "changed false",
                "listed ${listOf(listed(isConfirmed = false))}",
            ),
            steps,
        )
    }

    @Test
    fun `a received payment another part of the app told gets no notice`() = test {
        isClaimedHere = false

        sut.handle(received(), effects)

        assertEquals(
            listOf("check", "marked", "changed false", "listed ${listOf(listed(isConfirmed = false))}"),
            steps,
        )
    }

    @Test
    fun `a received payment that fails the checks is only listed`() = test {
        isShown = false

        sut.handle(received(), effects)

        assertEquals(listOf("check", "listed ${listOf(listed(isConfirmed = false))}"), steps)
    }

    @Test
    fun `a confirmed payment is written before the checks, which get its block`() = test {
        val event = Event.OnchainTransactionConfirmed(TXID, "hash", 100u, 50uL, details())

        sut.handle(event, effects)

        assertEquals(
            listOf(
                "confirmed",
                "check",
                "notice ${OnchainEventNotice.Received(TXID, 1_000uL)}",
                "marked",
                "changed false",
                "listed ${listOf(listed(isConfirmed = true))}",
            ),
            steps,
        )
        assertEquals(
            NotifyPaymentReceived.Command.Onchain(TXID, event.details, confirmationTime = 50uL, blockHeight = 100u),
            commands.single(),
        )
    }

    @Test
    fun `a replacement is told after the balance and private paykit, by its direction`() = test {
        val event = Event.OnchainTransactionReplaced(TXID, listOf("bb"))

        sut.handle(event, effects)
        assertEquals(
            listOf("replaced", "balance", "paykit", "notice ${OnchainEventNotice.SentReplaced(TXID)}"),
            steps,
        )

        steps.clear()
        whenever(activityRepo.isReceivedTransaction(TXID)).thenReturn(true)
        sut.handle(event, effects)
        assertEquals("notice ${OnchainEventNotice.ReceivedReplaced(TXID)}", steps.last())
    }

    @Test
    fun `a boost made here is not told as a replacement`() = test {
        val event = Event.OnchainTransactionReplaced(TXID, listOf("bb"))
        val quiet = listOf("replaced", "balance", "paykit")
        val boosted = mock<OnchainActivity> {
            on { isBoosted } doReturn true
            on { txType } doReturn PaymentType.SENT
        }
        whenever(activityRepo.getOnchainActivityByTxId(TXID)).thenReturn(boosted)
        sut.handle(event, effects)
        assertEquals(quiet, steps)

        // Recorded only while the balance syncs
        whenever(activityRepo.getOnchainActivityByTxId(TXID)).thenReturn(null)
        whenever(walletRepo.syncBalances()).doSuspendableAnswer {
            step("balance")
            whenever(activityRepo.isLocalRbfBoost(TXID)).thenReturn(true)
            Unit
        }
        steps.clear()
        sut.handle(event, effects)
        assertEquals(quiet, steps)
    }

    @Test
    fun `an evicted transaction is told as removed unless it was replaced`() = test {
        sut.handle(Event.OnchainTransactionEvicted(TXID), effects)
        assertEquals(listOf("evicted", "balance", "notice ${OnchainEventNotice.Removed(TXID)}"), steps)

        steps.clear()
        whenever(activityRepo.wasTransactionReplaced(TXID)).thenReturn(true)
        sut.handle(Event.OnchainTransactionEvicted(TXID), effects)
        assertEquals(listOf("evicted", "balance"), steps)
    }

    @Test
    fun `a reorged transaction is told without a balance sync, also when private paykit fails`() = test {
        whenever(privatePaykitRepo.handleOnchainActivity(any())).doSuspendableAnswer {
            step("paykit")
            Result.failure(IllegalStateException("offline"))
        }

        sut.handle(Event.OnchainTransactionReorged(TXID), effects)

        assertEquals(listOf("reorged", "paykit", "notice ${OnchainEventNotice.Unconfirmed(TXID)}"), steps)
    }

    @Test
    fun `another event of the node does nothing`() = test {
        sut.handle(Event.BalanceChanged(1uL, 1uL, 1uL, 1uL, 1uL, 1uL), effects)

        assertEquals(emptyList(), steps)
        verifyNoInteractions(walletRepo)
    }

    private fun step(name: String) {
        steps += name
    }

    private fun received() = Event.OnchainTransactionReceived(TXID, details())

    private fun details() = TransactionDetails(
        amountSats = 1_000L,
        inputs = emptyList(),
        outputs = listOf("first", null, "second").map { TxOutput("0014", null, it, 500L, 0u) },
    )

    private fun listed(isConfirmed: Boolean) =
        OnchainListedTransaction(TXID, isConfirmed, isHistory = false, outputAddresses = listOf("first", "second"))

    private fun sheet(command: NotifyPaymentReceived.Command.Onchain) = NewTransactionSheetDetails(
        type = NewTransactionSheetType.ONCHAIN,
        direction = NewTransactionSheetDirection.RECEIVED,
        paymentHashOrTxId = command.txid,
        sats = command.details.amountSats,
    )
}
