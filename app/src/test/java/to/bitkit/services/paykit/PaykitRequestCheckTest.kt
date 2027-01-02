package to.bitkit.services.paykit

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.synonym.paykit.Amount
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.RequestId
import com.synonym.paykit.WalletException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.App
import to.bitkit.CurrentActivity
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.ext.nowMillis
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.PubkyIdentityReadiness
import to.bitkit.repositories.PubkyRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import to.bitkit.ui.EXTRA_PAYKIT_PAYMENT
import to.bitkit.ui.pushNotification
import to.bitkit.ui.screens.paymentrequests.PaykitNotifiedRequests
import to.bitkit.ui.screens.paymentrequests.PaykitShownRequests
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
@Config(sdk = [34], qualifiers = "en")
@RunWith(RobolectricTestRunner::class)
class PaykitRequestCheckTest : BaseUnitTest() {
    companion object {
        private const val ALICE = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val BOB = "pubky8pinxras7ttb4i1bix6bgnpy9n3fqn9i9o4pg7stpmu5m7qyh4co"
        private const val WAKE = Long.MAX_VALUE
    }

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val notifications = shadowOf(notificationManager)

    private val settings = MutableStateFlow(SettingsData(notificationsGranted = true))
    private val areAllowancesOn = MutableStateFlow(true)
    private val settingsStore = mock<SettingsStore> {
        on { data } doReturn settings
        on { areAllowancesEnabled } doReturn areAllowancesOn
    }

    private val publicKey = MutableStateFlow<String?>(ALICE)
    private val contacts = MutableStateFlow(emptyList<PubkyProfile>())
    private val pubkyRepo = mock<PubkyRepo> {
        on { publicKey } doReturn publicKey
        on { contacts } doReturn contacts
        on { awaitIdentityReady() } doReturn PubkyIdentityReadiness.Ready
    }

    private var openWallet: NativeWallet? = null
    private var listed = listOf(request(1))
    private var hasAllRequests = true

    // Which of [listed] an Allowance that can't be read may pay.
    private var unsure = emptySet<String>()
    private var offers: List<PaykitOffer>? = emptyList()
    private var hasAllOffers = true
    private var isWhole = true

    // The offers of a blocked contact, and those that are listed as over.
    private var heldBack = emptyList<PaykitOffer>()
    private var over = emptyList<PaykitOffer>()
    private val walletService = mock<PaykitWalletService> {
        on { nativeWallet } doAnswer { openWallet }
        on { canOpen() } doReturn true
        on { openForWake() } doAnswer { found() }
        on { unpaidOnWake(any(), any(), any()) } doAnswer { unpaid(it.getArgument(1)) }
        on { offersOnWake(any()) } doAnswer { foundOffers() }
    }

    private val requests = mock<PaykitWalletRequests> {
        on { receivedRead(any()) } doAnswer { PaykitReceivedRead(listed, hasAllRequests) }
        on { triedRequests() } doReturn emptySet()
    }

    private val stored = mutableMapOf<String, String>()
    private val keychain = mock<Keychain> {
        on { loadString(any()) } doAnswer { stored[it.getArgument(0)] }
        on { upsertString(any(), any()) } doAnswer { stored[it.getArgument(0)] = it.getArgument(1) }
    }
    private val shownRequests = PaykitShownRequests(keychain, testDispatcher)
    private val notifiedRequests = PaykitNotifiedRequests(keychain, testDispatcher)
    private val backup = mutableMapOf<String, String>()
    private val walletBackup = PaykitWalletBackupStore(memoryKeychain(backup), Json)

    private val alerts = PaykitRequestNotifications(context, isEnabled = true)
    private val sut = check()

    // Another one is what a new process makes: it knows only what was saved.
    private fun check(enabled: Boolean = true) = PaykitRequestCheck(
        context = context,
        ioDispatcher = testDispatcher,
        settingsStore = settingsStore,
        pubkyRepo = pubkyRepo,
        walletService = walletService,
        requests = requests,
        shownRequests = shownRequests,
        notifiedRequests = notifiedRequests,
        walletBackup = walletBackup,
        notifications = if (enabled) alerts else PaykitRequestNotifications(context, isEnabled = false),
    )

    @Before
    fun allowNotifications() = shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

    @After
    fun leaveScreen() {
        App.currentActivity = null
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
    }

    @Test
    fun `a request that came while Bitkit was closed notifies once, and the tap names it`() = test {
        assertTrue(sut(WAKE).isSuccess)

        val tap = shadowOf(notifications.allNotifications.single().contentIntent).savedIntent
        assertEquals(request(1).key, tap.getStringExtra(EXTRA_PAYKIT_PAYMENT))
        assertEquals(setOf(request(1).key), notifiedRequests.load(ALICE))

        notificationManager.cancelAll()
        assertTrue(check()(WAKE).isSuccess)
        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun `each new request gets a notification of its own`() = test {
        sut(WAKE)
        listed = listOf(request(1), request(2), request(3))

        sut(WAKE)

        assertEquals(3, notifications.size())
        assertEquals(listed.map { it.key }.toSet(), notifiedRequests.load(ALICE))
        assertEquals(3, listed.map { requestNotificationId(it.key) }.toSet().size)
        assertTrue(listed.all { requestNotificationId(it.key) >= 1 shl 30 })
    }

    @Test
    fun `the notification names the contact, and anyone else by a short pubky`() = test {
        contacts.value = listOf(PubkyProfile.forDisplay(publicKey = BOB, name = "Bob", imageUrl = null))
        sut(WAKE)
        assertEquals("New Payment Request", notifications.allNotifications.single().title)
        assertEquals("Bob requests a payment. Open Bitkit to pay it.", notifications.allNotifications.single().text)

        notificationManager.cancelAll()
        contacts.value = emptyList()
        listed = listOf(request(2))
        sut(WAKE)

        assertEquals(
            "8pin...h4co requests a payment. Open Bitkit to pay it.",
            notifications.allNotifications.single().text,
        )
    }

    @Test
    fun `a request the user saw, or has nothing to do for, notifies nothing`() = test {
        shownRequests.save(ALICE, setOf(request(1).key))
        openWallet = mock()
        listed = listOf(
            request(1),
            request(2).copy(status = PaykitIncomingRequest.Status.PAID),
            request(3).copy(status = PaykitIncomingRequest.Status.EXPIRED),
            request(4).copy(awaitsAutomaticPayment = true),
        )

        assertTrue(sut(WAKE).isSuccess)

        assertTrue(notifications.allNotifications.isEmpty())
        assertTrue(notifiedRequests.load(ALICE).isEmpty())
    }

    @Test
    fun `a notified request the wallet no longer lists is forgotten`() = test {
        listed = listOf(request(1), request(2))
        sut(WAKE)
        listed = listOf(request(2).copy(status = PaykitIncomingRequest.Status.PAID))

        sut(WAKE)

        assertEquals(setOf(request(2).key), notifiedRequests.load(ALICE))
    }

    @Test
    fun `a check takes away the notifications of requests settled since, and no other`() = test {
        listed = (1..5).map { request(it) }
        sut(WAKE)
        context.pushNotification(title = "Payment Received", text = "", id = requestNotificationId("another"))
        val duePayment = PaykitIncomingRequest.key(request(2).id, BillingPeriod(1uL, 2uL))
        alerts.postReminder(duePayment)
        listed = listOf(
            request(1),
            request(2).copy(status = PaykitIncomingRequest.Status.PAID),
            request(3).copy(status = PaykitIncomingRequest.Status.EXPIRED),
            request(4).copy(status = PaykitIncomingRequest.Status.HELD),
        )

        assertTrue(check()(WAKE).isSuccess)

        assertEquals(
            setOf(request(1).key, request(4).key, duePayment, null),
            notifications.allNotifications.map {
                shadowOf(it.contentIntent).savedIntent.getStringExtra(EXTRA_PAYKIT_PAYMENT)
            }.toSet(),
        )
    }

    @Test
    fun `a request listed as settled loses its notification though another record can't be read`() = test {
        for ((seeds, wallet) in listOf(1..4 to null, 5..8 to mock<NativeWallet>())) {
            openWallet = wallet
            hasAllRequests = true
            val asked = seeds.map { request(it) }
            listed = asked
            assertTrue(sut(WAKE).isSuccess)

            // The last one is missing, and the one before it is only left from an earlier read.
            hasAllRequests = false
            val paid = asked[1]
            listed = listOf(
                asked[0],
                paid.copy(status = PaykitIncomingRequest.Status.PAID),
                asked[2].copy(isUnread = true),
            )
            assertTrue(sut(WAKE).isFailure)

            val left = notifications.allNotifications.map(::tapped).toSet()
            assertEquals((asked - paid).map { it.key }.toSet(), left)
            assertEquals(asked.map { it.key }.toSet(), notifiedRequests.load(ALICE))
        }
    }

    @Test
    fun `each new offer notifies once by the contact's name, and its tap names it`() = test {
        contacts.value = listOf(PubkyProfile.forDisplay(publicKey = BOB, name = "Bob", imageUrl = null))
        listed = emptyList()
        for ((id, wallet) in mapOf("closed" to null, "open" to mock<NativeWallet>())) {
            openWallet = wallet
            offers = listOf(subscription(id), allowance(id))

            assertTrue(check()(WAKE).isSuccess)

            assertEquals(
                mapOf(
                    "subscription:$id" to
                        ("New Subscription Request" to "Bob proposes a subscription. Open Bitkit to review it."),
                    "allowance:$id" to
                        ("New Allowance Request" to "Bob asks for an allowance. Open Bitkit to review it."),
                ),
                notifications.allNotifications.associate { tapped(it) to (it.title to it.text) },
            )
            val timeouts = notifications.allNotifications.associate { tapped(it) to it.timeoutAfter }
            assertTrue(timeouts.getValue("subscription:$id") in 1..1.hours.inWholeMilliseconds)
            assertEquals(0L, timeouts["allowance:$id"])

            notificationManager.cancelAll()
            assertTrue(check()(WAKE).isSuccess)
            assertTrue(notifications.allNotifications.isEmpty())
        }
    }

    @Test
    fun `two offers whose ids come out the same keep a notification and a tap each`() = test {
        listed = emptyList()
        offers = listOf(allowance("Aa"), allowance("BB"))
        assertEquals(1, offers.orEmpty().map { requestNotificationId(it.key) }.toSet().size)

        assertTrue(sut(WAKE).isSuccess)
        assertEquals(offers.orEmpty().map { it.key }.toSet(), notifications.allNotifications.map(::tapped).toSet())

        offers = listOf(allowance("BB"))
        assertTrue(sut(WAKE).isSuccess)
        assertEquals("allowance:BB", tapped(notifications.allNotifications.single()))
    }

    @Test
    fun `an offer whose review opened before notifies nothing, also after a restore`() = test {
        listed = emptyList()
        offers = listOf(subscription("a"), allowance("a"), subscription("b"), allowance("b"))
        val identity = checkNotNull(PubkyPublicKeyFormat.toBytes(ALICE))
        walletBackup.update { it.withSubscriptionPresented(identity, "a").withAllowancePresented(identity, "b") }

        assertTrue(sut(WAKE).isSuccess)

        assertEquals(setOf("allowance:a", "subscription:b"), notifications.allNotifications.map(::tapped).toSet())
        assertEquals(setOf("allowance:a", "subscription:b"), notifiedRequests.load(ALICE))
    }

    @Test
    fun `while it can't be told which reviews opened no offer is told, and a settled one loses its alert`() = test {
        listed = emptyList()
        val left = allowance("a")
        offers = listOf(subscription("a"), left)
        assertTrue(sut(WAKE).isSuccess)
        assertEquals(2, notifications.size())

        backup[Keychain.Key.PAYKIT_WALLET_BACKUP.name] = "unreadable"
        offers = listOf(left, allowance("b"))
        assertTrue(sut(WAKE).isFailure)

        assertEquals(left.key, tapped(notifications.allNotifications.single()))
        assertEquals(setOf(left.key), notifiedRequests.load(ALICE))
    }

    @Test
    fun `the next check takes away the notification of an offer that waits no more, and of no other`() = test {
        offers = listOf(subscription("a"), allowance("a"))
        sut(WAKE)
        assertEquals(3, notifications.size())

        offers = listOf(allowance("a"))
        assertTrue(check()(WAKE).isSuccess)

        val left = setOf(request(1).key, "allowance:a")
        assertEquals(left, notifications.allNotifications.map(::tapped).toSet())
        assertEquals(left, notifiedRequests.load(ALICE))
    }

    @Test
    fun `what a contact may have withdrawn keeps its notification, and gets no new one`() = test {
        offers = listOf(subscription("a"))
        sut(WAKE)

        listed = listOf(1, 2).map { request(it).copy(status = PaykitIncomingRequest.Status.HELD) }
        offers = listOf("a", "b").map { subscription(it).copy(isHeld = true) }
        assertTrue(check()(WAKE).isSuccess)

        val told = setOf(request(1).key, "subscription:a")
        assertEquals(told, notifications.allNotifications.map(::tapped).toSet())
        assertEquals(told, notifiedRequests.load(ALICE))
    }

    @Test
    fun `offers that can't be read hold up no request, keep what they had and are looked for again`() = test {
        listed = emptyList()
        offers = listOf(subscription("a"))
        sut(WAKE)

        listed = listOf(request(1))
        offers = null
        repeat(2) { assertTrue(check()(WAKE).isFailure) }
        val told = setOf(request(1).key, "subscription:a")
        assertEquals(told, notifications.allNotifications.map(::tapped).toSet())
        assertEquals(told, notifiedRequests.load(ALICE))

        notificationManager.cancelAll()
        offers = listOf(subscription("a"), allowance("b"))
        assertTrue(check()(WAKE).isSuccess)
        assertEquals("allowance:b", tapped(notifications.allNotifications.single()))
    }

    private fun tapped(notification: Notification): String =
        checkNotNull(shadowOf(notification.contentIntent).savedIntent.getStringExtra(EXTRA_PAYKIT_PAYMENT))

    private fun subscription(id: String) =
        PaykitOffer(PaykitOffer.Kind.SUBSCRIPTION, id, BOB, expiresAt = Clock.System.now() + 1.hours)

    private fun allowance(id: String) = PaykitOffer(PaykitOffer.Kind.ALLOWANCE, id, BOB)

    @Test
    fun `leaving takes away every notification of the identity, and no other`() = test {
        listed = listOf(request(1), request(2))
        offers = listOf(subscription("a"), allowance("a"))
        sut(WAKE)
        context.pushNotification("Payment Sent", "", tag = PaykitRequestNotifications.IDENTITY_TAG)
        context.pushNotification(title = "Payment Received", text = "", id = requestNotificationId("another"))

        PaykitRequestNotifications(context, isEnabled = true).clear()

        assertEquals("Payment Received", notifications.allNotifications.single().title)
    }

    @Test
    fun `a wake cannot read requests on a build without the test relay`() = test {
        assertTrue(check(enabled = false)(WAKE).isSuccess)
        verifyBlocking(walletService, never()) { canOpen() }
        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun `a first request is told though another record can't be read, which the next try looks for`() = test {
        openWallet = mock()
        hasAllRequests = false
        assertTrue(sut(WAKE).isFailure)
        assertEquals(setOf(request(1).key), notifiedRequests.load(ALICE))

        // Only the same read can say whether a one-time request is missing.
        listed = listOf(request(1).copy(isUnread = true))
        assertTrue(sut(WAKE).isFailure)
        assertEquals(1, notifications.size())

        hasAllRequests = true
        listed = listOf(request(1), request(2))
        assertTrue(sut(WAKE).isSuccess)
        verifyBlocking(requests, never()) { listedKeys() }
        assertEquals(listed.map { it.key }.toSet(), notifiedRequests.load(ALICE))
    }

    @Test
    fun `a request an unreadable allowance may pay waits for the next try, and nothing else does`() = test {
        for ((index, wallet) in listOf(null, mock<NativeWallet>()).withIndex()) {
            openWallet = wallet
            val (told, waiting) = listOf(index * 2 + 1, index * 2 + 2).map(::request)
            listed = listOf(told, waiting)
            offers = listOf(subscription("$index"))
            unsure = setOf(waiting.key)

            assertTrue(sut(WAKE).isFailure)
            val first = setOf(told.key, "subscription:$index")
            assertEquals(first, notifications.allNotifications.map(::tapped).toSet())
            assertEquals(first, notifiedRequests.load(ALICE))

            notificationManager.cancelAll()
            unsure = emptySet()
            assertTrue(sut(WAKE).isSuccess)
            assertEquals(waiting.key, tapped(notifications.allNotifications.single()))
        }
    }

    @Test
    fun `an unreadable record keeps the alerts and the keys that prevent a repeat, and holds up nothing new`() = test {
        var told = emptySet<String>()
        for ((index, wallet) in listOf(null, mock<NativeWallet>()).withIndex()) {
            openWallet = wallet
            hasAllRequests = false
            hasAllOffers = false
            isWhole = false
            // Each time without those before.
            repeat(2) {
                val name = "$index$it"
                listed = listOf(request(index * 2 + it + 1))
                offers = listOf(subscription(name), allowance(name))
                told += listOf(listed.single().key, "subscription:$name", "allowance:$name")

                assertTrue(sut(WAKE).isFailure)

                assertEquals(told, notifications.allNotifications.map(::tapped).toSet())
                assertEquals(told, notifiedRequests.load(ALICE))
            }
        }

        // An allowance that can't be used until its record is written again is no reason to read again.
        hasAllRequests = true
        hasAllOffers = true
        assertTrue(sut(WAKE).isSuccess)
        val left = told.filter { PaykitOffer.kindOf(it) == PaykitOffer.Kind.ALLOWANCE }.toSet() +
            listOf(listed.single().key, offers.orEmpty().first().key)
        assertEquals(left, notifications.allNotifications.map(::tapped).toSet())
        assertEquals(left, notifiedRequests.load(ALICE))
    }

    @Test
    fun `an allowance isn't told once they are switched off after the read, and is once they are on again`() = test {
        listed = emptyList()
        offers = listOf(allowance("a"))
        assertTrue(sut(WAKE).isSuccess)
        offers = listOf(allowance("a"), allowance("b"), subscription("a"))
        // The check asks for the notification permission again after the read.
        var asks = 0
        whenever(settingsStore.data).thenAnswer {
            if (++asks == 2) areAllowancesOn.value = false
            settings
        }

        assertTrue(sut(WAKE).isSuccess)
        assertEquals("subscription:a", tapped(notifications.allNotifications.single()))
        assertEquals(setOf("allowance:a", "subscription:a"), notifiedRequests.load(ALICE))

        areAllowancesOn.value = true
        assertTrue(sut(WAKE).isSuccess)
        assertEquals(
            setOf("subscription:a", "allowance:b"),
            notifications.allNotifications.map(::tapped).toSet(),
        )
    }

    @Test
    fun `an offer listed as over loses its alert though others can't be read`() = test {
        val ended = listOf(subscription("a"), allowance("a"))
        val waiting = listOf(subscription("b"), allowance("b"))
        offers = ended + waiting
        assertTrue(sut(WAKE).isSuccess)
        assertEquals(5, notifications.size())

        hasAllOffers = false
        isWhole = false
        offers = listOf(subscription("b"))
        over = ended
        assertTrue(sut(WAKE).isFailure)

        val left = setOf(request(1).key, "subscription:b", "allowance:b")
        assertEquals(left, notifications.allNotifications.map(::tapped).toSet())
        assertEquals(left, notifiedRequests.load(ALICE))
    }

    @Test
    fun `what doesn't wait for a while loses its alert, but isn't told again as new`() = test {
        val all = listOf(subscription("a"), allowance("a"), allowance("b"))
        offers = all
        assertTrue(sut(WAKE).isSuccess)
        assertEquals(4, notifications.size())

        // Its contact is blocked.
        listed = listOf(request(1).copy(payee = ALICE))
        offers = listOf(allowance("b"))
        heldBack = all - offers.orEmpty().toSet()
        assertTrue(sut(WAKE).isSuccess)
        assertEquals("allowance:b", tapped(notifications.allNotifications.single()))
        areAllowancesOn.value = false
        offers = emptyList()
        heldBack = listOf(subscription("a"))
        assertTrue(sut(WAKE).isSuccess)
        assertTrue(notifications.allNotifications.isEmpty())

        areAllowancesOn.value = true
        listed = listOf(request(1))
        offers = all
        heldBack = emptyList()
        assertTrue(sut(WAKE).isSuccess)
        assertTrue(notifications.allNotifications.isEmpty())
        assertEquals(all.map { it.key }.toSet() + request(1).key, notifiedRequests.load(ALICE))
    }

    @Test
    fun `nothing is read with notifications or Paykit off, or with nobody signed in`() = test {
        settings.value = SettingsData(notificationsGranted = false)
        assertTrue(sut(WAKE).isSuccess)

        settings.value = SettingsData(notificationsGranted = true)
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(sut(WAKE).isSuccess)

        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        whenever(walletService.canOpen()).thenReturn(false)
        assertTrue(sut(WAKE).isSuccess)

        whenever(walletService.canOpen()).thenReturn(true)
        whenever(pubkyRepo.awaitIdentityReady()).thenReturn(PubkyIdentityReadiness.Missing)
        assertTrue(sut(WAKE).isSuccess)

        verifyBlocking(walletService, never()) { openForWake() }
        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun `a check that could not read Paykit fails, so that it is tried again`() = test {
        whenever(walletService.openForWake()).thenReturn(null)
        assertTrue(sut(0).isFailure)

        publicKey.value = null
        whenever(pubkyRepo.awaitIdentityReady()).thenReturn(PubkyIdentityReadiness.Unavailable)
        assertTrue(sut(0).isFailure)

        publicKey.value = ALICE
        whenever(pubkyRepo.awaitIdentityReady()).thenReturn(PubkyIdentityReadiness.Ready)
        whenever(walletService.openForWake()).thenAnswer { found() }
        assertTrue(sut(0).isSuccess)
        assertEquals(1, notifications.size())
    }

    @Test
    fun `a wallet replaced under the same identity cannot post what the previous wallet read`() = test {
        openWallet = mock()
        val replacement = mock<NativeWallet>()
        whenever(requests.receivedRead(any())).thenAnswer {
            openWallet = replacement
            PaykitReceivedRead(listed, hasAll = true)
        }

        assertTrue(sut(WAKE).isFailure)
        assertTrue(notifications.allNotifications.isEmpty())
        assertTrue(notifiedRequests.load(ALICE).isEmpty())
    }

    @Test
    fun `a wake of an open wallet waits for a new read, which can bring the end of a request`() = test {
        openWallet = mock()
        val read = CompletableDeferred<Unit>()
        whenever(walletService.awaitWakeRead()).doSuspendableAnswer { read.await() }
        val result = async { sut(0) }
        runCurrent()
        assertFalse(result.isCompleted)
        assertTrue(notifications.allNotifications.isEmpty())

        listed = emptyList()
        read.complete(Unit)
        runCurrent()
        assertTrue(result.isCompleted)
        assertTrue(result.await().isSuccess)
        assertTrue(notifications.allNotifications.isEmpty())

        listed = listOf(request(2))
        assertTrue(sut(WAKE).isSuccess)
        assertEquals(setOf(request(2).key), notifiedRequests.load(ALICE))
        verifyBlocking(walletService, never()) { openForWake() }
    }

    @Test
    fun `a wake of an open wallet asks what an allowance pays once it has the requests`() = test {
        val wallet = mock<NativeWallet>()
        openWallet = wallet
        listed = listOf(request(1), request(2))
        val tried = setOf(request(2).key)
        whenever(requests.triedRequests()).thenReturn(tried)
        val read = PaykitWakeRead(listed, listed.map { it.key }.toSet(), hasAll = true)
        whenever(walletService.unpaidOnWake(wallet, read, tried))
            .thenReturn(read.copy(requests = listOf(request(1).copy(awaitsAutomaticPayment = true), request(2))))

        assertTrue(sut(WAKE).isSuccess)

        assertEquals(tried, notifiedRequests.load(ALICE))
    }

    @Test
    fun `a wake caught by background shutdown tells a fresh offer once in the same check`() = test {
        openWallet = mock()
        val offer = subscription("a")
        whenever(walletService.currentSignIn).thenReturn(7L)
        whenever(walletService.readAfterShutdown(any(), eq(7L), any())).doSuspendableAnswer {
            if (it.getArgument<suspend () -> Boolean>(2)()) found() else null
        }
        whenever(requests.receivedRead(any())).thenAnswer {
            openWallet = null
            listed = emptyList()
            offers = listOf(offer)
            throw WalletException.Closed()
        }

        assertTrue(sut(WAKE).isSuccess)
        verify(walletService).readAfterShutdown(any(), eq(7L), any())
        assertEquals(offer.key, tapped(notifications.allNotifications.single()))
        assertEquals(setOf(offer.key), notifiedRequests.load(ALICE))

        notificationManager.cancelAll()
        assertTrue(check()(WAKE).isSuccess)
        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun `a fresh read after shutdown removes new alerts for settled or now covered requests`() = test {
        openWallet = mock()
        listed = listOf(request(1), request(2))
        whenever(walletService.currentSignIn).thenReturn(7L)
        whenever(walletService.offersOnWake(any())).doSuspendableAnswer {
            assertEquals(listed.map { it.key }.toSet(), notifications.allNotifications.map(::tapped).toSet())
            openWallet = null
            listed = listOf(request(2))
            throw WalletException.Closed()
        }
        whenever(walletService.readAfterShutdown(any(), eq(7L), any())).doSuspendableAnswer {
            if (it.getArgument<suspend () -> Boolean>(2)()) {
                found().copy(requests = listOf(request(2).copy(awaitsAutomaticPayment = true)))
            } else {
                null
            }
        }

        assertTrue(sut(WAKE).isSuccess)
        verify(walletService).readAfterShutdown(any(), eq(7L), any())
        assertTrue(notifications.allNotifications.isEmpty())
        assertEquals(setOf(request(2).key), notifiedRequests.load(ALICE))
    }

    @Test
    fun `uncertain coverage after shutdown keeps existing alerts without repeating dismissed ones`() = test {
        openWallet = mock()
        val waiting = request(1)
        val dismissed = request(2)
        val covered = request(3)
        val shown = request(4)
        listed = listOf(waiting, dismissed, covered, shown)
        whenever(walletService.currentSignIn).thenReturn(7L)
        whenever(walletService.offersOnWake(any())).doSuspendableAnswer {
            assertEquals(4, notifications.size())
            val alert = notificationManager.activeNotifications.single { tapped(it.notification) == dismissed.key }
            notificationManager.cancel(alert.tag, alert.id)
            shownRequests.save(ALICE, setOf(shown.key))
            openWallet = null
            unsure = setOf(waiting.key, dismissed.key, shown.key)
            throw WalletException.Closed()
        }
        whenever(walletService.readAfterShutdown(any(), eq(7L), any())).doSuspendableAnswer {
            if (it.getArgument<suspend () -> Boolean>(2)()) {
                val read = found()
                read.copy(requests = read.requests.map { it.copy(awaitsAutomaticPayment = true) })
            } else {
                null
            }
        }

        assertTrue(sut(WAKE).isFailure)
        assertEquals(setOf(waiting.key, shown.key), notifications.allNotifications.map(::tapped).toSet())
        assertEquals(listed.map { it.key }.toSet(), notifiedRequests.load(ALICE))
        notificationManager.cancelAll()
        unsure = emptySet()
        assertTrue(check()(WAKE).isSuccess)
        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun `a wake caught by sign-out never opens the next wallet even under the same identity`() = test {
        openWallet = mock()
        var session = 7L
        whenever(walletService.currentSignIn).thenAnswer { session }
        whenever(requests.receivedRead(any())).thenAnswer {
            session++
            openWallet = null
            alerts.clear()
            throw WalletException.Closed()
        }

        sut(WAKE)

        verify(walletService, never()).readAfterShutdown(any(), any(), any())
        verify(walletService, never()).openForWake()
        assertTrue(notifications.allNotifications.isEmpty())
        assertTrue(notifiedRequests.load(ALICE).isEmpty())
    }

    @Test
    fun `a wake caught by shutdown leaves a locked app to the scheduler`() = test {
        openWallet = mock()
        whenever(walletService.currentSignIn).thenReturn(7L)
        whenever(requests.receivedRead(any())).thenAnswer {
            settings.value = settings.value.copy(isPinEnabled = true)
            openWallet = null
            throw WalletException.Closed()
        }

        var allowed: Boolean? = null
        whenever(walletService.readAfterShutdown(any(), eq(7L), any())).doSuspendableAnswer {
            allowed = it.getArgument<suspend () -> Boolean>(2)()
            null
        }

        assertTrue(sut(WAKE).isFailure)

        assertEquals(false, allowed)
        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun `a phone locked after an early read is told once by the next check`() = test {
        openWallet = mock()
        val offer = subscription("c")
        whenever(walletService.currentSignIn).thenReturn(7L)
        whenever(walletService.readAfterShutdown(any(), eq(7L), any())).doSuspendableAnswer {
            settings.value = settings.value.copy(isPinEnabled = true)
            found().copy(isEarly = true)
        }
        whenever(requests.receivedRead(any())).thenAnswer {
            openWallet = null
            listed = emptyList()
            offers = listOf(offer)
            throw WalletException.Closed()
        }

        assertTrue(sut(WAKE).isFailure)

        assertTrue(notifications.allNotifications.isEmpty())
        assertTrue(notifiedRequests.load(ALICE).isEmpty())

        assertTrue(sut(WAKE).isSuccess)

        verify(walletService).openForWake()
        assertEquals(offer.key, tapped(notifications.allNotifications.single()))
        assertEquals(setOf(offer.key), notifiedRequests.load(ALICE))
    }

    @Test
    fun `a phone locked via KeyguardManager after an early read is told once by the next check`() = test {
        openWallet = mock()
        val offer = subscription("d")
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        whenever(walletService.currentSignIn).thenReturn(7L)
        whenever(walletService.readAfterShutdown(any(), eq(7L), any())).doSuspendableAnswer {
            keyguard.setKeyguardLocked(true)
            found().copy(isEarly = true)
        }
        whenever(requests.receivedRead(any())).thenAnswer {
            openWallet = null
            listed = emptyList()
            offers = listOf(offer)
            throw WalletException.Closed()
        }

        assertTrue(sut(WAKE).isFailure)
        assertTrue(notifications.allNotifications.isEmpty())
        assertTrue(notifiedRequests.load(ALICE).isEmpty())

        assertTrue(sut(WAKE).isSuccess)
        verify(walletService).openForWake()
        assertEquals(offer.key, tapped(notifications.allNotifications.single()))
        assertEquals(setOf(offer.key), notifiedRequests.load(ALICE))
    }

    @Test
    fun `a screen lock while canOpen waits stops an early read after shutdown`() = test {
        openWallet = mock()
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        whenever(walletService.currentSignIn).thenReturn(7L)
        var lockOnCanOpen = false
        whenever(walletService.canOpen()).doSuspendableAnswer {
            if (lockOnCanOpen) keyguard.setKeyguardLocked(true)
            true
        }
        whenever(requests.receivedRead(any())).thenAnswer {
            openWallet = null
            throw WalletException.Closed()
        }
        var allowed: Boolean? = null
        whenever(walletService.readAfterShutdown(any(), eq(7L), any())).doSuspendableAnswer {
            lockOnCanOpen = true
            allowed = it.getArgument<suspend () -> Boolean>(2)()
            null
        }

        assertTrue(sut(WAKE).isFailure)
        assertEquals(false, allowed)
        assertTrue(notifications.allNotifications.isEmpty())
        assertTrue(notifiedRequests.load(ALICE).isEmpty())
    }

    @Test
    fun `an activity starting during the final PIN read of an early check notifies nothing`() = test {
        openWallet = mock()
        val offer = subscription("e")
        val screen = CurrentActivity()
        App.currentActivity = screen
        val activity = mock<Activity>()
        var readCount = 0
        var startActivityOnNextSettingsRead = false
        whenever(settingsStore.data).thenReturn(
            flow {
                readCount++
                if (startActivityOnNextSettingsRead && readCount >= 3) {
                    startActivityOnNextSettingsRead = false
                    screen.onActivityStarted(activity)
                }
                emit(settings.value)
            },
        )
        whenever(walletService.currentSignIn).thenReturn(7L)
        whenever(walletService.readAfterShutdown(any(), eq(7L), any())).doSuspendableAnswer {
            startActivityOnNextSettingsRead = true
            found().copy(isEarly = true)
        }
        whenever(requests.receivedRead(any())).thenAnswer {
            openWallet = null
            listed = emptyList()
            offers = listOf(offer)
            throw WalletException.Closed()
        }

        assertTrue(sut(WAKE).isSuccess)
        assertEquals(3, readCount)
        assertTrue(notifications.allNotifications.isEmpty())
        assertTrue(notifiedRequests.load(ALICE).isEmpty())
    }

    @Test
    fun `a wake caught by shutdown recovers from closed error, changed wallet, and locked close`() = test {
        val offer = subscription("b")
        whenever(walletService.currentSignIn).thenReturn(7L)
        whenever(walletService.readAfterShutdown(anyOrNull(), eq(7L), any())).doSuspendableAnswer {
            if (it.getArgument<suspend () -> Boolean>(2)()) found() else null
        }

        var onReceivedRead: () -> PaykitReceivedRead = {
            openWallet = null
            listed = emptyList()
            offers = listOf(offer)
            throw PaykitWalletClosedError()
        }
        whenever(requests.receivedRead(any())).thenAnswer { onReceivedRead() }

        // 1. receivedRead throws PaykitWalletClosedError once shutdown nulls nativeWallet.
        openWallet = mock()
        assertTrue(sut(WAKE).isSuccess)
        assertEquals(offer.key, tapped(notifications.allNotifications.single()))

        // 2. readOpen finishes after nativeWallet was nulled and throws IllegalStateException.
        notificationManager.cancelAll()
        notifiedRequests.save(ALICE, emptySet())
        openWallet = mock()
        onReceivedRead = {
            openWallet = null
            PaykitReceivedRead(emptyList(), hasAll = true)
        }
        assertTrue(sut(WAKE).isSuccess)
        assertEquals(offer.key, tapped(notifications.allNotifications.single()))

        // 3. nativeWallet is already null while shutdown still holds mutex, so openForWake returns null.
        notificationManager.cancelAll()
        notifiedRequests.save(ALICE, emptySet())
        openWallet = null
        whenever(walletService.isClosingForBackground).thenReturn(true)
        whenever(walletService.openForWake()).thenReturn(null)
        assertTrue(sut(WAKE).isSuccess)
        verify(walletService).readAfterShutdown(eq(null), eq(7L), any())
        assertEquals(offer.key, tapped(notifications.allNotifications.single()))

        // 4. An ordinary openForWake failure without an in-flight shutdown does not retry readAfterShutdown.
        notificationManager.cancelAll()
        notifiedRequests.save(ALICE, emptySet())
        whenever(walletService.isClosingForBackground).thenReturn(false)
        assertTrue(sut(WAKE).isFailure)
        verify(walletService, times(1)).readAfterShutdown(eq(null), eq(7L), any())
    }

    @Test
    fun `a wake of an open wallet that gets no new read fails and leaves the notifications alone`() = test {
        assertTrue(sut(0).isSuccess)
        openWallet = mock()
        listed = emptyList()
        whenever(walletService.awaitWakeRead()).doSuspendableAnswer { awaitCancellation() }
        val result = async { sut(WAKE) }
        advanceTimeBy(PaykitWakeRead.TIMEOUT - 1.seconds)
        assertFalse(result.isCompleted)
        advanceTimeBy(2.seconds)

        assertTrue(result.await().isFailure)
        assertEquals(1, notifications.size())
        assertEquals(setOf(request(1).key), notifiedRequests.load(ALICE))
    }

    @Test
    fun `a checked request is posted and remembered before a slow offer read, even when that read times out`() = test {
        openWallet = mock()
        var postedAtOfferStartMs: Long? = null
        whenever(walletService.offersOnWake(any())).doSuspendableAnswer {
            val key = listed.single().key
            if (key in notifications.allNotifications.map(::tapped) && key in notifiedRequests.load(ALICE)) {
                postedAtOfferStartMs = testScheduler.currentTime
            }
            awaitCancellation()
        }
        for ((seed, readTakes) in listOf(1 to 0.seconds, 2 to PaykitWakeRead.TIMEOUT - 1.seconds)) {
            whenever(walletService.awaitWakeRead()).doSuspendableAnswer { delay(readTakes) }
            listed = listOf(request(seed))
            val startedAtMs = testScheduler.currentTime

            assertTrue(sut(WAKE).isFailure)
            assertEquals(startedAtMs + readTakes.inWholeMilliseconds, postedAtOfferStartMs)

            // The offer read still has its own time and leaves the check open for another try.
            val takes = readTakes + PaykitWakeRead.REST_TIMEOUT * 3
            assertEquals(takes, (testScheduler.currentTime - startedAtMs).milliseconds)
            assertTrue(request(seed).key in notifications.allNotifications.map(::tapped))
            assertTrue(request(seed).key in notifiedRequests.load(ALICE))
        }
    }

    @Test
    fun `a wake cancelled during offers tells them on retry and withdraws requests now covered`() = test {
        openWallet = mock()
        val dismissed = request(1)
        val covered = request(2)
        val uncertain = request(3)
        listed = listOf(dismissed, covered, uncertain)
        val offer = subscription("a")
        offers = listOf(offer)
        val waiting = CompletableDeferred<Unit>()
        whenever(walletService.offersOnWake(any())).doSuspendableAnswer {
            waiting.await()
            foundOffers()
        }
        val result = launch { sut(WAKE) }
        runCurrent()
        assertEquals(listed.map { it.key }.toSet(), notifications.allNotifications.map(::tapped).toSet())
        val alert = notificationManager.activeNotifications.single { tapped(it.notification) == dismissed.key }
        notificationManager.cancel(alert.tag, alert.id)
        result.cancel()
        result.join()

        waiting.complete(Unit)
        listed = listOf(dismissed, covered.copy(awaitsAutomaticPayment = true), uncertain)
        unsure = setOf(dismissed.key, uncertain.key)
        repeat(3) {
            assertTrue(check()(WAKE).isFailure)
            assertEquals(setOf(offer.key, uncertain.key), notifications.allNotifications.map(::tapped).toSet())
            assertEquals(setOf(dismissed.key, covered.key, uncertain.key, offer.key), notifiedRequests.load(ALICE))
        }

        notificationManager.cancelAll()
        unsure = emptySet()
        assertTrue(check()(WAKE).isSuccess)
        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun `a failed request save is made before the offers are read, so a cancelled check repeats no alert`() = test {
        openWallet = mock()
        var writes = 0
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer {
            writes++
            if (writes == 1) error("save failed")
            stored[it.getArgument(0)] = it.getArgument(1)
        }
        val waiting = CompletableDeferred<Unit>()
        whenever(walletService.offersOnWake(any())).doSuspendableAnswer {
            waiting.await()
            foundOffers()
        }
        val result = launch { sut(WAKE) }
        runCurrent()
        assertEquals(request(1).key, tapped(notifications.allNotifications.single()))
        notificationManager.cancelAll()
        result.cancel()
        result.join()

        waiting.complete(Unit)
        assertTrue(check()(WAKE).isSuccess)
        assertTrue(notifications.allNotifications.isEmpty())
        assertEquals(setOf(request(1).key), notifiedRequests.load(ALICE))
    }

    @Test
    fun `a failed request save is retried after reading offers without posting again`() = test {
        openWallet = mock()
        var writes = 0
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer {
            writes++
            if (writes <= 2) error("save failed")
            stored[it.getArgument(0)] = it.getArgument(1)
        }
        whenever(walletService.offersOnWake(any())).doSuspendableAnswer {
            assertEquals(request(1).key, tapped(notifications.allNotifications.single()))
            notificationManager.cancelAll()
            foundOffers()
        }

        assertTrue(sut(WAKE).isSuccess)
        assertEquals(3, writes)
        assertEquals(setOf(request(1).key), notifiedRequests.load(ALICE))
        assertTrue(notifications.allNotifications.isEmpty())
        openWallet = null
        assertTrue(check()(WAKE).isSuccess)
        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun `allowances that take too long after a slow read cost no request or offer its notification`() = test {
        openWallet = mock()
        offers = listOf(subscription("a"))
        whenever(walletService.awaitWakeRead()).doSuspendableAnswer { delay(PaykitWakeRead.TIMEOUT - 4.seconds) }
        whenever(walletService.unpaidOnWake(any(), any(), any())).doSuspendableAnswer {
            delay(PaykitWakeRead.REST_TIMEOUT)
            it.getArgument<PaykitWakeRead>(1)
        }

        assertTrue(sut(WAKE).isSuccess)

        assertEquals(setOf(request(1).key, subscription("a").key), notifiedRequests.load(ALICE))
    }

    @Test
    fun `while another phone goes on with the wallet a wake ends at once and leaves the notifications alone`() = test {
        assertTrue(sut(0).isSuccess)
        openWallet = mock()
        listed = emptyList()
        whenever(requests.isWalletPaused).thenReturn(true)
        whenever(walletService.awaitWakeRead()).doSuspendableAnswer { awaitCancellation() }

        val result = async { sut(WAKE) }
        runCurrent()

        assertTrue(result.isCompleted)
        assertTrue(result.await().isSuccess)
        assertEquals(1, notifications.size())
    }

    @Test
    fun `a wake that finds another phone going on with the wallet isn't tried again`() = test {
        var isPaused = false
        whenever(requests.isWalletPaused).thenAnswer { isPaused }
        whenever(walletService.openForWake()).thenAnswer {
            isPaused = true
            null
        }
        whenever(walletService.awaitWakeRead()).doSuspendableAnswer {
            isPaused = true
            awaitCancellation()
        }
        for (wallet in listOf(null, mock<NativeWallet>())) {
            isPaused = false
            openWallet = wallet

            assertTrue(sut(WAKE).isSuccess)
            assertTrue(notifications.allNotifications.isEmpty())
        }
    }

    @Test
    fun `the notification of a request goes by itself once the request expires`() = test {
        val leftMs = 1.hours.inWholeMilliseconds
        listed = listOf(request(1).copy(expiresAtMs = nowMillis() + leftMs), request(2))

        sut(WAKE)

        val timeouts = notifications.allNotifications.map { it.timeoutAfter }.sorted()
        assertEquals(0L, timeouts.first())
        assertTrue(timeouts.last() in 1..leftMs)
    }

    @Test
    fun `what expires while the rest is read notifies nothing`() = test {
        listed = listOf(request(1).copy(expiresAtMs = nowMillis()))
        offers = listOf(subscription("a").copy(expiresAt = Clock.System.now()))

        assertTrue(sut(WAKE).isSuccess)

        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun `on screen nothing notifies, also when the app came there during the check`() = test {
        val screen = CurrentActivity()
        App.currentActivity = screen
        val activity = mock<Activity>()
        screen.onActivityStarted(activity)
        assertTrue(sut(WAKE).isSuccess)
        verifyBlocking(walletService, never()) { openForWake() }

        screen.onActivityStopped(activity)
        whenever(walletService.openForWake()).thenAnswer {
            screen.onActivityStarted(activity)
            found()
        }
        assertTrue(sut(WAKE).isSuccess)
        assertTrue(notifications.allNotifications.isEmpty())
        assertTrue(notifiedRequests.load(ALICE).isEmpty())
    }

    @Test
    fun `an identity that left during the check notifies nothing`() = test {
        whenever(walletService.openForWake()).thenAnswer {
            publicKey.value = BOB
            found()
        }

        assertTrue(sut(WAKE).isSuccess)

        assertTrue(notifications.allNotifications.isEmpty())
        assertTrue(stored.isEmpty())
    }

    @Test
    fun `a sign-out before the first open wallet alert skips the remaining reads and posts`() = test {
        openWallet = mock()
        whenever(requests.receivedRead(any())).thenAnswer {
            alerts.clear()
            PaykitReceivedRead(listed, hasAllRequests)
        }

        assertTrue(sut(WAKE).isSuccess)
        verify(walletService, never()).offersOnWake(any())
        assertTrue(notifications.allNotifications.isEmpty())
        assertTrue(stored.isEmpty())
    }

    @Test
    fun `a sign-out during a closed read drops its alerts even after signing in with the same key`() = test {
        whenever(walletService.openForWake()).thenAnswer {
            alerts.clear()
            found()
        }

        assertTrue(sut(WAKE).isSuccess)
        assertTrue(notifications.allNotifications.isEmpty())
        assertTrue(stored.isEmpty())
    }

    @Test
    fun `a wipe waits for no feed, and the check under way notifies and saves nothing after it`() = test {
        val read = CompletableDeferred<Unit>()
        whenever(walletService.openForWake()).doSuspendableAnswer {
            read.await()
            found()
        }
        val result = async { sut(WAKE) }
        runCurrent()

        val wipe = launch { sut.resetForWipe() }
        runCurrent()
        assertTrue(wipe.isCompleted)
        read.complete(Unit)

        assertTrue(result.await().isSuccess)
        assertTrue(notifications.allNotifications.isEmpty())
        assertTrue(stored.isEmpty())
    }

    @Test
    fun `a wipe waits until a check has saved what it notified`() = test {
        val saving = CompletableDeferred<Unit>()
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer { saving.await() }
        val result = async { sut(WAKE) }
        runCurrent()

        val wipe = launch { sut.resetForWipe() }
        runCurrent()
        assertFalse(wipe.isCompleted)
        saving.complete(Unit)
        result.await()
        runCurrent()

        assertTrue(wipe.isCompleted)
    }

    @Test
    fun `a wake from before the last good check reads nothing again, a later one does`() = test {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        val first = SystemClock.elapsedRealtime()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        sut(first)

        assertTrue(sut(first).isSuccess)
        verifyBlocking(walletService) { openForWake() }

        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        sut(SystemClock.elapsedRealtime())
        verifyBlocking(walletService, times(2)) { openForWake() }
    }

    @Test
    fun `a cancelled check is not taken for a failed one`() = test {
        whenever(walletService.openForWake()).doSuspendableAnswer { awaitCancellation() }
        var result: Result<Unit>? = null
        val check = launch { result = sut(WAKE) }
        runCurrent()

        check.cancel()
        check.join()

        assertEquals(null, result)
    }

    @Test
    fun `a push queues one expedited check behind those that wait, once there is a network`() {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        val workManager = mock<WorkManager>()

        PaykitRequestCheckWorker.enqueue(workManager)

        val work = argumentCaptor<OneTimeWorkRequest>()
        verify(workManager).enqueueUniqueWork(
            eq(PaykitRequestCheckWorker.WORK_NAME),
            eq(ExistingWorkPolicy.APPEND_OR_REPLACE),
            work.capture(),
        )
        val spec = work.firstValue.workSpec
        assertTrue(spec.expedited)
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertEquals(
            SystemClock.elapsedRealtime(),
            spec.input.getLong(PaykitRequestCheckWorker.KEY_WOKEN_AT, 0),
        )
    }

    @Test
    fun `a failed check runs three times, then lets the ones behind it run`() = test {
        val check = mock<PaykitRequestCheck>()
        whenever(check.invoke(7)).thenReturn(Result.failure(IllegalStateException("closed")))

        assertEquals(ListenableWorker.Result.retry(), worker(check, runs = 0).doWork())
        assertEquals(ListenableWorker.Result.retry(), worker(check, runs = 1).doWork())
        assertEquals(ListenableWorker.Result.success(), worker(check, runs = 2).doWork())
    }

    @Test
    fun `only the relay's wake checks for requests`() {
        assertTrue(isPaykitWake(mapOf("type" to "wake", "v" to "1")))
        assertFalse(isPaykitWake(mapOf("type" to "wake")))
        assertFalse(isPaykitWake(mapOf("type" to "wake", "v" to "2")))
        assertFalse(isPaykitWake(mapOf("wake" to "envelope")))
        assertFalse(isPaykitWake(emptyMap()))
        assertNotEquals(requestNotificationId("a"), requestNotificationId("b"))
    }

    @Test
    fun `insufficient balance notification is informational only and does not replace other alerts`() = test {
        val req = request(9)
        listed = listOf(req)
        assertTrue(sut(WAKE).isSuccess)
        context.pushNotification("Payment Sent", "Paid", tag = PaykitRequestNotifications.IDENTITY_TAG)

        val posted = alerts.postInsufficientBalance(req.key, expiresAtMs = null) { true }

        assertTrue(posted)
        assertEquals(setOf(req.key), alerts.postedInsufficientBalance())
        assertEquals(setOf(req.key), alerts.posted())
        val active = notificationManager.activeNotifications
        val info = active.single { it.tag == "paykit_insufficient_balance:${req.key}" }
        assertEquals("Insufficient balance", info.notification.title)
        assertEquals("A payment request is waiting for funds.", info.notification.text)
        assertNull(shadowOf(info.notification.contentIntent).savedIntent.getStringExtra(EXTRA_PAYKIT_PAYMENT))
        assertEquals(3, active.size)

        alerts.removeInsufficientBalance(setOf(req.key))
        assertTrue(alerts.postedInsufficientBalance().isEmpty())
        assertEquals(setOf(req.key), alerts.posted())
    }

    @Test
    fun `insufficient balance notification skips signed-out and expired requests and clears on sign-out`() = test {
        val req = request(10)
        assertFalse(alerts.postInsufficientBalance(req.key, expiresAtMs = null) { false })
        assertFalse(alerts.postInsufficientBalance(req.key, expiresAtMs = System.currentTimeMillis() - 1_000L) { true })
        assertTrue(alerts.postedInsufficientBalance().isEmpty())

        assertTrue(alerts.postInsufficientBalance(req.key, expiresAtMs = System.currentTimeMillis() + 60_000L) { true })
        assertEquals(setOf(req.key), alerts.postedInsufficientBalance())

        alerts.clear()
        assertTrue(alerts.postedInsufficientBalance().isEmpty())
    }

    @Test
    fun `only definite exclusions end balance notices when a request is held or contradictory`() {
        val open = request(1)
        val held = open.copy(status = PaykitIncomingRequest.Status.HELD)
        val divergent = open.copy(status = PaykitIncomingRequest.Status.UNAVAILABLE, isContradictory = true)
        assertTrue(held.endsBalanceNotice)
        assertTrue(divergent.endsBalanceNotice)
        assertTrue(open.copy(manualOnly = true).endsBalanceNotice)
        assertFalse(held.copy(isUnread = true).endsBalanceNotice)
        assertFalse(divergent.copy(mayBeBehind = true).endsBalanceNotice)
        assertFalse(divergent.copy(isContradictory = false).endsBalanceNotice)
        assertFalse(open.copy(status = PaykitIncomingRequest.Status.MAY_BE_PAID, manualOnly = true).endsBalanceNotice)
    }

    @Test
    fun `an open wallet wake clears a blocked notice but keeps a missing one on a partial read`() = test {
        openWallet = mock()
        hasAllRequests = false
        val blocked = setOf(request(11).key)
        val missing = setOf(request(12).key)
        val read = PaykitReceivedRead(emptyList(), hasAll = false, listed = blocked, blocked = blocked)
        whenever(requests.receivedRead()).thenReturn(read)
        (blocked + missing).forEach { key ->
            assertTrue(alerts.postInsufficientBalance(key, expiresAtMs = null) { true })
        }

        assertTrue(sut(WAKE).isFailure)
        assertEquals(missing, alerts.postedInsufficientBalance())
    }

    @Test
    fun `repeated cold wakes do not infer insufficient balance, preserve open notice, and clear resolved notice`() =
        test {
            val covered = request(11).copy(awaitsAutomaticPayment = true)
            listed = listOf(covered)

            assertTrue(sut(WAKE).isSuccess)
            assertTrue(alerts.postedInsufficientBalance().isEmpty())

            // Even an unsure wake leaves insufficient-balance notices uninferred.
            val maybeCovered = request(12)
            listed = listOf(covered, maybeCovered)
            unsure = setOf(maybeCovered.key)
            assertTrue(sut(WAKE).isFailure)
            assertTrue(alerts.postedInsufficientBalance().isEmpty())
            unsure = emptySet()
            listed = listOf(covered)

            assertTrue(alerts.postInsufficientBalance(covered.key, expiresAtMs = null) { true })
            assertTrue(sut(WAKE).isSuccess)
            assertEquals(setOf(covered.key), alerts.postedInsufficientBalance())

            listed = listOf(covered.copy(status = PaykitIncomingRequest.Status.BEING_PAID))
            assertTrue(sut(WAKE).isSuccess)
            assertEquals(setOf(covered.key), alerts.postedInsufficientBalance())
            val unread = covered.copy(isUnread = true)
            alerts.removeSettledInsufficientBalance(setOf(covered.key), listOf(unread))
            assertEquals(setOf(covered.key), alerts.postedInsufficientBalance())
            val filtered = PaykitWakeRead(emptyList(), listed = setOf(covered.key), hasAll = true)
            assertTrue(filtered.settledBalanceNotices(setOf(covered.key)).isEmpty())

            listed = listOf(covered.copy(status = PaykitIncomingRequest.Status.PAID))
            assertTrue(sut(WAKE).isSuccess)
            assertTrue(alerts.postedInsufficientBalance().isEmpty())
        }

    private fun worker(check: PaykitRequestCheck, runs: Int) = PaykitRequestCheckWorker(
        appContext = context,
        params = mock<WorkerParameters> {
            on { inputData } doReturn workDataOf(PaykitRequestCheckWorker.KEY_WOKEN_AT to 7L)
            on { runAttemptCount } doReturn runs
        },
        checkRequests = check,
    )

    private val Notification.title get() = extras.getString(Notification.EXTRA_TITLE)
    private val Notification.text get() = extras.getString(Notification.EXTRA_TEXT)

    private fun found() = unpaid(
        PaykitWakeRead(
            requests = listed.filter { it.payee == BOB },
            listed = listed.filterNot { it.isUnread }.map { it.key }.toSet(),
            hasAll = hasAllRequests,
            offers = foundOffers(),
        ),
    )

    private fun unpaid(read: PaykitWakeRead) = read.copy(
        requests = read.requests.map { if (it.key in unsure) it.copy(awaitsAutomaticPayment = true) else it },
        mayBeCovered = read.requests.map { it.key }.intersect(unsure),
    )

    private fun foundOffers() = offers?.let { waiting ->
        fun list(kind: PaykitOffer.Kind, isWhole: Boolean) = PaykitOfferList(
            kind = kind,
            waiting = waiting.filter { it.kind == kind },
            listed = (waiting + heldBack + over).map { it.key }.toSet(),
            isWhole = isWhole,
        )
        PaykitWakeOffers(
            subscriptions = list(PaykitOffer.Kind.SUBSCRIPTION, isWhole = hasAllOffers),
            allowances = list(PaykitOffer.Kind.ALLOWANCE, isWhole).takeIf { areAllowancesOn.value },
            open = (waiting + heldBack).map { it.key }.toSet(),
            hasAll = hasAllOffers,
        )
    }

    private fun request(seed: Int) = PaykitIncomingRequest(
        id = RequestId(ByteArray(32), ByteArray(32) { seed.toByte() }),
        payee = BOB,
        amount = Amount("btc", "0.0001"),
        note = "",
        createdAtMs = 0L,
        expiresAtMs = null,
        status = PaykitIncomingRequest.Status.PAYABLE,
        manualOnly = false,
    )
}
