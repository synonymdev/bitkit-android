package to.bitkit.ui.screens.subscriptions

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.synonym.paykit.Recurrence
import com.synonym.paykit.RecurrenceUnit
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitPaymentRequestTarget
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.PubkyProfile
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitSubscription
import to.bitkit.services.paykit.PaykitSubscriptionRole
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.services.paykit.toSubscription
import to.bitkit.test.annotations.ComposeUi
import to.bitkit.ui.components.PaykitPaymentOption
import to.bitkit.ui.screens.paymentrequests.PaymentRequestExpiration
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

@ComposeUi
class CreateSubscriptionScreenTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun detailsRequiresAmountNameAndCompletedIconLoad() {
        var amount by mutableStateOf(0uL)
        var asset by mutableStateOf(PaykitAsset.BTC)
        var name by mutableStateOf("")
        var frequency by mutableStateOf(SubscriptionFrequency.MONTHLY)
        var isLoadingIcon by mutableStateOf(false)
        var choseRecipient = false
        var clickedMethod: PaykitPaymentOption? = null
        var acceptedMethods by mutableStateOf(persistentListOf(MethodId.P2wpkh.rawValue))
        composeTestRule.setContent {
            AppThemeSurface {
                CreateSubscriptionDetails(
                    amount = PaykitAmount(asset, amount),
                    availableMethods = persistentListOf(MethodId.P2wpkh.rawValue, MethodId.UsdtArbitrum.rawValue),
                    acceptedMethods = acceptedMethods,
                    name = name,
                    description = "Monthly support",
                    frequency = frequency,
                    selectedIconUri = null,
                    isLoadingIcon = isLoadingIcon,
                    isCreating = false,
                    onAmountClick = {},
                    onClickMethod = { clickedMethod = it },
                    onNameChange = { name = it },
                    onDescriptionChange = {},
                    onFrequencyChange = { frequency = it },
                    onIconSelected = {},
                    onChooseRecipient = { choseRecipient = true },
                )
            }
        }

        composeTestRule.onNodeWithTag("SubscriptionChooseRecipient").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("SubscriptionName").performTextInput("Support")
        composeTestRule.onNodeWithTag("SubscriptionChooseRecipient").assertIsNotEnabled()
        composeTestRule.runOnIdle { amount = 1000uL }
        composeTestRule.onNodeWithTag("SubscriptionChooseRecipient").assertIsEnabled()
        mapOf(
            "day" to SubscriptionFrequency.DAILY,
            "week" to SubscriptionFrequency.WEEKLY,
            "month" to SubscriptionFrequency.MONTHLY,
            "year" to SubscriptionFrequency.YEARLY,
        ).forEach { (tab, option) ->
            composeTestRule.onNodeWithTag("Tab-$tab").performClick()
            assertEquals(option, frequency)
        }
        composeTestRule.onNodeWithTag("SubscriptionAccept-savings").performClick()
        assertEquals(PaykitPaymentOption.Savings, clickedMethod)
        composeTestRule.runOnIdle { acceptedMethods = persistentListOf() }
        composeTestRule.onNodeWithTag("SubscriptionChooseRecipient").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("SubscriptionAccept-savings").assertIsNotSelected()
        composeTestRule.onNodeWithTag("SubscriptionAccept-usdt").performClick()
        assertEquals(PaykitPaymentOption.Usdt, clickedMethod)
        composeTestRule.runOnIdle {
            asset = PaykitAsset.USD
            acceptedMethods = persistentListOf(MethodId.UsdtArbitrum.rawValue)
        }
        composeTestRule.onNodeWithTag("SubscriptionAccept-usdt").assertIsSelected()
        composeTestRule.onNodeWithTag("SubscriptionChooseRecipient").assertIsEnabled()
        composeTestRule.runOnIdle { isLoadingIcon = true }
        composeTestRule.onNodeWithTag("SubscriptionChooseRecipient").assertIsNotEnabled()
        composeTestRule.runOnIdle { isLoadingIcon = false }
        composeTestRule.onNodeWithTag("SubscriptionChooseRecipient").performClick()
        assertTrue(choseRecipient)
    }

    @Test
    fun recipientAllowsExactlyOneSelectionAndChangesExpiry() {
        val second = PaykitPaymentRequestTarget("pubky" + "z".repeat(52))
        var selected by mutableStateOf<PaykitPaymentRequestTarget?>(null)
        var expiration by mutableStateOf(PaymentRequestExpiration.Week)
        var hasAcceptedMethods by mutableStateOf(true)
        var proposedTo: PaykitPaymentRequestTarget? = null
        composeTestRule.setContent {
            AppThemeSurface {
                SubscriptionRecipient(
                    targets = persistentListOf(target, second),
                    targetsStatus = PaykitPaymentRequestTargetsStatus.Loaded,
                    contacts = persistentListOf(contact, PubkyProfile.forDisplay(second.publicKey, "Bob", null)),
                    selectedTarget = selected,
                    expiration = expiration,
                    hasAcceptedMethods = hasAcceptedMethods,
                    isCreating = false,
                    isLoadingIcon = false,
                    onBack = {},
                    onPaste = { "" },
                    onSelected = { selected = it },
                    onExpirationChange = { expiration = it },
                    onPropose = { proposedTo = selected },
                )
            }
        }

        composeTestRule.onNodeWithTag("SubscriptionPropose").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("SubscriptionContact${target.publicKey}").performClick().assertIsSelected()
        composeTestRule.onNodeWithTag("SubscriptionContact${second.publicKey}").performClick().assertIsSelected()
        composeTestRule.onNodeWithTag("SubscriptionContact${target.publicKey}").assertIsNotSelected()
        composeTestRule.onNodeWithTag("SubscriptionExpiration").performClick()
        composeTestRule.onNodeWithText("1 hour").performClick()
        assertEquals(PaymentRequestExpiration.Hour, expiration)
        composeTestRule.runOnIdle { hasAcceptedMethods = false }
        composeTestRule.onNodeWithTag("SubscriptionPropose").assertIsNotEnabled()
        composeTestRule.runOnIdle { hasAcceptedMethods = true }
        composeTestRule.onNodeWithTag("SubscriptionPropose").performClick()
        assertEquals(second, proposedTo)
    }

    @Test
    fun confirmationNeverClaimsQueuedProposalWasSent() {
        var isDelivered by mutableStateOf(false)
        composeTestRule.setContent {
            AppThemeSurface {
                Box(Modifier.height(520.dp)) {
                    SubscriptionProposalSent(
                        subscription.copy(isDelivered = isDelivered, note = "Long subscription name ".repeat(7)),
                        contact,
                        onDone = {},
                    )
                }
            }
        }

        composeTestRule.onNodeWithText("Queued").assertIsDisplayed()
        composeTestRule.onNodeWithText("OK").assertIsDisplayed()
        composeTestRule.onNodeWithTag("SubscriptionConfirmationBody").performScrollToNode(hasText("Anna"))
        composeTestRule.onNodeWithText("Anna").assertIsDisplayed()
        composeTestRule.onAllNodesWithText("Sent", substring = true, ignoreCase = true).assertCountEquals(0)
        composeTestRule.runOnIdle { isDelivered = true }
        composeTestRule.onNodeWithText("Sent").assertIsDisplayed()
        composeTestRule.onNodeWithTag("SubscriptionConfirmationBody")
            .performScrollToNode(hasText("You have sent a subscription proposal to"))
        composeTestRule.onNodeWithText("You have sent a subscription proposal to").assertIsDisplayed()
        composeTestRule.onNodeWithTag("SubscriptionConfirmationBody")
            .performScrollToNode(hasText("Monthly Subscription"))
        composeTestRule.onNodeWithText("Monthly Subscription").assertIsDisplayed()
        composeTestRule.onAllNodesWithText("Queued", substring = true, ignoreCase = true).assertCountEquals(0)
        composeTestRule.onNodeWithText("OK").assertIsDisplayed()
    }

    @Test
    fun confirmationNeverClaimsFailedProposalWasSentOrQueued() {
        val failed = checkNotNull(
            PaykitSentRequest(
                id = "creator-proposal",
                payer = target.publicKey,
                sats = 1000uL,
                note = "Support",
                createdAtMs = 0L,
                status = PaykitSentRequest.Status.FAILED,
                frequency = SubscriptionFrequency.MONTHLY,
            ).toSubscription()
        )
        composeTestRule.setContent {
            AppThemeSurface {
                SubscriptionProposalSent(failed, contact, onDone = {})
            }
        }

        composeTestRule.onNodeWithTag("SubscriptionConfirmationBody")
            .performScrollToNode(hasText("Failed To Send", ignoreCase = true))
        composeTestRule.onAllNodesWithText("Sent", substring = true, ignoreCase = true).assertCountEquals(0)
        composeTestRule.onAllNodesWithText("Queued", substring = true, ignoreCase = true).assertCountEquals(0)
    }

    private val target = PaykitPaymentRequestTarget("pubky" + "y".repeat(52))
    private val contact = PubkyProfile.forDisplay(target.publicKey, "Anna", null)
    private val subscription = PaykitSubscription(
        id = "creator-proposal",
        counterparty = target.publicKey,
        amount = PaykitAmount(PaykitAsset.BTC, 1000uL),
        note = "Support",
        proposalExpiresAt = Instant.parse("2027-01-22T08:00:00Z"),
        recurrence = Recurrence(every = 1uL, unit = RecurrenceUnit.MONTH, anchor = 0uL, startsAt = 0uL, endsAt = null),
        role = PaykitSubscriptionRole.Payee,
        state = PaykitSubscription.State.PROPOSED,
        paidPeriods = emptyList(),
    )
}
