package to.bitkit.services

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityException
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.OnchainEventTransaction
import com.synonym.bitkitcore.OnchainWalletEvent
import com.synonym.bitkitcore.OnchainWalletEventKind
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.TransactionDetails
import com.synonym.bitkitcore.TxInput
import com.synonym.bitkitcore.TxOutput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.MockedStatic
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.async.ServiceQueue
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.ext.create
import to.bitkit.ext.scopedActivityId
import to.bitkit.models.WalletScope
import to.bitkit.test.BaseUnitTest
import javax.inject.Provider
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The app's part of the calls the on-chain event pump makes, with bitkit-core's database stood in for. */
class ActivityServiceOnchainEventsTest : BaseUnitTest() {
    private companion object {
        val TEST_TIMEOUT = 20.seconds
        const val TXID = "00112233"
        const val TXID_BYTES_REVERSED = "33221100"
        const val OTHER_TXID = "44556677"
        const val GONE_TXID = "8899aabb"
        val LONG_TXID = "ab".repeat(32)
        const val HARDWARE_WALLET = "hardware"
    }

    private val binding = Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")
    private val cache = mock<CacheStore>()
    private val lightning = mock<LightningService>()
    private val sut by lazy {
        ActivityService(
            mock(),
            cache,
            lightning,
            Provider { mock() },
        )
    }

    /** The activities in the database, by id. */
    private val saved = mutableMapOf<String, OnchainActivity>()
    private val applied = mutableListOf<List<OnchainWalletEvent>>()
    private val deleted = mutableListOf<String>()
    private val seen = mutableListOf<String>()

    /** The transaction-details rows in the database, and the lists written to it. */
    private val details = mutableListOf<TransactionDetails>()
    private val detailWrites = mutableListOf<List<TransactionDetails>>()
    private val detailDeletes = mutableListOf<String>()

    private fun coreTest(
        cached: AppCacheData = AppCacheData(),
        block: suspend CoroutineScope.() -> Unit,
    ) = runTest(testDispatcher, timeout = TEST_TIMEOUT) {
        whenever(cache.data).thenReturn(flowOf(cached))
        // A static stand-in counts on the thread that made it, and the service calls bitkit-core on this queue
        ServiceQueue.CORE.background {
            mockStatic(binding).use { native ->
                stub(native)
                block()
            }
        }
    }

    private fun stub(native: MockedStatic<*>) {
        val apply = binding.getMethod("applyOnchainWalletEvents", String::class.java, List::class.java)
        val getByTx = binding.getMethod("getActivityByTxId", String::class.java, String::class.java)
        val delete = binding.getMethod("deleteActivityById", String::class.java, String::class.java)
        val update = binding.getMethod("updateActivity", String::class.java, Activity::class.java)
        val preserve = binding.getMethod("upsertOnchainActivityPreservingFeeRate", OnchainActivity::class.java)
        val markSeen = binding.methods.single { it.name.startsWith("markActivityAsSeen") }
        native.`when`<Any?> { apply.invoke(null, anyString(), any<List<OnchainWalletEvent>>()) }.thenAnswer {
            applied += it.getArgument<List<OnchainWalletEvent>>(1)
            emptyList<String>()
        }
        native.`when`<Any?> { getByTx.invoke(null, anyString(), anyString()) }.thenAnswer { call ->
            saved.values.firstOrNull { it.walletId == call.getArgument(0) && it.txId == call.getArgument(1) }
        }
        native.`when`<Any?> { delete.invoke(null, anyString(), anyString()) }.thenAnswer {
            deleted += it.getArgument<String>(1)
            saved.remove(it.getArgument<String>(1)) != null
        }
        native.`when`<Any?> { update.invoke(null, anyString(), any<Activity>()) }.thenAnswer {
            saved[it.getArgument(0)] = (it.getArgument<Activity>(1) as Activity.Onchain).v1
            Unit
        }
        native.`when`<Any?> { preserve.invoke(null, any<OnchainActivity>()) }.thenAnswer {
            val activity = it.getArgument<OnchainActivity>(0)
            saved[activity.id] = activity
            Unit
        }
        native.`when`<Any?> { markSeen.invoke(null, anyString(), anyString(), anyLong()) }.thenAnswer {
            val id = it.getArgument<String>(1)
            // As bitkit-core: an id that is not there is an error
            if (id !in saved) throw ActivityException.DataException("No activity found with given ID")
            seen += id
            Unit
        }
        val getDetails = binding.getMethod("getTransactionDetails", String::class.java, String::class.java)
        val upsertDetails = binding.getMethod("upsertTransactionDetails", List::class.java)
        native.`when`<Any?> { getDetails.invoke(null, anyString(), anyString()) }.thenAnswer { call ->
            details.firstOrNull { it.walletId == call.getArgument(0) && it.txId == call.getArgument(1) }
        }
        val deleteDetails = binding.getMethod("deleteTransactionDetails", String::class.java, String::class.java)
        native.`when`<Any?> { deleteDetails.invoke(null, anyString(), anyString()) }.thenAnswer {
            detailDeletes += it.getArgument<String>(1)
            true
        }
        native.`when`<Any?> { upsertDetails.invoke(null, any<List<TransactionDetails>>()) }.thenAnswer {
            detailWrites += it.getArgument<List<TransactionDetails>>(0)
            Unit
        }
    }

    private fun activity(
        txid: String,
        id: String = txid,
        txType: PaymentType = PaymentType.RECEIVED,
        walletId: String = WalletScope.default,
        isTransfer: Boolean = false,
        channelId: String? = null,
    ) = OnchainActivity.create(
        walletId = walletId,
        id = id,
        txType = txType,
        txId = txid,
        value = 1_000uL,
        fee = 0uL,
        address = "address",
        timestamp = 1uL,
        isTransfer = isTransfer,
        channelId = channelId,
        contact = "contact",
    ).also { saved[id] = it }

    private fun received(txid: String, id: ULong = 1uL) = OnchainWalletEvent(
        id = id,
        txid = txid,
        own = false,
        history = false,
        kind = OnchainWalletEventKind.Received(
            OnchainEventTransaction(
                amountSats = 1_000,
                feeSats = null,
                feeRate = null,
                address = "address",
                firstSeen = 1uL,
                inputs = emptyList(),
                outputs = emptyList(),
            ),
        ),
    )

    private fun evicted(txid: String) =
        OnchainWalletEvent(id = 9uL, txid = txid, own = false, history = false, kind = OnchainWalletEventKind.Evicted)

    @Test
    fun `events go to bitkit-core in one call and nothing is deleted without a list of deleted activities`() =
        coreTest {
            val events = listOf(received(TXID), received(OTHER_TXID, id = 2uL))

            sut.applyOnchainWalletEvents(events)

            assertEquals(listOf(events), applied)
            assertEquals(emptyList(), deleted)
        }

    @Test
    fun `an activity the user deleted is deleted again, under the id bitkit-core gives it`() = coreTest(
        AppCacheData(
            deletedActivities = listOf(
                // As ldk-node named the payment: the txid with its bytes in reverse
                scopedActivityId(WalletScope.default, TXID_BYTES_REVERSED),
                OTHER_TXID,
            ),
        ),
    ) {
        sut.applyOnchainWalletEvents(listOf(received(TXID), received(OTHER_TXID, id = 2uL), received("89ab", 3uL)))

        assertEquals(listOf(TXID, OTHER_TXID), deleted)
    }

    @Test
    fun `an event that lists no transaction deletes nothing`() = coreTest(
        AppCacheData(deletedActivities = listOf(TXID)),
    ) {
        sut.applyOnchainWalletEvents(listOf(evicted(TXID)))
        sut.applyOnchainWalletEvents(emptyList())

        assertEquals(emptyList(), deleted)
    }

    @Test
    fun `a deleted activity of another wallet does not delete this wallet's`() = coreTest(
        AppCacheData(deletedActivities = listOf(scopedActivityId(HARDWARE_WALLET, TXID))),
    ) {
        sut.applyOnchainWalletEvents(listOf(received(TXID)))

        assertEquals(emptyList(), deleted)
    }

    @Test
    fun `activities are read by txid whatever their id`() = coreTest {
        val released = activity(TXID, id = TXID_BYTES_REVERSED)
        activity(OTHER_TXID, walletId = HARDWARE_WALLET)

        assertEquals(mapOf(TXID to released), sut.onchainActivitiesByTxId(listOf(TXID, TXID, OTHER_TXID, "none")))
    }

    @Test
    fun `an incoming payment is marked as a transfer once and keeps the rest`() = coreTest {
        val payment = activity(TXID, id = TXID_BYTES_REVERSED)
        val closed = activity(OTHER_TXID)
        val sent = activity("sent", txType = PaymentType.SENT)
        val marked = activity("marked", isTransfer = true, channelId = "own-channel")

        sut.markOnchainTransfers(mapOf(TXID to null, OTHER_TXID to "channel", "sent" to null, "marked" to "channel"))

        assertEquals(payment.copy(isTransfer = true), saved[TXID_BYTES_REVERSED])
        assertEquals(closed.copy(isTransfer = true, channelId = "channel"), saved[OTHER_TXID])
        assertEquals(sent, saved["sent"])
        assertEquals(marked, saved["marked"])
    }

    @Test
    fun `an activity is hidden as an evicted one is and keeps the rest`() = coreTest {
        val unlisted = activity(TXID, id = TXID_BYTES_REVERSED)

        assertEquals(listOf(TXID), sut.markOnchainActivitiesRemoved(listOf(unlisted)))

        val hidden = saved.getValue(TXID_BYTES_REVERSED)
        assertFalse(hidden.doesExist)
        assertEquals(unlisted, hidden.copy(doesExist = true, updatedAt = unlisted.updatedAt))
    }

    @Test
    fun `an activity that changed since it was read is not hidden`() = coreTest {
        val read = activity(TXID)
        saved[TXID] = read.copy(confirmed = true)
        val gone = activity(OTHER_TXID)
        saved.remove(OTHER_TXID)

        assertEquals(emptyList(), sut.markOnchainActivitiesRemoved(listOf(read, gone)))

        assertTrue(saved.getValue(TXID).doesExist)
    }

    @Test
    fun `activities are marked as seen under their own ids`() = coreTest {
        sut.markOnchainActivitiesSeen(listOf(activity(TXID, id = TXID_BYTES_REVERSED), activity(OTHER_TXID)))

        assertEquals(listOf(TXID_BYTES_REVERSED, OTHER_TXID), seen)
    }

    @Test
    fun `an activity that is gone is left out and the others are marked as seen`() = coreTest {
        val activities = listOf(activity(TXID), activity(GONE_TXID), activity(OTHER_TXID))
        saved.remove(GONE_TXID)

        val marked = sut.markOnchainActivitiesSeen(activities)

        assertEquals(setOf(TXID, OTHER_TXID), marked)
        assertEquals(listOf(TXID, OTHER_TXID), seen)
    }

    @Test
    fun `the details of an event's transaction are written again as they are stored`() = coreTest {
        val stored = TransactionDetails(WalletScope.default, TXID, 5_000, emptyList(), emptyList())
        details += stored
        details += stored.copy(walletId = HARDWARE_WALLET, amountSats = 1)

        sut.rewriteOnchainEventDetails(received(TXID))
        sut.rewriteOnchainEventDetails(evicted(TXID))

        assertEquals(listOf(listOf(stored), listOf(stored)), detailWrites)
        assertEquals(emptyList(), detailDeletes)
    }

    @Test
    fun `details that are not stored are written from the event and deleted again`() = coreTest {
        sut.rewriteOnchainEventDetails(received(TXID))
        sut.rewriteOnchainEventDetails(evicted(OTHER_TXID))

        val written = listOf(
            TransactionDetails(WalletScope.default, TXID, 1_000, emptyList(), emptyList()),
            TransactionDetails(WalletScope.default, OTHER_TXID, 0, emptyList(), emptyList()),
        )
        assertEquals(written.map { listOf(it) }, detailWrites)
        assertEquals(listOf(TXID, OTHER_TXID), detailDeletes)
    }

    @Test
    fun `stored details without inputs and outputs are read as they are, and no node is asked`() = coreTest {
        val empty = TransactionDetails(WalletScope.default, LONG_TXID, 0, emptyList(), emptyList())
        details += empty

        assertEquals(empty, sut.getTransactionDetails(LONG_TXID))

        verifyNoInteractions(lightning)
    }

    @Test
    fun `a stored transaction tells the number of each output`() = coreTest {
        val input = TxInput(OTHER_TXID, 3u, "", emptyList(), 0u)
        val outputs = listOf(1u, 0u).map { TxOutput("0014", "v0_p2wpkh", "address $it", 1_000, it) }
        details += TransactionDetails(WalletScope.default, LONG_TXID, 1_000, listOf(input), outputs)

        val stored = sut.storedOnchainTransaction(LONG_TXID)

        assertEquals(listOf("address 1" to 1u, "address 0" to 0u), stored?.outputs?.map { it.address to it.vout })
    }

    @Test
    fun `stored details of a transaction are not fetched again`() = coreTest {
        val output = TxOutput("0014", "v0_p2wpkh", "address", 1_000, 0u)
        val stored = TransactionDetails(WalletScope.default, LONG_TXID, 1_000, emptyList(), listOf(output))
        details += stored

        assertEquals(stored, sut.getTransactionDetails(LONG_TXID))

        verifyNoInteractions(lightning)
    }
}
