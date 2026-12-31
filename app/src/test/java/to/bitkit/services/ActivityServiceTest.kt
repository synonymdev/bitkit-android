package to.bitkit.services

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityTags
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.bitkitcore.SortDirection
import com.synonym.bitkitcore.getActivities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.never
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.async.ServiceQueue
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.ext.create
import to.bitkit.ext.scopedActivityId
import to.bitkit.models.WalletScope
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.receiptResolverFixture
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.synonym.bitkitcore.TransactionDetails as CoreTransactionDetails

class ActivityServiceTest : BaseUnitTest() {
    companion object {
        private const val WALLET_ID = "bitkit"
        private const val ACTIVITY_ID = "activity"
        private const val CHANNEL_ID = "channel"
        private const val SEEN_AT = 1_790_000_000uL
    }

    private val binding = Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")
    private val getActivityById = binding.getMethod("getActivityById", String::class.java, String::class.java)
    private val updateActivity = binding.getMethod("updateActivity", String::class.java, Activity::class.java)
    private val preserveFeeRate = binding.getMethod(
        "upsertOnchainActivityPreservingFeeRate",
        OnchainActivity::class.java,
    )
    private val markActivityAsSeen = binding.methods.single { it.name.startsWith("markActivityAsSeen") }

    private val cacheStore = mock<CacheStore>()
    private val lightningService = mock<LightningService>()
    private val coreService = mock<CoreService>()

    private val sut by lazy {
        ActivityService(
            coreService = coreService,
            cacheStore = cacheStore,
            lightningService = lightningService,
            onchainBackend = mock(),
            settingsStore = mock(),
            privatePaykitContactResolver = javax.inject.Provider { receiptResolverFixture(testDispatcher) },
        )
    }

    @Test
    fun `transaction details are what the wallet stored, and no node is asked`() = test {
        val txid = "ab".repeat(32)
        val walletId = WalletScope.default
        val stored = CoreTransactionDetails(walletId, txid, 5000L, emptyList(), emptyList())
        val getDetails = binding.getMethod("getTransactionDetails", String::class.java, String::class.java)
        ServiceQueue.CORE.background {
            mockStatic(binding).use { native ->
                native.`when`<CoreTransactionDetails?> { getDetails.invoke(null, walletId, txid) }
                    .thenReturn(stored, null)
                assertEquals(stored, sut.getTransactionDetails(txid))
                assertNull(sut.getTransactionDetails(txid))
                assertNull(sut.getTransactionDetails(txid, "hardware-wallet"))
                verifyNoInteractions(lightningService)
            }
        }
    }

    @Test
    fun `a payment that is mined instead of its replacement is no boost of an incoming one`() = test {
        val getByTxId = binding.getMethod("getActivityByTxId", String::class.java, String::class.java)
        fun row(txid: String, type: PaymentType, boosts: List<String>, exists: Boolean = true) =
            activity().v1.copy(id = txid, txId = txid, txType = type, boostTxIds = boosts, doesExist = exists)
        ServiceQueue.CORE.background {
            var rows = emptyList<OnchainActivity>()
            mockStatic(binding).use { native ->
                native.`when`<List<Activity>> {
                    getActivities(
                        anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                        anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull()
                    )
                }.thenAnswer { rows.map { Activity.Onchain(it) } }
                native.`when`<OnchainActivity?> { getByTxId.invoke(null, anyString(), anyString()) }
                    .thenAnswer { call -> rows.firstOrNull { it.txId == call.getArgument(1) } }

                // The replacement names the first version, and is gone since that one was mined
                rows = listOf(
                    row("first", PaymentType.SENT, listOf("replacement")),
                    row("replacement", PaymentType.SENT, listOf("first"), exists = false),
                )
                assertFalse(sut.isCpfpChildTransaction("first"))
                assertFalse(sut.isCpfpChildTransaction("replacement"))

                // The same before the replacement is marked as gone
                rows = rows.map { it.copy(doesExist = true) }
                assertFalse(sut.isCpfpChildTransaction("first"))

                // The first version of an incoming payment that its sender replaced
                rows = listOf(
                    row("first", PaymentType.RECEIVED, listOf("replacement")),
                    row("replacement", PaymentType.RECEIVED, listOf("first"), exists = false),
                )
                assertFalse(sut.isCpfpChildTransaction("first"))

                // Imported from the first Bitkit app: the child of a sent payment, and one that is kept as incoming
                rows = listOf(
                    row("sent", PaymentType.SENT, listOf("child")).copy(confirmed = true),
                    row("child", PaymentType.SENT, emptyList()).copy(confirmed = true),
                    row("parent", PaymentType.RECEIVED, listOf("kept")).copy(confirmed = true),
                    row("kept", PaymentType.RECEIVED, emptyList()).copy(confirmed = true),
                )
                assertTrue(sut.isCpfpChildTransaction("child"))
                assertTrue(sut.isCpfpChildTransaction("kept"))

                // The boost of an incoming payment
                rows = listOf(
                    row("incoming", PaymentType.RECEIVED, listOf("child")),
                    row("child", PaymentType.SENT, emptyList()),
                )
                assertTrue(sut.isCpfpChildTransaction("child"))
                assertFalse(sut.isCpfpChildTransaction("incoming"))
            }
        }
    }

    @Test
    fun `only a received activity counts as a channel's onchain activity`() = test {
        val funding = activity().v1.copy(txType = PaymentType.SENT, channelId = CHANNEL_ID)
        val sweep = activity().v1.copy(txType = PaymentType.RECEIVED, channelId = CHANNEL_ID)
        ServiceQueue.CORE.background {
            var rows = listOf<Activity>(Activity.Onchain(funding))
            mockStatic(binding).use { native ->
                native.`when`<List<Activity>> {
                    getActivities(
                        anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                        anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull()
                    )
                }.thenAnswer { rows }

                assertFalse(sut.hasOnchainActivityForChannel(CHANNEL_ID))
                rows = rows + Activity.Onchain(sweep)
                assertTrue(sut.hasOnchainActivityForChannel(CHANNEL_ID))
            }
        }
    }

    @Test
    fun `a close receipt that left the mempool marks the close replaced until a receipt exists`() = test {
        val evictedClose = activity().v1.copy(txType = PaymentType.RECEIVED, channelId = CHANNEL_ID, doesExist = false)
        val sweep = activity().v1.copy(id = "sweep", txType = PaymentType.RECEIVED, channelId = CHANNEL_ID)
        ServiceQueue.CORE.background {
            var rows = listOf<Activity>()
            mockStatic(binding).use { native ->
                native.`when`<List<Activity>> {
                    getActivities(
                        anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                        anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull()
                    )
                }.thenAnswer { rows }

                assertFalse(sut.isChannelCloseEvicted(CHANNEL_ID))
                rows = listOf(Activity.Onchain(evictedClose))
                assertTrue(sut.isChannelCloseEvicted(CHANNEL_ID))
                assertFalse(sut.hasOnchainActivityForChannel(CHANNEL_ID))
                rows = rows + Activity.Onchain(sweep)
                assertFalse(sut.isChannelCloseEvicted(CHANNEL_ID))
                assertTrue(sut.hasOnchainActivityForChannel(CHANNEL_ID))
            }
        }
    }

    @Test
    fun `markActivityAsSeen persists the timestamp through the core seen call`() = test {
        ServiceQueue.CORE.background {
            mockStatic(binding).use { native ->
                native.`when`<Any?> { getActivityById.invoke(null, WALLET_ID, ACTIVITY_ID) }.thenReturn(activity())

                sut.markActivityAsSeen(ACTIVITY_ID, walletId = WALLET_ID, seenAt = SEEN_AT)

                native.verify { markActivityAsSeen.invoke(null, WALLET_ID, ACTIVITY_ID, SEEN_AT.toLong()) }
                native.verify({ updateActivity.invoke(null, anyString(), any(Activity::class.java)) }, never())
            }
        }
    }

    @Test
    fun `markActivityAsSeen skips the core seen call when the activity is missing`() = test {
        ServiceQueue.CORE.background {
            mockStatic(binding).use { native ->
                native.`when`<Any?> { getActivityById.invoke(null, WALLET_ID, ACTIVITY_ID) }.thenReturn(null)

                sut.markActivityAsSeen(ACTIVITY_ID, walletId = WALLET_ID, seenAt = SEEN_AT)

                native.verify({ markActivityAsSeen.invoke(null, anyString(), anyString(), anyLong()) }, never())
            }
        }
    }

    @Test
    fun `restored contact fills missing attribution and preserves a later edit`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        ServiceQueue.CORE.background {
            val getByTx = binding.getMethod("getActivityByTxId", String::class.java, String::class.java)
            val upsert = binding.getMethod("upsertActivity", Activity::class.java)
            for (existingContact in listOf(null, "later-contact")) {
                var saved = activity().v1.copy(txType = PaymentType.SENT, contact = existingContact)
                mockStatic(binding).use { native ->
                    native.`when`<Any?> { getByTx.invoke(null, WALLET_ID, ACTIVITY_ID) }.thenAnswer { saved }
                    native.`when`<Any?> { upsert.invoke(null, any(Activity::class.java)) }.thenAnswer {
                        saved = (it.getArgument<Activity>(0) as Activity.Onchain).v1
                        Unit
                    }
                    sut.restoreSentOnchainContact(ACTIVITY_ID, WALLET_ID, "original-contact")
                    kotlin.test.assertEquals(existingContact ?: "original-contact", saved.contact)
                    if (existingContact != null) {
                        native.verify({ upsert.invoke(null, any(Activity::class.java)) }, never())
                    }
                }
            }
        }
    }

    @Test
    fun `restored contact preserves durable manual detachment without blocking completion`() = test {
        whenever(cacheStore.data).thenReturn(
            flowOf(AppCacheData(detachedActivityContacts = setOf(scopedActivityId(WALLET_ID, ACTIVITY_ID))))
        )
        ServiceQueue.CORE.background {
            val getByTx = binding.getMethod("getActivityByTxId", String::class.java, String::class.java)
            val upsert = binding.getMethod("upsertActivity", Activity::class.java)
            var saved = activity().v1.copy(txType = PaymentType.SENT, contact = null)
            mockStatic(binding).use { native ->
                native.`when`<Any?> { getByTx.invoke(null, WALLET_ID, ACTIVITY_ID) }.thenAnswer { saved }
                native.`when`<Any?> { upsert.invoke(null, any(Activity::class.java)) }.thenAnswer {
                    saved = (it.getArgument<Activity>(0) as Activity.Onchain).v1
                    Unit
                }
                sut.restoreSentOnchainContact(ACTIVITY_ID, WALLET_ID, "original-contact")
                kotlin.test.assertNull(saved.contact)
                native.verify({ upsert.invoke(null, any(Activity::class.java)) }, never())
            }
        }
    }

    @Test
    fun `observed hardware tags use original wallet once and preserve later edits`() = test {
        ServiceQueue.CORE.background {
            val getByTx = binding.getMethod("getActivityByTxId", String::class.java, String::class.java)
            val getMetadata = binding.getMethod("getAllPreActivityMetadata")
            val getTags = binding.getMethod("getTags", String::class.java, String::class.java)
            val addTags = binding.getMethod("addTags", String::class.java, String::class.java, List::class.java)
            val upsertMetadata = binding.getMethod("upsertPreActivityMetadata", List::class.java)
            val original = tagMetadata(WALLET_ID)
            val foreign = tagMetadata("another-wallet").copy(tags = listOf("foreign"))
            var metadata = listOf(original, foreign)
            var tags = listOf("existing")
            mockStatic(binding).use { native ->
                native.`when`<Any?> { getByTx.invoke(null, WALLET_ID, ACTIVITY_ID) }
                    .thenReturn(activity().v1.copy(txType = PaymentType.SENT))
                native.`when`<Any?> { getMetadata.invoke(null) }.thenAnswer { metadata }
                native.`when`<Any?> { getTags.invoke(null, WALLET_ID, ACTIVITY_ID) }.thenAnswer { tags }
                native.`when`<Any?> {
                    addTags.invoke(null, WALLET_ID, ACTIVITY_ID, listOf("original"))
                }.thenAnswer {
                    tags = tags + "original"
                    Unit
                }
                native.`when`<Any?> { upsertMetadata.invoke(null, any(List::class.java)) }.thenAnswer {
                    val updated = it.getArgument<List<PreActivityMetadata>>(0)
                    metadata = metadata.map { row ->
                        updated.firstOrNull { it.walletId == row.walletId && it.paymentId == row.paymentId } ?: row
                    }
                    Unit
                }

                kotlin.test.assertTrue(sut.restoreSentOnchainTags(ACTIVITY_ID, WALLET_ID))
                kotlin.test.assertEquals(listOf("existing", "original"), tags)
                kotlin.test.assertEquals(original.copy(tags = emptyList()), metadata.first())
                kotlin.test.assertEquals(foreign, metadata.last())
                tags = listOf("later-edit")
                kotlin.test.assertFalse(sut.restoreSentOnchainTags(ACTIVITY_ID, WALLET_ID))
                kotlin.test.assertEquals(listOf("later-edit"), tags)
            }
        }
    }

    @Test
    fun `the activity backup snapshot reads the default wallet's activities, tags and closed channels`() = test {
        ServiceQueue.CORE.background {
            val getActivities = binding.methods.single { it.name.startsWith("getActivities-") }
            val getAllTags = binding.getMethod("getAllActivitiesTags")
            val getChannels = binding.getMethod("getAllClosedChannels", SortDirection::class.java)
            val wallet = WalletScope.default
            val own = ActivityTags(walletId = wallet, activityId = ACTIVITY_ID, tags = listOf("coffee"))
            val hardware = ActivityTags(walletId = "hardware-wallet", activityId = ACTIVITY_ID, tags = listOf("cold"))
            mockStatic(binding).use { native ->
                val noFilters = arrayOfNulls<Any>(8)
                native.`when`<Any?> { getActivities.invoke(null, wallet, *noFilters) }.thenReturn(listOf(activity()))
                native.`when`<Any?> { getAllTags.invoke(null) }.thenReturn(listOf(own, hardware))
                native.`when`<Any?> { getChannels.invoke(null, SortDirection.ASC) }.thenReturn(emptyList<Any>())

                val snapshot = sut.backupSnapshot()

                assertEquals(listOf<Activity>(activity()), snapshot.activities)
                assertEquals(listOf(own), snapshot.activityTags)
                assertTrue(snapshot.closedChannels.isEmpty())
            }
        }
    }

    @Test
    fun `failed hardware tag write retains saved tags for recovery`() = test {
        ServiceQueue.CORE.background {
            val getByTx = binding.getMethod("getActivityByTxId", String::class.java, String::class.java)
            val getMetadata = binding.getMethod("getAllPreActivityMetadata")
            val getTags = binding.getMethod("getTags", String::class.java, String::class.java)
            val addTags = binding.getMethod("addTags", String::class.java, String::class.java, List::class.java)
            val upsertMetadata = binding.getMethod("upsertPreActivityMetadata", List::class.java)
            mockStatic(binding).use { native ->
                native.`when`<Any?> { getByTx.invoke(null, WALLET_ID, ACTIVITY_ID) }
                    .thenReturn(activity().v1.copy(txType = PaymentType.SENT))
                native.`when`<Any?> { getMetadata.invoke(null) }.thenReturn(listOf(tagMetadata(WALLET_ID)))
                native.`when`<Any?> { getTags.invoke(null, WALLET_ID, ACTIVITY_ID) }.thenReturn(emptyList<String>())
                native.`when`<Any?> { addTags.invoke(null, WALLET_ID, ACTIVITY_ID, listOf("original")) }
                    .thenThrow(IllegalStateException("tag write failed"))
                kotlin.test.assertFails { sut.restoreSentOnchainTags(ACTIVITY_ID, WALLET_ID) }
                native.verify({ upsertMetadata.invoke(null, any(List::class.java)) }, never())
            }
        }
    }

    @Test
    fun `a send that ends after the wallet listed it keeps one activity and gives it its contact`() = test {
        val walletId = WalletScope.default
        val transactionId = "transaction"
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        val listed = activity().v1.copy(
            walletId = walletId,
            id = "listed",
            txId = transactionId,
            txType = PaymentType.SENT,
            fee = 300uL,
        )
        val payment = PaymentDetails(
            id = "ldk-payment-id",
            kind = PaymentKind.Onchain(transactionId, ConfirmationStatus.Unconfirmed),
            amountMsat = 5_000_000uL,
            feePaidMsat = 209_000uL,
            direction = PaymentDirection.OUTBOUND,
            status = PaymentStatus.SUCCEEDED,
            latestUpdateTimestamp = 100uL,
        )
        withOnchainActivities(transactionId) { saved ->
            saved[listed.id] = Activity.Onchain(listed)
            sut.createSentOnchainActivityFromSendResult(
                txid = transactionId,
                address = "recipient",
                amount = 5_000uL,
                fee = 209uL,
                feeRate = 1uL,
                isTransfer = false,
                channelId = null,
                walletId = walletId,
            )
            sut.restoreSentOnchainContact(transactionId, walletId, "recipient-contact")
            // The node may still know the transaction, and its list adds nothing
            sut.syncLdkNodePaymentsToActivities({ listOf(payment) })

            assertEquals(listOf(Activity.Onchain(listed.copy(contact = "recipient-contact"))), saved.values.toList())
        }
    }

    private suspend fun withOnchainActivities(
        transactionId: String,
        block: suspend CoroutineScope.(MutableMap<String, Activity.Onchain>) -> Unit,
    ) = ServiceQueue.CORE.background {
        val walletId = WalletScope.default
        val saved = mutableMapOf<String, Activity.Onchain>()
        val getByTx = binding.getMethod("getActivityByTxId", String::class.java, String::class.java)
        val upsert = binding.getMethod("upsertActivity", Activity::class.java)
        mockStatic(binding).use { native ->
            native.`when`<Any?> { getActivityById.invoke(null, anyString(), anyString()) }.thenAnswer {
                saved[it.getArgument<String>(1)]
            }
            native.`when`<Any?> { getByTx.invoke(null, walletId, transactionId) }.thenAnswer {
                saved.values.firstOrNull { it.v1.txId == transactionId }?.v1
            }
            native.`when`<Any?> { upsert.invoke(null, any(Activity::class.java)) }.thenAnswer {
                val activity = it.getArgument<Activity>(0) as Activity.Onchain
                saved[activity.v1.id] = activity
                Unit
            }
            native.`when`<Any?> { updateActivity.invoke(null, anyString(), any(Activity::class.java)) }.thenAnswer {
                val activity = it.getArgument<Activity>(1) as Activity.Onchain
                saved[activity.v1.id] = activity
                Unit
            }
            native.`when`<Any?> { preserveFeeRate.invoke(null, any(OnchainActivity::class.java)) }.thenAnswer {
                val activity = it.getArgument<OnchainActivity>(0)
                saved[activity.id] = Activity.Onchain(activity)
                Unit
            }
            block(saved)
        }
    }

    private fun tagMetadata(walletId: String) = PreActivityMetadata(
        walletId = walletId, paymentId = ACTIVITY_ID, tags = listOf("original"),
        paymentHash = null, txId = ACTIVITY_ID, address = "address", isReceive = false,
        feeRate = 0uL, isTransfer = false, channelId = null, createdAt = 1uL,
    )

    private fun activity() = Activity.Onchain(
        OnchainActivity.create(
            walletId = WALLET_ID,
            id = ACTIVITY_ID,
            txType = PaymentType.RECEIVED,
            txId = ACTIVITY_ID,
            value = 1uL,
            fee = 0uL,
            address = "address",
            timestamp = 1uL,
        )
    )
}
