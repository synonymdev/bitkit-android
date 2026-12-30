package to.bitkit.services.paykit

import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PushPlatform
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletPause
import com.synonym.paykit.WalletPushRegistration
import com.synonym.paykit.WalletPushRelay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitPushRegistrationTest : BaseUnitTest(StandardTestDispatcher()) {
    companion object {
        private const val RELAY = "https://push.example.com"
        private const val HOOK = "$RELAY/v1/hook"
    }

    private val settings = MutableStateFlow(SettingsData(notificationsGranted = true))
    private val settingsStore = mock<SettingsStore> { on { data } doReturn settings }
    private val feedReads = MutableSharedFlow<Unit>()
    private var isFeedRead = true
    private var editing: NativeWallet? = null
    private val requests = mock<PaykitWalletRequests> {
        onBlocking { editingRecord<Any?>(any(), any()) } doSuspendableAnswer {
            editing = it.getArgument(0)
            onEditing()
            try {
                it.getArgument<suspend () -> Any?>(1)()
            } finally {
                editing = null
            }
        }
        on { changes } doReturn feedReads
        on { isSynced } doAnswer { isFeedRead }
    }

    private val records = mutableMapOf<String, String>()
    private var systemPermission = true
    private var token = "token"
    private var isTokenFailing = false
    private var clockShift = Duration.ZERO

    private var onTokenRead: () -> Unit = {}
    private var onEditing: () -> Unit = {}

    /** Each read of the token, true when it also had FCM register this install. */
    private val tokenReads = mutableListOf<Boolean>()

    /** The push calls, in order. */
    private val calls = mutableListOf<String>()
    private val failures = ArrayDeque<Throwable>()

    @Test
    fun `a wallet that read its feed registers once, with this install's token`() = test {
        val sut = createSut()

        follow(sut, wallet())

        assertEquals(listOf("register $HOOK token"), calls)
        assertEquals(listOf(true), tokenReads)
        assertTrue(sut.mayBeRegistered(enrollment()))
    }

    @Test
    fun `nothing registers before the feed was read`() = test {
        isFeedRead = false
        val sut = createSut()

        follow(sut, wallet())
        feedReads.emit(Unit)
        advanceTimeBy(1.days)
        assertEquals(emptyList(), calls)

        isFeedRead = true
        feedReads.emit(Unit)
        runCurrent()
        assertEquals(1, calls.size)
    }

    @Test
    fun `a payment by hand or under an allowance goes first, a sign-out waits for none`() = test {
        for (wait in listOf<suspend PaykitWalletRequests.() -> Unit>(
            { awaitNothingToPay() },
            { awaitAutomaticPayment() },
        )) {
            calls.clear()
            settings.update { it.copy(notificationsGranted = true) }
            val payment = CompletableDeferred<Unit>()
            whenever { requests.wait() }.doSuspendableAnswer { payment.await() }
            val sut = createSut()
            val wallet = wallet()
            val following = backgroundScope.launch { sut.follow(wallet) }
            runCurrent()
            assertEquals(emptyList(), calls)

            payment.complete(Unit)
            runCurrent()
            assertEquals(listOf("register $HOOK token"), calls)

            val next = CompletableDeferred<Unit>()
            whenever { requests.wait() }.doSuspendableAnswer { next.await() }
            settings.update { it.copy(notificationsGranted = false) }
            runCurrent()
            assertEquals(1, calls.size)
            sut.unregister(wallet)
            assertEquals("unregister", calls.last())

            next.complete(Unit)
            runCurrent()
            assertEquals(2, calls.size)
            following.cancel()
        }
    }

    @Test
    fun `a payment that opens while the token or a payment under an allowance is awaited goes first too`() = test {
        val isPaying = MutableStateFlow(false)
        whenever { requests.awaitNothingToPay() }.doSuspendableAnswer {
            isPaying.first { !it }
            Unit
        }
        val opening = { isPaying.value = true }
        onTokenRead = opening
        follow(createSut(), wallet())
        assertEquals(emptyList(), calls)
        isPaying.value = false
        runCurrent()
        assertEquals(1, calls.size)

        onTokenRead = {}
        whenever { requests.awaitAutomaticPayment() }.doSuspendableAnswer { opening() }
        settings.update { it.copy(notificationsGranted = false) }
        runCurrent()
        assertEquals(1, calls.size)
        isPaying.value = false
        runCurrent()
        assertEquals("unregister", calls.last())
    }

    @Test
    fun `a payment that opens right before any push call goes first, but not at a sign-out`() = test {
        val isPaying = MutableStateFlow(false)
        whenever { requests.awaitNothingToPay() }.doSuspendableAnswer {
            isPaying.first { !it }
            Unit
        }
        whenever(requests.isSomethingToPay).thenAnswer { isPaying.value }
        // One opens as each call begins, and none once that call is tried again.
        var isFirstTry = true
        onEditing = {
            if (isFirstTry) isPaying.value = true
            isFirstTry = !isFirstTry
        }
        failures += WalletException.NeedsUser(failure("push_relay_quota_exceeded"))
        val sut = createSut()
        val wallet = wallet()
        follow(sut, wallet)

        val expected = mutableListOf<String>()
        for (call in listOf("register $HOOK token", "rotate", "unregister")) {
            if (call == "unregister") settings.update { it.copy(notificationsGranted = false) }
            runCurrent()
            assertEquals(expected, calls)
            isPaying.value = false
            runCurrent()
            expected += call
            assertEquals(expected, calls)
        }

        settings.update { it.copy(notificationsGranted = true) }
        runCurrent()
        assertEquals(expected, calls)
        sut.unregister(wallet)
        assertEquals(expected + "unregister", calls)
        assertTrue(isPaying.value)
    }

    @Test
    fun `without a relay nothing registers and no token is read`() = test {
        val sut = createSut(relayOrigin = null)
        val wallet = wallet()

        follow(sut, wallet)
        sut.unregister(wallet)

        assertEquals(emptyList(), calls)
        assertEquals(emptyList(), tokenReads)
        assertFalse(sut.mayBeRegistered(enrollment()))
    }

    @Test
    fun `notifications turned off register nothing until the user allows them`() = test {
        settings.update { it.copy(notificationsGranted = false) }
        val sut = createSut()
        follow(sut, wallet())
        assertEquals(emptyList(), calls)

        settings.update { it.copy(notificationsGranted = true) }
        runCurrent()

        assertEquals(1, calls.size)
    }

    @Test
    fun `turning notifications off stops retries and later token updates until permission returns`() = test {
        failures += WalletException.OutcomeUnknown(failure("transport_unavailable"))
        val sut = createSut()
        follow(sut, wallet())

        settings.update { it.copy(notificationsGranted = false) }
        runCurrent()
        sut.onFcmRegistered()
        advanceTimeBy(1.days)
        assertEquals(listOf("register $HOOK token", "unregister"), calls)
        assertTrue(records.isEmpty())

        settings.update { it.copy(notificationsGranted = true) }
        runCurrent()
        settings.update { it.copy(notificationsGranted = false) }
        runCurrent()
        assertEquals(listOf("register $HOOK token", "unregister", "register $HOOK token", "unregister"), calls)
    }

    @Test
    fun `revoking permission during registration withdraws even without an answer`() = test {
        val wallet = wallet()
        whenever(wallet.registerPush(any(), any(), any())).doSuspendableAnswer {
            assertSame(wallet, editing)
            calls += "register"
            awaitCancellation()
        }
        val sut = createSut()
        follow(sut, wallet)
        assertTrue(sut.mayBeRegistered(enrollment()))

        settings.update { it.copy(notificationsGranted = false) }
        runCurrent()

        assertEquals(listOf("register", "unregister"), calls)
        assertTrue(records.isEmpty())
    }

    @Test
    fun `a wallet that opens again registers nothing new, one of another app does`() = test {
        val sut = createSut()
        follow(sut, wallet())
        follow(sut, wallet())
        assertEquals(1, calls.size)

        follow(sut, wallet(appId = byteArrayOf(2)))

        assertEquals(2, calls.size)
    }

    @Test
    fun `a new process registers the same token again, as the relay can have dropped it`() = test {
        follow(createSut(), wallet())

        follow(createSut(), wallet())

        assertEquals(listOf("register $HOOK token", "register $HOOK token"), calls)
    }

    @Test
    fun `taking back the same app registers this phone again`() = test {
        val sut = createSut()
        follow(sut, wallet())

        sut.forgetRegistration()
        follow(sut, wallet())

        assertEquals(listOf("register $HOOK token", "register $HOOK token"), calls)
    }

    @Test
    fun `a new token registers at once, the same one not again`() = test {
        val sut = createSut()
        follow(sut, wallet())

        // FCM reports each registration, also the one this asked for.
        sut.onFcmRegistered()
        runCurrent()
        assertEquals(1, calls.size)

        token = "new"
        sut.onFcmRegistered()
        runCurrent()

        assertEquals(listOf("register $HOOK token", "register $HOOK new"), calls)
        assertEquals(listOf(true, false, false), tokenReads)
    }

    @Test
    fun `a token that can't be read is asked for again with the next FCM registration`() = test {
        isTokenFailing = true
        val sut = createSut()
        follow(sut, wallet())
        assertEquals(emptyList(), calls)

        isTokenFailing = false
        sut.onFcmRegistered()
        runCurrent()

        assertEquals(1, calls.size)
    }

    @Test
    fun `an unavailable relay is asked again after the time it names`() = test {
        failures += WalletException.RetryLater(failure("push_relay_unavailable", retryAfter = 5.minutes))
        follow(createSut(), wallet())

        advanceTimeBy(5.minutes - 1.seconds)
        assertEquals(1, calls.size)
        advanceTimeBy(2.seconds)

        assertEquals(2, calls.size)
        advanceTimeBy(1.days)
        assertEquals(2, calls.size)
    }

    @Test
    fun `a relay that stays away is asked after twice the pause each time, never more than an hour apart`() = test {
        repeat(99) { failures += WalletException.RetryLater(failure("push_relay_unavailable")) }
        val sut = createSut()
        val wallet = wallet()
        val following = backgroundScope.launch { sut.follow(wallet) }
        runCurrent()

        for ((made, pause) in listOf(30, 60, 120, 240, 480, 960, 1920, 3600, 3600).withIndex()) {
            assertEquals(made + 1, calls.size)
            advanceTimeBy(pause.seconds)
            assertEquals(made + 1, calls.size)
            runCurrent()
        }

        // Another opening doesn't ask any sooner, also once the clock was set back.
        following.cancel()
        failures.clear()
        clockShift = -9.days
        follow(sut, wallet)
        advanceTimeBy(1.hours)
        assertEquals(10, calls.size)
        runCurrent()
        assertEquals(11, calls.size)
        advanceTimeBy(30.days)
        assertEquals(11, calls.size)
    }

    @Test
    fun `the pause after a failed call holds no other app back`() = test {
        failures += WalletException.RetryLater(failure("push_relay_unavailable"))
        val sut = createSut()
        val wallet = wallet()
        val following = backgroundScope.launch { sut.follow(wallet) }
        runCurrent()
        following.cancel()

        follow(sut, wallet(appId = byteArrayOf(2)))

        assertEquals(2, calls.size)
    }

    @Test
    fun `a withdrawal that failed is made again after the pause, before the app registers`() = test {
        val sut = createSut()
        val wallet = wallet()
        val following = backgroundScope.launch { sut.follow(wallet) }
        runCurrent()
        following.cancel()
        failures += WalletException.RetryLater(failure("push_relay_unavailable"))
        runCatching { sut.unregister(wallet) }
        calls.clear()

        follow(sut, wallet)
        advanceTimeBy(30.seconds)
        assertEquals(emptyList(), calls)
        runCurrent()

        assertEquals(listOf("unregister", "register $HOOK token"), calls)
    }

    @Test
    fun `turning notifications off waits for no registration's pause, which still holds the next registration`() =
        test {
            val unavailable = WalletException.RetryLater(failure("push_relay_unavailable", retryAfter = 1.hours))
            val expected = mutableListOf("register $HOOK token")
            fun turn(isOn: Boolean) = settings.update { it.copy(notificationsGranted = isOn) }.also { runCurrent() }
            failures += unavailable
            follow(createSut(), wallet())

            turn(isOn = false)
            expected += "unregister"
            assertEquals(expected, calls)
            turn(isOn = true)
            advanceTimeBy(1.hours)
            assertEquals(expected, calls)
            runCurrent()
            expected += "register $HOOK token"
            assertEquals(expected, calls)

            // One that failed holds the next withdrawal in turn.
            failures += unavailable
            turn(isOn = false)
            expected += "unregister"
            turn(isOn = true)
            turn(isOn = false)
            advanceTimeBy(1.hours)
            assertEquals(expected, calls)
            runCurrent()
            assertEquals(expected + "unregister", calls)
        }

    @Test
    fun `a withdrawal that failed is made again after twice the pause each time, though notifications stay off`() =
        test {
            val expected = mutableListOf("register $HOOK token")
            follow(createSut(), wallet())
            failures += WalletException.OutcomeUnknown(failure("transport_unavailable"))
            failures += WalletException.RetryLater(failure("push_relay_unavailable"))
            failures += WalletException.NeedsUser(failure("push_relay_refused"))

            settings.update { it.copy(notificationsGranted = false) }
            runCurrent()
            for (pause in listOf(30, 60)) {
                expected += "unregister"
                advanceTimeBy(pause.seconds)
                assertEquals(expected, calls)
                runCurrent()
            }

            // What is refused waits for the next opening.
            expected += "unregister"
            advanceTimeBy(1.days)
            assertEquals(expected, calls)
            assertTrue(records.isNotEmpty())
        }

    @Test
    fun `a relay that names a long time is asked after an hour`() = test {
        failures += WalletException.RetryLater(failure("push_relay_unavailable", retryAfter = 9.days))
        follow(createSut(), wallet())

        advanceTimeBy(1.hours + 1.seconds)

        assertEquals(2, calls.size)
    }

    @Test
    fun `a registration over a day old is made again at the next feed read, as is one from after now`() = test {
        val sut = createSut()
        follow(sut, wallet())
        clockShift = 1.days
        sut.onFeedRead(1uL, isLost = false)
        runCurrent()
        assertEquals(1, calls.size)

        for ((again, shift) in listOf(1.days + 1.milliseconds, 0.days).withIndex()) {
            clockShift = shift
            repeat(2) {
                sut.onFeedRead(1uL, isLost = false)
                runCurrent()
            }
            assertEquals(2 + again, calls.size)
        }
    }

    @Test
    fun `a registration Paykit lost is made again, also at the next opening, but none the user turned off`() = test {
        val sut = createSut()
        val wallet = wallet()
        val following = backgroundScope.launch { sut.follow(wallet) }
        runCurrent()
        sut.onFeedRead(1uL, isLost = true)
        runCurrent()
        assertEquals(2, calls.size)

        following.cancel()
        sut.onFeedRead(1uL, isLost = true)
        runCurrent()
        assertEquals(2, calls.size)
        follow(sut, wallet)
        assertEquals(3, calls.size)

        settings.update { it.copy(notificationsGranted = false) }
        runCurrent()
        assertEquals("unregister", calls.last())
        sut.onFeedRead(1uL, isLost = true)
        runCurrent()
        assertEquals(4, calls.size)
    }

    @Test
    fun `an account that started again registers at the next feed read, also after a refusal`() = test {
        val sut = createSut()
        sut.onFeedRead(1uL, isLost = false)
        follow(sut, wallet())
        // The account is gone.
        failures += WalletException.NeedsUser(failure("push_relay_refused"))
        sut.onFeedRead(1uL, isLost = true)
        runCurrent()
        repeat(2) { sut.onFeedRead(1uL, isLost = false) }
        runCurrent()
        assertEquals(2, calls.size)

        repeat(2) {
            sut.onFeedRead(2uL, isLost = false)
            runCurrent()
        }

        assertEquals(3, calls.size)
    }

    @Test
    fun `a registration whose answer got lost or that came too early is made again`() = test {
        for (error in listOf(
            WalletException.OutcomeUnknown(failure("transport_unavailable")),
            WalletException.NeedsUser(failure("client_not_now")),
        )) {
            calls.clear()
            failures += error
            follow(createSut(), wallet())
            advanceTimeBy(31.seconds)
            assertEquals(2, calls.size)
        }
    }

    @Test
    fun `a full push key is replaced, which registers the device`() = test {
        failures += WalletException.NeedsUser(failure("push_relay_quota_exceeded"))
        val sut = createSut()

        follow(sut, wallet())
        follow(sut, wallet())

        assertEquals(listOf("register $HOOK token", "rotate"), calls)
    }

    @Test
    fun `a token that changes before a full push key is replaced registers after that`() = test {
        val isPaying = MutableStateFlow(false)
        whenever { requests.awaitNothingToPay() }.doSuspendableAnswer {
            isPaying.first { !it }
            Unit
        }
        whenever(requests.isSomethingToPay).thenAnswer { isPaying.value }
        // A payment opens once the relay refused the first call.
        onEditing = { isPaying.value = calls.isNotEmpty() }
        failures += WalletException.NeedsUser(failure("push_relay_quota_exceeded"))
        val sut = createSut()
        follow(sut, wallet())
        assertEquals(listOf("register $HOOK token"), calls)

        onEditing = {}
        token = "new"
        sut.onFcmRegistered()
        isPaying.value = false
        runCurrent()

        assertEquals(listOf("register $HOOK token", "rotate", "register $HOOK new"), calls)
        sut.onFcmRegistered()
        runCurrent()
        assertEquals(3, calls.size)
    }

    @Test
    fun `a refusal is not repeated before the next opening`() = test {
        failures += WalletException.NeedsUser(failure("push_relay_refused"))
        val sut = createSut()
        follow(sut, wallet())
        advanceTimeBy(1.days)
        assertEquals(1, calls.size)
        // The service may have started it before the relay refused.
        assertTrue(sut.mayBeRegistered(enrollment()))

        follow(sut, wallet())
        assertEquals(2, calls.size)
    }

    @Test
    fun `after leaving nothing is registered, and the next sign-in registers anew`() = test {
        val sut = createSut()
        val wallet = wallet()
        follow(sut, wallet)

        sut.unregister(wallet)

        assertEquals("unregister", calls.last())
        assertFalse(sut.mayBeRegistered(enrollment()))
        follow(sut, wallet())
        assertEquals(listOf("register $HOOK token", "unregister", "register $HOOK token"), calls)
        // The wipe has FCM forget this install.
        assertEquals(listOf(true, true), tokenReads)
        assertTrue(sut.mayBeRegistered(enrollment()))
    }

    @Test
    fun `a registration that couldn't be taken back stays one to take back`() = test {
        val sut = createSut()
        val wallet = wallet()
        follow(sut, wallet)
        failures += WalletException.RetryLater(failure("transport_unavailable"))

        runCatching { sut.unregister(wallet) }

        assertTrue(sut.mayBeRegistered(enrollment()))
        // Only a normal opening of this same app may retry the withdrawal, before it registers again.
        follow(createSut(), wallet())
        assertEquals(listOf("register $HOOK token", "unregister", "unregister", "register $HOOK token"), calls)
    }

    @Test
    fun `a withdrawal cut off by sign-out resumes on the next opening with permission off`() = test {
        val sut = createSut()
        val wallet = wallet()
        follow(sut, wallet)
        doSuspendableAnswer {
            calls += "withdrawal started"
            awaitCancellation()
        }.whenever(wallet).unregisterPush()

        withTimeoutOrNull(3.seconds) { sut.unregister(wallet) }
        assertEquals(listOf("register $HOOK token", "withdrawal started"), calls)
        val restarted = createSut()
        assertTrue(restarted.mayBeRegistered(enrollment()))
        assertTrue(records.values.none { token in it })
        systemPermission = false
        follow(restarted, wallet())

        assertEquals(listOf("register $HOOK token", "withdrawal started", "unregister"), calls)
        assertTrue(records.isEmpty())
        assertEquals(listOf(true), tokenReads)
    }

    @Test
    fun `a restart with permission revoked withdraws only the matching identity and app`() = test {
        follow(createSut(), wallet())
        systemPermission = false
        val restarted = createSut()
        follow(restarted, wallet(appId = byteArrayOf(2)))
        follow(restarted, wallet(identity = ByteArray(32) { 2 }))
        assertEquals(listOf("register $HOOK token"), calls)
        assertTrue(restarted.mayBeRegistered(enrollment()))

        follow(restarted, wallet())
        follow(createSut(), wallet())

        assertEquals(listOf("register $HOOK token", "unregister"), calls)
        assertTrue(records.isEmpty())
    }

    @Test
    fun `a paused phone with a remembered registration never withdraws the other phone's pushes`() = test {
        follow(createSut(), wallet())
        systemPermission = false
        val paused = wallet()
        whenever(paused.paused()).thenReturn(WalletPause(1uL, 2uL))
        val restarted = createSut()

        follow(restarted, paused)
        restarted.unregister(paused)

        assertEquals(listOf("register $HOOK token"), calls)
    }

    @Test
    fun `a paused wallet never replaces or ends the active phone's registration`() = test {
        val sut = createSut()
        val wallet = wallet()
        whenever(wallet.paused()).thenReturn(WalletPause(1uL, 2uL))

        follow(sut, wallet)
        sut.unregister(wallet)

        assertTrue(tokenReads.isEmpty())
        assertTrue(calls.isEmpty())
    }

    private fun enrollment() = PaykitEnrollmentState(
        reference = "ref",
        clientKey = "key",
        authSecret = "secret",
        appId = "01",
        identity = PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 1 }),
    )

    private fun TestScope.createSut(relayOrigin: String? = RELAY) = PaykitPushRegistration(
        relayOrigin = relayOrigin,
        settingsStore = settingsStore,
        keychain = memoryKeychain(records),
        notificationsEnabled = { systemPermission },
        requests = { requests },
        nowMs = { testScheduler.currentTime + clockShift.inWholeMilliseconds },
        pushToken = {
            tokenReads += it
            onTokenRead()
            if (isTokenFailing) throw AppError("offline") else token
        },
    )

    private suspend fun wallet(
        appId: ByteArray = byteArrayOf(1),
        identity: ByteArray = ByteArray(32) { 1 },
    ): NativeWallet = mock<NativeWallet>().also { wallet ->
        whenever(wallet.identity()).thenReturn(identity)
        whenever(wallet.appId()).thenReturn(appId)
        whenever(wallet.registerPush(any(), any(), any())).doSuspendableAnswer {
            assertSame(wallet, editing)
            assertEquals(WalletPushRelay(RELAY, PushPlatform.Fcm), it.getArgument(0))
            answer("register ${it.getArgument<String>(1)} ${it.getArgument<String>(2)}")
        }
        whenever(wallet.rotatePushKey(any())).doSuspendableAnswer {
            assertSame(wallet, editing)
            answer("rotate")
        }
        whenever(wallet.unregisterPush()).doSuspendableAnswer {
            assertSame(wallet, editing)
            answer("unregister")
            Unit
        }
    }

    private fun answer(call: String): WalletPushRegistration {
        calls += call
        failures.removeFirstOrNull()?.let { throw it }
        return WalletPushRegistration(HOOK, handles = 1uL)
    }

    private fun failure(code: String, retryAfter: Duration? = null): WalletFailure = mock {
        on { code() } doReturn code
        on { retryAfterMs() } doReturn retryAfter?.inWholeMilliseconds?.toULong()
    }

    /** Follows [wallet] as its feed does; it ends with the test. */
    private fun TestScope.follow(sut: PaykitPushRegistration, wallet: NativeWallet) {
        backgroundScope.launch { sut.follow(wallet) }
        runCurrent()
    }
}
