package to.bitkit.services

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.getActivityById
import com.synonym.bitkitcore.updateActivity
import com.synonym.bitkitcore.upsertActivity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.async.ServiceQueue
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.ext.create
import to.bitkit.ext.scopedActivityId
import to.bitkit.models.WalletScope
import to.bitkit.repositories.PrivatePaykitContactResolver
import to.bitkit.services.paykit.PaykitMethodAttempt
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.connectionRecoveryFixture
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ActivityServiceLightningMessageTest : BaseUnitTest() {
    companion object {
        private const val BITKIT_CORE_FFI_CLASS = "com.synonym.bitkitcore.Bitkitcore_androidKt"
        private const val HASH = "payment-hash"
        private const val COMMENT = "thanks"
        private val DESCRIPTION_HASH = "a".repeat(64)
    }

    private val cacheStore = mock<CacheStore>()
    private val lightningService = mock<LightningService>()
    private val contactResolver = mock<PrivatePaykitContactResolver>()

    // Pays 5,000 sats at 300 s to the invoice whose first try the node has as failed at 200 s.
    private val again = PaykitMethodAttempt(
        attemptId = "again",
        endpoint = "btc-lightning-bolt11",
        payload = "invoice",
        amountValue = "0.00005",
        rail = PaykitMethodAttempt.Rail.LIGHTNING,
        createdAtMs = 300_500,
        earlierNodeRecordMs = 200_000,
    )

    private var row: Activity? = null

    @Test
    fun `the comment of a payment is set without asking the node`() = coreTest {
        for (message in listOf("", DESCRIPTION_HASH)) {
            val paid = sent(status = PaymentState.SUCCEEDED, message = message, preimage = "pre")
            row = Activity.Lightning(paid)

            sut().setLightningMessageIfEmpty(HASH, COMMENT)

            assertEquals(paid.copy(message = COMMENT), (row as Activity.Lightning).v1)
        }
        verify(cacheStore, times(2)).removePendingLightningMessage(HASH)
        verifyNoInteractions(lightningService)
    }

    @Test
    fun `a note saved on a payment stays when its comment is set`() = coreTest {
        val noted = sent(status = PaymentState.SUCCEEDED, message = "Lunch")
        row = Activity.Lightning(noted)

        sut().setLightningMessageIfEmpty(HASH, COMMENT)

        assertEquals(noted, (row as Activity.Lightning).v1)
        verify(cacheStore).removePendingLightningMessage(HASH)
    }

    @Test
    fun `set message keeps the pending comment when the row does not exist yet`() = coreTest {
        sut().setLightningMessageIfEmpty(HASH, COMMENT)

        assertNull(row)
        verify(cacheStore, never()).removePendingLightningMessage(any())
    }

    @Test
    fun `a send that went through is recorded without the list of all payments`() = coreTest {
        row = Activity.Lightning(sent(status = PaymentState.PENDING, message = COMMENT))
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        whenever(lightningService.paidSend(HASH)).thenReturn(payment())

        sut().handlePaymentEvent(HASH)

        val stored = (row as Activity.Lightning).v1
        assertEquals(PaymentState.SUCCEEDED, stored.status)
        assertEquals("pre", stored.preimage)
        assertEquals(COMMENT, stored.message)
        verify(lightningService, never()).listPayments()
    }

    @Test
    fun `payment sync creates the row with the pending comment and clears it`() = coreTest {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(pendingLightningMessages = mapOf(HASH to COMMENT))))

        sut().syncLdkNodePaymentsToActivities({ listOf(payment()) })

        val stored = (row as Activity.Lightning).v1
        assertEquals(COMMENT, stored.message)
        assertEquals(PaymentState.SUCCEEDED, stored.status)
        verify(cacheStore).removePendingLightningMessage(HASH)
    }

    @Test
    fun `payment sync replaces the description hash on an existing row with the pending comment`() = coreTest {
        row = Activity.Lightning(sent(status = PaymentState.PENDING, message = DESCRIPTION_HASH))
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(pendingLightningMessages = mapOf(HASH to COMMENT))))

        sut().syncLdkNodePaymentsToActivities({ listOf(payment()) })

        val stored = (row as Activity.Lightning).v1
        assertEquals(COMMENT, stored.message)
        assertEquals(PaymentState.SUCCEEDED, stored.status)
        verify(cacheStore).removePendingLightningMessage(HASH)
    }

    @Test
    fun `payment sync keeps a comment stored while it read the pending messages`() = coreTest {
        row = Activity.Lightning(sent(status = PaymentState.PENDING, message = DESCRIPTION_HASH))
        val commentStoredMeanwhile: Flow<AppCacheData> = flow {
            row = Activity.Lightning(sent(status = PaymentState.PENDING, message = COMMENT))
            emit(AppCacheData())
        }
        whenever(cacheStore.data).thenReturn(commentStoredMeanwhile)

        sut().syncLdkNodePaymentsToActivities({ listOf(payment()) })

        val stored = (row as Activity.Lightning).v1
        assertEquals(COMMENT, stored.message)
        assertEquals(PaymentState.SUCCEEDED, stored.status)
    }

    @Test
    fun `payment sync keeps a pending spark retry over the channel's earlier failure`() = coreTest {
        val retry = sent(status = PaymentState.PENDING, message = "").copy(timestamp = 300uL, updatedAt = 300uL)
        row = Activity.Lightning(retry)
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(sparkSendHashes = listOf(HASH))))

        sut().syncLdkNodePaymentsToActivities({ listOf(payment().copy(status = PaymentStatus.FAILED)) })

        assertEquals(PaymentState.PENDING, (row as Activity.Lightning).v1.status)
    }

    @Test
    fun `payment sync fails a node send whose row was written after the node failed it`() = coreTest {
        row = Activity.Lightning(sent(status = PaymentState.PENDING, message = "").copy(updatedAt = 300uL))
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))

        sut().syncLdkNodePaymentsToActivities({ listOf(payment().copy(status = PaymentStatus.FAILED)) })

        assertEquals(PaymentState.FAILED, (row as Activity.Lightning).v1.status)
    }

    @Test
    fun `payment sync still fails the node's own earlier pending attempt`() = coreTest {
        row = Activity.Lightning(sent(status = PaymentState.PENDING, message = ""))
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))

        sut().syncLdkNodePaymentsToActivities({ listOf(payment().copy(status = PaymentStatus.FAILED)) })

        assertEquals(PaymentState.FAILED, (row as Activity.Lightning).v1.status)
    }

    @Test
    fun `an earlier try's failure shows as the payment of its invoice that is open`() = coreTest {
        val failure = payment().copy(status = PaymentStatus.FAILED)
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        whenever(contactResolver.paymentsMadeAgain()).thenReturn(mapOf(HASH to again))
        whenever(lightningService.listPayments()).thenReturn(listOf(failure))
        val reads = listOf<suspend () -> Unit>(
            { sut().syncLdkNodePaymentsToActivities({ listOf(failure) }) },
            { sut().handlePaymentEvent(HASH) },
        )
        for (read in reads) {
            for (status in listOf(null, PaymentState.FAILED, PaymentState.PENDING)) {
                row = status?.let { Activity.Lightning(sent(status = it, message = COMMENT)) }

                repeat(2) {
                    read()

                    val shown = (row as Activity.Lightning).v1
                    assertEquals(PaymentState.PENDING, shown.status, "$status")
                    assertEquals(5_000uL, shown.value, "$status")
                    assertEquals(300uL, shown.timestamp, "$status")
                }
            }
        }
    }

    @Test
    fun `an earlier failure shows as pending while another send of its invoice may be out`() = coreTest {
        val failure = payment().copy(status = PaymentStatus.FAILED, latestUpdateTimestamp = 200uL)
        whenever(contactResolver.paymentsMadeAgain()).thenReturn(emptyMap())
        whenever(cacheStore.data).thenReturn(
            flowOf(AppCacheData(ldkUncertainSends = setOf(HASH), ldkFailedBeforeUncertain = mapOf(HASH to 200))),
        )
        row = Activity.Lightning(sent(status = PaymentState.FAILED, message = ""))

        sut().syncLdkNodePaymentsToActivities({ listOf(failure) })
        assertEquals(PaymentState.PENDING, (row as Activity.Lightning).v1.status)

        sut().syncLdkNodePaymentsToActivities({ listOf(failure.copy(latestUpdateTimestamp = 201uL)) })
        assertEquals(PaymentState.FAILED, (row as Activity.Lightning).v1.status, "the later send's own failure")
    }

    @Test
    fun `an event reads the open payments only for a payment that failed`() = coreTest {
        val other = payment().copy(id = "other", status = PaymentStatus.FAILED)
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        whenever(lightningService.listPayments()).thenReturn(listOf(other, payment()))

        sut().handlePaymentEvent(HASH)

        assertEquals(PaymentState.SUCCEEDED, (row as Activity.Lightning).v1.status)
        verify(contactResolver, never()).paymentsMadeAgain()
    }

    @Test
    fun `no other failure shows as pending, nor does one end a success or bring back a deleted row`() = coreTest {
        val failure = payment().copy(status = PaymentStatus.FAILED)
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        whenever(contactResolver.paymentsMadeAgain()).thenReturn(mapOf(HASH to again))
        row = Activity.Lightning(sent(status = PaymentState.PENDING, message = ""))
        sut().syncLdkNodePaymentsToActivities({ listOf(failure.copy(latestUpdateTimestamp = 201uL)) })
        assertEquals(PaymentState.FAILED, (row as Activity.Lightning).v1.status, "The later payment failed")

        row = Activity.Lightning(sent(status = PaymentState.SUCCEEDED, message = "", preimage = "pre"))
        sut().syncLdkNodePaymentsToActivities({ listOf(failure) })
        assertEquals(PaymentState.SUCCEEDED, (row as Activity.Lightning).v1.status)

        row = null
        val deleted = AppCacheData(deletedActivities = listOf(scopedActivityId(WalletScope.default, HASH)))
        whenever(cacheStore.data).thenReturn(flowOf(deleted))
        sut().syncLdkNodePaymentsToActivities({ listOf(failure) })
        assertNull(row)

        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        whenever(contactResolver.paymentsMadeAgain()).thenThrow(IllegalStateException("unreadable"))
        sut().syncLdkNodePaymentsToActivities({ listOf(failure) })
        assertEquals(PaymentState.FAILED, (row as Activity.Lightning).v1.status, "The sync goes on")
    }

    @Test
    fun `payment sync keeps a succeeded row over an older pending snapshot`() = coreTest {
        row = Activity.Lightning(sent(status = PaymentState.SUCCEEDED, message = "", fee = 1uL, preimage = "pre"))
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))

        sut().syncLdkNodePaymentsToActivities({ listOf(payment().copy(status = PaymentStatus.PENDING)) })

        assertEquals(PaymentState.SUCCEEDED, (row as Activity.Lightning).v1.status)
    }

    @Test
    fun `a contact goes onto the row as it is by then, and only where it has none and none was removed`() = coreTest {
        val paid = sent(status = PaymentState.SUCCEEDED, message = COMMENT, fee = 1uL, preimage = "pre")
        row = Activity.Lightning(paid)
        val detached = AppCacheData(detachedActivityContacts = setOf(scopedActivityId(paid.walletId, HASH)))
        whenever(cacheStore.data).thenReturn(flowOf(detached), flowOf(AppCacheData()))

        assertFalse(sut().setStoredContactIfNone(HASH, paid.walletId, "payee"))
        assertEquals(paid, (row as Activity.Lightning).v1)
        assertTrue(sut().setStoredContactIfNone(HASH, paid.walletId, "payee"))
        assertFalse(sut().setStoredContactIfNone(HASH, paid.walletId, "other"))

        assertEquals(paid.copy(contact = "payee"), (row as Activity.Lightning).v1)
    }

    @Test
    fun `only a pending send's row ends as failed and keeps its details`() = coreTest {
        val pending = sent(status = PaymentState.PENDING, message = COMMENT)
        row = Activity.Lightning(pending)
        assertEquals(PaymentState.FAILED, sut().failPendingLightningSend(HASH))
        assertEquals(pending.copy(status = PaymentState.FAILED), (row as Activity.Lightning).v1)

        val paid = pending.copy(status = PaymentState.SUCCEEDED)
        row = Activity.Lightning(paid)
        assertEquals(PaymentState.SUCCEEDED, sut().failPendingLightningSend(HASH))
        assertEquals(paid, (row as Activity.Lightning).v1)

        val received = pending.copy(txType = PaymentType.RECEIVED)
        row = Activity.Lightning(received)
        assertNull(sut().failPendingLightningSend(HASH))
        assertEquals(received, (row as Activity.Lightning).v1)
    }

    private fun coreTest(block: suspend () -> Unit) = test {
        ServiceQueue.CORE.background {
            mockStatic(Class.forName(BITKIT_CORE_FFI_CLASS)).use { native ->
                native.`when`<Activity?> { getActivityById(any(), any()) }.thenAnswer { row }
                native.`when`<Unit> { updateActivity(any(), any()) }.thenAnswer {
                    row = it.arguments[1] as Activity
                    null
                }
                native.`when`<Unit> { upsertActivity(any()) }.thenAnswer {
                    row = it.arguments[0] as Activity
                    null
                }
                block()
            }
        }
    }

    private fun sut() = ActivityService(
        coreService = mock(),
        cacheStore = cacheStore,
        lightningService = lightningService,
        settingsStore = mock(),
        connectionRecovery = { connectionRecoveryFixture(mock()) },
        privatePaykitContactResolver = { contactResolver },
    )

    private fun sent(
        status: PaymentState,
        message: String,
        fee: ULong = 0uL,
        preimage: String? = null,
    ) = LightningActivity.create(
        id = HASH,
        txType = PaymentType.SENT,
        status = status,
        value = 22uL,
        invoice = "invoice",
        timestamp = 100uL,
        fee = fee,
        message = message,
        preimage = preimage,
    )

    private fun payment() = PaymentDetails(
        id = HASH,
        kind = PaymentKind.Bolt11(
            hash = HASH,
            preimage = "pre",
            secret = null,
            description = DESCRIPTION_HASH,
            bolt11 = "invoice",
        ),
        amountMsat = 22_000uL,
        feePaidMsat = 1_000uL,
        direction = PaymentDirection.OUTBOUND,
        status = PaymentStatus.SUCCEEDED,
        latestUpdateTimestamp = 200uL,
    )
}
