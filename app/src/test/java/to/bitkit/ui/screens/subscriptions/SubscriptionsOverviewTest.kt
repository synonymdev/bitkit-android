package to.bitkit.ui.screens.subscriptions

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.RingSignInRepo
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitWalletService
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
        composeRule.onNodeWithText("Sending\nProposal", ignoreCase = true).assertExists()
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
        composeRule.onNodeWithTag("SubscriptionProposalSentHourglass").assertExists()
        composeRule.onNodeWithTag("SubscriptionProposalSentCheck").assertDoesNotExist()

        order = order.copy(status = PaykitSentRequest.Status.REQUESTED)
        composeRule.onNodeWithText("Sent").assertExists()
        composeRule.onNodeWithTag("SubscriptionProposalSentCheck").assertExists()
        composeRule.onNodeWithTag("SubscriptionProposalSentHourglass").assertDoesNotExist()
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
    fun `the overview says when the wallet couldn't open, and goes on by itself once it is open`() {
        val mayOpen = MutableStateFlow(false)
        val open = MutableStateFlow(0L)
        val wallet = mock<PaykitWalletService> {
            on { mayOpenLater } doReturn mayOpen
            on { openToken } doReturn open
            on { startsInProgress } doReturn MutableStateFlow(1)
            on { isFirstReadUnreached } doReturn MutableStateFlow(false)
            on { isRefused } doReturn MutableStateFlow(false)
        }
        val pubky = mock<PubkyRepo> {
            on { publicKey } doReturn MutableStateFlow(null)
            on { awaitsSession } doReturn MutableStateFlow(false)
            on { isRestoringSession } doReturn MutableStateFlow(false)
            on { identityRefreshVersion } doReturn MutableStateFlow(0L)
            on { areLegacyPaymentsUnreached } doReturn MutableStateFlow(false)
        }
        val ringSignIn = mock<RingSignInRepo> {
            onBlocking { needsApproval() } doReturn false
            onBlocking { isSessionEnded() } doReturn false
        }
        val viewModel = WalletUnreachedViewModel(mock(), wallet, pubky, ringSignIn)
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
                    walletUnreached = walletUnreached(viewModel),
                )
            }
        }
        val unreached = composeRule.activity.getString(R.string.pubky_auth__identity_unavailable_desc)
        val empty = composeRule.activity.getString(R.string.subscriptions__empty_description)
        composeRule.onNodeWithTag("SubscriptionsLoading").assertExists()
        composeRule.onNodeWithText(unreached).assertDoesNotExist()

        mayOpen.value = true
        composeRule.onNodeWithText(unreached).assertExists()
        composeRule.onNodeWithText("Try Again").assertExists()
        composeRule.onNodeWithTag("SubscriptionsLoading").assertDoesNotExist()
        composeRule.onNodeWithText(empty).assertDoesNotExist()

        uiState = SubscriptionsUiState(persistentListOf(checkNotNull(created.toSubscription())), hasLoaded = false)
        composeRule.onNodeWithTag("SubscriptionMetrics").assertExists()
        composeRule.onNodeWithText(unreached).assertDoesNotExist()

        uiState = SubscriptionsUiState()
        composeRule.onNodeWithText(unreached).assertExists()

        mayOpen.value = false
        open.value = 1L
        composeRule.onNodeWithTag("SubscriptionsLoading").assertExists()
        composeRule.onNodeWithText(unreached).assertDoesNotExist()

        uiState = SubscriptionsUiState(hasLoaded = true)
        composeRule.onNodeWithText(empty).assertExists()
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
