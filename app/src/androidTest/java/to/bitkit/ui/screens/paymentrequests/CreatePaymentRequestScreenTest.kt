package to.bitkit.ui.screens.paymentrequests

import android.os.SystemClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableSet
import org.junit.Rule
import org.junit.Test
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitExchangeRate
import to.bitkit.models.PaykitPaymentRequestDraft
import to.bitkit.models.PaykitPaymentRequestTarget
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.PrimaryDisplay
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.AmountInputHandler
import to.bitkit.repositories.CurrencyState
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.test.annotations.ComposeUi
import to.bitkit.ui.LocalCurrencies
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AmountInputViewModel
import kotlin.test.assertEquals
import kotlin.time.Instant

@ComposeUi
class CreatePaymentRequestScreenTest {
    private companion object {
        const val PUBLIC_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"

        val state = CreatePaymentRequestUiState(
            payer = PUBLIC_KEY,
            amount = PaykitAmount(PaykitAsset.BTC, 25_000uL),
            note = "Dinner",
            receivingMethods = persistentListOf(MethodId.Bolt11.rawValue, MethodId.P2wpkh.rawValue),
        )

        val draft = PaykitPaymentRequestDraft(
            amount = state.amount,
            note = state.note,
            expiresAt = Instant.parse("2027-01-15T09:00:00Z"),
        )

        val target = PaykitPaymentRequestTarget(PUBLIC_KEY)
    }

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun detailsShowsAmountNoteExpiryAndSend() {
        composeTestRule.setContent {
            AppThemeSurface {
                PaymentRequestDetailsContent(
                    uiState = state,
                    contact = PubkyProfile.placeholder(PUBLIC_KEY),
                    onBack = {},
                    onEditAmount = {},
                    onNoteChange = {},
                    onExpirationChange = {},
                    onToggleMethod = {},
                    onSend = {},
                )
            }
        }

        composeTestRule.onNodeWithTag("PaymentRequestNote").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestExpiryWeek").assertIsSelected()
        composeTestRule.onNodeWithTag("PaymentRequestSend").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestNumberPad").assertDoesNotExist()
    }

    @Test
    fun detailsCanBeLeftWhileTheRequestIsSent() {
        var backs = 0
        composeTestRule.setContent {
            AppThemeSurface {
                PaymentRequestDetailsContent(
                    uiState = state.copy(isSending = true),
                    contact = PubkyProfile.placeholder(PUBLIC_KEY),
                    onBack = { backs++ },
                    onEditAmount = {},
                    onNoteChange = {},
                    onExpirationChange = {},
                    onToggleMethod = {},
                    onSend = {},
                )
            }
        }

        composeTestRule.onNodeWithTag("PaymentRequestSend").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("NavigationBack").performClick()

        assertEquals(1, backs)
    }

    @Test
    fun acceptedMethodsCanBeRemovedIndependentlyAndRequireASelection() {
        val savings = MethodId.P2wpkh.rawValue
        val spending = MethodId.Bolt11.rawValue
        val usdt = MethodId.UsdtArbitrum.rawValue
        // Without a rate a bitcoin amount is not offered in USDT.
        var uiState by mutableStateOf(
            state.copy(
                rate = PaykitExchangeRate(price = "100000", timestampMillis = 0),
                receivingMethods = persistentListOf(savings, spending, usdt),
            )
        )
        var submitted: List<String>? = null
        composeTestRule.setContent {
            AppThemeSurface {
                PaymentRequestDetailsContent(
                    uiState = uiState,
                    contact = PubkyProfile.placeholder(PUBLIC_KEY),
                    onBack = {},
                    onEditAmount = {},
                    onNoteChange = {},
                    onExpirationChange = {},
                    onToggleMethod = { option ->
                        val excluded = uiState.excludedMethods
                        uiState = uiState.copy(
                            excludedMethods = (if (option in excluded) excluded - option else excluded + option)
                                .toImmutableSet()
                        )
                    },
                    onSend = { submitted = it },
                )
            }
        }
        composeTestRule.onNodeWithTag("PaymentRequestAccept-savings")
            .performScrollTo().assertIsSelected().performClick()
        composeTestRule.onNodeWithTag("PaymentRequestAccept-spending").assertIsSelected()
        composeTestRule.onNodeWithTag("PaymentRequestSend").performClick()
        assertEquals(listOf(spending, usdt), submitted)
        composeTestRule.onNodeWithTag("PaymentRequestAccept-spending").performClick().assertIsNotSelected()
        composeTestRule.onNodeWithTag("PaymentRequestAccept-usdt").assertIsSelected()
        SystemClock.sleep(600)
        composeTestRule.onNodeWithTag("PaymentRequestSend").performClick()
        assertEquals(listOf(usdt), submitted)
        composeTestRule.onNodeWithTag("PaymentRequestAccept-usdt").performClick().assertIsNotSelected()
        composeTestRule.onNodeWithTag("PaymentRequestSend").assertIsNotEnabled()
        // Chip clicks use a 500 ms real-clock debounce, independent of the Compose test clock.
        SystemClock.sleep(600)
        composeTestRule.onNodeWithTag("PaymentRequestAccept-savings").performClick().assertIsSelected()
        SystemClock.sleep(600)
        composeTestRule.onNodeWithTag("PaymentRequestSend").assertIsEnabled().performClick()
        assertEquals(listOf(savings), submitted)
    }

    @Test
    fun recreationKeepsTheTypedAmount() {
        val amountInputViewModel = AmountInputViewModel(AmountInputHandler.stub())
        val restoration = StateRestorationTester(composeTestRule)
        restoration.setContent {
            AppThemeSurface {
                CompositionLocalProvider(
                    LocalInspectionMode provides true,
                    LocalCurrencies provides CurrencyState(),
                ) {
                    PaymentRequestAmountContent(
                        amountInputViewModel = amountInputViewModel,
                        initialDraft = draft,
                        contact = PubkyProfile.placeholder(PUBLIC_KEY),
                        onBack = {},
                        onContinue = {},
                    )
                }
            }
        }
        composeTestRule.runOnIdle { amountInputViewModel.setSats(5_000, CurrencyState()) }

        restoration.emulateSavedInstanceStateRestore()

        composeTestRule.runOnIdle { assertEquals(5_000L, amountInputViewModel.uiState.value.sats) }
    }

    @Test
    fun amountShowsNumberPadAndContinue() {
        var currencies by mutableStateOf(CurrencyState())
        val amountInputHandler = object : AmountInputHandler by AmountInputHandler.stub() {
            override suspend fun switchUnit(unit: PrimaryDisplay) = unit.not().also {
                currencies = currencies.copy(primaryDisplay = it)
            }
        }
        val amountInputViewModel = AmountInputViewModel(amountInputHandler)
        composeTestRule.setContent {
            AppThemeSurface {
                CompositionLocalProvider(
                    LocalInspectionMode provides true,
                    LocalCurrencies provides currencies,
                ) {
                    PaymentRequestAmountContent(
                        amountInputViewModel = amountInputViewModel,
                        initialDraft = draft,
                        contact = PubkyProfile.placeholder(PUBLIC_KEY),
                        onBack = {},
                        onContinue = {},
                    )
                }
            }
        }

        composeTestRule.onNodeWithTag("PaymentRequestAmountField").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestNumberPad").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestAmountContinue").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestNote").assertDoesNotExist()
        val unitButton = composeTestRule.onNodeWithTag("PaymentRequestAmountUnit", useUnmergedTree = true)
        unitButton.assert(hasAnyDescendant(hasText("BITCOIN"))).performClick()
        unitButton.assert(hasAnyDescendant(hasText("USD")))
        composeTestRule.runOnIdle { assertEquals(PrimaryDisplay.FIAT, currencies.primaryDisplay) }
    }

    @Test
    fun recipientShowsLoadingUntilDiscoveryFinishes() {
        var status by mutableStateOf(PaykitPaymentRequestTargetsStatus.Loading)
        composeTestRule.setContent {
            AppThemeSurface {
                PaymentRequestRecipientContent(
                    targets = persistentListOf(),
                    targetsStatus = status,
                    contacts = persistentListOf(),
                    onBack = {},
                    onPaste = { "" },
                    onSelected = {},
                )
            }
        }

        composeTestRule.onNodeWithTag("PaymentRequestRecipientLoading").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestRecipientUnavailable").assertDoesNotExist()

        status = PaykitPaymentRequestTargetsStatus.Failed
        composeTestRule.onNodeWithTag("PaymentRequestRecipientFailed").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestRecipientLoading").assertDoesNotExist()

        status = PaykitPaymentRequestTargetsStatus.Loaded
        composeTestRule.onNodeWithText(
            "Payment requests can only be sent to a saved contact with a private connection."
        ).assertIsDisplayed()
    }

    @Test
    fun recipientShowsEligibleContactAndAdvancesOnSelection() {
        var selectedTarget: PaykitPaymentRequestTarget? = null
        composeTestRule.setContent {
            AppThemeSurface {
                PaymentRequestRecipientContent(
                    targets = persistentListOf(target),
                    targetsStatus = PaykitPaymentRequestTargetsStatus.Loaded,
                    contacts = persistentListOf(PubkyProfile.placeholder(target.publicKey)),
                    onBack = {},
                    onPaste = { target.publicKey },
                    onSelected = { selectedTarget = it },
                )
            }
        }

        composeTestRule.onNodeWithTag("PaymentRequestContact${target.publicKey}").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestRecipientSearch").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestRecipientPaste", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestSend").assertDoesNotExist()
        composeTestRule.onNodeWithTag("PaymentRequestContact${target.publicKey}").performClick()
        assertEquals(target, selectedTarget)

        composeTestRule.onNodeWithTag("PaymentRequestRecipientSearch").performTextInput("not this contact")

        composeTestRule.onNodeWithTag("PaymentRequestContact${target.publicKey}").assertDoesNotExist()
        composeTestRule.onNodeWithText("No matching saved contact with a private connection.").assertIsDisplayed()
    }

    @Test
    fun sentShowsSuccessSurfaceAndStatus() {
        val contact = PubkyProfile.forDisplay(PUBLIC_KEY, "Anna", imageUrl = null)
        var sent by mutableStateOf(
            PaykitSentRequest(
                id = "sent",
                payer = PUBLIC_KEY,
                sats = 25_000uL,
                note = "",
                createdAtMs = 0,
                status = PaykitSentRequest.Status.SENDING,
                msgId = "message",
            )
        )
        composeTestRule.setContent {
            AppThemeSurface {
                PaymentRequestSentContent(sent = sent, contact = contact, onDone = {})
            }
        }

        composeTestRule.onNodeWithTag("PaymentRequestSent").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestSentHourglass").assertIsDisplayed()
        composeTestRule.onNodeWithText("Anna").assertIsDisplayed()
        composeTestRule.onNodeWithText("Sending request").assertIsDisplayed()
        composeTestRule.onNodeWithText("Your payment request is queued and will send automatically").assertIsDisplayed()
        composeTestRule.onNodeWithText("You have sent a payment request").assertDoesNotExist()
        composeTestRule.onNodeWithText("Queued").assertIsDisplayed()
        composeTestRule.onNodeWithText("Sent").assertDoesNotExist()

        composeTestRule.runOnIdle { sent = sent.copy(status = PaykitSentRequest.Status.REQUESTED) }

        composeTestRule.onNodeWithTag("PaymentRequestSentCheck").assertIsDisplayed()
        composeTestRule.onNodeWithText("Sent").assertIsDisplayed()
        composeTestRule.onNodeWithText("You have sent a payment request").assertIsDisplayed()
        composeTestRule.onNodeWithText("Your payment request is queued and will send automatically")
            .assertDoesNotExist()
        composeTestRule.onNodeWithText("Waiting for payment").assertIsDisplayed()

        composeTestRule.runOnIdle { sent = sent.copy(status = PaykitSentRequest.Status.PAID) }

        composeTestRule.onNodeWithText("Paid").assertIsDisplayed()
        composeTestRule.onNodeWithText("Waiting for payment").assertDoesNotExist()
    }
}
