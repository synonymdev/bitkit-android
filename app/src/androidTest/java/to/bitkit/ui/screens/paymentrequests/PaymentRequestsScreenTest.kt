package to.bitkit.ui.screens.paymentrequests

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.synonym.paykit.Amount
import com.synonym.paykit.RequestId
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import to.bitkit.ext.nowMillis
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PrimaryDisplay
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.CurrencyState
import to.bitkit.services.paykit.LegacyPaykitPayment
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.test.annotations.ComposeUi
import to.bitkit.ui.LocalCurrencies
import to.bitkit.ui.screens.subscriptions.WalletPausedCard
import to.bitkit.ui.theme.AppThemeSurface
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@ComposeUi
class PaymentRequestsScreenTest {
    private companion object {
        const val PUBLIC_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"

        fun incoming(
            hashByte: Byte = 1,
            status: PaykitIncomingRequest.Status = PaykitIncomingRequest.Status.PAYABLE,
        ) = PaykitIncomingRequest(
            id = RequestId(ByteArray(32), ByteArray(32) { hashByte }),
            payee = PUBLIC_KEY,
            amount = Amount("btc", "0.00025"),
            note = "Dinner",
            createdAtMs = 0L,
            expiresAtMs = null,
            status = status,
            manualOnly = false,
        )

        fun sent(id: String, status: PaykitSentRequest.Status) = PaykitSentRequest(
            id = id,
            payer = PUBLIC_KEY,
            sats = 10_000uL,
            note = "Lunch",
            createdAtMs = nowMillis(),
            status = status,
        )

        fun card(amount: PaykitAmount) =
            PaymentRequestItem.from(incoming(status = PaykitIncomingRequest.Status.DECLINED)).copy(amount = amount)

        fun loaded(
            incoming: List<PaykitIncomingRequest> = emptyList(),
            sent: List<PaykitSentRequest> = emptyList(),
        ) = PaymentRequestsUiState(
            incoming = persistentListOf(*incoming.toTypedArray()),
            sent = persistentListOf(*sent.toTypedArray()),
            hasLoaded = true,
            loadedAtMs = nowMillis(),
        )
    }

    private val originalLocale = Locale.getDefault()

    @get:Rule
    val composeTestRule = createComposeRule()

    @Before
    fun setup() {
        Locale.setDefault(Locale.US)
    }

    @After
    fun teardown() {
        Locale.setDefault(originalLocale)
    }

    @Test
    fun detailsOfAPayableRequestOfferPayWithTheTagsAndDismiss() {
        val request = incoming()
        var paid: Pair<PaykitIncomingRequest, ImmutableList<String>>? = null
        var dismissed: PaykitIncomingRequest? = null
        setDetails(
            PaymentRequestItem.from(request),
            onPay = { payable, tags -> paid = payable to tags },
            onDismiss = { dismissed = it },
        )

        composeTestRule.onNodeWithTag("PaymentRequestDetailsStatus").assertTextEquals("Waiting for payment")
        composeTestRule.onNodeWithTag("PaymentRequestDetailsPay").performClick()
        composeTestRule.onNodeWithTag("PaymentRequestDetailsDismiss").performClick()
        composeTestRule.runOnIdle {
            assertEquals(request to persistentListOf(), paid)
            assertEquals(request, dismissed)
        }
    }

    @Test
    fun detailsDisablePayWhileDismissing() {
        setDetails(PaymentRequestItem.from(incoming(), isBusy = true))

        composeTestRule.onNodeWithTag("PaymentRequestDetailsPay").assertIsNotEnabled()
    }

    @Test
    fun detailsOfARequestAnotherAppHandlesShowItPendingWithoutActions() {
        setDetails(PaymentRequestItem.from(incoming(status = PaykitIncomingRequest.Status.HANDLED_ELSEWHERE)))

        composeTestRule.onNodeWithTag("PaymentRequestDetailsStatus").assertTextEquals("pending")
        composeTestRule.onNodeWithTag("PaymentRequestDetailsPay").assertDoesNotExist()
    }

    @Test
    fun queueShowsIncomingRequestAndSeeAllAction() {
        val request = incoming()
        val tag = request.id.requestHash.toHex()
        setQueue(PaymentRequestItem.from(request))

        composeTestRule.onNodeWithTag("PaymentRequestRow-$tag").assertIsDisplayed()
        composeTestRule.onNodeWithTag("MoneyPrimary").assertIsDisplayed()
        composeTestRule.onNodeWithTag("MoneySecondary").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestsSeeAll").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestDismiss-$tag").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestPay-$tag").assertIsDisplayed()
        composeTestRule.onNodeWithText("Dismiss").assertIsDisplayed()
    }

    @Test
    fun queueDisablesActionsWhileRequestIsDismissing() {
        setQueue(PaymentRequestItem.from(incoming(), isBusy = true))

        composeTestRule.onNodeWithText("Dismiss").assertDoesNotExist()
        composeTestRule.onNodeWithText("Pay").assertIsNotEnabled()
    }

    @Test
    fun aListThatNeverLoadedWhileAnotherPhoneGoesOnStillShowsTheCard() {
        setContent(PaymentRequestsUiState(), walletPausedCard = { WalletPausedCard(false, onClickUseThisPhone = {}) })

        composeTestRule.onNodeWithText("Payments paused on this phone").assertIsDisplayed()
        composeTestRule.onNodeWithText("Use This Phone").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestsLoading").assertIsDisplayed()
    }

    @Test
    fun payableIncomingRequestOffersPayAndDismiss() {
        val request = incoming()
        val tag = request.id.requestHash.toHex()
        var paid: PaykitIncomingRequest? = null
        var dismissed: PaykitIncomingRequest? = null
        var opened: String? = null
        setContent(
            loaded(incoming = listOf(request)),
            onPay = { paid = it },
            onDismiss = { dismissed = it },
            onDetails = { opened = it },
        )

        composeTestRule.onNodeWithText("PAYMENT REQUESTS").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestPay-$tag").performClick()
        composeTestRule.onNodeWithTag("PaymentRequestDismiss-$tag").performClick()
        composeTestRule.onNodeWithText("Dinner").performClick()
        composeTestRule.runOnIdle {
            assertEquals(request, paid)
            assertEquals(request, dismissed)
            assertEquals(request.key, opened)
        }
    }

    @Test
    fun historyGroupsCompletedRequestsAndKeepsActiveOutgoingRequests() {
        setContent(
            loaded(
                incoming = listOf(incoming(status = PaykitIncomingRequest.Status.PAID)),
                sent = listOf(
                    sent("active", PaykitSentRequest.Status.REQUESTED),
                    sent("done", PaykitSentRequest.Status.DECLINED),
                ),
            ),
        )

        composeTestRule.onNodeWithText("PAYMENT REQUESTS").assertIsDisplayed()
        composeTestRule.onNode(
            hasText("pending") and hasAnyAncestor(hasTestTag("PaymentRequestRow-active"))
        ).assertIsDisplayed()
        composeTestRule.onNodeWithText("TODAY").assertIsDisplayed()
        composeTestRule.onNode(
            hasText("Rejected") and hasAnyAncestor(hasTestTag("PaymentRequestRow-done"))
        ).assertIsDisplayed()
        composeTestRule.onNodeWithText("EARLIER").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestCreate").assertIsDisplayed()
    }

    @Test
    fun rowsAddedAboveTheTopOfTheListShow() {
        val older = List(20) { sent("old-$it", PaykitSentRequest.Status.DECLINED).copy(createdAtMs = 0L) }
        val uiState = mutableStateOf(loaded(sent = older))
        setChangingContent(uiState)
        composeTestRule.onNodeWithText("EARLIER").assertIsDisplayed()

        composeTestRule.runOnIdle {
            uiState.value = loaded(sent = older + sent("new", PaykitSentRequest.Status.DECLINED))
        }

        composeTestRule.onNodeWithText("TODAY").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestRow-new").assertIsDisplayed()

        composeTestRule.runOnIdle {
            uiState.value = loaded(incoming = listOf(incoming()), sent = older)
        }

        composeTestRule.onNodeWithText("PAYMENT REQUESTS").assertIsDisplayed()
        composeTestRule.onNodeWithText("Dinner").assertIsDisplayed()
    }

    @Test
    fun rowsAddedAboveLeaveAScrolledListInItsPlace() {
        val older = List(20) { sent("old-$it", PaykitSentRequest.Status.DECLINED).copy(createdAtMs = 0L) }
        val uiState = mutableStateOf(loaded(sent = older))
        setChangingContent(uiState)
        composeTestRule.onNode(hasScrollToIndexAction()).performScrollToIndex(5)
        val row = composeTestRule.onNodeWithTag("PaymentRequestRow-old-5").assertIsDisplayed()
        val top = row.getUnclippedBoundsInRoot().top

        composeTestRule.runOnIdle {
            uiState.value = loaded(sent = older + sent("new", PaykitSentRequest.Status.DECLINED))
        }

        row.assertIsDisplayed()
        assertEquals(top, row.getUnclippedBoundsInRoot().top)
    }

    @Test
    fun aPaymentOfAnOlderVersionOpensItsDetails() {
        val payment = LegacyPaykitPayment(PUBLIC_KEY, "0.00017", "btc", 0L, LegacyPaykitPayment.Kind.PAID, "Coffee")
        var opened: String? = null
        setContent(loaded().copy(legacyPayments = persistentMapOf("old" to payment)), onDetails = { opened = it })

        composeTestRule.onNodeWithText("Coffee").performClick()

        composeTestRule.runOnIdle { assertEquals("old", opened) }
    }

    @Test
    fun unpaidHistoryKeepsPrimaryFiatAmountAndShowsLifecycleStatus() {
        val request = incoming(status = PaykitIncomingRequest.Status.HANDLED_ELSEWHERE)
        setContent(loaded(incoming = listOf(request)), currencies = CurrencyState(primaryDisplay = PrimaryDisplay.FIAT))

        composeTestRule.onNodeWithTag("MoneyPrimary").assertTextContains("$", substring = true)
        composeTestRule.onNode(
            hasText("pending") and hasAnyAncestor(hasTestTag("PaymentRequestRow-${request.id.requestHash.toHex()}"))
        ).assertIsDisplayed()
    }

    @Test
    fun outgoingRequestShowsPendingOnFiatLineWhenBitcoinIsPrimary() {
        setOutgoingRequestContent(PrimaryDisplay.BITCOIN)

        composeTestRule.onNodeWithTag("MoneyPrimary").assertTextContains("₿", substring = true)
        composeTestRule.onNodeWithTag("MoneySecondary").assertTextEquals("pending")
    }

    @Test
    fun outgoingRequestShowsPendingOnFiatLineWhenFiatIsPrimary() {
        setOutgoingRequestContent(PrimaryDisplay.FIAT)

        composeTestRule.onNodeWithTag("MoneyPrimary").assertTextEquals("pending")
        composeTestRule.onNodeWithTag("MoneySecondary").assertTextContains("₿", substring = true)
    }

    @Test
    fun emptyHistoryMatchesPaymentRequestsEmptyState() {
        var requested = false
        setContent(loaded(), onRequestPayment = { requested = true })

        composeTestRule.onNodeWithText("NO PAYMENT\nHISTORY").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestsEmptyIllustration").assertIsDisplayed()
        composeTestRule.onNodeWithText(
            "You have not made any payments to providers and don’t have any payment requests yet."
        ).assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestCreate").performClick()
        composeTestRule.runOnIdle { assertTrue(requested) }
    }

    @Test
    fun longReceiptStatusKeepsContactAndExactAmountReadable() {
        val status = "Płatność zweryfikowana · 0.001647 USDT"
        val asset = mutableStateOf(PaykitAsset.USDT)
        val fontScale = mutableStateOf(1.3f)
        composeTestRule.setContent {
            PaymentRequestsTestSurface {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale.value)) {
                    Box(Modifier.width(320.dp).padding(horizontal = 16.dp)) {
                        PaymentRequestCard(
                            request = card(PaykitAmount(asset.value, 1_647u)),
                            contact = PubkyProfile.forDisplay(PUBLIC_KEY, "Maria", imageUrl = null),
                            amountStatus = status,
                        )
                    }
                }
            }
        }
        for (scale in listOf(1.3f, 2f)) {
            composeTestRule.runOnIdle { fontScale.value = scale }
            for (denomination in listOf(PaykitAsset.USDT, PaykitAsset.USD, PaykitAsset.BTC)) {
                composeTestRule.runOnIdle { asset.value = denomination }
                for (text in listOf("Maria", status)) {
                    val results = mutableListOf<TextLayoutResult>()
                    composeTestRule.onNodeWithText(text).assertIsDisplayed()
                        .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
                    val layout = results.single()
                    assertFalse(layout.hasVisualOverflow, "$text must fit without truncation")
                    for (word in text.split(' ')) {
                        val start = text.indexOf(word)
                        assertEquals(layout.getLineForOffset(start), layout.getLineForOffset(start + word.length - 1))
                    }
                }
            }
        }
    }

    @Test
    fun shortWordContactKeepsFullNameBesideLongReceipt() {
        val name = "Ann Lee"
        val status = "Payment verified · 0.001647 USDT"
        val width = mutableStateOf(407.dp)
        composeTestRule.setContent {
            PaymentRequestsTestSurface {
                Box(Modifier.width(width.value).padding(horizontal = 16.dp)) {
                    PaymentRequestCard(
                        request = card(PaykitAmount(PaykitAsset.USDT, 1_647u)),
                        contact = PubkyProfile.forDisplay(PUBLIC_KEY, name, imageUrl = null),
                        subtitle = "09:41",
                        amountStatus = status,
                    )
                }
            }
        }
        for (size in listOf(407.dp, 412.dp)) {
            composeTestRule.runOnIdle { width.value = size }
            for (text in listOf(name, status)) {
                val results = mutableListOf<TextLayoutResult>()
                composeTestRule.onNodeWithText(text).assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
                assertFalse(results.single().hasVisualOverflow, "$text must fit without truncation at $size")
            }
        }
    }

    @Test
    fun shortAmountLeavesRoomForContactNameAtLargeText() {
        val name = "Alexandra Payer"
        composeTestRule.setContent {
            PaymentRequestsTestSurface {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, 1.3f)) {
                    Box(Modifier.width(375.dp).padding(horizontal = 16.dp)) {
                        PaymentRequestCard(
                            request = card(PaykitAmount(PaykitAsset.USD, 200u)),
                            contact = PubkyProfile.forDisplay(PUBLIC_KEY, name, imageUrl = null),
                            amountStatus = "Pending",
                        )
                    }
                }
            }
        }
        for (text in listOf(name, "$2.00", "Pending")) {
            val results = mutableListOf<TextLayoutResult>()
            composeTestRule.onNodeWithText(text).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            assertTrue(results.isNotEmpty())
            assertFalse(results.single().hasVisualOverflow, "$text must fit without truncation")
        }
    }

    @Test
    fun longAmountUsesAvailableCardWidthAtLargeText() {
        val asset = mutableStateOf(PaykitAsset.BTC)
        composeTestRule.setContent {
            PaymentRequestsTestSurface {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, 1.3f)) {
                    Box(Modifier.width(320.dp).padding(horizontal = 16.dp)) {
                        PaymentRequestCard(
                            request = card(PaykitAmount(asset.value, 1_000_000u)),
                            contact = PubkyProfile.forDisplay(PUBLIC_KEY, "Alice", imageUrl = null),
                        )
                    }
                }
            }
        }
        for ((value, text) in listOf(PaykitAsset.BTC to "₿ 1 000 000", PaykitAsset.USD to "$10,000.00")) {
            composeTestRule.runOnIdle { asset.value = value }
            val results = mutableListOf<TextLayoutResult>()
            composeTestRule.onNodeWithText(text).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            assertTrue(results.isNotEmpty())
            assertFalse(results.single().hasVisualOverflow, "$text must fit without truncation")
            assertTrue(results.single().lineCount == 1)
        }
    }

    @Test
    fun bitcoinReceiptStatusUsesCaptionInBothUnitSettings() {
        val primary = mutableStateOf(PrimaryDisplay.FIAT)
        val status = "Płatność zweryfikowana · 4,12485 USDT"
        composeTestRule.setContent {
            PaymentRequestsTestSurface(CurrencyState(primaryDisplay = primary.value)) {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, 1.3f)) {
                    Box(Modifier.width(360.dp)) {
                        PaymentRequestCard(
                            request = card(PaykitAmount(PaykitAsset.BTC, 5_000u)),
                            contact = PubkyProfile.forDisplay(PUBLIC_KEY, "Alice", imageUrl = null),
                            amountStatus = status,
                        )
                    }
                }
            }
        }
        val layouts = PrimaryDisplay.entries.map { value ->
            composeTestRule.runOnIdle { primary.value = value }
            val results = mutableListOf<TextLayoutResult>()
            composeTestRule.onNodeWithText(status).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            results.single().also { layout ->
                assertFalse(layout.hasVisualOverflow)
                val wordStart = status.indexOf("zweryfikowana")
                val wordEnd = wordStart + "zweryfikowana".lastIndex
                assertTrue(layout.getLineForOffset(wordStart) == layout.getLineForOffset(wordEnd))
            }
        }
        assertTrue(layouts.first().layoutInput.style.fontSize == layouts.last().layoutInput.style.fontSize)
    }

    private fun setOutgoingRequestContent(primaryDisplay: PrimaryDisplay) = setContent(
        loaded(sent = listOf(sent("outgoing", PaykitSentRequest.Status.REQUESTED))),
        currencies = CurrencyState(primaryDisplay = primaryDisplay),
    )

    private fun setQueue(request: PaymentRequestItem) = composeTestRule.setContent {
        PaymentRequestsTestSurface {
            PaymentRequestsSheetContent(
                requests = persistentListOf(request),
                contacts = persistentListOf(),
                onNotNow = {},
                onSeeAll = {},
                onPay = {},
                onDismiss = {},
                onDetails = {},
            )
        }
    }

    private fun setDetails(
        request: PaymentRequestItem,
        onPay: (PaykitIncomingRequest, ImmutableList<String>) -> Unit = { _, _ -> },
        onDismiss: (PaykitIncomingRequest) -> Unit = {},
    ) = composeTestRule.setContent {
        PaymentRequestsTestSurface {
            IncomingPaymentRequestDetailsContent(
                request = request,
                contact = PubkyProfile.placeholder(PUBLIC_KEY),
                onBack = {},
                onPay = onPay,
                onDismiss = onDismiss,
            )
        }
    }

    private fun setContent(
        uiState: PaymentRequestsUiState,
        currencies: CurrencyState = CurrencyState(),
        onPay: (PaykitIncomingRequest) -> Unit = {},
        onDismiss: (PaykitIncomingRequest) -> Unit = {},
        onRequestPayment: () -> Unit = {},
        onDetails: (String) -> Unit = {},
        walletPausedCard: (@Composable () -> Unit)? = null,
    ) = composeTestRule.setContent {
        PaymentRequestsTestSurface(currencies) {
            PaymentRequestsContent(
                uiState = uiState,
                contacts = persistentListOf(),
                onBack = {},
                onPay = onPay,
                onDismiss = onDismiss,
                onRequestPayment = onRequestPayment,
                onDetails = onDetails,
                walletPausedCard = walletPausedCard,
            )
        }
    }

    private fun setChangingContent(uiState: State<PaymentRequestsUiState>) = composeTestRule.setContent {
        PaymentRequestsTestSurface {
            PaymentRequestsContent(
                uiState = uiState.value,
                contacts = persistentListOf(),
                onBack = {},
                onPay = {},
                onDismiss = {},
                onRequestPayment = {},
                onDetails = {},
            )
        }
    }
}

@Composable
private fun PaymentRequestsTestSurface(
    currencies: CurrencyState = CurrencyState(),
    content: @Composable () -> Unit,
) {
    AppThemeSurface {
        CompositionLocalProvider(
            LocalInspectionMode provides true,
            LocalCurrencies provides currencies,
        ) {
            content()
        }
    }
}
