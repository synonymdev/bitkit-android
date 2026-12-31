package to.bitkit.repositories

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityFilter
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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

/** The checks before a send of an invoice an earlier version may have paid over its node, which never runs here. */
class StoredLightningPaymentsTest : BaseUnitTest() {
    private val activityService = mock<ActivityService>()
    private val coreService = mock<CoreService> { on { activity } doReturn activityService }
    private val cacheData = MutableStateFlow(AppCacheData())
    private var rowTime = NOW - 1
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

    @Test
    fun `a send has the state of what is stored and of spark`() = test {
        val cases = listOf(
            // stored row, kept hash, spark, expected
            Case(null, false, SparkLightningSend.NotFound, null),
            Case(null, false, SparkLightningSend.Unavailable, PaymentState.PENDING),
            Case(null, true, SparkLightningSend.NotFound, PaymentState.PENDING),
            Case(null, false, sparkPaid, PaymentState.SUCCEEDED),
            Case(null, false, sparkFailed, PaymentState.FAILED),
            Case(PaymentState.FAILED, false, SparkLightningSend.NotFound, PaymentState.FAILED),
            Case(PaymentState.FAILED, true, SparkLightningSend.NotFound, PaymentState.PENDING),
            Case(PaymentState.FAILED, true, sparkFailed, PaymentState.PENDING),
            Case(PaymentState.FAILED, true, sparkPaid, PaymentState.SUCCEEDED),
            Case(PaymentState.FAILED, false, sparkPending, PaymentState.PENDING),
            Case(PaymentState.PENDING, false, sparkFailed, PaymentState.FAILED),
            Case(PaymentState.PENDING, false, SparkLightningSend.NotFound, PaymentState.PENDING),
            Case(PaymentState.SUCCEEDED, true, sparkFailed, PaymentState.SUCCEEDED),
        )
        for (case in cases) {
            store(case.row, kept = listOf(HASH).filter { case.isKept })

            assertEquals(case.expected, sut.send(HASH.uppercase(), case.spark).state, "$case")
        }
    }

    @Test
    fun `on a restored wallet a failed row alone does not tell that the payment failed`() = test {
        store(PaymentState.FAILED, restoredAt = NOW)
        assertNull(sut.send(HASH, SparkLightningSend.NotFound).state)
        assertEquals(listOf(LightningSend(HASH, state = null)), sut.sends(emptyMap()))
        assertEquals(PaymentState.FAILED, sut.send(HASH, sparkFailed).state)

        store(PaymentState.FAILED, kept = listOf(HASH), restoredAt = NOW)
        assertEquals(PaymentState.PENDING, sut.send(HASH, SparkLightningSend.NotFound).state)
        assertEquals(PaymentState.PENDING, sut.sends(emptyMap()).single().state)
    }

    @Test
    fun `a failed row older than this version tells nothing where no node sends were kept`() = test {
        store(PaymentState.FAILED, isSeeded = false)
        assertNull(sut.send(HASH, SparkLightningSend.NotFound).state)
        assertEquals(listOf(LightningSend(HASH, state = null)), sut.sends(emptyMap()))
        assertEquals(PaymentState.FAILED, sut.send(HASH, sparkFailed).state)

        rowTime = NOW + 1
        store(PaymentState.FAILED, isSeeded = false)
        assertEquals(PaymentState.FAILED, sut.send(HASH, SparkLightningSend.NotFound).state)
        assertEquals(PaymentState.FAILED, sut.sends(emptyMap()).single().state)

        // On a restored wallet also a new row can hide an earlier send that the backup lacks
        store(PaymentState.FAILED, restoredAt = NOW)
        assertNull(sut.send(HASH, SparkLightningSend.NotFound).state)
    }

    @Test
    fun `the sends are the stored ones, the kept ones and those of spark, once each`() = test {
        store(PaymentState.SUCCEEDED, kept = listOf("kept"))

        val spark = mapOf(HASH.uppercase() to SparkPaymentStatus.FAILED, "spark" to SparkPaymentStatus.PENDING)
        val sends = sut.sends(spark)

        val expected = setOf(
            LightningSend(HASH, PaymentState.SUCCEEDED, amountSats = 1_000uL),
            LightningSend("kept", PaymentState.PENDING),
            LightningSend("spark", PaymentState.PENDING),
        )
        assertEquals(expected, sends.toSet())
        assertEquals(expected.size, sends.size)
    }

    @Test
    fun `the amount of a failed row is of an attempt that did not pay`() = test {
        store(PaymentState.FAILED, kept = listOf(HASH))
        assertNull(sut.sends(emptyMap()).single().amountSats)

        store(PaymentState.PENDING)
        assertEquals(1_000uL, sut.sends(emptyMap()).single().amountSats)
    }

    @Test
    fun `the list of sends fails when the stored ones cannot be read`() = test {
        whenever { activityService.get(filter = ActivityFilter.LIGHTNING, txType = PaymentType.SENT) }
            .thenAnswer { throw IOException("disk") }

        assertFailsWith<IOException> { sut.sends(emptyMap()) }
    }

    @Test
    fun `only a paid received row is received`() = test {
        store(PaymentState.SUCCEEDED, type = PaymentType.RECEIVED)
        assertTrue(sut.isReceived(HASH.uppercase()))

        store(PaymentState.PENDING, type = PaymentType.RECEIVED)
        assertFalse(sut.isReceived(HASH))
        store(PaymentState.SUCCEEDED)
        assertFalse(sut.isReceived(HASH))
        whenever { activityService.getActivity(HASH) }.thenAnswer { throw IOException("disk") }
        assertFalse(sut.isReceived(HASH))
    }

    private data class Case(
        val row: PaymentState?,
        val isKept: Boolean,
        val spark: SparkLightningSend,
        val expected: PaymentState?,
    )

    private suspend fun refusal(
        spark: SparkLightningSend = SparkLightningSend.NotFound,
        expiresAt: Long? = NOW + 1,
    ) = sut.refusal(HASH, expiresAt) { spark }

    private fun store(
        row: PaymentState?,
        kept: List<String> = emptyList(),
        type: PaymentType = PaymentType.SENT,
        restoredAt: Long? = null,
        isSeeded: Boolean = true,
    ) {
        cacheData.value = AppCacheData(
            ldkSendHashes = kept,
            ldkSendHashesSeeded = isSeeded,
            sparkOnlySince = NOW,
            sparkRestoredAt = restoredAt,
        )
        val activity = row?.let { state ->
            val payment = mock<LightningActivity> {
                on { id } doReturn HASH
                on { txType } doReturn type
                on { status } doReturn state
                on { value } doReturn 1_000uL
                on { timestamp } doReturn rowTime.toULong()
                on { fee } doReturn 2uL
                on { preimage } doReturn null
            }
            Activity.Lightning(payment)
        }
        whenever { activityService.getActivity(HASH) }.thenReturn(activity)
        whenever { activityService.get(filter = ActivityFilter.LIGHTNING, txType = PaymentType.SENT) }
            .thenReturn(listOfNotNull(activity).filter { type == PaymentType.SENT })
    }

    private companion object {
        const val HASH = "ab12"
        const val NOW = 1_800_000_000L
    }
}
