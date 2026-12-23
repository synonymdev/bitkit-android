package to.bitkit.utils.timedsheets.sheets

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.components.TimedSheetType

class NotificationsTimedSheetTest : BaseUnitTest() {
    private lateinit var settingsStore: SettingsStore
    private lateinit var requests: PaykitWalletRequests
    private lateinit var sut: NotificationsTimedSheet

    private val defaultSettings = SettingsData()
    private val settingsFlow = MutableStateFlow(defaultSettings)

    @Before
    fun setUp() = runBlocking {
        settingsStore = mock()
        requests = mock()

        whenever(settingsStore.data).thenReturn(settingsFlow)
        whenever(settingsStore.update(any())).then {
            val transform = it.getArgument<(SettingsData) -> SettingsData>(0)
            settingsFlow.value = transform(settingsFlow.value)
            flowOf(settingsFlow.value)
        }

        whenever(requests.recurringRequests()).thenReturn(listOf(mock<PaykitIncomingRequest>()))
        whenever(requests.sentRequests()).thenReturn(emptyList())

        sut = NotificationsTimedSheet(settingsStore, requests)
    }

    @Test
    fun `type is NOTIFICATIONS`() {
        assertTrue(sut.type == TimedSheetType.NOTIFICATIONS)
    }

    @Test
    fun `priority is 3`() {
        assertTrue(sut.priority == 3)
    }

    @Test
    fun `should not show when notifications granted`() = test {
        settingsFlow.value = defaultSettings.copy(notificationsGranted = true)

        val result = sut.shouldShow()

        assertFalse(result)
    }

    @Test
    fun `should not show without subscriptions`() = test {
        whenever(requests.recurringRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(listOf(sent(frequency = null)))

        assertFalse(sut.shouldShow())

        whenever(requests.recurringRequests()).thenAnswer { throw PaykitWalletClosedError() }

        assertFalse(sut.shouldShow())
    }

    @Test
    fun `should show with a created subscription`() = test {
        whenever(requests.recurringRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(listOf(sent(frequency = SubscriptionFrequency.MONTHLY)))

        assertTrue(sut.shouldShow())
    }

    @Test
    fun `should not show within one week timeout`() = test {
        val sixDaysAgo = System.currentTimeMillis() - (6L * 24 * 60 * 60 * 1000)
        settingsFlow.value = defaultSettings.copy(
            notificationsGranted = false,
            notificationsIgnoredMillis = sixDaysAgo
        )

        val result = sut.shouldShow()

        assertFalse(result)
    }

    @Test
    fun `should show after one week timeout with subscriptions`() = test {
        val eightDaysAgo = System.currentTimeMillis() - (8L * 24 * 60 * 60 * 1000)
        settingsFlow.value = defaultSettings.copy(
            notificationsGranted = false,
            notificationsIgnoredMillis = eightDaysAgo
        )

        val result = sut.shouldShow()

        assertTrue(result)
    }

    @Test
    fun `should show when never dismissed`() = test {
        settingsFlow.value = defaultSettings.copy(
            notificationsGranted = false,
            notificationsIgnoredMillis = 0L
        )

        val result = sut.shouldShow()

        assertTrue(result)
    }

    @Test
    fun `updates ignored timestamp on dismissed`() = test {
        sut.onDismissed()

        verify(settingsStore).update(any())
        assertTrue(settingsFlow.value.notificationsIgnoredMillis > 0)
    }

    private fun sent(frequency: SubscriptionFrequency?) = PaykitSentRequest(
        id = "sent",
        payer = "payer",
        sats = 1_000uL,
        note = "",
        createdAtMs = 0L,
        frequency = frequency,
    )
}
