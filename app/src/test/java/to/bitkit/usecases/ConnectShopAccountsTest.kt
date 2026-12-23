package to.bitkit.usecases

import com.synonym.bitkitcore.PubkyCompanionClaimException
import com.synonym.paykit.AppApprovalOutcome
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.SignedStatement
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.WatchOnlyAccountData
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.WatchOnlyAccountXpubSerializer
import to.bitkit.data.markAccountActive
import to.bitkit.data.markAccountDelivered
import to.bitkit.data.reserveAccountIndex
import to.bitkit.models.PubkyAuthClaim
import to.bitkit.models.PubkyAuthRequest
import to.bitkit.models.PubkyAuthShop
import to.bitkit.models.WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.models.WatchOnlyAccountShop
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.repositories.WatchOnlyAccountRepo
import to.bitkit.services.PubkyService
import to.bitkit.services.WatchOnlyAccountLifecycleCoordinator
import to.bitkit.services.WatchOnlyAccountXpubDeriver
import to.bitkit.services.paykit.PaykitRingShopApproval
import to.bitkit.services.paykit.PaykitSigningWallet
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What connecting a shop leaves of the accounts, with the real [WatchOnlyAccountRepo]. */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectShopAccountsTest : BaseUnitTest() {
    companion object {
        private const val LINK = "pubkyauth://signin_grant?x-pubky-dispatch-request=a"
        private const val SELLER = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        private const val OTHER_SELLER = "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        private val SHOP = PubkyAuthShop(appId = "07".repeat(16), label = "shop-1", requestHash = "0a".repeat(32))
        private val ACCOUNT_SHOP = WatchOnlyAccountShop(SHOP.appId, SELLER)
        private val OTHER_SHOP = ACCOUNT_SHOP.copy(appId = "08".repeat(16))
    }

    private var stored = WatchOnlyAccountData()
    private var sent = 0
    private val store = mock<WatchOnlyAccountStore> {
        on { data } doReturn flow { emit(stored) }
        onBlocking { load() } doAnswer { stored.accounts }
        onBlocking { save(any()) } doAnswer { stored = stored.copy(accounts = it.getArgument(0)) }
        onBlocking { update(any()) } doAnswer {
            val change = it.getArgument<(List<WatchOnlyAccountRecord>) -> List<WatchOnlyAccountRecord>>(0)
            stored = stored.copy(accounts = change(stored.accounts))
        }
        onBlocking { markDelivered(any()) } doAnswer { stored = stored.markAccountDelivered(it.getArgument(0)) }
        onBlocking { markActive(any()) } doAnswer { stored = stored.markAccountActive(it.getArgument(0)) }
        onBlocking { reserveAccountIndex(any(), any()) } doAnswer {
            stored.reserveAccountIndex(it.getArgument(0), it.getArgument(1)).also { stored = it.data }.accountIndex
        }
    }
    private val xpubDeriver = mock<WatchOnlyAccountXpubDeriver>()
    private val xpubSerializer = mock<WatchOnlyAccountXpubSerializer>()
    private val accountRepo = WatchOnlyAccountRepo(
        testDispatcher,
        store,
        mock(),
        WatchOnlyAccountLifecycleCoordinator(),
        xpubSerializer,
        xpubDeriver,
    )
    private val app = mock<NativeWallet>()
    private val paykitAppsRepo = mock<PaykitAppsRepo>()
    private val pubkyService = mock<PubkyService>()
    private val wallet = PaykitSigningWallet(mock(), SELLER, 0) {}.also { it.app = app }
    private val ringShop = PaykitRingShopApproval(
        memoryKeychain(),
        Json,
        ringPubky = { null },
        isBitkitApproved = { false },
        isSigningIn = { false },
    )
    private val walletService = mock<PaykitWalletService> {
        on { ringShop } doReturn ringShop
        on { signingWallet() } doAnswer { wallet }
    }
    private val sut = ConnectShopUseCase(
        paykitAppsRepo,
        pubkyService,
        walletService,
        accountRepo,
        mock(),
        mock(),
        mock(),
        mock(),
        testDispatcher,
    )

    @Before
    fun setUp() {
        whenever { xpubDeriver.derive(any()) }.thenReturn("xpub")
        whenever(xpubSerializer.serialize(any())).thenReturn(ByteArray(78))
        whenever { app.signStatement(any(), any()) }.thenReturn(SignedStatement(ByteArray(64), ByteArray(5)))
        whenever { paykitAppsRepo.open(any(), any(), anyOrNull()) }.thenReturn(Result.success(wallet))
        whenever { paykitAppsRepo.approve(any(), any(), any(), any()) }
            .thenReturn(Result.success(AppApprovalOutcome.COMPLETED))
    }

    @Test
    fun `accounts keep their shops when sharing one of them fails before or while it is sent`() = test {
        stored = WatchOnlyAccountData(
            accounts = listOf(account("chosen", 1, OTHER_SHOP), account("own", 2, ACCOUNT_SHOP)),
        )

        whenever { app.signStatement(any(), any()) }.doSuspendableAnswer { throw PaykitWalletClosedError() }
        assertTrue(connect(ShopChoice("paykit server", accountId = "chosen")).isFailure)
        assertEquals(mapOf("chosen" to OTHER_SHOP, "own" to ACCOUNT_SHOP), shops())

        whenever { app.signStatement(any(), any()) }.thenReturn(SignedStatement(ByteArray(64), ByteArray(5)))
        whenever { pubkyService.deliverCompanionMessage(any(), any(), any()) }.doSuspendableAnswer {
            assertEquals(mapOf("chosen" to ACCOUNT_SHOP, "own" to null), shops())
            throw PubkyCompanionClaimException.InvalidClaim("x")
        }
        assertTrue(connect(ShopChoice("paykit server", accountId = "chosen")).isFailure)
        assertEquals(mapOf("chosen" to OTHER_SHOP, "own" to ACCOUNT_SHOP), shops())
    }

    @Test
    fun `an account whose sharing was cut short stays watched and is finished only once its shop got it`() = test {
        whenever { pubkyService.deliverCompanionMessage(any(), any(), any()) }
            .doSuspendableAnswer { awaitCancellation() }
        val connecting = launch { connect(ShopChoice("paykit server")) }
        runCurrent()
        connecting.cancelAndJoin()

        // As a resume does when the approval of an earlier link of this shop completed.
        accountRepo.finishSetup(ACCOUNT_SHOP)
        assertEquals(listOf(WatchOnlyAccountSetupState.Authorizing), stored.accounts.map { it.setupState })
        assertEquals(listOf(true), stored.accounts.map { it.isTrackingEnabled })

        countDeliveries()
        connect(ShopChoice("paykit server"))
        accountRepo.finishSetup(ACCOUNT_SHOP)

        assertEquals(1, sent)
        assertEquals(listOf(WatchOnlyAccountSetupState.Active), stored.accounts.map { it.setupState })
    }

    @Test
    fun `an earlier approval that completes finishes no account that is still being sent`() = test {
        whenever { pubkyService.deliverCompanionMessage(any(), any(), any()) }.doSuspendableAnswer {
            accountRepo.finishSetup(ACCOUNT_SHOP)
            throw PubkyCompanionClaimException.InvalidClaim("x")
        }

        assertTrue(connect(ShopChoice("paykit server")).isFailure)

        assertEquals(listOf(WatchOnlyAccountSetupState.PendingDelivery), stored.accounts.map { it.setupState })
        assertEquals(listOf(false), stored.accounts.map { it.isTrackingEnabled })
    }

    @Test
    fun `an account whose sharing was cut short before it was sent is neither watched nor finished`() = test {
        whenever { app.signStatement(any(), any()) }.doSuspendableAnswer { awaitCancellation() }
        val connecting = launch { connect(ShopChoice("paykit server")) }
        runCurrent()
        connecting.cancelAndJoin()

        accountRepo.finishSetup(ACCOUNT_SHOP)

        assertEquals(listOf(WatchOnlyAccountSetupState.PendingDelivery), stored.accounts.map { it.setupState })
        assertEquals(listOf(false), stored.accounts.map { it.isTrackingEnabled })
    }

    @Test
    fun `an answer is sent again only with its own account`() = test {
        stored = WatchOnlyAccountData(accounts = listOf(account("chosen", 1, OTHER_SHOP)))
        failDelivery()
        assertTrue(connect(ShopChoice("paykit server", accountId = "chosen")).isFailure)
        // Of the same shop, as an earlier link leaves it.
        val unfinished = account("unfinished", 2, ACCOUNT_SHOP)
            .copy(setupState = WatchOnlyAccountSetupState.Authorizing)
        stored = stored.copy(accounts = stored.accounts + unfinished)

        countDeliveries()
        connect(ShopChoice("paykit server", isAsked = false)).getOrThrow()

        assertEquals(1, sent)
        assertEquals(mapOf("chosen" to ACCOUNT_SHOP, "unfinished" to null), shops())
        assertEquals(unfinished.setupState, stored.accounts.last().setupState)
    }

    @Test
    fun `no other account is shared in place of an answer that is gone`() = test {
        stored = WatchOnlyAccountData(accounts = listOf(account("chosen", 1, OTHER_SHOP)))
        failDelivery()
        assertTrue(connect(ShopChoice("paykit server", accountId = "chosen")).isFailure)

        // With the account, as after a restore, or with the wallet.
        val before = WatchOnlyAccountData(accounts = listOf(account("restored", 1, OTHER_SHOP)))
        stored = before
        assertIs<ShopAnswerGoneError>(connect(ShopChoice("paykit server", isAsked = false)).exceptionOrNull())
        val next = PaykitSigningWallet(mock(), SELLER, 0) {}.also { it.app = app }
        whenever { paykitAppsRepo.open(any(), any(), anyOrNull()) }.thenReturn(Result.success(next))
        assertIs<ShopAnswerGoneError>(connect(ShopChoice("paykit server", isAsked = false)).exceptionOrNull())

        assertEquals(before, stored)
    }

    @Test
    fun `one seller's unfinished account never goes to another seller of the same link`() = test {
        failDelivery()
        assertTrue(connect(ShopChoice("paykit server")).isFailure)
        val first = stored.accounts.single()
        val next = PaykitSigningWallet(mock(), OTHER_SELLER, 0) {}.also { it.app = app }
        whenever { paykitAppsRepo.open(any(), any(), anyOrNull()) }.thenReturn(Result.success(next))
        assertFalse(accountRepo.hasIncompleteSetup(LINK, ACCOUNT_SHOP.copy(sellerPubky = OTHER_SELLER)))

        connect(ShopChoice("paykit server"))

        assertEquals(first, stored.accounts.first())
        assertEquals(listOf(SELLER, OTHER_SELLER), stored.accounts.map { it.sellerPubky })
        assertEquals(listOf(1, 2), stored.accounts.map { it.accountIndex })
        assertTrue(accountRepo.hasIncompleteSetup(LINK, ACCOUNT_SHOP))
    }

    private fun countDeliveries() = whenever { pubkyService.deliverCompanionMessage(any(), any(), any()) }
        .doSuspendableAnswer {
            sent++
            Unit
        }

    private fun failDelivery() = whenever { pubkyService.deliverCompanionMessage(any(), any(), any()) }
        .doSuspendableAnswer { throw PubkyCompanionClaimException.RelayDeliveryFailure("x") }

    private fun shops() = stored.accounts.associate { it.id to it.shop }

    private suspend fun connect(choice: ShopChoice) = sut(
        PubkyAuthRequest(
            rawUrl = LINK,
            clientId = "paykit.test",
            relay = "",
            capabilities = "",
            permissions = emptyList(),
            serviceNames = listOf("paykit"),
            bitkitClaim = PubkyAuthClaim.WatchOnlyAccount,
            shop = SHOP,
        ),
        choice,
    ) { error("Waited for an unlock without Ring") }

    private fun account(id: String, accountIndex: Int, shop: WatchOnlyAccountShop) = WatchOnlyAccountRecord(
        id = id,
        walletIndex = 0,
        accountIndex = accountIndex,
        addressType = WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE,
        xpub = "xpub",
        requestFingerprint = id,
        createdAt = 1,
        name = "paykit server",
        isTrackingEnabled = true,
        setupState = WatchOnlyAccountSetupState.Active,
        appId = shop.appId,
        sellerPubky = shop.sellerPubky,
    )
}
