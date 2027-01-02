package to.bitkit.services

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityTags
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.bitkitcore.SortDirection
import com.synonym.bitkitcore.TxOutput
import com.synonym.bitkitcore.getActivities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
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
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.async.ServiceQueue
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.ext.create
import to.bitkit.ext.scopedActivityId
import to.bitkit.models.WalletScope
import to.bitkit.repositories.ActivityRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.connectionRecoveryFixture
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import com.synonym.bitkitcore.TransactionDetails as CoreTransactionDetails
import org.lightningdevkit.ldknode.TransactionDetails as LdkTransactionDetails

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
            settingsStore = mock(),
            connectionRecovery = { connectionRecoveryFixture(mock()) },
            privatePaykitContactResolver = { mock() },
        )
    }

    @Test
    fun `transaction detail cache misses use only the default wallets local node`() = test {
        val txid = "ab".repeat(32)
        val walletId = WalletScope.default
        val stored = CoreTransactionDetails(walletId, txid, 5000L, emptyList(), emptyList())
        val details = LdkTransactionDetails(5000L, emptyList(), emptyList())
        val getDetails = binding.getMethod("getTransactionDetails", String::class.java, String::class.java)
        whenever(coreService.walletIndex).thenReturn(7)
        whenever(lightningService.getTransactionDetails(txid, 7)).thenReturn(details)
        ServiceQueue.CORE.background {
            mockStatic(binding).use { native ->
                native.`when`<CoreTransactionDetails?> { getDetails.invoke(null, walletId, txid) }
                    .thenReturn(stored, null)
                assertEquals(stored, sut.getTransactionDetails(txid))
                verify(lightningService, never()).getTransactionDetails(txid, 7)
                assertEquals(stored, sut.getTransactionDetails(txid))
                verify(lightningService).getTransactionDetails(txid, 7)
                assertNull(sut.getTransactionDetails(txid, "hardware-wallet"))
                assertNull(sut.getTransactionDetails("invalid"))
                verify(lightningService, never()).getTransactionDetails("invalid", 7)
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
    fun `an address was sent to when an existing activity or its stored transaction pays it`() = test {
        val sent = activity().v1.copy(txType = PaymentType.SENT, address = "paid")
        val watched = sent.copy(walletId = "hardware-wallet", txId = "watched", address = "")
        val outputs = listOf("change", "payee").map { address ->
            mock<TxOutput> { on { scriptpubkeyAddress } doReturn address }
        }
        val details = CoreTransactionDetails("hardware-wallet", "watched", 1L, emptyList(), outputs)
        val getDetails = binding.getMethod("getTransactionDetails", String::class.java, String::class.java)
        ServiceQueue.CORE.background {
            var rows = listOf<Activity>(Activity.Onchain(sent), Activity.Onchain(watched))
            mockStatic(binding).use { native ->
                native.`when`<List<Activity>> {
                    getActivities(
                        anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                        anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull()
                    )
                }.thenAnswer { rows }
                native.`when`<CoreTransactionDetails?> { getDetails.invoke(null, "hardware-wallet", "watched") }
                    .thenReturn(details)

                assertTrue(sut.hasSentOnchainTo("paid"))
                assertTrue(sut.hasSentOnchainTo("payee"))
                assertFalse(sut.hasSentOnchainTo("other"))
                rows = listOf(Activity.Onchain(sent.copy(doesExist = false)))
                assertFalse(sut.hasSentOnchainTo("paid"))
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
    fun `sync overlapping send completion keeps one attributed activity through confirmation`() = test {
        val walletId = WalletScope.default
        val transactionId = "transaction"
        val syncPaused = CompletableDeferred<Unit>()
        val resumeSync = CompletableDeferred<Unit>()
        var pauseOnce = true
        whenever(cacheStore.data).thenReturn(
            flow {
                if (pauseOnce) {
                    pauseOnce = false
                    syncPaused.complete(Unit)
                    resumeSync.await()
                }
                emit(AppCacheData())
            },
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
            val syncing = async { sut.syncLdkNodePaymentsToActivities({ listOf(payment) }) }
            syncPaused.await()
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
            resumeSync.complete(Unit)
            syncing.await()

            assertEquals(listOf(transactionId), saved.keys.toList())
            val confirmed = mock<ConfirmationStatus.Confirmed> { on { timestamp }.thenReturn(200uL) }
            sut.syncLdkNodePaymentsToActivities(
                {
                    listOf(
                        payment.copy(
                            kind = PaymentKind.Onchain(transactionId, confirmed),
                            latestUpdateTimestamp = 200uL,
                        ),
                    )
                },
            )
            val activity = saved.values.single().v1
            assertEquals(transactionId, activity.id)
            assertEquals("recipient-contact", activity.contact)
            assertEquals("recipient", activity.address)
            assertEquals(209uL, activity.fee)
            assertTrue(activity.confirmed)
        }
    }

    @Test
    fun `a row whose wallet is wiped while it is checked isn't written for the next wallet`() = test {
        val recovery = connectionRecoveryFixture(mock())
        whenever(coreService.activity).thenReturn(sut)
        val checking = CompletableDeferred<Unit>()
        val resumeCheck = CompletableDeferred<Unit>()
        whenever(cacheStore.data).thenReturn(
            flow {
                checking.complete(Unit)
                resumeCheck.await()
                emit(AppCacheData())
            },
        )
        val repo = ActivityRepo(
            bgDispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            coreService = coreService,
            lightningRepo = mock(),
            blocktankRepo = mock(),
            cacheStore = cacheStore,
            hwWalletStore = mock(),
            transferRepo = mock(),
            connectionRecovery = recovery,
            clock = Clock.System,
        )
        withOnchainActivities(ACTIVITY_ID) { saved ->
            val saving = async { repo.upsertActivity(activity()) }
            checking.await()
            recovery.withIdentityChange { }
            resumeCheck.complete(Unit)

            assertTrue(saving.await().isFailure)
            assertTrue(saved.isEmpty())

            // A migration saves its rows while it sets the wallet up.
            recovery.withIdentityChange { repo.upsertActivity(activity()).getOrThrow() }
            assertEquals(setOf(ACTIVITY_ID), saved.keys)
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
