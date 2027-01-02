package to.bitkit.ui.screens.wallets.usdt

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.synonym.bitkitcore.UsdtDestination
import com.synonym.bitkitcore.UsdtQuote
import com.synonym.bitkitcore.usdtFormatAmount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletSessions
import to.bitkit.ext.nowTimestamp
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.CurrencyState
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.UsdtWalletState
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.utils.AppError
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.SendUiState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Config(application = Application::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class PaykitUsdtReviewSessionTest {
    private companion object {
        const val NOTE = "Lunch"
        const val OTHER_RECIPIENT = "0x2222222222222222222222222222222222222222"
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val quote = UsdtQuote(
        id = "payment",
        recipient = "0x1111111111111111111111111111111111111111",
        destination = UsdtDestination.ARBITRUM,
        bridgeProvider = null,
        amount = 1_250_000u,
        receivedAmount = 1_250_000u,
        maximumFee = 20u,
        expiresAt = nowTimestamp().epochSecond.toULong() + 120u,
    )
    private val send = SendUiState(
        session = 1L,
        usdtRecipient = quote.recipient,
        paykitAmount = "1.25",
        paykitUsesUsdt = true,
        isPaymentRequest = true,
        paymentRequestNote = NOTE,
        contactPaymentProfile = PubkyProfile.placeholder("pubkycontact"),
    )
    private val others = listOf(
        SendUiState(session = 2L, isPaymentRequest = true),
        SendUiState(session = 3L, usdtRecipient = OTHER_RECIPIENT, paykitAmount = "2", paykitUsesUsdt = true),
    )
    private val sendUiState = MutableStateFlow(send)
    private val settings = MutableStateFlow(SettingsData())
    private val sent = CompletableDeferred<Unit>()
    private val busyReviews = mutableMapOf<Any, Boolean>()
    private val isUnderWay get() = busyReviews.containsValue(true)
    private val switchable = mutableMapOf<Any, Long?>()
    private val presenters = mutableSetOf<Any>()
    private var shown by mutableStateOf(emptyList<UsdtViewModel>())

    private val repo = mock<UsdtRepo> { on { state } doReturn MutableStateFlow(UsdtWalletState()) }
    private val settingsStore = mock<SettingsStore> { on { data } doReturn settings }
    private val sparkRepo = mock<SparkRepo> {
        on { state } doReturn MutableStateFlow(SparkState())
        on { usdtSpendingPayments } doReturn MutableSharedFlow()
    }
    private val currencyRepo = mock<CurrencyRepo> { on { currencyState } doReturn MutableStateFlow(CurrencyState()) }
    private val app = mock<AppViewModel> {
        on { sendUiState } doReturn this@PaykitUsdtReviewSessionTest.sendUiState
        on { beginPaymentReview() } doReturn {}
    }
    private lateinit var core: MockedStatic<*>
    private lateinit var viewModel: UsdtViewModel

    @Before
    fun setUp() {
        core = Mockito.mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt"))
        core.`when`<String> { usdtFormatAmount(quote.amount) }.thenReturn("1.25")
        whenever { repo.quote(any(), any(), any(), any()) }.thenReturn(Result.success(quote))
        whenever { app.sendPaykitUsdt(any()) }.doSuspendableAnswer { sent.await() }
        doAnswer {
            val review = it.getArgument<Any>(0)
            if (it.getArgument(1)) busyReviews.put(review, it.getArgument(2)) else busyReviews.remove(review)
        }.whenever(app).updatePaykitUsdtBusy(any(), any(), any())
        doAnswer {
            val presenter = it.getArgument<Any>(0)
            if (it.getArgument(1)) presenters.add(presenter) else presenters.remove(presenter)
        }.whenever(repo).setSendPresented(any(), any())
        viewModel = createViewModel()
    }

    @After
    fun tearDown() = core.close()

    @Test
    fun `the review of a request keeps its own data after another payment was opened over it`() {
        setContent()
        composeRule.onNodeWithTag("PaymentRequestFor").assertTextEquals(NOTE)

        failUnder(others.first())

        for (other in others) {
            cover(other)
            uncover()

            composeRule.onNodeWithTag("PaymentRequestFor").assertTextEquals(NOTE)
            composeRule.onNodeWithTag("UsdtError").assertExists()
            composeRule.onNodeWithTag("UsdtRetryQuote").assertDoesNotExist()
            assertNull(viewModel.state.value.quote)
            verifyBlocking(repo, times(1)) { quote(any(), any(), any(), any()) }
        }
    }

    @Test
    fun `the review of a contact payment keeps its own amount after another payment was opened over it`() {
        sendUiState.value = send.copy(isPaymentRequest = false, paymentRequestNote = null)
        setContent()

        failUnder(others.first())

        for (other in others) {
            cover(other)
            uncover()

            composeRule.onNodeWithText(send.paykitAmount).assertExists()
            composeRule.onNodeWithTag("UsdtError").assertExists()
            composeRule.onNodeWithTag("UsdtReview").assertIsNotEnabled()
            assertNull(viewModel.state.value.quote)
            verifyBlocking(repo, times(1)) { quote(any(), any(), any(), any()) }
        }
    }

    @Test
    fun `a review pays nothing after another payment was opened over it`() {
        setContent()
        cover(send.copy(session = 2L))
        uncover()

        pay()

        verifyBlocking(app, never()) { sendPaykitUsdt(any()) }
        assertNotNull(viewModel.state.value.error)
        assertFalse(viewModel.state.value.submitted)
    }

    @Test
    fun `a payment is under way only from its approval on`() {
        settings.value = SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true)
        val quoted = CompletableDeferred<Result<UsdtQuote>>()
        whenever { repo.quote(any(), any(), any(), any()) }.doSuspendableAnswer { quoted.await() }
        setContent()
        assertTrue(viewModel.state.value.busy)
        assertFalse(isUnderWay)

        quoted.complete(Result.success(quote))
        composeRule.waitForIdle()
        pay()
        assertTrue(viewModel.state.value.authenticationRequired)
        assertFalse(isUnderWay)

        composeRule.runOnUiThread { viewModel.authenticationVerified() }
        composeRule.waitForIdle()
        verifyBlocking(app) { sendPaykitUsdt(quote) }
        assertTrue(isUnderWay)
    }

    @Test
    fun `a review can be paid another way only until its approval, also once another payment is opened`() {
        val later = createViewModel()
        setContent()
        assertEquals(1L, switchable[viewModel])

        composeRule.runOnUiThread { sendUiState.value = send.copy(session = 2L) }
        show(viewModel, later)
        assertEquals(mapOf<Any, Long?>(viewModel to 1L, later to 2L), switchable)
        composeRule.runOnUiThread { sendUiState.value = send }
        show(viewModel)

        pay()
        assertNull(switchable[viewModel])
        sent.complete(Unit)
        composeRule.waitForIdle()
        assertTrue(viewModel.state.value.submitted)
        assertNull(switchable[viewModel])
    }

    @Test
    fun `a review that leaves the screen takes back only its own marks`() {
        setContent()
        pay()
        assertTrue(isUnderWay)
        val later = createViewModel()

        composeRule.runOnUiThread { sendUiState.value = send.copy(session = 2L) }
        // Both are on screen while one takes the other's place.
        show(viewModel, later)
        show(later)
        assertFalse(isUnderWay)
        assertTrue(presenters.isNotEmpty())

        show(later, viewModel)
        show(viewModel)
        assertTrue(isUnderWay)
        assertTrue(presenters.isNotEmpty())
    }

    private fun createViewModel() = UsdtViewModel(repo, settingsStore, sparkRepo, currencyRepo, WalletSessions())

    private fun setContent() {
        shown = listOf(viewModel)
        composeRule.setContent {
            AppThemeSurface {
                for (review in shown) {
                    key(review) {
                        PaykitUsdtReview(
                            uiState = sendUiState.collectAsState().value,
                            app = app,
                            onBack = {},
                            onDone = {},
                            onSwitchable = { switchable[review] = it },
                            viewModel = review,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun show(vararg reviews: UsdtViewModel) {
        composeRule.runOnUiThread { shown = reviews.toList() }
        composeRule.waitForIdle()
    }

    private fun pay() {
        composeRule.runOnUiThread { viewModel.confirm() }
        composeRule.waitForIdle()
    }

    /** Pays, with [other] opened over the review before the payment fails. */
    private fun failUnder(other: SendUiState) {
        pay()
        cover(other)
        sent.completeExceptionally(AppError("offline"))
        composeRule.waitForIdle()
    }

    /** Opens [other] over the review, which leaves the screen with its view model kept. */
    private fun cover(other: SendUiState) {
        composeRule.runOnUiThread {
            shown = emptyList()
            sendUiState.value = other
        }
        composeRule.waitForIdle()
    }

    private fun uncover() = show(viewModel)
}
