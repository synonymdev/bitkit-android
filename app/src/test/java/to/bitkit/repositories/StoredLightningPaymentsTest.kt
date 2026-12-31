package to.bitkit.repositories

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.services.ActivityService
import to.bitkit.services.CoreService
import to.bitkit.test.BaseUnitTest
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Instant
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

/** The checks before a send of an invoice an earlier version may have paid over its node, which never runs here. */
class StoredLightningPaymentsTest : BaseUnitTest() {
    private val activityService = mock<ActivityService>()
    private val coreService = mock<CoreService> { on { activity } doReturn activityService }
    private val cacheData = MutableStateFlow(AppCacheData())
    private val cacheStore = mock<CacheStore> { on { data } doReturn cacheData }
    private val sut = StoredLightningPayments(
        coreService = coreService,
        cacheStore = cacheStore,
        clock = object : Clock {
            override fun now() = Instant.fromEpochSeconds(NOW)
        },
    )

    private val sparkFailed = SparkLightningSend.Found(SparkPaymentStatus.FAILED, null)
    private val sparkPending = SparkLightningSend.Found(SparkPaymentStatus.PENDING, null)
    private val sparkPaid = SparkLightningSend.Found(SparkPaymentStatus.COMPLETED, null)
    private val sparkAnswers =
        listOf(SparkLightningSend.NotFound, SparkLightningSend.Unavailable, sparkFailed, sparkPending, sparkPaid)

    @Before
    fun setUp() = store(row = null)

    @Test
    fun `an invoice stored as paid is already paid, whatever spark lists and also when it expired`() = test {
        store(PaymentState.SUCCEEDED)

        for (spark in sparkAnswers) {
            assertEquals(EarlierSend.Paid(HASH), refusal(spark), "$spark")
            assertEquals(EarlierSend.Paid(HASH), refusal(spark, expiresAt = NOW), "$spark")
        }
    }

    @Test
    fun `a kept node send holds its invoice until it expires, also beside a failed row`() = test {
        for (row in listOf(null, PaymentState.FAILED, PaymentState.PENDING)) {
            store(row, kept = listOf(HASH))

            for (spark in sparkAnswers - sparkPaid) {
                assertEquals(EarlierSend.Pending(HASH), refusal(spark), "$row $spark")
            }
            assertEquals(EarlierSend.Pending(HASH), refusal(expiresAt = null), "$row")
            // Its own expiry was never kept, so the one of the invoice being paid ends it
            assertNull(refusal(expiresAt = NOW), "$row")
        }
    }

    @Test
    fun `an invoice spark paid is left to spark`() = test {
        store(PaymentState.FAILED, kept = listOf(HASH))

        assertNull(refusal(sparkPaid))
    }

    @Test
    fun `a pending row holds the invoice only while spark holds no send of it`() = test {
        store(PaymentState.PENDING)

        assertEquals(EarlierSend.Pending(HASH), refusal(SparkLightningSend.NotFound))
        assertEquals(EarlierSend.Pending(HASH), refusal(SparkLightningSend.Unavailable))
        assertNull(refusal(sparkPending))
        assertNull(refusal(sparkFailed))
        assertNull(refusal(SparkLightningSend.NotFound, expiresAt = NOW))
    }

    @Test
    fun `an invoice with a failed row or none goes on to spark`() = test {
        for (row in listOf(null, PaymentState.FAILED)) {
            store(row, kept = listOf("other"))

            for (spark in sparkAnswers) assertNull(refusal(spark), "$row $spark")
        }
    }

    @Test
    fun `what cannot be read holds the invoice`() = test {
        whenever(cacheStore.data).thenReturn(flow { throw IOException("disk") })
        assertEquals(EarlierSend.Pending(HASH), refusal())
        assertEquals(StoredLightningPayment.Pending, sut.status(HASH))

        whenever(cacheStore.data).thenReturn(cacheData)
        whenever { activityService.getActivity(HASH) }.thenAnswer { throw IOException("disk") }
        assertEquals(EarlierSend.Pending(HASH), refusal())
        assertEquals(StoredLightningPayment.Pending, sut.status(HASH))
    }

    @Test
    fun `the marks of an earlier version hold nothing`() = test {
        for (isSeeded in listOf(false, true)) {
            cacheData.value = AppCacheData(ldkSendHashesSeeded = isSeeded, ldkHistoryUnseededSince = NOW)

            assertNull(refusal())
        }
    }

    @Test
    fun `the status names what is stored and never reads an expiry`() = test {
        assertEquals(StoredLightningPayment.NotKnown, sut.status(HASH))
        store(PaymentState.FAILED)
        assertEquals(StoredLightningPayment.Failed, sut.status(HASH.uppercase()))
        store(PaymentState.FAILED, kept = listOf(HASH))
        assertEquals(StoredLightningPayment.Pending, sut.status(HASH.uppercase()))
        store(PaymentState.SUCCEEDED, kept = listOf(HASH))
        assertEquals(StoredLightningPayment.Paid(1_000uL, 2uL, null), sut.status(HASH))
    }

    @Test
    fun `a received payment is no send`() = test {
        store(PaymentState.SUCCEEDED, type = PaymentType.RECEIVED)

        assertNull(refusal())
        assertEquals(StoredLightningPayment.NotKnown, sut.status(HASH))
    }

    private suspend fun refusal(
        spark: SparkLightningSend = SparkLightningSend.NotFound,
        expiresAt: Long? = NOW + 1,
    ) = sut.refusal(HASH, expiresAt) { spark }

    private fun store(
        row: PaymentState?,
        kept: List<String> = emptyList(),
        type: PaymentType = PaymentType.SENT,
    ) {
        cacheData.value = AppCacheData(ldkSendHashes = kept)
        val activity = row?.let { state ->
            val payment = mock<LightningActivity> {
                on { txType } doReturn type
                on { status } doReturn state
                on { value } doReturn 1_000uL
                on { fee } doReturn 2uL
                on { preimage } doReturn null
            }
            Activity.Lightning(payment)
        }
        whenever { activityService.getActivity(HASH) }.thenReturn(activity)
    }

    private companion object {
        const val HASH = "ab12"
        const val NOW = 1_800_000_000L
    }
}
