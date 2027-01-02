package to.bitkit.repositories

import com.synonym.bitkitcore.PubkySwapException
import com.synonym.bitkitcore.PubkySwapRestoreReport
import com.synonym.bitkitcore.PubkySwapRoutePayment
import com.synonym.bitkitcore.PubkySwapRouteState
import com.synonym.bitkitcore.PubkySwapRouteStatus
import com.synonym.bitkitcore.PubkySwapSentPayment
import com.synonym.bitkitcore.pubkySwapsAdvance
import com.synonym.bitkitcore.pubkySwapsCommitRoute
import com.synonym.bitkitcore.pubkySwapsRestore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.ext.WipeDrainTimeout
import to.bitkit.models.PubkyProfile
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.GivenAddressFixture
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

class PubkySwapsRouteRepoTest : BaseUnitTest() {
    companion object {
        private const val SWAP_ID = "swap"
        private const val CLAIM_TXID = "claim"
        private const val CONFIRMED_CLAIM_TXID = "confirmed"
        private const val HOLD_HASH = "hold"

        /** The Kotlin facade holding bitkit-core's top-level functions, which Kotlin sources cannot name. */
        private val CORE: Class<*> = Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")
    }

    /** A swap polls until it ends, so one a failing test leaves behind would keep the whole run from ending. */
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val keychain = mock<Keychain>()
    private val contacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
    private val pubkyRepo = mock<PubkyRepo> { on { contacts } doReturn contacts }
    private val nodeEvents = MutableSharedFlow<Event>()
    private val lightningRepo = mock<LightningRepo> { on { nodeEvents } doReturn nodeEvents }
    private val cacheData = MutableStateFlow(AppCacheData())
    private val cacheStore = mock<CacheStore> { on { data } doReturn cacheData }
    private val addressReservationRepo = mock<PrivatePaykitAddressReservationRepo>()
    private lateinit var sut: PubkySwapsRouteRepo

    @Before
    fun setUp() {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("mnemonic")
        whenever { cacheStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            cacheData.update(transform)
        }
        sut = createSut(addressReservationRepo)
    }

    private fun createSut(reservations: PrivatePaykitAddressReservationRepo) = PubkySwapsRouteRepo(
        ioDispatcher = testDispatcher,
        keychain = keychain,
        pubkyRepo = pubkyRepo,
        lightningRepo = lightningRepo,
        cacheStore = cacheStore,
        addressReservationRepo = reservations,
    )

    @Test
    fun `awaitClaim finishes once the claim is broadcast`() = test {
        val txid = advancing(
            PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u),
            PubkySwapRouteState.ClaimBroadcast(CLAIM_TXID),
            PubkySwapRouteState.Claimed(CONFIRMED_CLAIM_TXID),
        ) { sut.awaitClaim(SWAP_ID, timeout = 1.minutes) }

        assertEquals(Result.success(CLAIM_TXID), txid)
    }

    @Test
    fun `awaitClaim keeps polling after a failed advance`() = test {
        val txid = advancing(
            AppError("electrum unreachable"),
            PubkySwapRouteState.ClaimBroadcast(CLAIM_TXID),
            PubkySwapRouteState.Claimed(CLAIM_TXID),
        ) { sut.awaitClaim(SWAP_ID, timeout = 1.minutes) }

        assertEquals(Result.success(CLAIM_TXID), txid)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `awaitClaim running out leaves the swap open and keeps advancing it`() = test {
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u)))
                .thenReturn(status(PubkySwapRouteState.Claimed(CONFIRMED_CLAIM_TXID)))

            val result = sut.awaitClaim(SWAP_ID, timeout = 1.seconds)
            advanceUntilIdle()

            assertIs<PubkySwapClaimTimeoutException>(result.exceptionOrNull())
            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, times(2))
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `awaitClaim keeps advancing the swap after its caller is cancelled`() = test {
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u)))
                .thenReturn(status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u)))
                .thenReturn(status(PubkySwapRouteState.Claimed(CONFIRMED_CLAIM_TXID)))

            val caller = launch { sut.awaitClaim(SWAP_ID) }
            runCurrent()
            caller.cancel()
            advanceUntilIdle()

            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, atLeast(3))
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `awaitClaim stops advancing the swap once its hold payment fails`() = test {
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u)))
            val holdFailure = CompletableDeferred<Unit>()
            cacheData.value = AppCacheData(unfinishedPubkySwaps = listOf(SWAP_ID))

            val result = async { sut.awaitClaim(SWAP_ID, holdFailure = holdFailure) }
            runCurrent()
            holdFailure.complete(Unit)
            advanceUntilIdle()

            assertIs<PubkySwapHoldFailedException>(result.await().exceptionOrNull())
            // The provider never funds a swap whose hold payment failed, so no later start resumes it.
            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, times(1))
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `awaitClaim keeps advancing the swap when its hold payment watch is cancelled`() = test {
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u)))
                .thenReturn(status(PubkySwapRouteState.ClaimBroadcast(CLAIM_TXID)))
                .thenReturn(status(PubkySwapRouteState.Claimed(CONFIRMED_CLAIM_TXID)))
            val holdFailure = CompletableDeferred<Unit>()

            val result = async { sut.awaitClaim(SWAP_ID, holdFailure = holdFailure) }
            runCurrent()
            holdFailure.cancel()
            advanceUntilIdle()

            assertEquals(Result.success(CLAIM_TXID), result.await())
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `commit keeps the swap to resume until its claim confirms`() = test {
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsCommitRoute(any(), any(), any(), anyOrNull()) } }
                .thenReturn(swapPayment())
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.ClaimBroadcast(CLAIM_TXID)))
                .thenReturn(status(PubkySwapRouteState.Claimed(CONFIRMED_CLAIM_TXID)))

            sut.commit("quote")
            assertEquals(listOf(SWAP_ID), cacheData.value.unfinishedPubkySwaps)

            sut.awaitClaim(SWAP_ID)
            advanceUntilIdle()
            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `resumeUnfinishedSwaps advances a stored swap past an hour until its claim confirms`() = test {
        cacheData.value = AppCacheData(unfinishedPubkySwaps = listOf(SWAP_ID))
        mockStatic(CORE).use { core ->
            var calls = 0
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }.thenAnswer {
                // At 30 s apart, 150 unconfirmed claims outlast an hour.
                if (++calls <= 150) {
                    status(PubkySwapRouteState.ClaimBroadcast(CLAIM_TXID))
                } else {
                    status(PubkySwapRouteState.Claimed(CONFIRMED_CLAIM_TXID))
                }
            }

            sut.resumeUnfinishedSwaps()
            advanceUntilIdle()

            assertEquals(151, calls)
            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `resumeUnfinishedSwaps drops a swap that failed`() = test {
        cacheData.value = AppCacheData(unfinishedPubkySwaps = listOf(SWAP_ID))
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.Failed("refunded")))

            sut.resumeUnfinishedSwaps()
            advanceUntilIdle()

            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `resumeUnfinishedSwaps drops a swap bitkit-core has no record of`() = test {
        cacheData.value = AppCacheData(unfinishedPubkySwaps = listOf(SWAP_ID))
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenThrow(PubkySwapException.NotFound("no swap record"))

            sut.resumeUnfinishedSwaps()
            advanceUntilIdle()

            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, times(1))
        }
    }

    @Test
    fun `restoredSwaps asks again only the providers it read in part`() = test {
        contacts.value = listOf(PubkyProfile.placeholder("provider-a"), PubkyProfile.placeholder("provider-b"))
        val asked = mutableListOf<List<String>>()
        val swaps = restoring(
            asked,
            report(restored = listOf("swap-a"), incomplete = listOf("provider-a")),
            report(restored = listOf("swap-a", "swap-a2")),
        ) { sut.restoredSwaps().take(2).toList() }

        assertEquals(listOf(listOf("swap-a"), listOf("swap-a2")), swaps.map { it.restored })
        assertEquals(listOf("provider-a"), asked.last())
    }

    @Test
    fun `restoredSwaps matches a hold invoice spark paid`() = test {
        contacts.value = listOf(PubkyProfile.placeholder("provider-a"))
        val sent = mutableListOf<PubkySwapSentPayment>()
        restoring(
            mutableListOf(),
            report(restored = listOf("swap-a")),
            sparkSends = listOf(SparkSentLightning(HOLD_HASH, 20_100uL, settled = true)),
            sentPayments = sent,
        ) { sut.restoredSwaps().first() }

        assertEquals(listOf(PubkySwapSentPayment(HOLD_HASH, 20_100uL, true)), sent)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `restoredSwaps asks no provider while spark can't list its sends`() = test {
        contacts.value = listOf(PubkyProfile.placeholder("provider-a"))
        val asked = mutableListOf<List<String>>()
        restoring(asked, report(), sparkSends = null) {
            backgroundScope.launch { sut.restoredSwaps().collect {} }
            advanceUntilIdle()
        }

        assertTrue(asked.isEmpty())
    }

    @Test
    fun `restoredSwaps waits for spark to list its sends, without using up its attempts`() = test {
        contacts.value = listOf(PubkyProfile.placeholder("provider-a"))
        val asked = mutableListOf<List<String>>()
        val swaps = restoring(asked, report(restored = listOf("swap-a"))) {
            whenever(lightningRepo.sparkLightningSends()).thenReturn(null, null, null, null, emptyList())
            sut.restoredSwaps().first()
        }

        assertEquals(listOf("swap-a"), swaps.restored)
        assertEquals(listOf(listOf("provider-a")), asked)
    }

    @Test
    fun `restoredSwaps reports the swaps a call restored when a later call fails, and asks its providers again`() =
        test {
            val keys = (1..31).map { "provider-$it" }
            contacts.value = keys.map(PubkyProfile::placeholder)
            val asked = mutableListOf<List<String>>()
            val swaps = restoring(asked, report(restored = listOf("swap-a")), failingCalls = setOf(1)) {
                sut.restoredSwaps().first()
            }

            assertEquals(listOf("swap-a"), swaps.restored)
            assertEquals(asked.last(), swaps.incompleteProviders)
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `restoredSwaps asks the providers past bitkit-core's limit in another call`() = test {
        val keys = (1..31).map { "provider-$it" }
        contacts.value = keys.map(PubkyProfile::placeholder)
        val asked = mutableListOf<List<String>>()
        restoring(asked, report()) {
            backgroundScope.launch { sut.restoredSwaps().collect {} }
            advanceUntilIdle()
        }

        assertEquals(keys.toSet(), asked.flatten().toSet())
        assertTrue(asked.all { it.size <= 30 })
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `restoredSwaps restores again for contacts that load later`() = test {
        val asked = mutableListOf<List<String>>()
        restoring(asked, report()) {
            backgroundScope.launch { sut.restoredSwaps().collect {} }
            advanceUntilIdle()
            contacts.value = listOf(PubkyProfile.placeholder("provider-late"))
            advanceUntilIdle()
        }

        assertEquals(listOf("provider-late"), asked.last())
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `dropFailedSwap stops advancing a swap after its claim wait ran out`() = test {
        cacheData.value = AppCacheData(unfinishedPubkySwaps = listOf(SWAP_ID))
        mockStatic(CORE).use { core ->
            var calls = 0
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }.thenAnswer {
                calls++
                status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u))
            }

            sut.awaitClaim(SWAP_ID, timeout = 1.seconds)
            sut.dropFailedSwap(SWAP_ID)
            val callsAtDrop = calls
            advanceTimeBy(10.minutes)
            runCurrent()

            assertEquals(callsAtDrop, calls)
            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `restoredSwaps reveals one payout address for all its restores`() = test {
        contacts.value = listOf(PubkyProfile.placeholder("provider-a"))
        val asked = mutableListOf<List<String>>()
        restoring(asked, report(incomplete = listOf("provider-a"))) {
            backgroundScope.launch { sut.restoredSwaps().collect {} }
            advanceTimeBy(5.minutes)
            contacts.value = listOf(PubkyProfile.placeholder("provider-a"), PubkyProfile.placeholder("provider-b"))
            advanceTimeBy(5.minutes)
        }

        assertEquals(6, asked.size)
        verify(addressReservationRepo, times(1)).nextSavingsAddress()
    }

    @Test
    fun `a restored swap never pays out to an address a contact holds`() = test {
        val given = GivenAddressFixture(testDispatcher, lightningRepo).apply { stubLightningRepo() }
        contacts.value = listOf(PubkyProfile.placeholder("provider-a"))
        val payouts = mutableListOf<String>()
        restoring(mutableListOf(), report(restored = listOf("swap-a")), payouts = payouts) {
            createSut(given.reservations).restoredSwaps().first()
        }

        assertEquals(listOf(GivenAddressFixture.PAST_GIVEN), payouts)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `restoredSwaps after a wipe asks again the providers the wiped wallet read`() = test {
        contacts.value = listOf(PubkyProfile.placeholder("provider-a"))
        val asked = mutableListOf<List<String>>()
        restoring(asked, report()) {
            val first = backgroundScope.launch { sut.restoredSwaps().collect {} }
            advanceUntilIdle()
            sut.resetForWipe()
            advanceUntilIdle()
            assertTrue(first.isCompleted)

            backgroundScope.launch { sut.restoredSwaps().collect {} }
            advanceUntilIdle()
        }

        assertEquals(listOf(listOf("provider-a"), listOf("provider-a")), asked)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `resumeUnfinishedSwaps drops a swap whose hold payment failed while the app was closed`() = test {
        cacheData.value = AppCacheData(
            unfinishedPubkySwaps = listOf(SWAP_ID),
            pubkySwapHoldHashes = mapOf(SWAP_ID to HOLD_HASH),
        )
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(listOf(holdPayment(PaymentStatus.FAILED))))
        whenever(lightningRepo.sparkLightningSend(HOLD_HASH)).thenReturn(SparkLightningSend.NotFound)
        mockStatic(CORE).use { core ->
            sut.resumeUnfinishedSwaps()
            advanceUntilIdle()

            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, never())
            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
            assertEquals(emptyMap(), cacheData.value.pubkySwapHoldHashes)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `resumeUnfinishedSwaps keeps a swap whose failed hold payment was retried`() = test {
        cacheData.value = AppCacheData(
            unfinishedPubkySwaps = listOf(SWAP_ID),
            pubkySwapHoldHashes = mapOf(SWAP_ID to HOLD_HASH),
        )
        val retry = holdPayment(PaymentStatus.PENDING).copy(id = "retry")
        whenever(lightningRepo.getPayments())
            .thenReturn(Result.success(listOf(holdPayment(PaymentStatus.FAILED), retry)))
        whenever(lightningRepo.sparkLightningSend(HOLD_HASH)).thenReturn(SparkLightningSend.NotFound)
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }.thenAnswer {
                status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u))
            }

            sut.resumeUnfinishedSwaps()
            runCurrent()

            assertEquals(listOf(SWAP_ID), cacheData.value.unfinishedPubkySwaps)
            // Once the retry fails too, the swap is dropped and its polling ends.
            whenever(lightningRepo.getPayments()).thenReturn(
                Result.success(listOf(retry.copy(status = PaymentStatus.FAILED), holdPayment(PaymentStatus.FAILED))),
            )
            advanceUntilIdle()
            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
        }
    }

    @Test
    fun `resumeUnfinishedSwaps keeps a swap whose pending retry is listed before the failed attempt`() = test {
        assertRetryListedFirstKeepsSwap(PaymentStatus.PENDING)
    }

    @Test
    fun `resumeUnfinishedSwaps keeps a swap whose paid retry is listed before the failed attempt`() = test {
        assertRetryListedFirstKeepsSwap(PaymentStatus.SUCCEEDED)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `resumeUnfinishedSwaps drops a swap whose hold payment failed over spark`() = test {
        cacheData.value = AppCacheData(
            unfinishedPubkySwaps = listOf(SWAP_ID),
            pubkySwapHoldHashes = mapOf(SWAP_ID to HOLD_HASH),
        )
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(emptyList()))
        whenever(lightningRepo.sparkLightningSend(HOLD_HASH))
            .thenReturn(SparkLightningSend.Found(SparkPaymentStatus.FAILED, preimage = null))
        mockStatic(CORE).use { core ->
            sut.resumeUnfinishedSwaps()
            advanceUntilIdle()

            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, never())
            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `resumeUnfinishedSwaps keeps a swap spark failed while the node can't list its payments`() = test {
        cacheData.value = AppCacheData(
            unfinishedPubkySwaps = listOf(SWAP_ID),
            pubkySwapHoldHashes = mapOf(SWAP_ID to HOLD_HASH),
        )
        whenever(lightningRepo.getPayments()).thenReturn(Result.failure(AppError("node stopped")))
        whenever(lightningRepo.sparkLightningSend(HOLD_HASH))
            .thenReturn(SparkLightningSend.Found(SparkPaymentStatus.FAILED, preimage = null))
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }.thenAnswer {
                status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u))
            }

            sut.resumeUnfinishedSwaps()
            runCurrent()

            assertEquals(listOf(SWAP_ID), cacheData.value.unfinishedPubkySwaps)
            // Once the node lists the hold as failed too, the swap is dropped and its polling ends.
            whenever(lightningRepo.getPayments()).thenReturn(Result.success(listOf(holdPayment(PaymentStatus.FAILED))))
            advanceUntilIdle()
            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a hold payment failing stops its resumed swap`() = test {
        cacheData.value = AppCacheData(
            unfinishedPubkySwaps = listOf(SWAP_ID),
            pubkySwapHoldHashes = mapOf(SWAP_ID to HOLD_HASH),
        )
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(listOf(holdPayment(PaymentStatus.PENDING))))
        mockStatic(CORE).use { core ->
            var calls = 0
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }.thenAnswer {
                calls++
                status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u))
            }

            sut.resumeUnfinishedSwaps()
            runCurrent()
            whenever(lightningRepo.getPayments()).thenReturn(Result.success(listOf(holdPayment(PaymentStatus.FAILED))))
            whenever(lightningRepo.sparkLightningSend(HOLD_HASH)).thenReturn(SparkLightningSend.NotFound)
            nodeEvents.emit(Event.PaymentFailed(paymentId = HOLD_HASH, paymentHash = HOLD_HASH, reason = null))
            runCurrent()
            val callsAtFailure = calls
            advanceTimeBy(10.minutes)
            runCurrent()

            assertTrue(callsAtFailure > 0)
            assertEquals(callsAtFailure, calls)
            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `an earlier hold attempt failing keeps the swap whose retry is pending`() = test {
        cacheData.value = AppCacheData(
            unfinishedPubkySwaps = listOf(SWAP_ID),
            pubkySwapHoldHashes = mapOf(SWAP_ID to HOLD_HASH),
        )
        val retry = holdPayment(PaymentStatus.PENDING).copy(id = "retry")
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(listOf(retry)))
        whenever(lightningRepo.sparkLightningSend(HOLD_HASH)).thenReturn(SparkLightningSend.NotFound)
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }.thenAnswer {
                status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u))
            }

            sut.resumeUnfinishedSwaps()
            runCurrent()
            whenever(lightningRepo.getPayments())
                .thenReturn(Result.success(listOf(holdPayment(PaymentStatus.FAILED), retry)))
            nodeEvents.emit(Event.PaymentFailed(paymentId = HOLD_HASH, paymentHash = HOLD_HASH, reason = null))
            runCurrent()

            assertEquals(listOf(SWAP_ID), cacheData.value.unfinishedPubkySwaps)
            // The retry failing too drops the swap, which ends its polling.
            whenever(lightningRepo.getPayments()).thenReturn(
                Result.success(listOf(holdPayment(PaymentStatus.FAILED), retry.copy(status = PaymentStatus.FAILED))),
            )
            advanceUntilIdle()
            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a restored swap stops once the hold payment bitkit-core reports fails`() = test {
        // A restore tracks the swap with no hold payment on record.
        cacheData.value = AppCacheData(unfinishedPubkySwaps = listOf(SWAP_ID))
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(listOf(holdPayment(PaymentStatus.FAILED))))
        whenever(lightningRepo.sparkLightningSend(HOLD_HASH)).thenReturn(SparkLightningSend.NotFound)
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u), HOLD_HASH))

            sut.resumeUnfinishedSwaps()
            advanceTimeBy(10.minutes)
            runCurrent()
            val claim = sut.awaitClaim(SWAP_ID)
            val cache = cacheData.value
            // Ends any swap still advancing, so one that never stops fails the test instead of hanging it.
            sut.resetForWipe()

            // The first advance reports the hash, and the next check finds that payment failed.
            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, times(1))
            assertEquals(emptyList(), cache.unfinishedPubkySwaps)
            assertEquals(emptyMap(), cache.pubkySwapHoldHashes)
            assertIs<PubkySwapHoldFailedException>(claim.exceptionOrNull())
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a restored swap's claim wait stops when its hold failed before the hash was on record`() = test {
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(listOf(holdPayment(PaymentStatus.FAILED))))
        whenever(lightningRepo.sparkLightningSend(HOLD_HASH)).thenReturn(SparkLightningSend.NotFound)
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u), HOLD_HASH))
            sut.resumeUnfinishedSwaps()
            runCurrent()

            // A restore tracks the swap with no hold payment on record, so the failure event matches nothing.
            cacheData.value = AppCacheData(unfinishedPubkySwaps = listOf(SWAP_ID))
            nodeEvents.emit(Event.PaymentFailed(paymentId = HOLD_HASH, paymentHash = HOLD_HASH, reason = null))
            runCurrent()
            val claim = sut.awaitClaim(SWAP_ID)
            val cache = cacheData.value
            val claimAgain = sut.awaitClaim(SWAP_ID)
            sut.resetForWipe()

            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, times(1))
            assertIs<PubkySwapHoldFailedException>(claim.exceptionOrNull())
            assertEquals(emptyList(), cache.unfinishedPubkySwaps)
            assertEquals(emptyMap(), cache.pubkySwapHoldHashes)
            assertIs<PubkySwapHoldFailedException>(claimAgain.exceptionOrNull())
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a restored swap's claim wait stops once a later lookup finds its hold failed`() = test {
        // A restore tracks the swap with no hold payment on record.
        cacheData.value = AppCacheData(unfinishedPubkySwaps = listOf(SWAP_ID))
        // Spark has not synced at the first lookup, and the node's history fails to load at the second.
        whenever(lightningRepo.getPayments())
            .thenReturn(Result.success(listOf(holdPayment(PaymentStatus.FAILED))))
            .thenReturn(Result.failure(AppError("history unavailable")))
            .thenReturn(Result.success(listOf(holdPayment(PaymentStatus.FAILED))))
        whenever(lightningRepo.sparkLightningSend(HOLD_HASH))
            .thenReturn(SparkLightningSend.Unavailable)
            .thenReturn(SparkLightningSend.NotFound)
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u), HOLD_HASH))

            val claim = sut.awaitClaim(SWAP_ID)
            val cache = cacheData.value
            sut.resetForWipe()

            // Each advance after the hash is recorded checks the hold again, and the third lookup finds it failed.
            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, times(2))
            assertIs<PubkySwapHoldFailedException>(claim.exceptionOrNull())
            assertEquals(emptyList(), cache.unfinishedPubkySwaps)
            assertEquals(emptyMap(), cache.pubkySwapHoldHashes)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `the send flow's claim wait leaves its hold payment to the send flow`() = test {
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(listOf(holdPayment(PaymentStatus.FAILED))))
        whenever(lightningRepo.sparkLightningSend(HOLD_HASH)).thenReturn(SparkLightningSend.NotFound)
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsCommitRoute(any(), any(), any(), anyOrNull()) } }
                .thenReturn(swapPayment())
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u), HOLD_HASH))
                .thenReturn(status(PubkySwapRouteState.ClaimBroadcast(CLAIM_TXID), HOLD_HASH))
            sut.commit("quote")
            sut.watchHold(SWAP_ID, HOLD_HASH)

            // The send flow watches its own hold payment, so the history the lookup reads never ends this wait.
            val claim = sut.awaitClaim(SWAP_ID, holdFailure = CompletableDeferred<Unit>())
            sut.resetForWipe()

            assertEquals(Result.success(CLAIM_TXID), claim)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a claim wait never advances a swap dropped during its hold lookup`() = test {
        // A swap a restore found again, with its hold payment on record.
        cacheData.value = AppCacheData(
            unfinishedPubkySwaps = listOf(SWAP_ID),
            pubkySwapHoldHashes = mapOf(SWAP_ID to HOLD_HASH),
        )
        val lookup = CompletableDeferred<Unit>()
        whenever(lightningRepo.getPayments()).doSuspendableAnswer {
            lookup.await()
            // A stale answer, read before the node failed the payment.
            Result.success(listOf(holdPayment(PaymentStatus.PENDING)))
        }
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u), HOLD_HASH))

            val claim = async { sut.awaitClaim(SWAP_ID) }
            runCurrent()
            // The node's failure event drops the swap while the lookup is running.
            sut.dropFailedSwap(SWAP_ID)
            lookup.complete(Unit)
            advanceUntilIdle()

            assertIs<PubkySwapHoldFailedException>(claim.await().exceptionOrNull())
            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, never())
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `an advance keeps the hold payment the app recorded`() = test {
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(listOf(holdPayment(PaymentStatus.PENDING))))
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsCommitRoute(any(), any(), any(), anyOrNull()) } }
                .thenReturn(swapPayment())
            var calls = 0
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }.thenAnswer {
                calls++
                // Another hash than the recorded one, so a replaced record would show.
                status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u), "reported")
            }
            sut.commit("quote")
            sut.watchHold(SWAP_ID, HOLD_HASH)

            sut.resumeUnfinishedSwaps()
            advanceTimeBy(1.minutes)
            runCurrent()
            val recorded = cacheData.value.pubkySwapHoldHashes
            sut.resetForWipe()

            assertTrue(calls >= 2)
            assertEquals(mapOf(SWAP_ID to HOLD_HASH), recorded)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `dropFailedSwap stops a running claim wait`() = test {
        mockStatic(CORE).use { core ->
            var calls = 0
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }.thenAnswer {
                calls++
                status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u))
            }

            val claim = async { sut.awaitClaim(SWAP_ID) }
            runCurrent()
            sut.dropFailedSwap(SWAP_ID)
            advanceTimeBy(5.seconds)
            runCurrent()
            val callsAfterDrop = calls
            advanceTimeBy(20.minutes)
            runCurrent()

            assertIs<PubkySwapHoldFailedException>(claim.await().exceptionOrNull())
            assertEquals(callsAfterDrop, calls)
            assertIs<PubkySwapHoldFailedException>(sut.awaitClaim(SWAP_ID).exceptionOrNull())
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `resetForWipe stops a running claim wait`() = test {
        mockStatic(CORE).use { core ->
            var calls = 0
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }.thenAnswer {
                calls++
                status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u))
            }

            val caller = launch { sut.awaitClaim(SWAP_ID) }
            runCurrent()
            sut.resetForWipe()
            runCurrent()
            val callsAtWipe = calls
            advanceTimeBy(20.minutes)
            runCurrent()

            assertEquals(callsAtWipe, calls)
            assertTrue(caller.isCompleted)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a wipe waits for the step bitkit-core still runs for a stopped swap`() = test {
        mockStatic(CORE).use { core ->
            val step = CompletableDeferred<Unit>()
            var hasEnded = false
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }.doSuspendableAnswer {
                step.await()
                hasEnded = true
                status(PubkySwapRouteState.ClaimBroadcast(CLAIM_TXID))
            }
            val caller = launch { sut.awaitClaim(SWAP_ID) }
            runCurrent()
            sut.resetForWipe()
            runCurrent()
            assertTrue(caller.isCompleted)

            val wait = launch { sut.awaitStoppedWork() }
            runCurrent()
            assertFalse(wait.isCompleted)
            step.complete(Unit)
            runCurrent()

            assertTrue(hasEnded, "The claim isn't cut short")
            assertTrue(wait.isCompleted)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a wipe fails once a step bitkit-core runs takes too long`() = test {
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .doSuspendableAnswer { awaitCancellation() }
            launch { sut.awaitClaim(SWAP_ID) }
            runCurrent()
            sut.resetForWipe()

            assertFailsWith<WipeDrainTimeout> { sut.awaitStoppedWork() }
        }
    }

    @Test
    fun `a swap call whose secrets were read as the wipe began never starts, and the next wallet's does`() = test {
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.ClaimBroadcast(CLAIM_TXID)))
            whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenAnswer {
                sut.resetForWipe()
                null
            }

            val claim = sut.claimTxid(SWAP_ID)

            assertIs<PubkySwapWalletWipedException>(claim.exceptionOrNull())
            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, never())
            // The refused call holds up no wipe.
            sut.awaitStoppedWork()

            whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenReturn(null)
            assertEquals(Result.success(CLAIM_TXID), sut.claimTxid(SWAP_ID))
        }
    }

    @Test
    fun `a wipe beginning as a swap call is admitted neither starts it nor waits for it`() = test {
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.ClaimBroadcast(CLAIM_TXID)))
            var hasSecrets = false
            whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenAnswer {
                hasSecrets = true
                null
            }
            var drain: Job? = null
            whenever(keychain.loadWipePending()).thenAnswer {
                if (hasSecrets) {
                    sut.resetForWipe()
                    drain = launch { sut.awaitStoppedWork() }
                }
                null
            }

            val claim = sut.claimTxid(SWAP_ID)

            assertIs<PubkySwapWalletWipedException>(claim.exceptionOrNull())
            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, never())
            assertEquals(true, drain?.isCompleted)
        }
    }

    @Test
    fun `a swap call that read the erased wallet's secrets never starts once the wipe ended`() = test {
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.ClaimBroadcast(CLAIM_TXID)))
            var pendingWipe: String? = "intent"
            whenever(keychain.loadWipePending()).thenAnswer { pendingWipe }
            whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenAnswer {
                pendingWipe = null
                null
            }
            sut.resetForWipe()

            assertIs<PubkySwapWalletWipedException>(sut.claimTxid(SWAP_ID).exceptionOrNull())

            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, never())
        }
    }

    @Test
    fun `no swap call starts while a wipe is pending`() = test {
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.ClaimBroadcast(CLAIM_TXID)))
            core.`when`<Any> { runBlocking { pubkySwapsCommitRoute(any(), any(), any(), anyOrNull()) } }
                .thenReturn(swapPayment())
            whenever(keychain.loadWipePending()).thenReturn("intent")
            sut.resetForWipe()

            assertIs<PubkySwapWalletWipedException>(sut.claimTxid(SWAP_ID).exceptionOrNull())
            assertIs<PubkySwapWalletWipedException>(sut.commit("quote").exceptionOrNull())

            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, never())
            core.verify({ runBlocking { pubkySwapsCommitRoute(any(), any(), any(), anyOrNull()) } }, never())
            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a wipe landing as the claim wait ends leaves the swap for the restored wallet to advance`() = test {
        // The wait lets go of its hold payment watch once the poll completed, just before it hands the swap over to
        // advance: the wipe lands there.
        val holdFailure = mock<Job> {
            on { invokeOnCompletion(any()) } doReturn DisposableHandle { sut.resetForWipe() }
        }
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.ClaimBroadcast(CLAIM_TXID)))
                .thenReturn(status(PubkySwapRouteState.Claimed(CONFIRMED_CLAIM_TXID)))

            launch { sut.awaitClaim(SWAP_ID, timeout = 1.minutes, holdFailure = holdFailure) }
            advanceUntilIdle()

            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, times(1))

            cacheData.value = AppCacheData(unfinishedPubkySwaps = listOf(SWAP_ID))
            sut.resumeUnfinishedSwaps()
            advanceUntilIdle()

            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, times(2))
            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a wipe landing as resumeUnfinishedSwaps starts leaves the swap for the restored wallet to advance`() = test {
        val stored = AppCacheData(unfinishedPubkySwaps = listOf(SWAP_ID))
        // The wipe lands once the resume read the store, as it hands the swap over to advance.
        whenever(cacheStore.data).thenReturn(
            object : Flow<AppCacheData> {
                override suspend fun collect(collector: FlowCollector<AppCacheData>) {
                    sut.resetForWipe()
                    collector.emit(stored)
                }
            }
        )
        advancing(PubkySwapRouteState.Claimed(CONFIRMED_CLAIM_TXID)) {
            sut.resumeUnfinishedSwaps()
            advanceUntilIdle()
            whenever(cacheStore.data).thenReturn(cacheData)
            cacheData.value = stored

            sut.resumeUnfinishedSwaps()
            advanceUntilIdle()

            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `restoredSwaps leaves a swap dropped this session alone`() = test {
        contacts.value = listOf(PubkyProfile.placeholder("provider-a"))
        sut.dropFailedSwap(SWAP_ID)
        val asked = mutableListOf<List<String>>()
        val found = mutableListOf<RestoredPubkySwaps>()
        restoring(asked, report(known = listOf(SWAP_ID, "other-swap"))) {
            backgroundScope.launch { sut.restoredSwaps().collect { found += it } }
            advanceUntilIdle()
        }

        assertEquals(listOf(listOf("other-swap")), found.map { it.known })
        assertEquals(listOf("other-swap"), cacheData.value.unfinishedPubkySwaps)
    }

    @Test
    fun `claimTxid reads the claim once broadcast and nothing before`() = test {
        assertEquals(
            Result.success(null),
            advancing(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u)) { sut.claimTxid(SWAP_ID) },
        )
        assertEquals(
            Result.success(CLAIM_TXID),
            advancing(PubkySwapRouteState.ClaimBroadcast(CLAIM_TXID)) { sut.claimTxid(SWAP_ID) },
        )
        assertTrue(advancing(PubkySwapRouteState.Failed("refunded")) { sut.claimTxid(SWAP_ID) }.isFailure)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `claimInBackground stops once a wipe lands and hands over nothing`() = test {
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
                .thenReturn(status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u)))
                .thenReturn(status(PubkySwapRouteState.ClaimBroadcast(CLAIM_TXID)))
            var claimed: String? = null

            sut.claimInBackground(SWAP_ID) { claimed = it }
            runCurrent()
            sut.resetForWipe()
            advanceUntilIdle()

            core.verify({ runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }, times(1))
            assertNull(claimed)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `claimInBackground hands over the claim txid`() = test {
        val claimed = CompletableDeferred<String>()
        advancing(PubkySwapRouteState.ClaimBroadcast(CLAIM_TXID), PubkySwapRouteState.Claimed(CLAIM_TXID)) {
            sut.claimInBackground(SWAP_ID) { claimed.complete(it) }
            advanceUntilIdle()
        }

        assertEquals(CLAIM_TXID, claimed.await())
    }

    private suspend fun <T> restoring(
        asked: MutableList<List<String>>,
        vararg reports: PubkySwapRestoreReport,
        sparkSends: List<SparkSentLightning>? = emptyList(),
        sentPayments: MutableList<PubkySwapSentPayment> = mutableListOf(),
        failingCalls: Set<Int> = emptySet(),
        payouts: MutableList<String> = mutableListOf(),
        block: suspend () -> T,
    ): T {
        whenever(addressReservationRepo.nextSavingsAddress()).thenReturn(Result.success("bcrt1qpayout"))
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(emptyList()))
        whenever(lightningRepo.sparkLightningSends()).thenReturn(sparkSends)
        return mockStatic(CORE).use { core ->
            var call = 0
            core.`when`<Any> {
                runBlocking {
                    pubkySwapsRestore(any(), any(), any(), any(), eq(2uL), any(), any(), anyOrNull())
                }
            }.thenAnswer {
                @Suppress("UNCHECKED_CAST")
                asked += it.arguments[0] as List<String>
                @Suppress("UNCHECKED_CAST")
                sentPayments += it.arguments[1] as List<PubkySwapSentPayment>
                payouts += it.arguments[3] as String
                if (call in failingCalls) {
                    call++
                    error("restore failed")
                }
                reports[minOf(call++, reports.lastIndex)]
            }
            block()
        }
    }

    private fun swapPayment() = PubkySwapRoutePayment(
        swapId = SWAP_ID,
        invoice = "invoice",
        debitSat = 20_100u,
        deliveredSat = 20_000u,
        destinationAddress = "address",
        htlcAddress = "htlc",
        timeoutBlockHeight = 0u,
        providerTakesWake = false,
    )

    private fun report(
        restored: List<String> = emptyList(),
        incomplete: List<String> = emptyList(),
        known: List<String> = emptyList(),
    ) = PubkySwapRestoreReport(
        restored = restored,
        known = known,
        finished = emptyList(),
        incompleteProviders = incomplete,
    )

    private suspend fun <T> advancing(vararg answers: Any, block: suspend () -> T): T =
        mockStatic(CORE).use { core ->
            var stub = core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }
            answers.forEach { answer ->
                stub = when (answer) {
                    is Throwable -> stub.thenAnswer { throw answer }
                    else -> stub.thenReturn(status(answer as PubkySwapRouteState))
                }
            }
            block()
        }

    private fun status(state: PubkySwapRouteState, paymentHashHex: String = "") = PubkySwapRouteStatus(
        swapId = SWAP_ID,
        state = state,
        providerPubky = "provider",
        deliveredSat = 20_000u,
        destinationAddress = "address",
        paymentHashHex = paymentHashHex,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.assertRetryListedFirstKeepsSwap(retryStatus: PaymentStatus) {
        cacheData.value = AppCacheData(
            unfinishedPubkySwaps = listOf(SWAP_ID),
            pubkySwapHoldHashes = mapOf(SWAP_ID to HOLD_HASH),
        )
        val retry = holdPayment(retryStatus).copy(id = "retry")
        whenever(lightningRepo.getPayments())
            .thenReturn(Result.success(listOf(retry, holdPayment(PaymentStatus.FAILED))))
        whenever(lightningRepo.sparkLightningSend(HOLD_HASH)).thenReturn(SparkLightningSend.NotFound)
        mockStatic(CORE).use { core ->
            core.`when`<Any> { runBlocking { pubkySwapsAdvance(any(), any(), anyOrNull()) } }.thenAnswer {
                status(PubkySwapRouteState.AwaitingLockup(confirmations = 0u, required = 1u))
            }

            sut.resumeUnfinishedSwaps()
            runCurrent()

            assertEquals(listOf(SWAP_ID), cacheData.value.unfinishedPubkySwaps)
            // The retry failing too drops the swap, which ends its polling.
            whenever(lightningRepo.getPayments()).thenReturn(
                Result.success(listOf(retry.copy(status = PaymentStatus.FAILED), holdPayment(PaymentStatus.FAILED))),
            )
            advanceUntilIdle()
            assertEquals(emptyList(), cacheData.value.unfinishedPubkySwaps)
        }
    }

    private fun holdPayment(status: PaymentStatus) = PaymentDetails(
        id = HOLD_HASH,
        kind = PaymentKind.Bolt11(
            hash = HOLD_HASH,
            preimage = null,
            secret = null,
            description = null,
            bolt11 = "bolt11"
        ),
        amountMsat = 1_000_000uL,
        feePaidMsat = null,
        direction = PaymentDirection.OUTBOUND,
        status = status,
        latestUpdateTimestamp = 0uL,
    )
}
