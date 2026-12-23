package to.bitkit.usecases

import com.synonym.bitkitcore.PubkyCompanionClaimException
import com.synonym.paykit.AppApprovalOutcome
import com.synonym.paykit.GrantException
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.SignedStatement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.ext.fromHex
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
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WatchOnlyAccountAuthorizationStartError
import to.bitkit.repositories.WatchOnlyAccountRepo
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.PaykitRingShopApproval
import to.bitkit.services.paykit.PaykitSigningWallet
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectShopUseCaseTest : BaseUnitTest() {
    companion object {
        private const val CLIENT_ID = "paykit.test"
        private const val LINK = "pubkyauth://signin_grant?x-pubky-dispatch-request=a"
        private const val SELLER = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        private const val OTHER = "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        private const val USDT_ADDRESS = "0x00112233445566778899aabbccddeeff00112233"
        private val SHOP = PubkyAuthShop(appId = "07".repeat(16), label = "shop-1", requestHash = "0a".repeat(32))
        private val ACCOUNT_SHOP = WatchOnlyAccountShop(SHOP.appId, SELLER)
        private val PAYLOAD = ByteArray(84) { 1 }
        private val CERTIFICATE = ByteArray(5) { 3 }
    }

    private val paykitAppsRepo = mock<PaykitAppsRepo>()
    private val pubkyService = mock<PubkyService>()
    private val ringShop = PaykitRingShopApproval(
        memoryKeychain(),
        Json,
        ringPubky = { null },
        isBitkitApproved = { false },
        isSigningIn = { false },
    )
    private val app = mock<NativeWallet>()
    private val wallet = wallet()
    private var openWallet: PaykitSigningWallet? = wallet
    private val walletService = mock<PaykitWalletService> {
        on { ringShop } doReturn ringShop
        on { signingWallet() } doAnswer { openWallet ?: throw PaykitWalletClosedError() }
    }
    private val accounts = MutableStateFlow(listOf(account()))
    private val accountRepo = mock<WatchOnlyAccountRepo> { on { currentWalletAccounts } doReturn accounts }
    private val usdtRepo = mock<UsdtRepo>()
    private val usdtEnabled = MutableStateFlow(true)
    private val usdtPreferences = mock<UsdtPreferencesRepo> { on { enabled } doReturn usdtEnabled }
    private val sent = mutableListOf<ByteArray>()
    private val sut = ConnectShopUseCase(
        paykitAppsRepo,
        pubkyService,
        walletService,
        accountRepo,
        usdtRepo,
        usdtPreferences,
        mock(),
        mock(),
        mock(),
        testDispatcher,
    )

    @Before
    fun setUp() {
        openIn(wallet)
        whenever { app.signStatement(any(), any()) }.thenReturn(SignedStatement(ByteArray(64) { 2 }, CERTIFICATE))
        whenever { accountRepo.shareWith(any(), any(), any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(2).invoke()
        }
        whenever { usdtRepo.paymentEndpoint() }
            .thenReturn(Result.success(Endpoint(MethodId.UsdtArbitrum, USDT_ADDRESS, rawPayload = "{}")))
        deliver { }
        prepare(account())
    }

    @Test
    fun `the account is tracked and sent before the shop is approved once`() = test {
        assertEquals(AppApprovalOutcome.COMPLETED, connect(request(), ShopChoice("paykit server")).getOrThrow())

        inOrder(paykitAppsRepo, accountRepo, pubkyService) {
            verifyBlocking(paykitAppsRepo) { open(LINK, SHOP, null) }
            verifyBlocking(accountRepo) { prepareUnsignedClaim(LINK, "paykit server", ACCOUNT_SHOP, null) }
            verifyBlocking(accountRepo) { beginAuthorization("account") }
            verifyBlocking(accountRepo) { shareWith(eq(ACCOUNT_SHOP), eq("account"), any()) }
            verifyBlocking(pubkyService) { deliverCompanionMessage(eq(LINK), eq("watch-only-account-v1"), any()) }
            verifyBlocking(paykitAppsRepo, times(1)) { approve(LINK, SHOP, CLIENT_ID, wallet) }
        }
        assertContentEquals(byteArrayOf(2) + PAYLOAD + ByteArray(64) { 2 } + CERTIFICATE, sent.single())
        verifyBlocking(accountRepo, never()) { cancelAuthorization(any(), any()) }
        verifyNoInteractions(usdtRepo)
    }

    @Test
    fun `the pubky the seller saw is the one that is asked and approves`() = test {
        val seen = "pubky$SELLER"
        whenever(paykitAppsRepo.open(LINK, SHOP, seen)).thenReturn(Result.success(wallet))
        whenever(paykitAppsRepo.open(LINK, SHOP, null))
            .thenReturn(Result.failure(PubkyAuthRequestError.RequesterChanged))

        connect(request(), ShopChoice("paykit server", seller = seen)).getOrThrow()

        verifyBlocking(paykitAppsRepo) { approve(LINK, SHOP, CLIENT_ID, wallet) }
    }

    @Test
    fun `a link that asks for no receiving details only approves the shop`() = test {
        connect(request(claim = null), ShopChoice("paykit server")).getOrThrow()

        verifyBlocking(paykitAppsRepo) { approve(LINK, SHOP, CLIENT_ID, wallet) }
        verifyNoInteractions(accountRepo, pubkyService, app)
    }

    @Test
    fun `a request for another pubky prepares nothing`() = test {
        val mismatch = PubkyAuthRequestError.SignerMismatch("other")
        whenever(paykitAppsRepo.open(LINK, SHOP, null)).thenReturn(Result.failure(mismatch))

        assertEquals(mismatch, connect(request(), ShopChoice("paykit server")).exceptionOrNull())

        verifyNoInteractions(accountRepo, pubkyService)
        verifyBlocking(paykitAppsRepo, never()) { approve(any(), any(), any(), any()) }
    }

    @Test
    fun `the USDT address is sent only if the seller shares it and USDT is on`() = test {
        val claim = PubkyAuthClaim.WatchOnlyAccountAndUsdt
        val withUsdt = byteArrayOf(2) + PAYLOAD + ByteArray(64) { 2 } + CERTIFICATE +
            USDT_ADDRESS.removePrefix("0x").fromHex() + ByteArray(64) { 2 }

        connect(request(claim), ShopChoice("paykit server", usdtAddress = USDT_ADDRESS)).getOrThrow()
        assertContentEquals(withUsdt, sent.single())
        assertTrue(assertNotNull(sut.answerTo(request(claim))).sharesUsdt)
        verifyBlocking(pubkyService) {
            deliverCompanionMessage(eq(LINK), eq("watch-only-account-v1.usdt-address-v1"), any())
        }

        openIn(wallet())
        connect(request(claim), ShopChoice("paykit server")).getOrThrow()
        usdtEnabled.value = false
        openIn(wallet())
        connect(request(claim), ShopChoice("paykit server", usdtAddress = USDT_ADDRESS)).getOrThrow()

        sent.drop(1).forEach { assertContentEquals(withUsdt.copyOf(withUsdt.size - 84), it) }
        assertEquals(3, sent.size)
    }

    @Test
    fun `combined authorization rechecks USDT preference after Bitcoin account preparation`() = test {
        whenever(accountRepo.prepareUnsignedClaim(any(), any(), any(), anyOrNull())).doSuspendableAnswer {
            usdtEnabled.value = false
            PreparedWatchOnlyAccountClaim(account(), PAYLOAD)
        }

        val choice = ShopChoice("paykit server", usdtAddress = USDT_ADDRESS)
        connect(request(PubkyAuthClaim.WatchOnlyAccountAndUsdt), choice).getOrThrow()

        assertEquals(1 + 84 + 64 + CERTIFICATE.size, sent.single().size)
        assertEquals(false, sut.answerTo(request(PubkyAuthClaim.WatchOnlyAccountAndUsdt))?.sharesUsdt)
    }

    @Test
    fun `an address other than the reviewed one is refused before an account is prepared`() = test {
        val choice = ShopChoice("paykit server", usdtAddress = "0x" + "11".repeat(20))
        val result = connect(request(PubkyAuthClaim.WatchOnlyAccountAndUsdt), choice)

        assertEquals(PubkyAuthRequestError.InvalidPaymentDetails, result.exceptionOrNull())
        verifyBlocking(accountRepo, never()) { prepareUnsignedClaim(any(), any(), any(), anyOrNull()) }
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `text that is no USDT address is refused before an account is prepared`() = test {
        val hex = USDT_ADDRESS.removePrefix("0x")
        val texts = listOf(hex, "0X$hex", "0x${hex.drop(1)}", "0x${hex}00", "0x${hex.dropLast(1)}g")
        for (text in texts + "0x${"0".repeat(40)}") {
            whenever(usdtRepo.paymentEndpoint())
                .thenReturn(Result.success(Endpoint(MethodId.UsdtArbitrum, text, rawPayload = "{}")))
            val choice = ShopChoice("paykit server", usdtAddress = text)

            val result = connect(request(PubkyAuthClaim.WatchOnlyAccountAndUsdt), choice)

            assertEquals(PubkyAuthRequestError.InvalidPaymentDetails, result.exceptionOrNull(), text)
        }
        verifyBlocking(accountRepo, never()) { prepareUnsignedClaim(any(), any(), any(), anyOrNull()) }
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `a message that was not sent approves nothing and unloads the new account`() = test {
        val failures = listOf(
            PubkyCompanionClaimException.InvalidAuthUrl("x"),
            PubkyCompanionClaimException.InvalidClaim("x"),
            PubkyCompanionClaimException.EncryptionFailure("x"),
        )
        for (failure in failures) {
            clearInvocations(accountRepo)
            deliver { throw failure }

            assertEquals(failure, connect(request(), ShopChoice("paykit server")).exceptionOrNull())

            verifyBlocking(accountRepo) { cancelAuthorization("account", preserveAuthorizingState = false) }
            assertNull(sut.answerTo(request()))
        }
        verifyBlocking(paykitAppsRepo, never()) { approve(any(), any(), any(), any()) }
    }

    @Test
    fun `a statement that can't be signed unloads the new account`() = test {
        whenever(app.signStatement(any(), any())).doSuspendableAnswer { throw PaykitWalletClosedError() }

        assertIs<PaykitWalletClosedError>(connect(request(), ShopChoice("paykit server")).exceptionOrNull())

        assertTrue(sent.isEmpty())
        verifyBlocking(accountRepo) { cancelAuthorization("account", preserveAuthorizingState = false) }
        verifyBlocking(paykitAppsRepo, never()) { approve(any(), any(), any(), any()) }
    }

    @Test
    fun `a message that may have arrived keeps the account tracked and is sent again unchanged`() = test {
        deliver { throw PubkyCompanionClaimException.RelayDeliveryFailure("x") }
        val choice = ShopChoice("paykit server", usdtAddress = USDT_ADDRESS)
        assertIs<PubkyCompanionClaimException.RelayDeliveryFailure>(
            connect(request(PubkyAuthClaim.WatchOnlyAccountAndUsdt), choice).exceptionOrNull(),
        )
        verifyBlocking(accountRepo) { cancelAuthorization("account", preserveAuthorizingState = true) }
        verifyBlocking(paykitAppsRepo, never()) { approve(any(), any(), any(), any()) }

        deliver { }
        val changed = ShopChoice("paykit server", accountId = "other")
        connect(request(PubkyAuthClaim.WatchOnlyAccountAndUsdt), changed).getOrThrow()

        assertEquals(2, sent.size)
        assertContentEquals(sent[0], sent[1])
        verifyBlocking(accountRepo) { prepareClaimAgain("account") }
        verifyBlocking(accountRepo, never()) { prepareUnsignedClaim(LINK, "paykit server", ACCOUNT_SHOP, "other") }
        verifyBlocking(app, times(2)) { signStatement(any(), any()) }
        verifyBlocking(paykitAppsRepo, times(1)) { approve(LINK, SHOP, CLIENT_ID, wallet) }
    }

    @Test
    fun `a canceled delivery keeps the account tracked and is sent again unchanged`() = test {
        val sending = CompletableDeferred<Unit>()
        deliver {
            sending.complete(Unit)
            awaitCancellation()
        }
        val connecting = launch { connect(request(), ShopChoice("paykit server")) }
        sending.await()
        connecting.cancelAndJoin()

        verifyBlocking(accountRepo) { cancelAuthorization("account", preserveAuthorizingState = true) }
        verifyBlocking(paykitAppsRepo, never()) { approve(any(), any(), any(), any()) }

        deliver { }
        connect(request(), ShopChoice("paykit server")).getOrThrow()

        assertEquals(2, sent.size)
        assertContentEquals(sent[0], sent[1])
    }

    @Test
    fun `an approval that fails after delivery keeps the account and a retry sends nothing again`() = test {
        whenever(paykitAppsRepo.approve(LINK, SHOP, CLIENT_ID, wallet)).thenReturn(
            Result.failure(PaykitWalletClosedError()),
            Result.success(AppApprovalOutcome.COMPLETED),
        )
        assertIs<PaykitWalletClosedError>(connect(request(), ShopChoice("paykit server")).exceptionOrNull())
        verifyBlocking(accountRepo, never()) { cancelAuthorization(any(), any()) }

        connect(request(), ShopChoice("paykit server")).getOrThrow()

        assertEquals(1, sent.size)
        verifyBlocking(paykitAppsRepo, times(2)) { approve(LINK, SHOP, CLIENT_ID, wallet) }
    }

    @Test
    fun `retry after process restart reuses the account and sends the same message`() = test {
        deliver { throw PubkyCompanionClaimException.RelayDeliveryFailure("x") }
        connect(request(), ShopChoice("paykit server"))

        prepare(account(WatchOnlyAccountSetupState.Authorizing))
        deliver { }
        openIn(wallet())
        assertNull(sut.answerTo(request()))
        connect(request(), ShopChoice("paykit server")).getOrThrow()

        assertContentEquals(sent[0], sent[1])
    }

    @Test
    fun `retry delivery failure keeps a previously delivered account authorizing`() = test {
        prepare(account(WatchOnlyAccountSetupState.Authorizing))
        whenever(accountRepo.beginAuthorization("account")).thenReturn(true)
        deliver { throw PubkyCompanionClaimException.InvalidClaim("x") }

        connect(request(), ShopChoice("paykit server"))

        verifyBlocking(accountRepo) { cancelAuthorization("account", preserveAuthorizingState = true) }
    }

    @Test
    fun `tracking preparation failure unloads the account without sending it`() = test {
        for (preserves in listOf(false, true)) {
            clearInvocations(accountRepo)
            // Stubbed this way round: `whenever(call)` would run the answer of the round before.
            doSuspendableAnswer {
                throw WatchOnlyAccountAuthorizationStartError(preserves, IllegalStateException("Wallet sync failed"))
            }.whenever(accountRepo).beginAuthorization("account")

            assertTrue(connect(request(), ShopChoice("paykit server")).isFailure)

            verifyBlocking(accountRepo) { cancelAuthorization("account", preserveAuthorizingState = preserves) }
        }
        assertTrue(sent.isEmpty())
        verifyBlocking(paykitAppsRepo, never()) { approve(any(), any(), any(), any()) }
    }

    @Test
    fun `a reused account is tracked before it is sent and stays tracked whatever follows`() = test {
        prepare(account(WatchOnlyAccountSetupState.Active))
        val choice = ShopChoice("paykit server", accountId = "account")
        deliver { throw PubkyCompanionClaimException.InvalidClaim("x") }
        connect(request(), choice)
        deliver { throw PubkyCompanionClaimException.RelayDeliveryFailure("x") }
        connect(request(), choice)
        whenever(paykitAppsRepo.approve(LINK, SHOP, CLIENT_ID, wallet))
            .thenReturn(Result.failure(GrantException.NotSent()))
        deliver { }
        connect(request(), choice)

        verifyBlocking(accountRepo, times(3)) { trackReusedAccount("account") }
        verifyBlocking(accountRepo, never()) { beginAuthorization(any()) }
        verifyBlocking(accountRepo, never()) { cancelAuthorization(any(), any()) }
        verifyBlocking(accountRepo, never()) { setTrackingEnabled(any(), any()) }
    }

    @Test
    fun `a reused account that cannot be tracked is not sent`() = test {
        prepare(account(WatchOnlyAccountSetupState.Active))
        whenever(accountRepo.trackReusedAccount("account")).doSuspendableAnswer { error("node stopped") }

        assertTrue(connect(request(), ShopChoice("paykit server", accountId = "account")).isFailure)

        assertTrue(sent.isEmpty())
        verifyBlocking(paykitAppsRepo, never()) { approve(any(), any(), any(), any()) }
    }

    @Test
    fun `an answer made with another wallet's account is not sent again`() = test {
        deliver { throw PubkyCompanionClaimException.RelayDeliveryFailure("x") }
        connect(request(), ShopChoice("paykit server"))

        accounts.value = listOf(account().copy(id = "new wallet"))

        assertNull(sut.answerTo(request()))
    }

    @Test
    fun `accounts that can't be read are no answer and end the approval as any failure`() = test {
        connect(request(), ShopChoice("paykit server")).getOrThrow()
        whenever(accountRepo.currentWalletAccounts).thenReturn(flow { throw IOException("store") })

        assertNull(sut.answerTo(request()))
        assertIs<IOException>(connect(request(), ShopChoice("paykit server")).exceptionOrNull())
    }

    @Test
    fun `an answer goes with its wallet and neither shows for nor stands in for the next one's`() = test {
        connect(request(), ShopChoice("paykit server")).getOrThrow()
        assertNotNull(sut.answerTo(request()))

        openWallet = null
        assertNull(sut.answerTo(request()))
        openIn(wallet(OTHER))
        assertNull(sut.answerTo(request()))
        whenever(app.signStatement(any(), any())).thenReturn(SignedStatement(ByteArray(64) { 4 }, CERTIFICATE))
        connect(request(), ShopChoice("paykit server")).getOrThrow()

        assertContentEquals(byteArrayOf(2) + PAYLOAD + ByteArray(64) { 4 } + CERTIFICATE, sent.last())
        assertEquals(2, sent.size)
    }

    @Test
    fun `an answer belongs to what its link asked for`() = test {
        val withUsdt = request(PubkyAuthClaim.WatchOnlyAccountAndUsdt)
        deliver { throw PubkyCompanionClaimException.RelayDeliveryFailure("x") }
        connect(withUsdt, ShopChoice("paykit server", usdtAddress = USDT_ADDRESS))
        assertNotNull(sut.answerTo(withUsdt))
        assertNull(sut.answerTo(request()))
        assertNull(sut.answerTo(request(claim = null)))

        deliver { }
        connect(request(), ShopChoice("paykit server")).getOrThrow()

        assertContentEquals(byteArrayOf(2) + PAYLOAD + ByteArray(64) { 2 } + CERTIFICATE, sent.last())
    }

    @Test
    fun `an answer that names the USDT address is made again without it once USDT is off`() = test {
        val request = request(PubkyAuthClaim.WatchOnlyAccountAndUsdt)
        deliver { throw PubkyCompanionClaimException.RelayDeliveryFailure("x") }
        connect(request, ShopChoice("paykit server", usdtAddress = USDT_ADDRESS))
        usdtEnabled.value = false

        deliver { }
        connect(request, ShopChoice("paykit server")).getOrThrow()

        assertContentEquals(byteArrayOf(2) + PAYLOAD + ByteArray(64) { 2 } + CERTIFICATE, sent.last())
        assertEquals(false, sut.answerTo(request)?.sharesUsdt)
    }

    @Test
    fun `an answer that may have arrived stays when sending it again fails before it is sent`() = test {
        deliver { throw PubkyCompanionClaimException.RelayDeliveryFailure("x") }
        connect(request(), ShopChoice("paykit server"))
        deliver { throw PubkyCompanionClaimException.EncryptionFailure("x") }
        connect(request(), ShopChoice("paykit server"))
        assertNotNull(sut.answerTo(request()))

        deliver { }
        connect(request(), ShopChoice("paykit server")).getOrThrow()

        verifyBlocking(app, times(1)) { signStatement(any(), any()) }
        verifyBlocking(accountRepo, never()) { cancelAuthorization("account", preserveAuthorizingState = false) }
    }

    @Test
    fun `once the wallet of the approval closed nothing is set up, signed or sent`() = test {
        wallet.close()

        assertIs<PaykitWalletClosedError>(connect(request(), ShopChoice("paykit server")).exceptionOrNull())

        verifyBlocking(accountRepo, never()) { prepareUnsignedClaim(any(), any(), any(), anyOrNull()) }
        verifyNoInteractions(app)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `a wallet that closes while the account is tracked or signed sends nothing, though another is open`() = test {
        whenever(accountRepo.beginAuthorization("account")).doSuspendableAnswer {
            wallet.close()
            openWallet = wallet()
            false
        }
        assertIs<PaykitWalletClosedError>(connect(request(), ShopChoice("paykit server")).exceptionOrNull())
        verifyNoInteractions(app)

        val next = wallet()
        openIn(next)
        prepare(account())
        whenever(app.signStatement(any(), any())).doSuspendableAnswer {
            next.close()
            SignedStatement(ByteArray(64) { 2 }, CERTIFICATE)
        }
        assertIs<PaykitWalletClosedError>(connect(request(), ShopChoice("paykit server")).exceptionOrNull())

        assertTrue(sent.isEmpty())
        assertNull(sut.answerTo(request()))
        verifyBlocking(accountRepo, times(2)) { cancelAuthorization("account", preserveAuthorizingState = false) }
    }

    @Test
    fun `a wallet that closes during a delivery leaves no answer and keeps the account the shop may have`() = test {
        deliver {
            wallet.close()
            openWallet = wallet()
            throw PubkyCompanionClaimException.RelayDeliveryFailure("x")
        }

        connect(request(), ShopChoice("paykit server"))

        assertNull(sut.answerTo(request()))
        verifyBlocking(accountRepo) { cancelAuthorization("account", preserveAuthorizingState = true) }
    }

    @Test
    fun `an answer made before isn't sent once the wallet closed`() = test {
        deliver { throw PubkyCompanionClaimException.RelayDeliveryFailure("x") }
        connect(request(), ShopChoice("paykit server"))
        wallet.close()

        assertIs<PaykitWalletClosedError>(connect(request(), ShopChoice("paykit server")).exceptionOrNull())

        assertEquals(1, sent.size)
    }

    @Test
    fun `a close waits for a message that is being sent`() = test {
        val delivery = CompletableDeferred<Unit>()
        deliver { delivery.await() }
        val connecting = launch { connect(request(), ShopChoice("paykit server")) }
        runCurrent()

        wallet.close()
        val closing = launch { wallet.awaitCalls() }
        runCurrent()
        assertTrue(closing.isActive)

        delivery.complete(Unit)
        runCurrent()
        assertTrue(closing.isCompleted)
        connecting.join()
    }

    // Only a trip to Ring can lock the app on the way.
    private suspend fun connect(request: PubkyAuthRequest, choice: ShopChoice) =
        sut(request, choice, NoSheet)

    private fun wallet(publicKey: String = SELLER) =
        PaykitSigningWallet(mock(), publicKey, 0) {}.also { it.app = app }

    private fun openIn(wallet: PaykitSigningWallet) {
        openWallet = wallet
        whenever { paykitAppsRepo.open(LINK, SHOP, null) }.thenReturn(Result.success(wallet))
        whenever { paykitAppsRepo.approve(LINK, SHOP, CLIENT_ID, wallet) }
            .thenReturn(Result.success(AppApprovalOutcome.COMPLETED))
    }

    private fun prepare(account: WatchOnlyAccountRecord) {
        val prepared = PreparedWatchOnlyAccountClaim(account, PAYLOAD)
        whenever { accountRepo.prepareUnsignedClaim(any(), any(), any(), anyOrNull()) }.thenReturn(prepared)
        whenever { accountRepo.prepareClaimAgain(account.id) }.thenReturn(prepared)
        whenever { accountRepo.beginAuthorization(account.id) }.thenReturn(false)
    }

    private fun deliver(result: suspend () -> Unit) {
        whenever { pubkyService.deliverCompanionMessage(any(), any(), any()) }.doSuspendableAnswer {
            sent += it.getArgument<ByteArray>(2)
            result()
        }
    }

    private fun request(claim: PubkyAuthClaim? = PubkyAuthClaim.WatchOnlyAccount) = PubkyAuthRequest(
        rawUrl = LINK,
        clientId = CLIENT_ID,
        relay = "",
        capabilities = "",
        permissions = emptyList(),
        serviceNames = listOf("paykit"),
        bitkitClaim = claim,
        shop = SHOP,
    )

    private fun account(setupState: WatchOnlyAccountSetupState = WatchOnlyAccountSetupState.PendingDelivery) =
        WatchOnlyAccountRecord(
            id = "account",
            walletIndex = 0,
            accountIndex = 1,
            addressType = WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE,
            xpub = "xpub",
            requestFingerprint = "request",
            createdAt = 1,
            name = "paykit server",
            isTrackingEnabled = false,
            setupState = setupState,
        )
}

/** Without Ring nothing asks for the sheet. */
object NoSheet : ShopSheet {
    override val isOpen: Boolean get() = error("Asked for the sheet without Ring")

    override suspend fun awaitUnlock() = error("Waited for an unlock without Ring")
}
