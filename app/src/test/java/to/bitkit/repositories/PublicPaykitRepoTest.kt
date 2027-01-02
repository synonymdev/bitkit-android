package to.bitkit.repositories

import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.NetworkType
import com.synonym.bitkitcore.Scanner
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PublicEndpoint
import com.synonym.paykit.PublicationState
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletNotice
import com.synonym.paykit.WalletNoticeKind
import dagger.Lazy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.Event
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.PubkyStore
import to.bitkit.data.PubkyStoreData
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.UsdtPreference
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.CoreService
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitUsdtLiveRail
import to.bitkit.services.paykit.PaykitUsdtProfile
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class PublicPaykitRepoTest : BaseUnitTest() {
    companion object {
        private const val INVOICE = "lnbcrt1public"
        private const val NEW_INVOICE = "lnbcrt1replacement"
        private const val ADDRESS = "bcrt1qpublicaddress"
        private const val NEW_ADDRESS = "bcrt1qrotatedaddress"
        private val PAYMENT_HASH = byteArrayOf(1, 2, 3)
        private val IDENTITY_BYTES = ByteArray(32) { 1 }
        private val IDENTITY = checkNotNull(PubkyPublicKeyFormat.fromBytes(IDENTITY_BYTES))
        private const val USDT_ADDRESS = "0x00000000000000000000000000000000000000aa"
        private val ONCHAIN = checkNotNull(PaykitBitcoin.onchainIdentifier(ADDRESS))
    }

    private var now = Instant.fromEpochSeconds(1_800_000_000)
    private val clock = object : Clock {
        override fun now() = now
    }
    private val settings = MutableStateFlow(
        SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitUsdtEnabled = false,
        ),
    )
    private val nodeEvents = MutableSharedFlow<Event>()
    private val settingsStore = mock<SettingsStore>()
    private val lightningRepo = mock<LightningRepo>()
    private val coreService = mock<CoreService>()
    private val usdtRepo = mock<UsdtRepo>()
    private val reservations = mock<PrivatePaykitAddressReservationRepo>()
    private val pubkyData = MutableStateFlow(PubkyStoreData(legacyPaykitEndpointsRemoved = setOf(IDENTITY)))
    private val pubkyStore = mock<PubkyStore>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val usdtRail = mock<PaykitUsdtLiveRail>()
    private val wallet = mock<NativeWallet>()
    private val backupRepo = mock<BackupRepo>()
    private var held = listOf<PublicEndpoint>()
    private val isSetupPending = MutableStateFlow(false)
    private val deletedProfile = MutableStateFlow<String?>(null)
    private val isProfileUnread = MutableStateFlow(false)
    private val isWiping = MutableStateFlow(false)

    private val sut = PublicPaykitRepo(
        ioDispatcher = testDispatcher,
        settingsStore = settingsStore,
        lightningRepo = lightningRepo,
        coreService = coreService,
        usdtRepo = usdtRepo,
        usdtRail = Lazy { usdtRail },
        addressReservationRepo = reservations,
        pubkyStore = pubkyStore,
        pubkyRepo = Lazy { pubkyRepo },
        backupRepo = Lazy { backupRepo },
        clock = clock,
    )

    @Before
    fun setUp() {
        PublicPaykitRepo.lightningRouteHintsValidator = { true }
        whenever(settingsStore.data).thenReturn(settings)
        whenever(settingsStore.isPaykitSwitchOn).thenReturn(flowOf(true))
        whenever(pubkyStore.data).thenReturn(pubkyData)
        whenever(settingsStore.isPubkyProfileMissing).thenReturn(
            combine(isSetupPending, isProfileUnread, deletedProfile) { isPending, isUnread, deleted ->
                isPending || isUnread || deleted != null
            },
        )
        whenever(backupRepo.isWiping).thenReturn(isWiping)
        whenever { settingsStore.update(any()) }.thenAnswer {
            settings.update(it.getArgument<(SettingsData) -> SettingsData>(0))
        }
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)),
        )
        whenever(lightningRepo.nodeEvents).thenReturn(nodeEvents)
        whenever(lightningRepo.canReceive()).thenReturn(true)
        whenever { lightningRepo.needsSparkInvoice(any(), any()) }.thenReturn(false)
        whenever { lightningRepo.isSparkInvoice(any(), any()) }.thenReturn(false)
        whenever(lightningRepo.contactEndpointGoesToSpark()).thenReturn(null)
        whenever { lightningRepo.createInvoice(anyOrNull(), any(), any(), any()) }
            .thenReturn(Result.success(INVOICE), Result.success(NEW_INVOICE))
        whenever { coreService.decode(any()) }.thenAnswer { Scanner.Lightning(invoice(it.getArgument(0))) }
        whenever(usdtRepo.state).thenReturn(MutableStateFlow(UsdtWalletState()))
        whenever { reservations.currentOrRotatedPublicAddress(any()) }.thenReturn(Result.success(ADDRESS))
        whenever { wallet.identity() }.thenReturn(IDENTITY_BYTES)
        whenever { wallet.ownPublicEndpoints() }.thenAnswer { held }
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }.thenAnswer {
            held = it.getArgument(0)
            PublicationState.Published
        }
    }

    @After
    fun tearDown() {
        PublicPaykitRepo.lightningRouteHintsValidator = null
    }

    @Test
    fun `publishes the invoice and the reserved address with bare payloads and no deadline`() = test {
        sut.syncIfOwed(wallet)

        val offer = listOf(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE), PublicEndpoint(ONCHAIN, ADDRESS))
        verify(wallet).setPublicEndpoints(eq(offer), isNull())
        verify(reservations).currentOrRotatedPublicAddress(IDENTITY)
        assertEquals(INVOICE, settings.value.publicPaykitBolt11)
        assertEquals(PAYMENT_HASH.toHex(), settings.value.publicPaykitBolt11PaymentHash)
        assertEquals(
            now.toEpochMilliseconds() + 24.hours.inWholeMilliseconds,
            settings.value.publicPaykitBolt11ExpiresAtMillis,
        )
    }

    @Test
    fun `publishes only the payment options the settings share`() = test {
        settings.update { it.copy(publicPaykitLightningEnabled = false) }

        sut.syncIfOwed(wallet)

        verify(wallet).setPublicEndpoints(eq(listOf(PublicEndpoint(ONCHAIN, ADDRESS))), isNull())
        verify(lightningRepo, never()).createInvoice(anyOrNull(), any(), any(), any())
    }

    @Test
    fun `withdraws with an empty set when sharing is off`() = test {
        held = listOf(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE))
        settings.update { it.copy(sharesPublicPaykitEndpoints = false) }

        sut.syncIfOwed(wallet)

        verify(wallet).setPublicEndpoints(eq(emptyList()), isNull())
        verify(lightningRepo, never()).createInvoice(anyOrNull(), any(), any(), any())
    }

    @Test
    fun `a profile still being set up publishes nothing`() = test {
        isSetupPending.value = true

        sut.syncIfOwed(wallet)

        verify(wallet, times(1)).setPublicEndpoints(any(), anyOrNull())
        assertTrue(held.isEmpty())
        verify(lightningRepo, never()).createInvoice(anyOrNull(), any(), any(), any())
    }

    @Test
    fun `a profile found missing between two reads publishes nothing`() = test {
        isSetupPending.value = true
        // One edit changes both, so a read before it and one after it see neither.
        whenever(settingsStore.isPubkyProfileSetupPending).thenReturn(flowOf(false))
        whenever(settingsStore.isPubkyProfileUnread).thenReturn(flowOf(false))

        sut.syncIfOwed(wallet)

        assertTrue(held.isEmpty())
        verify(lightningRepo, never()).createInvoice(anyOrNull(), any(), any(), any())
    }

    @Test
    fun `a profile this wallet deleted withdraws what it published and publishes nothing`() = test {
        sut.syncIfOwed(wallet)
        deletedProfile.value = "pubky"

        sut.syncIfOwed(wallet)

        verify(wallet).setPublicEndpoints(eq(emptyList()), isNull())
    }

    @Test
    fun `nothing is shared before it is known whether there is a profile, and then at once`() = test {
        isProfileUnread.value = true
        val following = launch { sut.followSharing(wallet) }
        sut.syncIfOwed(wallet)
        assertEquals(emptyList(), held)
        verify(lightningRepo, never()).createInvoice(anyOrNull(), any(), any(), any())

        isProfileUnread.value = false
        assertTrue(held.isNotEmpty())
        following.cancel()
    }

    @Test
    fun `a wipe under way publishes nothing`() = test {
        isWiping.value = true

        sut.syncIfOwed(wallet)

        verify(wallet, never()).setPublicEndpoints(any(), anyOrNull())
    }

    @Test
    fun `a profile deleted remotely withdraws at the next receive`() = test {
        sut.syncIfOwed(wallet)
        isSetupPending.value = true

        sut.syncIfOwed(wallet)

        verify(wallet).setPublicEndpoints(eq(emptyList()), isNull())
    }

    @Test
    fun `a withdrawn offer's invoice coming due runs no pass`() = test {
        sut.syncIfOwed(wallet)
        isSetupPending.value = true
        sut.syncIfOwed(wallet)
        now += 23.hours + 31.minutes

        sut.syncIfOwed(wallet)

        verify(wallet, times(2)).setPublicEndpoints(any(), anyOrNull())
    }

    @Test
    fun `a wipe begun while the invoice is made publishes nothing`() = test {
        val making = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever { lightningRepo.createInvoice(anyOrNull(), any(), any(), any()) }.doSuspendableAnswer {
            making.complete(Unit)
            release.await()
            Result.success(INVOICE)
        }
        val pass = launch { sut.syncIfOwed(wallet) }
        making.await()

        isWiping.value = true
        release.complete(Unit)
        pass.join()

        assertEquals("", settings.value.publicPaykitBolt11)
        verify(wallet, never()).setPublicEndpoints(any(), anyOrNull())
    }

    @Test
    fun `offers again only when something asked for it`() = test {
        sut.syncIfOwed(wallet)
        sut.syncIfOwed(wallet)
        verify(wallet, times(1)).setPublicEndpoints(any(), anyOrNull())

        // Only Paykit knows whether the homeserver holds an unchanged offer.
        sut.requestSync()
        sut.syncIfOwed(wallet)
        sut.syncIfOwed(wallet)
        verify(wallet, times(2)).setPublicEndpoints(any(), anyOrNull())
    }

    @Test
    fun `reuses the cached invoice and replaces it within the refresh window`() = test {
        sut.syncIfOwed(wallet)
        now += 23.hours
        sut.syncIfOwed(wallet)
        verify(wallet, times(1)).setPublicEndpoints(any(), anyOrNull())

        now += 31.minutes
        sut.syncIfOwed(wallet)

        verify(wallet).setPublicEndpoints(
            eq(listOf(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, NEW_INVOICE), PublicEndpoint(ONCHAIN, ADDRESS))),
            isNull(),
        )
        assertEquals(NEW_INVOICE, settings.value.publicPaykitBolt11)
    }

    @Test
    fun `replaces the published invoice once it is paid`() = test {
        val job = launch { sut.watchReceipts() }
        sut.syncIfOwed(wallet)
        assertEquals(INVOICE, settings.value.publicPaykitBolt11)
        nodeEvents.emit(mock<Event.PaymentReceived> { on { paymentHash } doReturn PAYMENT_HASH.toHex() })

        assertEquals("", settings.value.publicPaykitBolt11)
        sut.syncIfOwed(wallet)
        assertEquals(NEW_INVOICE, settings.value.publicPaykitBolt11)
        job.cancel()
    }

    @Test
    fun `keeps the sync owed until the record is published`() = test {
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }.thenReturn(PublicationState.AwaitingRecord)

        sut.syncIfOwed(wallet)
        sut.syncIfOwed(wallet)

        verify(wallet, times(2)).setPublicEndpoints(any(), anyOrNull())
    }

    @Test
    fun `an edit refused until the signer renews the app stays owed until after a later receive`() = test {
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }
            .thenAnswer { throw WalletException.RetryLater(failure("record_renewal_refused")) }
            .thenAnswer {
                held = it.getArgument(0)
                PublicationState.Published
            }

        repeat(2) { sut.syncIfOwed(wallet) }

        assertTrue(held.isNotEmpty())
        verify(wallet, times(2)).setPublicEndpoints(any(), anyOrNull())
        verify(wallet, never()).receive()
    }

    @Test
    fun `an edit refused while a record read is owed stays owed until after a later receive`() = test {
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }
            .thenAnswer { throw WalletException.RetryLater(failure("record_read_owed")) }
            .thenAnswer {
                held = it.getArgument(0)
                PublicationState.Published
            }

        sut.syncIfOwed(wallet)
        verify(wallet, times(1)).setPublicEndpoints(any(), anyOrNull())
        assertTrue(held.isEmpty())

        sut.syncIfOwed(wallet)
        assertTrue(held.isNotEmpty())
        verify(wallet, never()).receive()
    }

    @Test
    fun `a notice whose withdrawal is refused while a record read is owed waits for a later receive`() = test {
        whenever { wallet.removePublicEndpoint(any()) }
            .thenAnswer { throw WalletException.RetryLater(failure("record_read_owed")) }
            .thenReturn(PublicationState.Published)
        val notice = notice(withdrawn = listOf(ONCHAIN))

        assertFailsWith<WalletException.RetryLater> { sut.handleNotice(wallet, notice) }
        verify(wallet, times(1)).removePublicEndpoint(ONCHAIN)
        verify(wallet, never()).acknowledgeNotice(any())

        assertTrue(sut.handleNotice(wallet, notice))
        verify(wallet).acknowledgeNotice("notice-1")
        verify(wallet, never()).receive()
    }

    @Test
    fun `keeps a pending change without sending it again`() = test {
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }
            .thenAnswer { throw WalletException.NeedsUser(failure("public_endpoint_change_pending")) }

        sut.syncIfOwed(wallet)
        sut.syncIfOwed(wallet)

        verify(wallet, times(1)).setPublicEndpoints(any(), anyOrNull())
        val pending = failure("public_endpoint_change_pending")
        assertTrue(PublicPaykitRepo.isChangePending(WalletException.Recovery(pending)))
        assertTrue(PublicPaykitRepo.isChangePending(WalletException.RetryLater(pending)))
        assertFalse(PublicPaykitRepo.isChangePending(WalletException.NeedsUser(failure("not_now"))))
    }

    @Test
    fun `a change Paykit reports unpublished is offered again`() = test {
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }
            .thenAnswer { throw WalletException.NeedsUser(failure("public_endpoint_change_pending")) }
            .thenAnswer {
                held = it.getArgument(0)
                PublicationState.Published
            }
        sut.syncIfOwed(wallet)

        sut.handleNotice(wallet, notice(withdrawn = emptyList()))
        sut.syncIfOwed(wallet)

        verify(wallet, times(2)).setPublicEndpoints(any(), anyOrNull())
        assertTrue(held.isNotEmpty())
    }

    @Test
    fun `a teardown withdraws although an earlier withdrawal still waits for its signing`() = test {
        held = listOf(PublicEndpoint(ONCHAIN, ADDRESS))
        settings.update { it.copy(sharesPublicPaykitEndpoints = false) }
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }
            .thenAnswer { throw WalletException.NeedsUser(failure("public_endpoint_change_pending")) }
            .thenAnswer {
                held = it.getArgument(0)
                PublicationState.Published
            }
        sut.syncIfOwed(wallet)

        sut.withdraw(wallet)

        assertTrue(held.isEmpty())
        assertTrue(sut.isTakenDown)
    }

    @Test
    fun `an open after a pending change offers afresh`() = test {
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }
            .thenAnswer { throw WalletException.NeedsUser(failure("public_endpoint_change_pending")) }
        sut.syncIfOwed(wallet)

        sut.resume()
        sut.syncIfOwed(wallet)

        verify(wallet, times(2)).setPublicEndpoints(any(), anyOrNull())
    }

    @Test
    fun `withdraws again what an unpublished change withdrew, then acknowledges`() = test {
        val notice = notice(withdrawn = listOf(PaykitBitcoin.LIGHTNING_BOLT11, ONCHAIN))

        assertTrue(sut.handleNotice(wallet, notice))

        val order = inOrder(wallet)
        order.verify(wallet).removePublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11)
        order.verify(wallet).removePublicEndpoint(ONCHAIN)
        order.verify(wallet).acknowledgeNotice("notice-1")
    }

    @Test
    fun `leaves the notice unacknowledged when a withdrawal fails`() = test {
        whenever { wallet.removePublicEndpoint(any()) }.thenAnswer {
            throw WalletException.NeedsUser(failure("usage"))
        }

        runSuspendCatching { sut.handleNotice(wallet, notice(withdrawn = listOf(ONCHAIN))) }

        verify(wallet, never()).acknowledgeNotice(any())
    }

    @Test
    fun `ignores other notices`() = test {
        val notice = mock<WalletNotice> { on { kind } doReturn WalletNoticeKind.HELD_WITHOUT_PAY }

        assertFalse(sut.handleNotice(wallet, notice))

        verify(wallet, never()).acknowledgeNotice(any())
    }

    @Test
    fun `publishing waits until the v0_1 endpoints are removed`() = test {
        pubkyData.value = PubkyStoreData()
        whenever { pubkyRepo.removeLegacyPaymentEndpointsFor(IDENTITY) }.thenReturn(false)

        sut.syncIfOwed(wallet)
        verify(wallet, never()).setPublicEndpoints(any(), anyOrNull())

        pubkyData.value = PubkyStoreData(legacyPaykitEndpointsRemoved = setOf(IDENTITY))
        sut.syncIfOwed(wallet)
        verify(wallet).setPublicEndpoints(any(), anyOrNull())
    }

    @Test
    fun `an identity with no v0_1 removal recorded removes them and publishes`() = test {
        pubkyData.value = PubkyStoreData()
        whenever { pubkyRepo.removeLegacyPaymentEndpointsFor(IDENTITY) }.thenReturn(true)

        sut.syncIfOwed(wallet)

        verify(wallet).setPublicEndpoints(any(), anyOrNull())
    }

    @Test
    fun `withdrawing does not wait for the v0_1 endpoints to be removed`() = test {
        sut.syncIfOwed(wallet)
        pubkyData.value = PubkyStoreData()
        settings.update { it.copy(sharesPublicPaykitEndpoints = false) }

        sut.syncIfOwed(wallet)

        verify(wallet).setPublicEndpoints(eq(emptyList()), anyOrNull())
        verify(pubkyRepo, never()).removeLegacyPaymentEndpointsFor(any())
    }

    @Test
    fun `a receipt naming the invoice's hash in upper case still replaces it`() = test {
        val job = launch { sut.watchReceipts() }
        sut.syncIfOwed(wallet)
        nodeEvents.emit(mock<Event.PaymentReceived> { on { paymentHash } doReturn PAYMENT_HASH.toHex().uppercase() })

        assertEquals("", settings.value.publicPaykitBolt11)
        job.cancel()
    }

    @Test
    fun `a channel change drops the invoice and publishes a new one`() = test {
        val job = launch { sut.watchReceipts() }
        sut.syncIfOwed(wallet)
        assertEquals(INVOICE, settings.value.publicPaykitBolt11)
        nodeEvents.emit(mock<Event.ChannelReady>())

        assertEquals("", settings.value.publicPaykitBolt11)
        sut.syncIfOwed(wallet)
        assertEquals(NEW_INVOICE, settings.value.publicPaykitBolt11)
        job.cancel()
    }

    @Test
    fun `the invoice joins the offer once the wallet can receive over lightning`() = test {
        whenever(lightningRepo.canReceive()).thenReturn(false)
        sut.syncIfOwed(wallet)
        assertTrue(held.none { it.identifier == PaykitBitcoin.LIGHTNING_BOLT11 })

        whenever(lightningRepo.canReceive()).thenReturn(true)
        sut.syncIfOwed(wallet)

        assertTrue(held.any { it.identifier == PaykitBitcoin.LIGHTNING_BOLT11 })
    }

    @Test
    fun `an invoice a channel change overtook is made again, so lightning stays offered`() = test {
        val job = launch { sut.watchReceipts() }
        var calls = 0
        whenever { lightningRepo.createInvoice(anyOrNull(), any(), any(), any()) }.doSuspendableAnswer {
            if (++calls == 1) nodeEvents.emit(mock<Event.ChannelReady>())
            Result.success(if (calls == 1) INVOICE else NEW_INVOICE)
        }

        sut.syncIfOwed(wallet)

        assertEquals(NEW_INVOICE, settings.value.publicPaykitBolt11)
        assertTrue(held.contains(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, NEW_INVOICE)))
        job.cancel()
    }

    @Test
    fun `an invoice made before its route hints are known is made again at the next pass`() = test {
        PublicPaykitRepo.lightningRouteHintsValidator = { false }
        sut.syncIfOwed(wallet)
        assertEquals("", settings.value.publicPaykitBolt11)
        assertTrue(held.none { it.identifier == PaykitBitcoin.LIGHTNING_BOLT11 })

        PublicPaykitRepo.lightningRouteHintsValidator = { true }
        sut.syncIfOwed(wallet)

        assertEquals(NEW_INVOICE, settings.value.publicPaykitBolt11)
        assertTrue(held.contains(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, NEW_INVOICE)))
    }

    @Test
    fun `an invoice spark made is offered without route hints, and made only once`() = test {
        PublicPaykitRepo.lightningRouteHintsValidator = { false }
        whenever { lightningRepo.isSparkInvoice(INVOICE, PAYMENT_HASH.toHex()) }.thenReturn(true)

        sut.syncIfOwed(wallet)
        sut.requestSync()
        sut.syncIfOwed(wallet)

        val offer = listOf(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE), PublicEndpoint(ONCHAIN, ADDRESS))
        verify(wallet, times(2)).setPublicEndpoints(eq(offer), isNull())
        assertEquals(INVOICE, settings.value.publicPaykitBolt11)
        verify(lightningRepo, times(1)).createInvoice(anyOrNull(), any(), any(), any())
    }

    @Test
    fun `a cached invoice that lost its route hints is replaced`() = test {
        sut.syncIfOwed(wallet)
        PublicPaykitRepo.lightningRouteHintsValidator = { it != INVOICE }

        sut.requestSync()
        sut.syncIfOwed(wallet)

        assertEquals(NEW_INVOICE, settings.value.publicPaykitBolt11)
    }

    @Test
    fun `a cached invoice spark should receive is replaced, and kept when the replacement fails`() = test {
        sut.syncIfOwed(wallet)
        whenever { lightningRepo.needsSparkInvoice(any(), any()) }.thenReturn(true)
        whenever { lightningRepo.createInvoice(anyOrNull(), any(), any(), any()) }
            .thenReturn(Result.failure(AppError("spark down")), Result.success(NEW_INVOICE))

        sut.requestSync()
        sut.syncIfOwed(wallet)
        assertEquals(INVOICE, settings.value.publicPaykitBolt11)
        assertTrue(held.contains(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))

        sut.syncIfOwed(wallet)
        assertEquals(NEW_INVOICE, settings.value.publicPaykitBolt11)
        assertTrue(held.contains(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, NEW_INVOICE)))
    }

    @Test
    fun `an invoice spark made before the node ran is replaced once the channels take it`() = test {
        val node = stubSparkInvoiceBeforeNodeRuns()
        sut.syncIfOwed(wallet)
        assertEquals(INVOICE, offeredInvoice())

        node.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        whenever(lightningRepo.contactEndpointGoesToSpark()).thenReturn(false)
        sut.syncIfOwed(wallet)
        assertEquals(NEW_INVOICE, offeredInvoice())
        assertEquals(NEW_INVOICE, settings.value.publicPaykitBolt11)

        sut.requestSync()
        sut.syncIfOwed(wallet)
        verify(lightningRepo, times(2)).createInvoice(anyOrNull(), any(), any(), any())
    }

    @Test
    fun `an invoice spark made is replaced once the channels take it though nothing else changed`() = test {
        whenever { lightningRepo.isSparkInvoice(eq(INVOICE), any()) }.thenReturn(true)
        whenever(lightningRepo.contactEndpointGoesToSpark()).thenReturn(true)
        repeat(2) { sut.syncIfOwed(wallet) }
        assertEquals(INVOICE, offeredInvoice())
        verify(wallet, times(1)).setPublicEndpoints(any(), anyOrNull())

        whenever(lightningRepo.contactEndpointGoesToSpark()).thenReturn(false)
        repeat(2) { sut.syncIfOwed(wallet) }
        assertEquals(NEW_INVOICE, offeredInvoice())
        verify(wallet, times(2)).setPublicEndpoints(any(), anyOrNull())
        verify(lightningRepo, times(2)).createInvoice(anyOrNull(), any(), any(), any())
    }

    @Test
    fun `an invoice spark made before the node ran stays while spark still takes it or nobody can tell`() = test {
        val node = stubSparkInvoiceBeforeNodeRuns()
        sut.syncIfOwed(wallet)
        node.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)

        for (goesToSpark in listOf(null, true)) {
            whenever(lightningRepo.contactEndpointGoesToSpark()).thenReturn(goesToSpark)
            sut.requestSync()
            sut.syncIfOwed(wallet)
            assertEquals(INVOICE, offeredInvoice(), "goes to spark: $goesToSpark")
        }
        verify(lightningRepo, times(1)).createInvoice(anyOrNull(), any(), any(), any())
    }

    @Test
    fun `an invoice spark made stays while the one of the channels has no route hints yet`() = test {
        val node = stubSparkInvoiceBeforeNodeRuns()
        PublicPaykitRepo.lightningRouteHintsValidator = { false }
        sut.syncIfOwed(wallet)
        node.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        whenever(lightningRepo.contactEndpointGoesToSpark()).thenReturn(false)

        sut.syncIfOwed(wallet)
        assertEquals(INVOICE, offeredInvoice())

        PublicPaykitRepo.lightningRouteHintsValidator = { true }
        sut.syncIfOwed(wallet)
        assertEquals(NEW_INVOICE, offeredInvoice())
    }

    private fun offeredInvoice() = held.single { it.identifier == PaykitBitcoin.LIGHTNING_BOLT11 }.payload

    private fun stubSparkInvoiceBeforeNodeRuns(): MutableStateFlow<LightningState> {
        val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Stopped))
        whenever(lightningRepo.lightningState).thenReturn(node)
        whenever { lightningRepo.isSparkInvoice(eq(INVOICE), any()) }.thenReturn(true)
        return node
    }

    @Test
    fun `a watch that starts drops an invoice that may have been paid unseen`() = test {
        sut.syncIfOwed(wallet)
        assertEquals(INVOICE, settings.value.publicPaykitBolt11)

        val job = launch { sut.watchReceipts() }

        assertEquals("", settings.value.publicPaykitBolt11)
        sut.syncIfOwed(wallet)
        assertEquals(NEW_INVOICE, settings.value.publicPaykitBolt11)
        job.cancel()
    }

    @Test
    fun `a spark-only wallet offers its invoice and keeps the published address`() = test {
        held = listOf(PublicEndpoint(ONCHAIN, ADDRESS))
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)),
        )

        sut.syncIfOwed(wallet)

        assertEquals(
            setOf(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE), PublicEndpoint(ONCHAIN, ADDRESS)),
            held.toSet(),
        )
        verify(reservations, never()).currentOrRotatedPublicAddress(any())
    }

    @Test
    fun `a withdrawal ends the pass under way instead of waiting for it`() = test {
        held = listOf(PublicEndpoint(ONCHAIN, ADDRESS))
        val making = CompletableDeferred<Unit>()
        whenever { lightningRepo.createInvoice(anyOrNull(), any(), any(), any()) }.doSuspendableAnswer {
            making.complete(Unit)
            awaitCancellation()
        }
        val pass = launch { sut.syncIfOwed(wallet) }
        making.await()

        assertNotNull(withTimeoutOrNull(1.seconds) { sut.withdraw(wallet) })
        pass.join()

        assertTrue(held.isEmpty())
        assertEquals("", settings.value.publicPaykitBolt11)
        verify(wallet, times(1)).setPublicEndpoints(any(), anyOrNull())
    }

    @Test
    fun `a withdrawal waits for a pass that is still ending after its feed was stopped`() = test {
        val publishing = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }.doSuspendableAnswer {
            if (publishing.complete(Unit)) withContext(NonCancellable) { ended.await() }
            held = it.getArgument(0)
            PublicationState.Published
        }
        val feed = launch { sut.syncIfOwed(wallet) }
        publishing.await()
        feed.cancel()
        val withdrawal = launch { sut.withdraw(wallet) }
        yield()
        try {
            verify(wallet, times(1)).setPublicEndpoints(any(), anyOrNull())
        } finally {
            ended.complete(Unit)
        }
        withdrawal.join()

        assertTrue(held.isEmpty())
    }

    @Test
    fun `a withdrawal doesn't wait for a call the node is held up in`() = test {
        held = listOf(PublicEndpoint(ONCHAIN, ADDRESS))
        val calling = CompletableDeferred<Unit>()
        val synced = CompletableDeferred<Unit>()
        whenever { lightningRepo.createInvoice(anyOrNull(), any(), any(), any()) }.doSuspendableAnswer {
            withContext(NonCancellable) {
                calling.complete(Unit)
                synced.await()
            }
            Result.success(INVOICE)
        }
        val pass = launch { sut.syncIfOwed(wallet) }
        calling.await()

        val withdrawn = withTimeoutOrNull(1.seconds) { sut.withdraw(wallet) }
        synced.complete(Unit)
        pass.join()

        assertNotNull(withdrawn)
        assertTrue(held.isEmpty())
        assertEquals("", settings.value.publicPaykitBolt11)
    }

    @Test
    fun `an option switched off or an invoice paid while the offer is made isn't published once more`() = test {
        val lightning = PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)
        val onchain = PublicEndpoint(ONCHAIN, ADDRESS)
        val cases = listOf<Triple<String, (SettingsData) -> SettingsData, List<PublicEndpoint>>>(
            Triple("on-chain off", { it.copy(publicPaykitOnchainEnabled = false) }, listOf(lightning)),
            Triple("lightning off", { it.copy(publicPaykitLightningEnabled = false) }, listOf(onchain)),
            Triple("sharing off", { it.copy(sharesPublicPaykitEndpoints = false) }, emptyList()),
            Triple("invoice paid", { it.copy(publicPaykitBolt11 = "") }, listOf(onchain)),
        )
        for ((name, change, expected) in cases) {
            settings.value = SettingsData(sharesPublicPaykitEndpoints = true, publicPaykitUsdtEnabled = false)
            whenever { lightningRepo.createInvoice(anyOrNull(), any(), any(), any()) }
                .thenReturn(Result.success(INVOICE))
            whenever { reservations.currentOrRotatedPublicAddress(any()) }.doSuspendableAnswer {
                settings.update(change)
                Result.success(ADDRESS)
            }
            sut.requestSync()

            sut.syncIfOwed(wallet)

            assertEquals(expected, held, name)
        }
    }

    @Test
    fun `a profile found missing while the offer is made publishes nothing`() = test {
        whenever { reservations.currentOrRotatedPublicAddress(any()) }.doSuspendableAnswer {
            isSetupPending.value = true
            Result.success(ADDRESS)
        }

        sut.syncIfOwed(wallet)

        assertTrue(held.isEmpty())
    }

    @Test
    fun `an invoice spark made goes down once spark is exiting, with a new one in its place if there can be`() = test {
        whenever { lightningRepo.isSparkInvoice(INVOICE, PAYMENT_HASH.toHex()) }.thenReturn(true)
        sut.syncIfOwed(wallet)
        assertTrue(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE) in held)

        whenever(lightningRepo.isSparkExiting()).thenReturn(true)
        sut.syncIfOwed(wallet)
        assertTrue(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, NEW_INVOICE) in held)

        whenever { lightningRepo.isSparkInvoice(eq(NEW_INVOICE), any()) }.thenReturn(true)
        whenever { lightningRepo.createInvoice(anyOrNull(), any(), any(), any()) }
            .thenReturn(Result.failure(AppError("no channel")))
        sut.requestSync()
        sut.syncIfOwed(wallet)
        assertEquals(listOf(PublicEndpoint(ONCHAIN, ADDRESS)), held)
    }

    @Test
    fun `a withdrawal whose time ran out before it began still drops the invoice`() = test {
        sut.syncIfOwed(wallet)
        val published = held
        val opened = CompletableDeferred<Unit>()
        val teardown = launch {
            withContext(NonCancellable) { opened.await() }
            sut.withdraw(wallet)
        }
        yield()
        teardown.cancel()
        opened.complete(Unit)
        teardown.join()

        assertEquals("", settings.value.publicPaykitBolt11)
        assertEquals(published, held)
        assertFalse(sut.isTakenDown)
    }

    @Test
    fun `a withdrawal that gives up still stops publishing and drops the invoice`() = test {
        sut.syncIfOwed(wallet)
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }.doSuspendableAnswer { awaitCancellation() }

        assertNull(withTimeoutOrNull(1.seconds) { sut.withdraw(wallet) })

        assertEquals("", settings.value.publicPaykitBolt11)
        assertFalse(sut.isTakenDown)
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }.thenAnswer {
            held = it.getArgument(0)
            PublicationState.Published
        }
        sut.syncIfOwed(wallet)
        assertTrue(held.isEmpty())
        assertTrue(sut.isTakenDown)
    }

    @Test
    fun `nothing is offered while a backup restore runs`() = test {
        whenever(backupRepo.isRestoreInProgress()).thenReturn(true)

        sut.syncIfOwed(wallet)

        verify(wallet, never()).setPublicEndpoints(any(), anyOrNull())
    }

    @Test
    fun `an address that cannot be checked stays and holds back neither a paid invoice nor usdt switched off`() = test {
        val address = PublicEndpoint(ONCHAIN, ADDRESS)
        held = listOf(
            PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, "lnbcrt1paid"),
            address,
            PublicEndpoint(PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS),
        )
        whenever { reservations.currentOrRotatedPublicAddress(any()) }
            .thenReturn(Result.failure(AppError("node stopped")), Result.success(NEW_ADDRESS))

        sut.syncIfOwed(wallet)
        val invoice = PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)
        assertEquals(listOf(invoice, address), held)

        sut.syncIfOwed(wallet)
        assertEquals(listOf(invoice, PublicEndpoint(ONCHAIN, NEW_ADDRESS)), held)
    }

    @Test
    fun `a paid invoice goes down although no new one can be made, which the next pass tries again`() = test {
        val address = PublicEndpoint(ONCHAIN, ADDRESS)
        held = listOf(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, "lnbcrt1paid"), address)
        whenever { lightningRepo.createInvoice(anyOrNull(), any(), any(), any()) }
            .thenReturn(Result.failure(AppError("no channel")), Result.success(INVOICE))

        sut.syncIfOwed(wallet)
        assertEquals(listOf(address), held)

        sut.syncIfOwed(wallet)
        assertEquals(listOf(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE), address), held)
    }

    @Test
    fun `an invoice about to expire stays up while no new one can be made, until it expired`() = test {
        sut.syncIfOwed(wallet)
        whenever { lightningRepo.createInvoice(anyOrNull(), any(), any(), any()) }
            .thenReturn(Result.failure(AppError("no channel")))
        whenever { reservations.currentOrRotatedPublicAddress(any()) }.thenReturn(Result.success(NEW_ADDRESS))

        now += 23.hours + 31.minutes
        sut.syncIfOwed(wallet)
        val address = PublicEndpoint(ONCHAIN, NEW_ADDRESS)
        assertEquals(listOf(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE), address), held)

        now += 30.minutes
        sut.syncIfOwed(wallet)
        assertEquals(listOf(address), held)
    }

    @Test
    fun `an invoice paid while its replacement fails goes down`() = test {
        val job = launch { sut.watchReceipts() }
        sut.syncIfOwed(wallet)
        val paid = mock<Event.PaymentReceived> { on { paymentHash } doReturn PAYMENT_HASH.toHex() }
        whenever { lightningRepo.createInvoice(anyOrNull(), any(), any(), any()) }.doSuspendableAnswer {
            nodeEvents.emit(paid)
            Result.failure(AppError("no channel"))
        }

        now += 23.hours + 31.minutes
        sut.syncIfOwed(wallet)

        assertEquals(listOf(PublicEndpoint(ONCHAIN, ADDRESS)), held)
        job.cancel()
    }

    @Test
    fun `an invoice that cannot be dropped from the settings holds back no other option`() = test {
        val address = PublicEndpoint(ONCHAIN, ADDRESS)
        val changes = listOf<Pair<String, () -> Unit>>(
            "lightning switched off" to {
                settings.update { it.copy(publicPaykitLightningEnabled = false) }
            },
            "nothing to receive with" to {
                settings.update { it.copy(publicPaykitLightningEnabled = true) }
                whenever(lightningRepo.canReceive()).thenReturn(false)
            },
        )
        for ((name, change) in changes) {
            settings.update { it.copy(publicPaykitBolt11 = INVOICE) }
            held = listOf(
                PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE),
                address,
                PublicEndpoint(PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS),
            )
            change()
            sut.requestSync()
            whenever { settingsStore.update(any()) }.thenAnswer { throw AppError("disk full") }

            sut.syncIfOwed(wallet)
            assertEquals(listOf(address), held, name)

            whenever { settingsStore.update(any()) }.thenAnswer {
                settings.update(it.getArgument<(SettingsData) -> SettingsData>(0))
            }
            sut.syncIfOwed(wallet)
            assertEquals("", settings.value.publicPaykitBolt11, name)
        }
    }

    @Test
    fun `usdt switched off goes down while the node is stopped, and the rest stays`() = test {
        sut.syncIfOwed(wallet)
        val rest = held
        held = rest + PublicEndpoint(PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS)
        whenever(lightningRepo.canReceive()).thenReturn(false)
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)),
        )

        sut.syncIfOwed(wallet)

        assertEquals(rest, held)
        assertEquals(INVOICE, settings.value.publicPaykitBolt11)
    }

    @Test
    fun `a paid invoice is replaced although a pass before failed to read the v0_1 removal`() = test {
        val job = launch { sut.watchReceipts() }
        sut.syncIfOwed(wallet)
        nodeEvents.emit(mock<Event.PaymentReceived> { on { paymentHash } doReturn PAYMENT_HASH.toHex() })
        whenever(pubkyStore.data).thenReturn(flow { throw AppError("unreadable") })
        runSuspendCatching { sut.syncIfOwed(wallet) }

        whenever(pubkyStore.data).thenReturn(pubkyData)
        sut.syncIfOwed(wallet)

        assertTrue(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, NEW_INVOICE) in held)
        job.cancel()
    }

    @Test
    fun `a pass that fails before it publishes leaves the change owed to the next one`() = test {
        sut.syncIfOwed(wallet)
        whenever { reservations.currentOrRotatedPublicAddress(any()) }.thenReturn(Result.success(NEW_ADDRESS))
        whenever(lightningRepo.canReceive()).thenThrow(IllegalStateException("unreadable")).thenReturn(true)
        sut.requestSync()
        runSuspendCatching { sut.syncIfOwed(wallet) }

        sut.syncIfOwed(wallet)

        assertEquals(NEW_ADDRESS, held.single { PaykitBitcoin.isOnchain(it.identifier) }.payload)
    }

    @Test
    fun `a usdt address that cannot be read is left out without holding back the others`() = test {
        assumeTrue(Env.isUsdtEnabled)
        settings.update { it.copy(usdtPreference = UsdtPreference.ENABLED, publicPaykitUsdtEnabled = true) }
        whenever { usdtRail.ownAddress() }.thenAnswer { throw IllegalStateException("locked") }

        sut.syncIfOwed(wallet)

        val offer = listOf(PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE), PublicEndpoint(ONCHAIN, ADDRESS))
        verify(wallet).setPublicEndpoints(eq(offer), isNull())
    }

    @Test
    fun `turning usdt sharing on publishes again at the next receive`() = test {
        assumeTrue(Env.isUsdtEnabled)
        whenever { usdtRail.ownAddress() }.thenReturn(USDT_ADDRESS)
        sut.syncIfOwed(wallet)

        settings.update { it.copy(usdtPreference = UsdtPreference.ENABLED, publicPaykitUsdtEnabled = true) }
        sut.syncIfOwed(wallet)

        verify(wallet).setPublicEndpoints(
            eq(
                listOf(
                    PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE),
                    PublicEndpoint(ONCHAIN, ADDRESS),
                    PublicEndpoint(PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS),
                ),
            ),
            isNull(),
        )
    }

    @Test
    fun `a profile being deleted publishes nothing, also once its wallet opens again`() = test {
        sut.syncIfOwed(wallet)
        whenever(pubkyRepo.isDeletingProfile()).thenReturn(true)
        sut.withdraw(wallet)
        assertTrue(held.isEmpty())

        sut.resume()
        sut.syncIfOwed(wallet)
        assertTrue(held.isEmpty())

        // The deletion failed: the profile is still there.
        whenever(pubkyRepo.isDeletingProfile()).thenReturn(false)
        sut.syncIfOwed(wallet)
        assertTrue(held.isNotEmpty())
    }

    @Test
    fun `a failed withdrawal still drops the invoice`() = test {
        sut.syncIfOwed(wallet)
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }.thenAnswer { throw AppError("homeserver down") }

        assertFailsWith<AppError> { sut.withdraw(wallet) }

        assertEquals("", settings.value.publicPaykitBolt11)
    }

    @Test
    fun `a failed withdrawal is tried again at the next receive and publishes nothing else`() = test {
        sut.syncIfOwed(wallet)
        val published = held
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }.thenAnswer { throw AppError("homeserver down") }
        assertFailsWith<AppError> { sut.withdraw(wallet) }
        assertEquals(published, held)

        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }.thenAnswer {
            held = it.getArgument(0)
            PublicationState.Published
        }
        sut.syncIfOwed(wallet)
        assertTrue(held.isEmpty())

        sut.requestSync()
        sut.syncIfOwed(wallet)
        assertTrue(held.isEmpty())
        verify(wallet, times(2)).setPublicEndpoints(eq(emptyList()), isNull())
    }

    @Test
    fun `a withdrawal signed before a restart goes out again until the homeserver holds it`() = test {
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }
            .thenReturn(PublicationState.Owed("connect"), PublicationState.Owed("connect"), PublicationState.Published)

        sut.withdraw(wallet)
        assertFalse(sut.isTakenDown)
        sut.withdraw(wallet)
        assertFalse(sut.isTakenDown)
        sut.syncIfOwed(wallet)
        assertTrue(sut.isTakenDown)

        verify(wallet, times(3)).setPublicEndpoints(eq(emptyList()), isNull())
    }

    @Test
    fun `an offer of another phone that a read after the refused withdrawal brings goes down too`() = test {
        sut.syncIfOwed(wallet)
        var isReadOwed = true
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }.thenAnswer {
            if (isReadOwed) throw WalletException.RetryLater(failure("record_read_owed"))
            held = it.getArgument(0)
            PublicationState.Published
        }

        assertFailsWith<WalletException.RetryLater> { sut.withdraw(wallet) }
        assertFalse(sut.isTakenDown)

        isReadOwed = false
        held = listOf(PublicEndpoint(ONCHAIN, NEW_ADDRESS))
        sut.syncIfOwed(wallet)

        assertTrue(held.isEmpty())
        assertTrue(sut.isTakenDown)
    }

    @Test
    fun `sharing turned off stays owed until the homeserver holds the withdrawal`() = test {
        sut.syncIfOwed(wallet)
        settings.update { it.copy(sharesPublicPaykitEndpoints = false) }
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }
            .thenAnswer {
                held = it.getArgument(0)
                PublicationState.Owed("connect")
            }
            .thenReturn(PublicationState.Published)

        sut.syncIfOwed(wallet)
        sut.syncIfOwed(wallet)
        sut.syncIfOwed(wallet)

        verify(wallet, times(2)).setPublicEndpoints(eq(emptyList()), isNull())
    }

    @Test
    fun `withdrawing takes every published endpoint down`() = test {
        sut.syncIfOwed(wallet)

        sut.withdraw(wallet)

        verify(wallet).setPublicEndpoints(eq(emptyList()), isNull())
        assertTrue(held.isEmpty())
    }

    @Test
    fun `a sync after a withdrawal publishes nothing until the wallet opens again`() = test {
        sut.syncIfOwed(wallet)
        sut.withdraw(wallet)

        sut.syncIfOwed(wallet)
        assertTrue(held.isEmpty())

        sut.resume()
        sut.syncIfOwed(wallet)
        assertTrue(held.isNotEmpty())
    }

    @Test
    fun `a published usdt address stays while it cannot be read`() = test {
        assumeTrue(Env.isUsdtEnabled)
        settings.update { it.copy(usdtPreference = UsdtPreference.ENABLED, publicPaykitUsdtEnabled = true) }
        whenever { usdtRail.ownAddress() }.thenReturn(USDT_ADDRESS)
        sut.syncIfOwed(wallet)
        val published = held

        whenever { usdtRail.ownAddress() }.thenAnswer { throw IllegalStateException("locked") }
        sut.requestSync()
        sut.syncIfOwed(wallet)

        assertEquals(published, held)
    }

    @Test
    fun `a usdt address that cannot be read yet is tried again at the next receive`() = test {
        assumeTrue(Env.isUsdtEnabled)
        settings.update { it.copy(usdtPreference = UsdtPreference.ENABLED, publicPaykitUsdtEnabled = true) }
        var isLocked = true
        whenever { usdtRail.ownAddress() }.thenAnswer {
            check(!isLocked) { "locked" }
            USDT_ADDRESS
        }
        sut.syncIfOwed(wallet)

        isLocked = false
        sut.syncIfOwed(wallet)

        assertTrue(PublicEndpoint(PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS) in held)
    }

    @Test
    fun `turning off monitoring for the address type publishes the rotated address`() = test {
        settings.update { it.copy(selectedAddressType = "nativeSegwit", addressTypesToMonitor = listOf("taproot")) }
        sut.syncIfOwed(wallet)
        whenever { reservations.currentOrRotatedPublicAddress(any()) }.thenReturn(Result.success(NEW_ADDRESS))

        settings.update { it.copy(addressTypesToMonitor = emptyList()) }
        sut.syncIfOwed(wallet)

        assertTrue(PublicEndpoint(checkNotNull(PaykitBitcoin.onchainIdentifier(NEW_ADDRESS)), NEW_ADDRESS) in held)
    }

    @Test
    fun `a saved profile's endpoints go out at once, and a failed try is left to the next receive`() = test {
        settings.update { it.copy(sharesPublicPaykitEndpoints = false) }
        isSetupPending.value = true
        val following = launch { sut.followSharing(wallet) }
        sut.syncIfOwed(wallet)
        verify(wallet, times(1)).setPublicEndpoints(any(), anyOrNull())
        whenever { wallet.setPublicEndpoints(any(), anyOrNull()) }
            .thenAnswer { throw WalletException.RetryLater(failure("offline")) }
            .thenAnswer {
                held = it.getArgument(0)
                PublicationState.Published
            }

        isSetupPending.value = false
        sut.enableForNewProfile()
        verify(wallet, times(2)).setPublicEndpoints(any(), anyOrNull())
        assertEquals(emptyList(), held)
        sut.syncIfOwed(wallet)
        assertTrue(held.isNotEmpty())

        // Nor does it wait to withdraw, as after the profile was deleted on another phone.
        isSetupPending.value = true
        assertEquals(emptyList(), held)
        following.cancel()
    }

    @Test
    fun `turns public sharing on and asks for a sync`() = test {
        settings.update { it.copy(sharesPublicPaykitEndpoints = false) }
        sut.syncIfOwed(wallet)

        assertTrue(sut.setPublicEnabled(true).isSuccess)
        sut.syncIfOwed(wallet)

        assertTrue(settings.value.sharesPublicPaykitEndpoints)
        assertTrue(settings.value.hasConfirmedPublicPaykitEndpoints)
        assertTrue(held.isNotEmpty())
    }

    private fun failure(code: String) = mock<WalletFailure> { on { code() } doReturn code }

    private fun notice(withdrawn: List<String>) = mock<WalletNotice> {
        on { id } doReturn "notice-1"
        on { kind } doReturn WalletNoticeKind.PUBLIC_ENDPOINT_CHANGE_NOT_PUBLISHED
        on { endpointsWithdrawn } doReturn withdrawn
        on { endpointsOffered } doReturn emptyList()
        on { endpointsChanged } doReturn emptyList()
    }

    private fun invoice(bolt11: String) = LightningInvoice(
        bolt11 = bolt11,
        paymentHash = if (bolt11 == INVOICE) PAYMENT_HASH else byteArrayOf(4, 5, 6),
        amountSatoshis = 0u,
        timestampSeconds = 0u,
        expirySeconds = 86_400u,
        isExpired = false,
        description = "",
        networkType = NetworkType.REGTEST,
        payeeNodeId = null,
    )
}
