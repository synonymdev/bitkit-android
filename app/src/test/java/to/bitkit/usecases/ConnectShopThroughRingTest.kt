package to.bitkit.usecases

import com.synonym.bitkitcore.PubkyCompanionClaimException
import com.synonym.paykit.AppApprovalOutcome
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.SignedStatement
import com.synonym.paykit.WalletException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.data.sharedpubky.RingUnavailableError
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.ext.fromHex
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.Endpoint
import to.bitkit.models.MethodId
import to.bitkit.models.PreparedWatchOnlyAccountClaim
import to.bitkit.models.PubkyAuthClaim
import to.bitkit.models.PubkyAuthRequest
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyAuthShop
import to.bitkit.models.WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.models.WatchOnlyAccountShop
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.RingSignInError
import to.bitkit.repositories.RingSignInRepo
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WatchOnlyAccountRepo
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.PaykitRingLinkError
import to.bitkit.services.paykit.PaykitRingShopApproval
import to.bitkit.services.paykit.PaykitRingShopTimedOutError
import to.bitkit.services.paykit.PaykitSigningWallet
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.errorBack
import to.bitkit.test.memoryKeychain
import to.bitkit.test.wayBack
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectShopThroughRingTest : BaseUnitTest() {
    companion object {
        private const val CLIENT_ID = "paykit.test"
        private const val LINK = "pubkyauth://signin_grant?secret=abc&x-pubky-dispatch-request=a"
        private const val SELLER = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        private const val USDT_ADDRESS = "0x00112233445566778899aabbccddeeff00112233"
        private const val ACCOUNT_NAME = "paykit server"
        private val SHOP = PubkyAuthShop(appId = "07".repeat(16), label = "shop-1", requestHash = "0a".repeat(32))
        private val PAYLOAD = ByteArray(84) { 1 }
        private val SIGNATURE = ByteArray(64) { 2 }
        private val CERTIFICATE = ByteArray(5) { 3 }
        private val ACCOUNT_MESSAGE = byteArrayOf(2) + PAYLOAD + SIGNATURE + CERTIFICATE
    }

    private val saved = mutableMapOf<String, String>()
    private val keychain = memoryKeychain(saved)
    private val openToken = MutableStateFlow(1L)
    private val paykitAppsRepo = mock<PaykitAppsRepo>()
    private val pubkyService = mock<PubkyService>()
    private val app = mock<NativeWallet>()
    private val wallet = PaykitSigningWallet(mock(), SELLER, 0) {}.also { it.app = app }
    private val walletService = mock<PaykitWalletService> {
        on { ringPubky() } doReturn SELLER
        on { openToken } doReturn openToken
        on { signingWallet() } doReturn wallet
    }
    private val accountRepo = mock<WatchOnlyAccountRepo> {
        on { currentWalletAccounts } doReturn MutableStateFlow(listOf(account()))
    }
    private val usdtRepo = mock<UsdtRepo>()
    private val usdtPreferences = mock<UsdtPreferencesRepo> { on { enabled } doReturn MutableStateFlow(true) }
    private val pubkyRepo = mock<PubkyRepo>()
    private val ringSignInRepo = mock<RingSignInRepo>()
    private val isUnlocked = MutableStateFlow(true)
    private var isSheetOpen = true
    private val sheet = object : ShopSheet {
        override val isOpen get() = isSheetOpen

        override suspend fun awaitUnlock() {
            isUnlocked.first { it }
        }
    }
    private val opened = mutableListOf<String>()
    private var openRing = Result.success(Unit)
    private val sharedPubkyClient = mock<SharedPubkyClient> {
        on { openRing(any()) } doAnswer {
            opened += it.getArgument<String>(0)
            openRing
        }
    }
    private var signedIn: String? = SELLER
    private var isBitkitApproved = false
    private val sent = mutableListOf<ByteArray>()
    private var sut = createSut()

    @Before
    fun setUp() {
        whenever { paykitAppsRepo.open(LINK, SHOP, SELLER) }
            .thenReturn(Result.failure(WalletException.NotSigner()))
        whenever { ringSignInRepo.openPaykitWallet() }.thenReturn(Result.success(true))
        whenever { app.signStatement(any(), any()) }.thenReturn(SignedStatement(SIGNATURE, CERTIFICATE))
        whenever { usdtRepo.paymentEndpoint() }
            .thenReturn(Result.success(Endpoint(MethodId.UsdtArbitrum, USDT_ADDRESS, rawPayload = "{}")))
        val prepared = PreparedWatchOnlyAccountClaim(account(), PAYLOAD)
        whenever { accountRepo.prepareUnsignedClaim(any(), any(), any(), anyOrNull()) }.thenReturn(prepared)
        whenever { accountRepo.prepareClaimAgain("account") }.thenReturn(prepared)
        whenever { accountRepo.shareWith(any(), any(), any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(2).invoke()
        }
        whenever { accountRepo.beginAuthorization("account") }.thenReturn(false)
        deliver { }
    }

    @Test
    fun `ring approves the shop before anything is shared, and bitkit only sends the account then`() = test {
        assertNull(connect().getOrThrow())
        assertTrue(opened.single().startsWith("$LINK&spk=$SELLER&"))
        verifyNoInteractions(accountRepo, pubkyService)

        returned(opened.single().wayBack("x-success"))
        assertEquals(AppApprovalOutcome.COMPLETED, connect().getOrThrow())

        assertEquals(1, opened.size)
        assertContentEquals(ACCOUNT_MESSAGE, sent.single())
        inOrder(accountRepo, pubkyService, paykitAppsRepo) {
            verifyBlocking(accountRepo) {
                prepareUnsignedClaim(LINK, ACCOUNT_NAME, WatchOnlyAccountShop(SHOP.appId, SELLER), null)
            }
            verifyBlocking(accountRepo) { beginAuthorization("account") }
            verifyBlocking(pubkyService) { deliverCompanionMessage(any(), any(), any()) }
            verify(accountRepo).endSetup()
            verifyBlocking(paykitAppsRepo) { finishSetup(SHOP.appId, SELLER) }
        }
        verifyBlocking(paykitAppsRepo, never()) { approve(any(), any(), any(), any()) }
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `ring approves bitkit itself before it gets the shop's link`() = test {
        connect().getOrThrow()

        inOrder(paykitAppsRepo, ringSignInRepo, sharedPubkyClient) {
            verifyBlocking(paykitAppsRepo) { open(LINK, SHOP, SELLER) }
            verifyBlocking(ringSignInRepo) { openPaykitWallet() }
            verify(sharedPubkyClient).openRing(any())
        }
    }

    @Test
    fun `without its own approval bitkit asks ring for no shop and keeps nothing`() = test {
        whenever(ringSignInRepo.openPaykitWallet()).thenReturn(Result.success(false))
        assertNull(connect().getOrThrow())

        whenever(ringSignInRepo.openPaykitWallet()).thenReturn(Result.failure(RingSignInError()))
        assertIs<RingSignInError>(connect().exceptionOrNull())

        assertTrue(opened.isEmpty())
        assertTrue(saved.isEmpty())
        assertFalse(sut.isAskingRing.value)
    }

    @Test
    fun `leaving while ring still has to approve bitkit keeps nothing`() = test {
        whenever(ringSignInRepo.openPaykitWallet()).doSuspendableAnswer { awaitCancellation() }
        val connecting = launch { connect() }
        runCurrent()
        assertTrue(sut.isAskingRing.value)
        assertFalse(saved.isEmpty())

        connecting.cancelAndJoin()

        assertFalse(sut.isAskingRing.value)
        assertTrue(saved.isEmpty())
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `ring isn't asked to approve bitkit for a shop whose sheet was closed`() = test {
        whenever(paykitAppsRepo.open(LINK, SHOP, SELLER)).doSuspendableAnswer {
            isSheetOpen = false
            Result.failure(WalletException.NotSigner())
        }

        assertIs<ShopSheetClosedError>(connect().exceptionOrNull())

        verifyBlocking(ringSignInRepo, never()) { openPaykitWallet() }
        assertTrue(opened.isEmpty())
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `a cancel in ring shares nothing, and the next try asks ring anew`() = test {
        connect().getOrThrow()

        returned(opened.single().wayBack("x-cancel"))
        assertNull(connect().getOrThrow())

        assertEquals(2, opened.size)
        assertTrue(opened[0] != opened[1])
        verifyNoInteractions(accountRepo, pubkyService)
    }

    @Test
    fun `an error in ring shares nothing, and the next try asks ring for the same`() = test {
        connect().getOrThrow()

        for (code in listOf("AUTH_FAILED", "dispatch-pending/retry")) {
            returned(opened.first().errorBack(code))
            assertNull(connect().getOrThrow())
        }

        assertEquals(3, opened.size)
        assertEquals(1, opened.distinct().size)
        verifyNoInteractions(accountRepo, pubkyService)
    }

    @Test
    fun `a pubky that is gone once the USDT address is read leaves no request for ring`() = test {
        whenever(usdtRepo.paymentEndpoint()).doSuspendableAnswer {
            signedIn = null
            Result.success(Endpoint(MethodId.UsdtArbitrum, USDT_ADDRESS, rawPayload = "{}"))
        }
        whenever(ringSignInRepo.openPaykitWallet()).doSuspendableAnswer { awaitCancellation() }

        val connecting = async { connect(ShopChoice(ACCOUNT_NAME, null, USDT_ADDRESS), withUsdt = true) }
        runCurrent()

        assertTrue(saved.isEmpty())
        assertIs<PaykitRingShopTimedOutError>(connecting.await().exceptionOrNull())
    }

    @Test
    fun `a missing ring is an error that keeps nothing`() = test {
        openRing = Result.failure(RingUnavailableError())

        assertIs<RingUnavailableError>(connect().exceptionOrNull())

        assertTrue(saved.isEmpty())
        verifyNoInteractions(accountRepo, pubkyService)
    }

    @Test
    fun `a setup ends once the account was sent, also when the finished request can't be deleted`() = test {
        connect().getOrThrow()
        returned(opened.single().wayBack("x-success"))
        whenever { keychain.delete(any()) }.doSuspendableAnswer { error("keychain") }

        assertTrue(connect().isFailure)

        verifyBlocking(pubkyService) { deliverCompanionMessage(any(), any(), any()) }
        verify(accountRepo).endSetup()
        verifyBlocking(paykitAppsRepo, never()) { finishSetup(any(), any()) }
    }

    @Test
    fun `an approval ring isn't sure of shares the account and is unconfirmed`() = test {
        connect().getOrThrow()

        returned(opened.single().errorBack("dispatch-pending/unconfirmed"))

        assertEquals(AppApprovalOutcome.UNCONFIRMED, connect().getOrThrow())
        assertContentEquals(ACCOUNT_MESSAGE, sent.single())
        verifyBlocking(paykitAppsRepo) { finishSetup(SHOP.appId, SELLER) }
    }

    @Test
    fun `a delivery that failed is made again with the same bytes and without ring`() = test {
        connect().getOrThrow()
        returned(opened.single().wayBack("x-success"))
        deliver { throw PubkyCompanionClaimException.RelayDeliveryFailure("x") }

        assertIs<PubkyCompanionClaimException.RelayDeliveryFailure>(connect().exceptionOrNull())
        verifyBlocking(accountRepo) { cancelAuthorization("account", preserveAuthorizingState = true) }
        verifyBlocking(paykitAppsRepo, never()) { finishSetup(any(), any()) }

        deliver { }
        assertEquals(AppApprovalOutcome.COMPLETED, connect(ShopChoice("other", accountId = "other")).getOrThrow())

        assertEquals(1, opened.size)
        assertEquals(2, sent.size)
        assertContentEquals(sent[0], sent[1])
        verifyBlocking(app, times(1)) { signStatement(any(), any()) }
    }

    @Test
    fun `after a restart the return goes on with what the seller chose`() = test {
        connect(ShopChoice(ACCOUNT_NAME, accountId = "account", usdtAddress = USDT_ADDRESS), withUsdt = true)
        sut = createSut()

        returned(opened.single().wayBack("x-success"))
        sut = createSut()

        assertEquals(USDT_ADDRESS, sut.readyAfterRing(LINK).getOrThrow()?.usdtAddress)
        assertEquals(AppApprovalOutcome.COMPLETED, connect(ShopChoice("other"), withUsdt = true).getOrThrow())
        verifyBlocking(accountRepo) { prepareUnsignedClaim(any(), any(), any(), anyOrNull()) }
        verifyBlocking(accountRepo) {
            prepareUnsignedClaim(LINK, ACCOUNT_NAME, WatchOnlyAccountShop(SHOP.appId, SELLER), "account")
        }
        assertContentEquals(ACCOUNT_MESSAGE + USDT_ADDRESS.removePrefix("0x").fromHex() + SIGNATURE, sent.single())
        assertEquals(1, opened.size)
    }

    @Test
    fun `after a restart ring gets the shop's link once it approved bitkit, with what the seller chose`() = test {
        restartWhileSigningIn(ShopChoice(ACCOUNT_NAME, accountId = "account", usdtAddress = USDT_ADDRESS))
        openToken.value = 0L
        isBitkitApproved = true

        val connecting = async { connect(ShopChoice("other"), withUsdt = true) }
        runCurrent()
        verify(walletService).startIfInUse()
        assertTrue(sut.isAskingRing.value)
        assertTrue(opened.isEmpty())
        openToken.value = 2L

        assertNull(connecting.await().getOrThrow())
        assertFalse(sut.isAskingRing.value)
        assertTrue(opened.single().startsWith("$LINK&spk=$SELLER&"))
        verifyNoInteractions(accountRepo, pubkyService)
        returned(opened.single().wayBack("x-success"))
        assertEquals(AppApprovalOutcome.COMPLETED, connect(ShopChoice("other"), withUsdt = true).getOrThrow())
        verifyBlocking(accountRepo) {
            prepareUnsignedClaim(LINK, ACCOUNT_NAME, WatchOnlyAccountShop(SHOP.appId, SELLER), "account")
        }
        assertContentEquals(ACCOUNT_MESSAGE + USDT_ADDRESS.removePrefix("0x").fromHex() + SIGNATURE, sent.single())
        verifyBlocking(paykitAppsRepo, times(1)) { open(any(), any(), anyOrNull()) }
    }

    @Test
    fun `after a restart ring gets no link of a shop whose time ended before the wallet opened`() = test {
        restartWhileSigningIn(ShopChoice(ACCOUNT_NAME))
        openToken.value = 0L
        isBitkitApproved = true
        val connecting = async { connect(withUsdt = true) }

        advanceTimeBy(5.minutes)

        assertIs<PaykitRingShopTimedOutError>(connecting.await().exceptionOrNull())
        assertTrue(opened.isEmpty())
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `without USDT only the account is sent`() = test {
        connect(withUsdt = true)
        returned(opened.single().wayBack("x-success"))

        assertNull(assertNotNull(sut.readyAfterRing(LINK).getOrThrow()).usdtAddress)
        connect(ShopChoice(ACCOUNT_NAME, usdtAddress = USDT_ADDRESS), withUsdt = true).getOrThrow()

        assertContentEquals(ACCOUNT_MESSAGE, sent.single())
    }

    @Test
    fun `a link after which ring wouldn't return to bitkit is refused before ring opens at all`() = test {
        for (link in listOf("$LINK&x-success=https%3A%2F%2Fshop.test", "$LINK#shop")) {
            whenever(paykitAppsRepo.open(link, SHOP, SELLER))
                .thenReturn(Result.failure(WalletException.NotSigner()))

            val request = request(PubkyAuthClaim.WatchOnlyAccount, link)
            assertIs<PaykitRingLinkError>(connect(request, ShopChoice(ACCOUNT_NAME)).exceptionOrNull(), link)
        }

        verifyNoInteractions(ringSignInRepo, sharedPubkyClient, accountRepo, pubkyService)
        assertTrue(saved.isEmpty())
        assertFalse(sut.isAskingRing.value)
    }

    @Test
    fun `a USDT address other than the reviewed one never opens ring`() = test {
        val choice = ShopChoice(ACCOUNT_NAME, usdtAddress = "0x" + "11".repeat(20))

        assertEquals(PubkyAuthRequestError.InvalidPaymentDetails, connect(choice, withUsdt = true).exceptionOrNull())

        assertTrue(opened.isEmpty())
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `a shop that asks for no account is connected once ring approved it`() = test {
        assertNull(connect(request(claim = null), ShopChoice(ACCOUNT_NAME)).getOrThrow())
        returned(opened.single().wayBack("x-success"))

        assertEquals(
            AppApprovalOutcome.COMPLETED,
            connect(request(claim = null), ShopChoice(ACCOUNT_NAME)).getOrThrow(),
        )

        verifyNoInteractions(accountRepo, pubkyService)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `the account waits for a wallet that closed while ring was in front`() = test {
        connect().getOrThrow()
        openToken.value = 0L
        returned(opened.single().wayBack("x-success"))

        val connecting = async { connect() }
        runCurrent()
        verify(walletService).startIfInUse()
        assertTrue(sent.isEmpty())
        openToken.value = 2L

        assertEquals(AppApprovalOutcome.COMPLETED, connecting.await().getOrThrow())
        assertEquals(1, sent.size)
    }

    @Test
    fun `a wallet that never opens ends with the time of the link`() = test {
        connect().getOrThrow()
        openToken.value = 0L
        returned(opened.single().wayBack("x-success"))
        val connecting = async { connect() }

        advanceTimeBy(5.minutes)

        assertIs<PaykitRingShopTimedOutError>(connecting.await().exceptionOrNull())
        assertTrue(sent.isEmpty())
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `a pubky bitkit signs for never opens ring`() = test {
        whenever(paykitAppsRepo.open(LINK, SHOP, SELLER)).thenReturn(Result.success(wallet))
        whenever(paykitAppsRepo.approve(LINK, SHOP, CLIENT_ID, wallet))
            .thenReturn(Result.success(AppApprovalOutcome.COMPLETED))

        assertEquals(AppApprovalOutcome.COMPLETED, connect().getOrThrow())

        verifyNoInteractions(sharedPubkyClient, ringSignInRepo)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `another signer is told as before when ring has no pubky or another one than shown`() = test {
        for (pubky in listOf(null, "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo")) {
            whenever(walletService.ringPubky()).thenReturn(pubky)

            assertIs<WalletException.NotSigner>(connect().exceptionOrNull())
        }

        verifyNoInteractions(sharedPubkyClient, ringSignInRepo)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `an answer that is gone neither opens ring nor goes to it as a choice`() = test {
        assertIs<ShopAnswerGoneError>(connect(ShopChoice(ACCOUNT_NAME, isAsked = false)).exceptionOrNull())

        verifyNoInteractions(sharedPubkyClient, ringSignInRepo)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `what ring approved for one pubky is never shared from another one's wallet`() = test {
        connect().getOrThrow()
        returned(opened.single().wayBack("x-success"))
        val other = PaykitSigningWallet(mock(), "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo", 1) {}
        whenever(walletService.signingWallet()).thenReturn(other)

        assertIs<PaykitWalletClosedError>(connect().exceptionOrNull())

        verifyNoInteractions(accountRepo, pubkyService)
    }

    @Test
    fun `a request for another pubky is refused before ring opens`() = test {
        val mismatch = PubkyAuthRequestError.SignerMismatch("other")
        whenever(paykitAppsRepo.open(LINK, SHOP, SELLER)).thenReturn(Result.failure(mismatch))

        assertEquals(mismatch, connect().exceptionOrNull())

        verifyNoInteractions(sharedPubkyClient, ringSignInRepo)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `ring isn't opened with the shop's link while bitkit is locked`() = test {
        isUnlocked.value = false
        val connecting = async { connect() }
        runCurrent()
        verifyBlocking(ringSignInRepo) { openPaykitWallet() }
        assertTrue(opened.isEmpty())

        isUnlocked.value = true

        assertNull(connecting.await().getOrThrow())
        assertEquals(1, opened.size)
    }

    @Test
    fun `nothing is shared while bitkit is locked, and then what the seller chose before`() = test {
        connect(ShopChoice(ACCOUNT_NAME, accountId = "account", usdtAddress = USDT_ADDRESS), withUsdt = true)
        isUnlocked.value = false
        returned(opened.single().wayBack("x-success"))

        val connecting = async { connect(ShopChoice("other"), withUsdt = true) }
        runCurrent()
        verifyNoInteractions(accountRepo, pubkyService)
        isUnlocked.value = true

        assertEquals(AppApprovalOutcome.COMPLETED, connecting.await().getOrThrow())
        verifyBlocking(accountRepo) {
            prepareUnsignedClaim(LINK, ACCOUNT_NAME, WatchOnlyAccountShop(SHOP.appId, SELLER), "account")
        }
        assertContentEquals(ACCOUNT_MESSAGE + USDT_ADDRESS.removePrefix("0x").fromHex() + SIGNATURE, sent.single())
        assertEquals(1, opened.size)
    }

    @Test
    fun `a lock that outlasts the link's time shares nothing`() = test {
        connect().getOrThrow()
        isUnlocked.value = false
        returned(opened.single().wayBack("x-success"))
        val connecting = async { connect() }

        advanceTimeBy(6.minutes)
        isUnlocked.value = true

        assertIs<PaykitRingShopTimedOutError>(connecting.await().exceptionOrNull())
        assertTrue(sent.isEmpty())
        assertTrue(saved.isEmpty())
    }

    private suspend fun connect(choice: ShopChoice = ShopChoice(ACCOUNT_NAME), withUsdt: Boolean = false) = connect(
        request(if (withUsdt) PubkyAuthClaim.WatchOnlyAccountAndUsdt else PubkyAuthClaim.WatchOnlyAccount),
        choice,
    )

    private suspend fun connect(request: PubkyAuthRequest, choice: ShopChoice) =
        sut(request, choice.copy(seller = SELLER), sheet)

    // Android ends Bitkit while Ring still has to approve it, so nothing of the call cleans up.
    private suspend fun TestScope.restartWhileSigningIn(choice: ShopChoice) {
        whenever(ringSignInRepo.openPaykitWallet()).doSuspendableAnswer { awaitCancellation() }
        val connecting = launch { connect(choice, withUsdt = true) }
        runCurrent()
        val kept = saved.toMap()
        connecting.cancelAndJoin()
        saved += kept
        sut = createSut()
    }

    private suspend fun returned(link: String) = walletService.ringShop.onReturn(link)

    // The keychain outlives the use case, as it outlives the process.
    private fun createSut(): ConnectShopUseCase {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testDispatcher.scheduler.currentTime)
        }
        val ringShop = PaykitRingShopApproval(
            keychain = keychain,
            json = Json,
            ringPubky = { signedIn },
            isBitkitApproved = { isBitkitApproved },
            isSigningIn = { !isBitkitApproved },
            clock = clock,
        )
        whenever(walletService.ringShop).thenReturn(ringShop)
        whenever { pubkyRepo.beginRingShop(any(), any(), any(), anyOrNull(), anyOrNull()) }.doSuspendableAnswer {
            val (link, pubky, accountName) = List(3) { i -> it.getArgument<String>(i) }
            runSuspendCatching { ringShop.begin(link, pubky, accountName, it.getArgument(3), it.getArgument(4)) }
        }
        whenever { pubkyRepo.ringShopLink(any()) }
            .doSuspendableAnswer { runSuspendCatching { ringShop.ringLink(it.getArgument(0)) } }
        return ConnectShopUseCase(
            paykitAppsRepo,
            pubkyService,
            walletService,
            accountRepo,
            usdtRepo,
            usdtPreferences,
            pubkyRepo,
            ringSignInRepo,
            sharedPubkyClient,
            testDispatcher,
        )
    }

    private fun deliver(result: () -> Unit) {
        whenever { pubkyService.deliverCompanionMessage(any(), any(), any()) }.doSuspendableAnswer {
            sent += it.getArgument<ByteArray>(2)
            result()
        }
    }

    private fun request(claim: PubkyAuthClaim?, link: String = LINK) = PubkyAuthRequest(
        rawUrl = link,
        clientId = CLIENT_ID,
        relay = "",
        capabilities = "",
        permissions = emptyList(),
        serviceNames = listOf("paykit"),
        bitkitClaim = claim,
        shop = SHOP,
    )

    private fun account() = WatchOnlyAccountRecord(
        id = "account",
        walletIndex = 0,
        accountIndex = 1,
        addressType = WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE,
        xpub = "xpub",
        requestFingerprint = "request",
        createdAt = 1,
        name = ACCOUNT_NAME,
        isTrackingEnabled = false,
        setupState = WatchOnlyAccountSetupState.PendingDelivery,
    )
}
