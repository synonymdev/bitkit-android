package to.bitkit.services

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import org.junit.Test
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.async.ServiceQueue
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.PrivatePaykitCacheData
import to.bitkit.data.PrivatePaykitCacheStore
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.ext.create
import to.bitkit.ext.scopedActivityId
import to.bitkit.models.WalletScope
import to.bitkit.repositories.PaykitPaymentRequestRepo
import to.bitkit.repositories.PaykitReceivedPaymentContacts
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.PrivatePaykitContactResolver
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.utils.RbfOriginalConfirmed
import javax.inject.Provider
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ActivityServiceRbfTest : BaseUnitTest() {
    private val binding = Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")
    private val recovery = connectionRecoveryFixture(mock())
    private val receiptCache = mock<PrivatePaykitCacheStore>()
    private val reservations = mock<PrivatePaykitAddressReservationRepo>()
    private val requests = mock<PaykitPaymentRequestRepo>()
    private val resolver by lazy {
        PrivatePaykitContactResolver(
            testDispatcher,
            receiptCache,
            Provider { reservations },
            Provider { requests },
            ProfileRemovalStore.inMemoryForTesting(),
            Provider { recovery },
        )
    }

    private suspend fun prepareReceipt() {
        whenever(receiptCache.data).thenReturn(flowOf(PrivatePaykitCacheData()))
        whenever(requests.receivedPaymentContacts).thenReturn(PaykitReceivedPaymentContacts.Empty)
        whenever(reservations.receiptAssignments()).thenReturn(
            PrivatePaykitAddressReservationRepo.ReceiptAssignments(emptyList(), 0L),
        )
    }

    private val cache = mock<CacheStore>()
    private val lightning = mock<LightningService>()
    private val sut by lazy { ActivityService(mock(), cache, lightning, mock(), mock(), mock(), Provider { resolver }) }
    private val genericWrites = mutableListOf<String>()

    @Test
    fun `recordRbfBoost calls the atomic core API with the requested wallet and rate`() = test {
        val record = binding.methods.single { it.name.startsWith("recordRbfBoost") }
        ServiceQueue.CORE.background {
            mockStatic(binding).use { native ->
                sut.recordRbfBoost("payment-a", "b", 25uL, "trezor:test")
                native.verify { record.invoke(null, "trezor:test", "payment-a", "b", 25L) }
            }
        }
    }

    @Test
    fun `publication keeps the recorded replacement fee rate`() = test {
        whenever(cache.data).thenReturn(flowOf(AppCacheData()))
        withActivities { saved, _ ->
            saved["b"] = saved.getValue("b").copy(feeRate = 25uL)
            val result = sut.publishRbfBoost("a", "b").v1
            assertEquals(25uL, result.feeRate)
            assertEquals(25uL, saved.getValue("b").feeRate)
            assertEquals(1uL, saved.getValue("a").feeRate)
            assertEquals(emptyList(), genericWrites)
        }
    }

    @Test
    fun `external replacement keeps the recorded replacement fee rate`() = test {
        whenever(cache.data).thenReturn(flowOf(AppCacheData()))
        withActivities { saved, _ ->
            saved["b"] = saved.getValue("b").copy(feeRate = 25uL)
            sut.handleOnchainTransactionReplaced("a", listOf("b"))
            assertEquals(25uL, saved.getValue("b").feeRate)
            assertTrue(saved.getValue("b").isBoosted)
            assertFalse(saved.getValue("a").doesExist)
            assertEquals(emptyList(), genericWrites)
        }
    }

    @Test
    fun `payment sync merges an existing transaction without overwriting its fee rate`() = test {
        whenever(cache.data).thenReturn(flowOf(AppCacheData()))
        withActivities { saved, _ ->
            saved["b"] = saved.getValue("b").copy(feeRate = 25uL)
            sut.syncLdkNodePaymentsToActivities({ listOf(payment("b")) })
            assertTrue(saved.getValue("b").confirmed)
            assertEquals(25uL, saved.getValue("b").feeRate)
            assertEquals(422uL, saved.getValue("b").fee)
            assertEquals(emptyList(), genericWrites)
        }
    }

    @Test
    fun `reorg and eviction keep the recorded fee rate`() = test {
        withActivities { saved, _ ->
            saved["b"] = saved.getValue("b").copy(feeRate = 25uL, confirmed = true)
            sut.handleOnchainTransactionReorged("b")
            assertFalse(saved.getValue("b").confirmed)
            sut.handleOnchainTransactionEvicted("b")
            assertFalse(saved.getValue("b").doesExist)
            assertEquals(25uL, saved.getValue("b").feeRate)
            assertEquals(emptyList(), genericWrites)
        }
    }

    @Test
    fun `publication rereads fresh metadata after suspension and preserves real transaction fees`() = test {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        whenever(cache.data).thenReturn(
            flow {
                entered.complete(Unit)
                resume.await()
                emit(AppCacheData())
            }
        )
        withActivities { saved, tags ->
            val publishing = async { sut.publishRbfBoost("a", "b") }
            entered.await()
            assertFalse(saved.getValue("b").isBoosted)
            assertTrue(saved.getValue("a").doesExist)
            saved["a"] = saved.getValue("a").copy(contact = "fresh-original")
            saved["b"] = saved.getValue("b").copy(contact = "fresh-recipient")
            val result = publishing.also { resume.complete(Unit) }.await().v1
            assertEquals("payment-b", result.id)
            assertEquals("b", result.txId)
            assertEquals(422uL, result.fee)
            assertEquals("fresh-recipient", result.contact)
            assertEquals(141uL, saved.getValue("a").fee)
            assertFalse(saved.getValue("a").doesExist)
            assertTrue(result.isBoosted)
            assertEquals(listOf("a"), result.boostTxIds)
            assertEquals(setOf("original-tag", "replacement-tag"), tags.getValue("payment-b"))
            verify(lightning, never()).sync()
        }
    }

    @Test
    fun `wallet replacement drains held RBF publication without retiring original metadata`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(cache.data).thenReturn(
            flow {
                entered.complete(Unit)
                release.await()
                emit(AppCacheData())
            }
        )
        withActivities { saved, _ ->
            val original = saved.getValue("a")
            val replacement = saved.getValue("b")
            val publication = async { sut.publishRbfBoost("a", "b") }
            entered.await()
            var replaced = false
            val transition = launch(start = CoroutineStart.UNDISPATCHED) {
                recovery.withIdentityChange { replaced = true }
            }
            assertFalse(replaced)
            assertFalse(transition.isCompleted)
            release.complete(Unit)
            assertFailsWith<CancellationException> { publication.await() }
            transition.join()
            assertTrue(replaced)
            assertEquals(original, saved.getValue("a"))
            assertEquals(replacement, saved.getValue("b"))
        }
    }

    @Test
    fun `publication cannot retire an original that confirms during the wait`() = test {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        whenever(cache.data).thenReturn(
            flow {
                entered.complete(Unit)
                resume.await()
                emit(AppCacheData())
            }
        )
        withActivities { saved, _ ->
            val publishing = async { runCatching { sut.publishRbfBoost("a", "b") } }
            entered.await()
            val original = saved.getValue("a").copy(confirmed = true)
            saved["a"] = original
            resume.complete(Unit)
            val error = publishing.await().exceptionOrNull()
            assertTrue(error is RbfOriginalConfirmed || error?.cause is RbfOriginalConfirmed)
            assertEquals(original, saved.getValue("a"))
            assertFalse(saved.getValue("b").isBoosted)
        }
    }

    @Test
    fun `publication waits for wallet sync to discover the broadcast replacement`() = test {
        whenever(cache.data).thenReturn(flowOf(AppCacheData()))
        whenever(lightning.listPayments()).thenReturn(emptyList())
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        withActivities { saved, tags ->
            val replacement = saved.remove("b")!!
            whenever(lightning.sync()).doSuspendableAnswer {
                entered.complete(Unit)
                resume.await()
                saved["b"] = replacement
            }
            val publishing = async { sut.publishRbfBoost("a", "b") }
            entered.await()
            assertFalse(publishing.isCompleted)
            assertTrue(saved.getValue("a").doesExist)
            assertFalse("b" in saved)
            saved["a"] = saved.getValue("a").copy(contact = "edited-during-sync")
            val result = publishing.also { resume.complete(Unit) }.await().v1
            assertEquals("b", result.txId)
            assertEquals(422uL, result.fee)
            assertEquals("edited-during-sync", result.contact)
            assertEquals(listOf("a"), result.boostTxIds)
            assertTrue(result.isBoosted)
            assertFalse(saved.getValue("a").doesExist)
            assertEquals(141uL, saved.getValue("a").fee)
            assertEquals(setOf("original-tag", "replacement-tag"), tags.getValue("payment-b"))
            verify(lightning).sync()
        }
    }

    @Test
    fun `wallet sync failure preserves original and can retry publication without a broadcast`() = test {
        whenever(cache.data).thenReturn(flowOf(AppCacheData()))
        whenever(lightning.listPayments()).thenReturn(emptyList())
        withActivities { saved, _ ->
            val replacement = saved.remove("b")!!
            val original = saved.getValue("a")
            whenever(lightning.sync()).thenThrow(IllegalStateException("sync unavailable"))
            assertFailsWith<Exception> { sut.publishRbfBoost("a", "b") }
            assertEquals(original, saved.getValue("a"))
            saved["b"] = replacement
            assertEquals("b", sut.publishRbfBoost("a", "b").v1.txId)
            verify(lightning).sync()
        }
    }

    @Test
    fun `cancellation while discovering the replacement does not publish it`() = test {
        whenever(cache.data).thenReturn(flowOf(AppCacheData()))
        whenever(lightning.listPayments()).thenReturn(emptyList())
        whenever(lightning.sync()).thenThrow(CancellationException("cancelled sync"))
        withActivities { saved, _ ->
            saved.remove("b")
            val original = saved.getValue("a")
            assertFailsWith<CancellationException> { sut.publishRbfBoost("a", "b") }
            assertEquals(original, saved.getValue("a"))
            assertFalse("b" in saved)
        }
    }

    @Test
    fun `duplicate and delayed events preserve retired successors and repair partial tag writes`() = test {
        whenever(cache.data).thenReturn(flowOf(AppCacheData()))
        withActivities(failFirstTagWrite = true) { saved, tags ->
            assertFailsWith<Exception> { sut.publishRbfBoost("a", "b") }
            assertFalse(saved.getValue("b").isBoosted)
            sut.handleOnchainTransactionReplaced("a", listOf("b"))
            assertEquals(setOf("original-tag", "replacement-tag"), tags.getValue("payment-b"))
            sut.publishRbfBoost("b", "c")
            saved["b"] = saved.getValue("b").copy(contact = "later-contact")
            sut.handleOnchainTransactionReplaced("a", listOf("b"))
            assertFalse(saved.getValue("a").doesExist)
            assertFalse(saved.getValue("b").doesExist)
            assertEquals("later-contact", saved.getValue("b").contact)
            assertEquals(listOf("a"), saved.getValue("b").boostTxIds)
            assertEquals(listOf("b"), saved.getValue("c").boostTxIds)
            assertEquals(setOf("original-tag", "replacement-tag"), tags.getValue("payment-c"))
        }
    }

    @Test
    fun `duplicate replacement event preserves edits made after completed publication`() = test {
        whenever(cache.data).thenReturn(flowOf(AppCacheData()))
        withActivities { saved, tags ->
            sut.publishRbfBoost("a", "b")
            tags["payment-b"] = setOf("replacement-tag")
            saved["b"] = saved.getValue("b").copy(contact = null)
            sut.handleOnchainTransactionReplaced("a", listOf("b"))
            assertEquals(setOf("replacement-tag"), tags.getValue("payment-b"))
            assertEquals(null, saved.getValue("b").contact)
        }
    }

    @Test
    fun `external replacement retires original even if metadata fails and repairs on retry`() = test {
        whenever(cache.data).thenReturn(flowOf(AppCacheData()))
        withActivities(failFirstTagWrite = true) { saved, tags ->
            saved["a"] = saved.getValue("a").copy(txType = PaymentType.RECEIVED)
            saved["b"] = saved.getValue("b").copy(txType = PaymentType.RECEIVED)
            sut.handleOnchainTransactionReplaced("a", listOf("b"))
            assertFalse(saved.getValue("a").doesExist)
            assertFalse(saved.getValue("b").isBoosted)
            sut.handleOnchainTransactionReplaced("a", listOf("b"))
            assertTrue(saved.getValue("b").isBoosted)
            assertEquals(PaymentType.RECEIVED, saved.getValue("b").txType)
            assertEquals(setOf("original-tag", "replacement-tag"), tags.getValue("payment-b"))
        }
    }

    @Test
    fun `external replacement metadata failures do not skip later conflicts and remain repairable`() = test {
        whenever(cache.data).thenReturn(flowOf(AppCacheData()))
        for (failRead in listOf(false, true)) {
            withActivities(failFirstTagWrite = !failRead, failFirstTagRead = failRead) { saved, tags ->
                sut.handleOnchainTransactionReplaced("a", listOf("b", "c"))
                assertFalse(saved.getValue("a").doesExist)
                assertFalse(saved.getValue("b").isBoosted)
                assertEquals(emptyList(), saved.getValue("b").boostTxIds)
                assertTrue(saved.getValue("c").isBoosted)
                assertEquals(listOf("a"), saved.getValue("c").boostTxIds)
                assertEquals("original", saved.getValue("c").contact)
                assertEquals(setOf("original-tag"), tags.getValue("payment-c"))
                saved["c"] = saved.getValue("c").copy(contact = "edited-contact")
                tags["payment-c"] = setOf("edited-tag")
                sut.handleOnchainTransactionReplaced("a", listOf("b", "c"))
                assertTrue(saved.getValue("b").isBoosted)
                assertEquals(listOf("a"), saved.getValue("b").boostTxIds)
                assertEquals(setOf("original-tag", "replacement-tag"), tags.getValue("payment-b"))
                assertEquals("edited-contact", saved.getValue("c").contact)
                assertEquals(setOf("edited-tag"), tags.getValue("payment-c"))
                assertEquals(141uL, saved.getValue("a").fee)
                assertEquals(422uL, saved.getValue("c").fee)
            }
        }
    }

    @Test
    fun `external replacement discovery failure does not skip an available later conflict`() = test {
        whenever(cache.data).thenReturn(flowOf(AppCacheData()))
        whenever(lightning.listPayments()).thenThrow(IllegalStateException("payments unavailable"))
        withActivities { saved, tags ->
            saved.remove("b")
            sut.handleOnchainTransactionReplaced("a", listOf("b", "c"))
            assertFalse(saved.getValue("a").doesExist)
            assertFalse("b" in saved)
            assertTrue(saved.getValue("c").isBoosted)
            assertEquals(listOf("a"), saved.getValue("c").boostTxIds)
            assertEquals("original", saved.getValue("c").contact)
            assertEquals(setOf("original-tag"), tags.getValue("payment-c"))
        }
    }

    @Test
    fun `external replacement cancellation stops processing later conflicts`() = test {
        whenever(cache.data).thenReturn(flow { throw CancellationException("cancelled") })
        withActivities { saved, _ ->
            assertFailsWith<CancellationException> {
                sut.handleOnchainTransactionReplaced("a", listOf("b", "c"))
            }
            assertFalse(saved.getValue("a").doesExist)
            assertFalse(saved.getValue("b").isBoosted)
            assertFalse(saved.getValue("c").isBoosted)
        }
    }

    @Test
    fun `manual contact detachment and existing replacement metadata survive publication`() = test {
        whenever(cache.data).thenReturn(
            flowOf(
                AppCacheData(
                    detachedActivityContacts = setOf(scopedActivityId(WalletScope.default, "payment-b")),
                )
            )
        )
        withActivities { saved, _ ->
            saved["b"] = saved.getValue("b").copy(boostTxIds = listOf("earlier"))
            val result = sut.publishRbfBoost("a", "b").v1
            assertEquals(null, result.contact)
            assertEquals(listOf("earlier", "a"), result.boostTxIds)
        }
    }

    @Test
    fun `missing replacement fails without fabricating original state`() = test {
        whenever(cache.data).thenReturn(flowOf(AppCacheData()))
        whenever(lightning.listPayments()).thenReturn(emptyList())
        withActivities { saved, _ ->
            saved.remove("b")
            val original = saved.getValue("a")
            assertFailsWith<Exception> { sut.publishRbfBoost("a", "b") }
            assertEquals(original, saved.getValue("a"))
            assertFalse("b" in saved)
            sut.handleOnchainTransactionReplaced("a", listOf("b"))
            assertFalse(saved.getValue("a").doesExist)
        }
    }

    @Test
    fun `cancelled publication does not retire the original`() = test {
        whenever(cache.data).thenReturn(flow { throw CancellationException("cancelled") })
        withActivities { saved, _ ->
            assertFailsWith<CancellationException> { sut.publishRbfBoost("a", "b") }
            assertTrue(saved.getValue("a").doesExist)
            assertFalse(saved.getValue("b").isBoosted)
        }
    }

    private fun payment(txid: String) = PaymentDetails(
        id = "payment-$txid",
        kind = PaymentKind.Onchain(
            txid = txid,
            status = ConfirmationStatus.Confirmed(blockHash = "block", height = 100u, timestamp = 200uL),
        ),
        amountMsat = 10_000_000uL,
        feePaidMsat = 422_000uL,
        direction = PaymentDirection.OUTBOUND,
        status = PaymentStatus.SUCCEEDED,
        latestUpdateTimestamp = 200uL,
    )

    private fun recordGenericWrite(saved: MutableMap<String, OnchainActivity>, activity: Activity) {
        val onchain = (activity as? Activity.Onchain)?.v1 ?: return
        genericWrites += onchain.txId
        saved[onchain.txId] = onchain
    }

    private suspend fun withActivities(
        failFirstTagWrite: Boolean = false,
        failFirstTagRead: Boolean = false,
        block: suspend CoroutineScope.(MutableMap<String, OnchainActivity>, MutableMap<String, Set<String>>) -> Unit,
    ) = ServiceQueue.CORE.background {
        prepareReceipt()
        val wallet = WalletScope.default
        val saved = listOf("a", "b", "c").associateWith { txid ->
            OnchainActivity.create(
                walletId = wallet, id = "payment-$txid", txId = txid, txType = PaymentType.SENT,
                value = 10_000uL, fee = if (txid == "a") 141uL else 422uL,
                address = "recipient", timestamp = 1uL, contact = if (txid == "a") "original" else null,
            )
        }.toMutableMap()
        val tags = mutableMapOf("payment-a" to setOf("original-tag"), "payment-b" to setOf("replacement-tag"))
        var failTags = failFirstTagWrite
        var failTagRead = failFirstTagRead
        val getByTx = binding.getMethod("getActivityByTxId", String::class.java, String::class.java)
        val update = binding.getMethod("updateActivity", String::class.java, Activity::class.java)
        val upsert = binding.getMethod("upsertActivity", Activity::class.java)
        val upsertList = binding.getMethod("upsertActivities", List::class.java)
        val insert = binding.getMethod("insertActivity", Activity::class.java)
        val preserve = binding.getMethod("upsertOnchainActivityPreservingFeeRate", OnchainActivity::class.java)
        val getById = binding.getMethod("getActivityById", String::class.java, String::class.java)
        val getTags = binding.getMethod("getTags", String::class.java, String::class.java)
        val addTags = binding.getMethod("addTags", String::class.java, String::class.java, List::class.java)
        mockStatic(binding).use { native ->
            native.`when`<Any?> { getByTx.invoke(null, anyString(), anyString()) }.thenAnswer {
                saved[it.getArgument<String>(1)].takeIf { activity -> activity?.walletId == it.getArgument<String>(0) }
            }
            native.`when`<Any?> { update.invoke(null, anyString(), any<Activity>()) }.thenAnswer {
                recordGenericWrite(saved, it.getArgument(1))
            }
            native.`when`<Any?> { upsert.invoke(null, any<Activity>()) }.thenAnswer {
                recordGenericWrite(saved, it.getArgument(0))
            }
            native.`when`<Any?> { insert.invoke(null, any<Activity>()) }.thenAnswer {
                recordGenericWrite(saved, it.getArgument(0))
            }
            native.`when`<Any?> { upsertList.invoke(null, any<List<Activity>>()) }.thenAnswer {
                it.getArgument<List<Activity>>(0).forEach { activity -> recordGenericWrite(saved, activity) }
            }
            native.`when`<Any?> { preserve.invoke(null, any<OnchainActivity>()) }.thenAnswer {
                val activity = it.getArgument<OnchainActivity>(0)
                val storedRate = saved[activity.txId]?.feeRate ?: 0uL
                saved[activity.txId] = if (storedRate > 0uL) activity.copy(feeRate = storedRate) else activity
                Unit
            }
            native.`when`<Any?> { getById.invoke(null, anyString(), anyString()) }.thenAnswer { call ->
                saved.values.firstOrNull { it.walletId == call.getArgument(0) && it.id == call.getArgument(1) }
                    ?.let { Activity.Onchain(it) }
            }
            native.`when`<Any?> { getTags.invoke(null, anyString(), anyString()) }.thenAnswer {
                if (failTagRead) {
                    failTagRead = false
                    error("tag read failed")
                }
                tags[it.getArgument<String>(1)].orEmpty().toList()
            }
            native.`when`<Any?> { addTags.invoke(null, anyString(), anyString(), any<List<String>>()) }.thenAnswer {
                if (failTags) {
                    failTags = false
                    error("tag write failed")
                }
                val id = it.getArgument<String>(1)
                tags[id] = tags[id].orEmpty() + it.getArgument<List<String>>(2)
                Unit
            }
            block(saved, tags)
        }
    }
}
