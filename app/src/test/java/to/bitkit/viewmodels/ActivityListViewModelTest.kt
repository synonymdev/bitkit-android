package to.bitkit.viewmodels

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsStore
import to.bitkit.ext.create
import to.bitkit.ext.rawId
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.NewTransactionSheetDirection
import to.bitkit.models.NewTransactionSheetType
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.ActivityState
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.screens.wallets.activity.components.ActivityTab
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class ActivityListViewModelTest : BaseUnitTest() {

    private val activityRepo = mock<ActivityRepo>()
    private val hwWalletRepo = mock<HwWalletRepo>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val settingsStore = mock<SettingsStore>()

    private val dbActivity = onchainActivity(id = "db1", txType = PaymentType.SENT, timestamp = 200uL)
    private val hwActivity = onchainActivity(
        id = "hw1",
        txType = PaymentType.RECEIVED,
        timestamp = 100uL,
        walletId = "hardware-wallet",
    )
    private lateinit var hardwareActivities: MutableStateFlow<ImmutableList<Activity>>

    @Before
    fun setUp() {
        hardwareActivities = MutableStateFlow(persistentListOf(hwActivity))
        whenever(activityRepo.state).thenReturn(MutableStateFlow(ActivityState()))
        whenever(activityRepo.activitiesChanged).thenReturn(MutableStateFlow(0L))
        whenever { activityRepo.syncActivities() }.thenReturn(Result.success(Unit))
        whenever { activityRepo.getTxIdsInBoostTxIds(any()) }.thenReturn(emptySet())
        whenever {
            activityRepo.getActivities(
                anyOrNull(),
                anyOrNull(),
                anyOrNull(),
                anyOrNull(),
                anyOrNull(),
                anyOrNull(),
                anyOrNull(),
                anyOrNull(),
                anyOrNull(),
            )
        }.thenReturn(Result.success(listOf(dbActivity)))
        whenever(hwWalletRepo.activities).thenReturn(hardwareActivities)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(settingsStore.isPaykitEnabled).thenReturn(MutableStateFlow(false))
    }

    private fun createViewModel() = ActivityListViewModel(
        bgDispatcher = testDispatcher,
        activityRepo = activityRepo,
        hwWalletRepo = hwWalletRepo,
        pubkyRepo = pubkyRepo,
        settingsStore = settingsStore,
        paykitPaymentChecks = mock { on { checks } doReturn flowOf(emptyList()) },
        paykitUsdtContacts = mock { on { contacts } doReturn flowOf(emptyMap()) },
        paykitReceipts = mock { on { statuses } doReturn flowOf(emptyMap()) },
    )

    @Test
    fun `filtered activities merge hardware activities newest first`() = test {
        val sut = createViewModel()
        advanceUntilIdle()

        assertEquals(listOf("db1", "hw1"), sut.filteredActivities.value?.map { it.rawId() })
    }

    @Test
    fun `filtered activities exclude hardware activities not matching the tab`() = test {
        val sut = createViewModel()
        sut.setTab(ActivityTab.SENT)
        advanceUntilIdle()

        assertEquals(listOf("db1"), sut.filteredActivities.value?.map { it.rawId() })
    }

    @Test
    fun `filtered activities exclude hardware activities when a tag filter is active`() = test {
        val sut = createViewModel()
        sut.toggleTag("tag1")
        advanceUntilIdle()

        assertEquals(listOf("db1"), sut.filteredActivities.value?.map { it.rawId() })
    }

    @Test
    fun `a received sheet finds its receipt by payment hash, address or usdt transfer`() = test {
        val sut = createViewModel()
        val onchain = mock<OnchainActivity> { on { address } doReturn "BCRT1Q" }
        whenever(activityRepo.getOnchainActivityByTxId("txid")).thenReturn(onchain)
        val lightning = NewTransactionSheetDetails(
            type = NewTransactionSheetType.LIGHTNING,
            direction = NewTransactionSheetDirection.RECEIVED,
            paymentHashOrTxId = "HASH",
        )

        assertEquals("hash", sut.receiptPayment(lightning))
        assertEquals("0xab:1", sut.receiptPayment(lightning.copy(usdtTransferId = "0xAB:1")))
        val savings = lightning.copy(type = NewTransactionSheetType.ONCHAIN, paymentHashOrTxId = "txid")
        assertEquals("bcrt1q", sut.receiptPayment(savings))
        assertNull(sut.receiptPayment(savings.copy(paymentHashOrTxId = "unknown")))
        assertNull(sut.receiptPayment(lightning.copy(direction = NewTransactionSheetDirection.SENT)))
    }

    @Test
    fun `hardware ids expose the hardware activity ids`() = test {
        val sut = createViewModel()
        val job = launch { sut.hardwareIds.collect {} }
        advanceUntilIdle()

        assertEquals(setOf("hardware-wallet:hw1"), sut.hardwareIds.value)
        job.cancel()
    }

    @Test
    fun `same raw id in different wallets remains visible`() = test {
        hardwareActivities.value = persistentListOf(
            hwActivity,
            onchainActivity(
                id = "db1",
                txType = PaymentType.RECEIVED,
                timestamp = 300uL,
                walletId = "hardware-wallet",
            ),
        )
        val sut = createViewModel()
        val job = launch { sut.hardwareIds.collect {} }
        advanceUntilIdle()

        assertEquals(listOf("db1", "db1", "hw1"), sut.filteredActivities.value?.map { it.rawId() })
        assertEquals(setOf("hardware-wallet:db1", "hardware-wallet:hw1"), sut.hardwareIds.value)
        job.cancel()
    }

    private fun onchainActivity(
        id: String,
        txType: PaymentType,
        timestamp: ULong,
        walletId: String = "wallet0",
    ) = Activity.Onchain(
        OnchainActivity.create(
            walletId = walletId,
            id = id,
            txType = txType,
            txId = id,
            value = 1_000uL,
            fee = 1uL,
            address = "bc1",
            timestamp = timestamp,
            confirmed = true,
        )
    )
}
