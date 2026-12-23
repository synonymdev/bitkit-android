package to.bitkit.usecases

import com.synonym.bitkitcore.PubkyCompanionClaimException
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.SignedStatement
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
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
import kotlin.test.assertTrue

/** What connecting a shop leaves of the accounts, with the real [WatchOnlyAccountRepo]. */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectShopAccountsTest : BaseUnitTest() {
    companion object {
        private const val LINK = "pubkyauth://signin_grant?x-pubky-dispatch-request=a"
        private const val SELLER = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        private val SHOP = PubkyAuthShop(appId = "07".repeat(16), label = "shop-1", requestHash = "0a".repeat(32))
        private val ACCOUNT_SHOP = WatchOnlyAccountShop(SHOP.appId, SELLER)
        private val OTHER_SHOP = ACCOUNT_SHOP.copy(appId = "08".repeat(16))
    }

    private var stored = WatchOnlyAccountData()
    private val store = mock<WatchOnlyAccountStore> {
        on { data } doAnswer { flowOf(stored) }
        onBlocking { load() } doAnswer { stored.accounts }
        onBlocking { save(any()) } doAnswer { stored = stored.copy(accounts = it.getArgument(0)) }
        onBlocking { update(any()) } doAnswer {
            val change = it.getArgument<(List<WatchOnlyAccountRecord>) -> List<WatchOnlyAccountRecord>>(0)
            stored = stored.copy(accounts = change(stored.accounts))
        }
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
    private val ringShop = PaykitRingShopApproval(
        memoryKeychain(),
        Json,
        ringPubky = { null },
        isBitkitApproved = { false },
        isSigningIn = { false },
    )
    private val walletService = mock<PaykitWalletService> {
        on { ringShop } doReturn ringShop
        on { signInId } doReturn MutableStateFlow(0L)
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
        val wallet = PaykitSigningWallet(mock(), SELLER, 0) {}.also { it.app = app }
        whenever { paykitAppsRepo.open(any(), any(), anyOrNull()) }.thenReturn(Result.success(wallet))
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
    fun `an earlier approval that completes finishes no account that is still being sent`() = test {
        whenever { pubkyService.deliverCompanionMessage(any(), any(), any()) }.doSuspendableAnswer {
            // As a resume does when the approval of an earlier link of this shop completed.
            accountRepo.finishSetup(ACCOUNT_SHOP)
            throw PubkyCompanionClaimException.InvalidClaim("x")
        }

        assertTrue(connect(ShopChoice("paykit server")).isFailure)

        assertEquals(listOf(WatchOnlyAccountSetupState.PendingDelivery), stored.accounts.map { it.setupState })
    }

    @Test
    fun `an account whose sharing was cut short is finished once its shop joins`() = test {
        whenever { pubkyService.deliverCompanionMessage(any(), any(), any()) }
            .doSuspendableAnswer { awaitCancellation() }
        val connecting = launch { connect(ShopChoice("paykit server")) }
        runCurrent()
        connecting.cancelAndJoin()
        assertEquals(listOf(WatchOnlyAccountSetupState.Authorizing), stored.accounts.map { it.setupState })

        accountRepo.finishSetup(ACCOUNT_SHOP)

        assertEquals(listOf(WatchOnlyAccountSetupState.Active), stored.accounts.map { it.setupState })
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
    ) {}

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
