package to.bitkit.ui.screens.subscriptions

import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.synonym.paykit.Recurrence
import com.synonym.paykit.RecurrenceUnit
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PubkyProfile
import to.bitkit.services.paykit.PaykitSubscription
import to.bitkit.test.annotations.ComposeUi
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import kotlin.test.assertTrue
import kotlin.time.Instant

@ComposeUi
class SubscriptionsScreenTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun subscriptionReviewDisclosesAcceptedMethods() {
        val now = Instant.parse("2027-01-15T08:00:00Z")
        val startsAt = now.toEpochMilliseconds().toULong()
        val subscription = mutableStateOf(
            PaykitSubscription(
                id = "subscription",
                counterparty = "pubky" + "y".repeat(52),
                amount = PaykitAmount(PaykitAsset.USD, 300uL),
                note = null,
                proposalExpiresAt = Instant.parse("2027-01-22T08:00:00Z"),
                recurrence = Recurrence(1uL, RecurrenceUnit.MONTH, startsAt, startsAt, endsAt = null),
                acceptedEndpointIdentifiers = listOf(MethodId.UsdtArbitrum.rawValue),
                state = PaykitSubscription.State.PROPOSED,
                paidPeriods = emptyList(),
            )
        )
        composeTestRule.setContent {
            AppThemeSurface {
                SubscriptionReview(
                    subscription = subscription.value,
                    contact = PubkyProfile.forDisplay(subscription.value.counterparty, "Anna", null),
                    now = now,
                    onDetails = {},
                    onSubscribe = { true },
                )
            }
        }
        composeTestRule.onNodeWithTag("SubscriptionAcceptedMethods").assertIsDisplayed()
        composeTestRule.onNodeWithText("USDT").assertIsDisplayed()
        composeTestRule.onNodeWithText("Swipe To Subscribe").assertIsDisplayed()
        val pixels = composeTestRule.onNodeWithTag("GRAB").captureToImage().toPixelMap()
        assertTrue((0 until pixels.height).any { y ->
            (0 until pixels.width).any { x -> pixels[x, y].toArgb() == Colors.Usdt.toArgb() }
        }, "USDT subscription swipe must use the USDT accent")
        composeTestRule.runOnIdle {
            subscription.value = subscription.value.copy(
                acceptedEndpointIdentifiers = listOf(MethodId.P2tr.rawValue, MethodId.Lnurl.rawValue),
            )
        }
        composeTestRule.onNodeWithText("USDT").assertDoesNotExist()
        composeTestRule.onNodeWithText("Savings").assertIsDisplayed()
        composeTestRule.onNodeWithText("Spending").assertIsDisplayed()
    }

    @Test
    fun emptyOverviewOffersCreationWithoutDiscover() {
        var requestedCreation = false
        composeTestRule.setContent {
            AppThemeSurface {
                SubscriptionsContent(
                    uiState = SubscriptionsUiState(hasLoaded = true),
                    contacts = persistentListOf(),
                    now = Instant.parse("2027-01-15T08:00:00Z"),
                    onBack = {},
                    onSubscription = {},
                    onCreateSubscription = { requestedCreation = true },
                )
            }
        }

        composeTestRule.onNodeWithText("At the moment, you don’t have any active subscriptions from any providers.")
            .assertIsDisplayed()
        composeTestRule.onAllNodesWithText("Discover").assertCountEquals(0)
        composeTestRule.onNodeWithTag("SubscriptionCreate").assertIsDisplayed().performClick()
        assertTrue(requestedCreation)
    }

    @Test
    fun aListThatNeverLoadedWhileAnotherPhoneGoesOnStillShowsTheCard() {
        composeTestRule.setContent {
            AppThemeSurface {
                SubscriptionsContent(
                    uiState = SubscriptionsUiState(hasLoaded = false),
                    contacts = persistentListOf(),
                    now = Instant.parse("2027-01-15T08:00:00Z"),
                    onBack = {},
                    onSubscription = {},
                    onCreateSubscription = {},
                    walletPausedCard = { WalletPausedCard(isWorking = false, onClickUseThisPhone = {}) },
                )
            }
        }

        composeTestRule.onNodeWithText("Payments paused on this phone").assertIsDisplayed()
        composeTestRule.onNodeWithText("Use This Phone").assertIsDisplayed()
        composeTestRule.onNodeWithText("At the moment, you don’t have any active subscriptions from any providers.")
            .assertDoesNotExist()
    }

    @Test
    fun hiddenAllowancesLeaveOverviewAndPaymentsTabs() {
        composeTestRule.setContent {
            AppThemeSurface {
                SubscriptionsContent(
                    uiState = SubscriptionsUiState(hasLoaded = true),
                    contacts = persistentListOf(),
                    now = Instant.parse("2027-01-15T08:00:00Z"),
                    onBack = {},
                    initialTab = SubscriptionTab.Payments,
                    pendingPaymentRequestCount = 0,
                    showAllowances = false,
                    onSubscription = {},
                    onCreateSubscription = {},
                    paymentsContent = { Text("Payments content") },
                )
            }
        }

        composeTestRule.onAllNodesWithText("Allowances").assertCountEquals(0)
        composeTestRule.onNodeWithText("Overview").assertIsDisplayed()
        composeTestRule.onNodeWithText("Payments content").assertIsDisplayed()
    }

    @Test
    fun hiddenAllowancesTabFallsBackToOverview() {
        composeTestRule.setContent {
            AppThemeSurface {
                SubscriptionsContent(
                    uiState = SubscriptionsUiState(hasLoaded = true),
                    contacts = persistentListOf(),
                    now = Instant.parse("2027-01-15T08:00:00Z"),
                    onBack = {},
                    initialTab = SubscriptionTab.Allowances,
                    pendingPaymentRequestCount = 0,
                    showAllowances = false,
                    onSubscription = {},
                    onCreateSubscription = {},
                    paymentsContent = {},
                )
            }
        }

        composeTestRule.onAllNodesWithText("Allowances").assertCountEquals(0)
        composeTestRule.onNodeWithText("At the moment, you don’t have any active subscriptions from any providers.")
            .assertIsDisplayed()
    }
}
