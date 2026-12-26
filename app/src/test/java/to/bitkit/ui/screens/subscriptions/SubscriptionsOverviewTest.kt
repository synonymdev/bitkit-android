package to.bitkit.ui.screens.subscriptions

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.services.paykit.toSubscription
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SubscriptionsOverviewTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val created = PaykitSentRequest(
        id = "created",
        payer = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg",
        sats = 1_000uL,
        note = "Gym",
        createdAtMs = 0L,
        frequency = SubscriptionFrequency.MONTHLY,
    )

    @Test
    fun `a proposal reads as being sent until Paykit has it, then queued, and sent once it is delivered`() {
        var order by mutableStateOf(created)
        var isSheet by mutableStateOf(true)
        composeRule.setContent {
            AppThemeSurface {
                if (isSheet) {
                    SubscriptionProposalSent(
                        subscription = checkNotNull(order.toSubscription()),
                        contact = PubkyProfile.placeholder(order.payer),
                        onDone = {},
                    )
                } else {
                    SubscriptionsContent(
                        uiState = SubscriptionsUiState(
                            subscriptions = persistentListOf(checkNotNull(order.toSubscription())),
                            hasLoaded = true,
                        ),
                        contacts = persistentListOf(),
                        now = Instant.fromEpochMilliseconds(1L),
                        onBack = {},
                        onSubscription = {},
                        onCreateSubscription = {},
                    )
                }
            }
        }
        val sending = composeRule.activity.getString(R.string.wallet__payment_request_sending)
        val queued = composeRule.activity.getString(R.string.subscriptions__proposal_queued_status)
        val willSend = composeRule.activity.getString(R.string.subscriptions__proposal_queued_description)

        composeRule.onNodeWithText("Subscription").assertExists()
        composeRule.onNodeWithText(sending, ignoreCase = true).assertExists()
        composeRule.onNodeWithText("Queued").assertDoesNotExist()
        composeRule.onNodeWithText(willSend).assertDoesNotExist()
        isSheet = false
        composeRule.onNodeWithText(sending).assertExists()
        composeRule.onNodeWithText(queued).assertDoesNotExist()

        order = created.copy(msgId = "message")
        composeRule.onNodeWithText(queued).assertExists()
        composeRule.onNodeWithText(sending).assertDoesNotExist()
        isSheet = true
        composeRule.onNodeWithText("Queued").assertExists()
        composeRule.onNodeWithText(willSend).assertExists()

        order = order.copy(status = PaykitSentRequest.Status.REQUESTED)
        composeRule.onNodeWithText("Sent").assertExists()
        composeRule.onNodeWithText("Queued").assertDoesNotExist()
    }

    @Test
    fun `the overview shows what was read last while the wallet loads, and says it is empty only after that`() {
        var uiState by mutableStateOf(SubscriptionsUiState())
        composeRule.setContent {
            AppThemeSurface {
                SubscriptionsContent(
                    uiState = uiState,
                    contacts = persistentListOf(),
                    now = Instant.parse("2027-01-15T08:00:00Z"),
                    onBack = {},
                    onSubscription = {},
                    onCreateSubscription = {},
                )
            }
        }
        val empty = composeRule.activity.getString(R.string.subscriptions__empty_description)
        composeRule.onNodeWithTag("SubscriptionsLoading").assertExists()
        composeRule.onNodeWithText(empty).assertDoesNotExist()

        uiState = SubscriptionsUiState(persistentListOf(checkNotNull(created.toSubscription())), hasLoaded = false)
        composeRule.onNodeWithTag("SubscriptionMetrics").assertExists()
        composeRule.onNodeWithTag("SubscriptionsLoading").assertDoesNotExist()

        uiState = SubscriptionsUiState(hasLoaded = true)
        composeRule.onNodeWithText(empty).assertExists()
        composeRule.onNodeWithTag("SubscriptionsLoading").assertDoesNotExist()
    }

    @Test
    fun `the details show a spinner until the list is there, and only then that the subscription isn't`() {
        var hasLoaded by mutableStateOf(false)
        composeRule.setContent {
            AppThemeSurface {
                SubscriptionDetailContent(
                    subscription = null,
                    contacts = persistentListOf(),
                    now = Instant.parse("2027-01-15T08:00:00Z"),
                    onBack = {},
                    onMoreInfo = {},
                    onCancel = {},
                    hasLoaded = hasLoaded,
                )
            }
        }
        val unavailable = composeRule.activity.getString(R.string.subscriptions__unavailable)
        composeRule.onNodeWithTag("SubscriptionDetailLoading").assertExists()
        composeRule.onNodeWithText(unavailable).assertDoesNotExist()

        hasLoaded = true
        composeRule.onNodeWithTag("SubscriptionDetailLoading").assertDoesNotExist()
        composeRule.onNodeWithText(unavailable).assertExists()
    }
}
