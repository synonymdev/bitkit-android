package to.bitkit.repositories

import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.PubkyStore
import to.bitkit.data.PubkyStoreData
import to.bitkit.data.SettingsStore
import to.bitkit.models.PaykitPaymentRequestTarget
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.PubkyFileNotFoundError
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class PaykitRequestTargetsRepoTest : BaseUnitTest() {
    companion object {
        private const val ANNA = "3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val BEN = "8pinxxgqs41n4aididenw5apqp1urfmzdztr8jt4abrkdn435ewo"
        private const val CARL = "o1gg96ewuojmopcjbz8895478wdtxtzzuxnfjjz8o8e77csa1ngo"
        private val CONNECTED = signed("""{"v":1,"apps":[{"app_id":"bitkit","cert":"00"}]}""")
        private val NOT_CONNECTED = signed("""{"v":1,"apps":[]}""")
        private val NONE = PaykitPaymentRequestTargets(emptyList(), PaykitPaymentRequestTargetsStatus.Loaded)

        private fun signed(body: String): String {
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(body.encodeToByteArray())
            return """{"body":"$encoded","sig":"00"}"""
        }
    }

    private val publicKey = MutableStateFlow<String?>("pubky$ANNA")
    private val contacts = MutableStateFlow(emptyList<PubkyProfile>())
    private val loadVersion = MutableStateFlow(1L)
    private val isLoading = MutableStateFlow(false)
    private val pubkyRepo = mock<PubkyRepo> {
        on { publicKey } doReturn publicKey
        on { contacts } doReturn contacts
        on { contactsLoadVersion } doReturn loadVersion
        on { isLoadingContacts } doReturn isLoading
    }
    private var contactSave = 1L
    private var signIn = PubkySignIn("pubky$ANNA", generation = 1L)
    private var stored = PubkyStoreData()
    private val pubkyStore = mock<PubkyStore>()
    private val pubkyService = mock<PubkyService>()
    private val isPaykitSwitchOn = MutableStateFlow(true)
    private val settingsStore = mock<SettingsStore> { on { isPaykitSwitchOn } doReturn isPaykitSwitchOn }
    private val startsInProgress = MutableStateFlow(0)
    private val mayOpenLater = MutableStateFlow(false)
    private val walletService = mock<PaykitWalletService> {
        on { startsInProgress } doReturn startsInProgress
        on { mayOpenLater } doReturn mayOpenLater
    }

    @Before
    fun setUp() {
        whenever { pubkyRepo.hasIdentity() }.thenReturn(true)
        whenever(pubkyRepo.currentSignIn()).thenAnswer { signIn }
        whenever(pubkyRepo.isCurrent(any())).thenAnswer { it.getArgument<PubkySignIn>(0) == signIn }
        whenever(pubkyStore.data).thenAnswer { flowOf(stored) }
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored)
        }
        whenever(pubkyRepo.contactSave(any())).thenAnswer { call ->
            contactSave.takeIf { contacts.value.any { it.publicKey == call.getArgument<String>(0) } }
        }
    }

    private fun createSut(arePaymentsAvailable: Boolean = true) = PaykitRequestTargetsRepo(
        pubkyRepo = pubkyRepo,
        pubkyService = pubkyService,
        pubkyStore = pubkyStore,
        settingsStore = settingsStore,
        walletService = walletService,
        ioDispatcher = testDispatcher,
        arePaymentsAvailable = arePaymentsAvailable,
    )

    private fun save(vararg keys: String) = contacts.update { keys.map { PubkyProfile.placeholder("pubky$it") } }

    private suspend fun apps(key: String, json: String) =
        whenever(pubkyService.fetchFile(eq("pubky://$key/pub/pubky-dispatch/v1/identity.json"), any()))
            .thenReturn(json.encodeToByteArray())

    private suspend fun noAnswer(key: String) =
        whenever(pubkyService.fetchFile(eq("pubky://$key/pub/pubky-dispatch/v1/identity.json"), any()))
            .doSuspendableAnswer { CompletableDeferred<ByteArray>().await() }

    private suspend fun verifyLookUps(key: String, count: Int) = verify(pubkyService, times(count))
        .fetchFile(eq("pubky://$key/pub/pubky-dispatch/v1/identity.json"), any())

    private fun remember(vararg keys: String, owner: String = ANNA) {
        val identity = checkNotNull(PubkyPublicKeyFormat.canonicalized("pubky$owner"))
        stored = PubkyStoreData(contactsWithApp = mapOf(identity to keys.map { "pubky$it" }.toSet()))
    }

    private fun loading(vararg keys: String) =
        PaykitPaymentRequestTargets(targets(*keys), PaykitPaymentRequestTargetsStatus.Loading)

    private fun loaded(vararg keys: String) =
        PaykitPaymentRequestTargets(targets(*keys), PaykitPaymentRequestTargetsStatus.Loaded)

    private fun targets(vararg keys: String) = keys.map { PaykitPaymentRequestTarget("pubky$it") }

    private suspend fun settled(sut: PaykitRequestTargetsRepo) =
        sut.targets.first { it.status != PaykitPaymentRequestTargetsStatus.Loading }

    // The list once every check of it is through.
    private suspend fun Flow<PaykitPaymentRequestTargets>.settledForGood(): PaykitPaymentRequestTargets? {
        var last: PaykitPaymentRequestTargets? = null
        withTimeoutOrNull(1.minutes) { collect { last = it } }
        return last
    }

    @Test
    fun `offers the contacts with a connected app, and leaves out the ones without`() = test {
        save(ANNA, BEN, CARL)
        apps(ANNA, CONNECTED)
        apps(BEN, NOT_CONNECTED)
        whenever(pubkyService.fetchFile(eq("pubky://$CARL/pub/pubky-dispatch/v1/identity.json"), any()))
            .doSuspendableAnswer { throw PubkyFileNotFoundError() }

        val result = settled(createSut())

        assertEquals(PaykitPaymentRequestTargets(targets(ANNA), PaykitPaymentRequestTargetsStatus.Loaded), result)
    }

    @Test
    fun `offers a contact whose apps can't be read`() = test {
        save(ANNA, BEN)
        whenever(pubkyService.fetchFile(eq("pubky://$ANNA/pub/pubky-dispatch/v1/identity.json"), any()))
            .doSuspendableAnswer { throw AppError("offline") }

        listOf("not json", signed("not json"), signed("""{"v":1}"""), """{"apps":[]}""").forEach {
            apps(BEN, it)
            assertEquals(targets(ANNA, BEN), settled(createSut()).targets, it)
        }
    }

    @Test
    fun `offers a contact whose homeserver doesn't answer in time`() = test {
        save(ANNA)
        whenever(pubkyService.fetchFile(any(), any())).doSuspendableAnswer { CompletableDeferred<ByteArray>().await() }

        assertEquals(targets(ANNA), settled(createSut()).targets)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `gives the checks of a list five seconds together, and offers the contacts not checked by then`() = test {
        val silent = "abcdefghijkm".map { ANNA.dropLast(1) + it }
        save(BEN, *silent.toTypedArray())
        whenever(pubkyService.fetchFile(any(), any())).doSuspendableAnswer {
            if (BEN !in it.getArgument<String>(0)) CompletableDeferred<ByteArray>().await()
            NOT_CONNECTED.encodeToByteArray()
        }

        val result = settled(createSut())

        assertEquals(targets(*silent.toTypedArray()), result.targets)
        assertEquals(PaykitPaymentRequestTargetsStatus.Loaded, result.status)
        assertEquals(5_000L, testScheduler.currentTime)
    }

    @Test
    fun `a contact seen with an app is offered at once, and one without is read again`() = test {
        save(ANNA, BEN)
        apps(ANNA, CONNECTED)
        apps(BEN, NOT_CONNECTED)
        val sut = createSut()
        settled(sut)
        apps(BEN, CONNECTED)

        sut.targets.test {
            assertEquals(
                PaykitPaymentRequestTargets(targets(ANNA), PaykitPaymentRequestTargetsStatus.Loading),
                awaitItem(),
            )
            assertEquals(targets(ANNA, BEN), awaitItem().targets)
            cancelAndIgnoreRemainingEvents()
        }
        verify(pubkyService, times(1)).fetchFile(eq("pubky://$ANNA/pub/pubky-dispatch/v1/identity.json"), any())
    }

    @Test
    fun `offers nobody without Paykit payments or without an identity`() = test {
        save(ANNA)
        assertEquals(NONE, settled(createSut(arePaymentsAvailable = false)))

        isPaykitSwitchOn.value = false
        assertEquals(NONE, settled(createSut()))
        isPaykitSwitchOn.value = true

        whenever(pubkyRepo.hasIdentity()).thenReturn(false)
        publicKey.update { null }
        assertEquals(NONE, settled(createSut()))
        verify(pubkyService, never()).fetchFile(any(), any())
    }

    @Test
    fun `contacts that can't be known yet read as failed, not as nobody to ask`() = test {
        val failed = NONE.copy(status = PaykitPaymentRequestTargetsStatus.Failed)
        loadVersion.update { 0L }
        assertEquals(failed, settled(createSut()))

        publicKey.update { null }
        assertEquals(failed, settled(createSut()))
    }

    @Test
    fun `contacts are still loading while the wallet opens for the first time, not while it tries again`() = test {
        val failed = NONE.copy(status = PaykitPaymentRequestTargetsStatus.Failed)
        val loading = NONE.copy(status = PaykitPaymentRequestTargetsStatus.Loading)
        loadVersion.update { 0L }
        startsInProgress.update { 1 }
        val sut = createSut()
        assertEquals(loading, sut.targets.first())
        // As at a start of the app, before the identity's session is there.
        publicKey.update { null }
        assertEquals(loading, sut.targets.first())
        publicKey.update { "pubky$ANNA" }

        mayOpenLater.update { true }
        startsInProgress.update { 0 }
        assertEquals(failed, sut.targets.first())

        startsInProgress.update { 1 }
        assertEquals(failed, sut.targets.first(), "Tries again")
    }

    @Test
    fun `a request is offered to a saved contact unless it shows no app`() = test {
        save(ANNA, BEN)
        apps(ANNA, CONNECTED)
        apps(BEN, NOT_CONNECTED)
        val sut = createSut()

        assertTrue(sut.canRequest("pubky$ANNA"))
        assertFalse(sut.canRequest("pubky$BEN"))
        assertFalse(sut.canRequest("pubky$CARL"))
        verify(pubkyService, never())
            .fetchFile(eq("pubky://$CARL/pub/pubky-dispatch/v1/identity.json"), any())
    }

    @Test
    fun `a contact removed and saved again is checked anew`() = test {
        save(ANNA)
        apps(ANNA, CONNECTED)
        val sut = createSut()
        assertEquals(targets(ANNA), settled(sut).targets)

        save()
        contactSave++
        save(ANNA)
        apps(ANNA, NOT_CONNECTED)

        assertEquals(NONE, settled(sut))
        assertFalse(sut.canRequest("pubky$ANNA"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a check of a removed contact tells nothing of it saved again`() = test {
        save(ANNA)
        val answer = CompletableDeferred<ByteArray>()
        whenever(pubkyService.fetchFile(any(), any())).doSuspendableAnswer { answer.await() }
        val sut = createSut()
        val check = async { sut.canRequest("pubky$ANNA") }
        runCurrent()

        save()
        contactSave++
        save(ANNA)
        answer.complete(CONNECTED.encodeToByteArray())
        check.await()
        apps(ANNA, NOT_CONNECTED)

        assertFalse(sut.canRequest("pubky$ANNA"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `after a restart a contact that had an app is offered before any look-up has answered`() = test {
        save(ANNA, BEN)
        apps(BEN, CONNECTED)
        noAnswer(ANNA)
        settled(createSut())
        val time = testScheduler.currentTime
        noAnswer(BEN)
        val sut = createSut()

        assertEquals(loading(BEN), sut.targets.first())
        assertTrue(sut.canRequest("pubky$BEN"))
        assertEquals(time, testScheduler.currentTime)
    }

    @Test
    fun `a look-up without an answer keeps a contact that had an app`() = test {
        save(BEN)
        remember(BEN)

        noAnswer(BEN)
        assertEquals(loaded(BEN), createSut().targets.settledForGood())
        whenever(pubkyService.fetchFile(any(), any())).doSuspendableAnswer { throw AppError("offline") }
        assertEquals(loaded(BEN), createSut().targets.settledForGood())

        assertEquals(loaded(BEN), createSut().targets.first())
    }

    @Test
    fun `a contact that had an app is offered until a look-up shows none`() = test {
        save(ANNA, BEN)
        remember(ANNA, BEN)
        apps(ANNA, CONNECTED)
        apps(BEN, NOT_CONNECTED)

        createSut().targets.test {
            assertEquals(loaded(ANNA, BEN), awaitItem())
            assertEquals(loaded(ANNA), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals(loading(ANNA), createSut().targets.first())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a request to a contact that had an app is offered at once, and no more once a look-up showed none`() = test {
        save(BEN)
        remember(BEN)
        apps(BEN, NOT_CONNECTED)
        val sut = createSut()

        assertTrue(sut.canRequest("pubky$BEN"))
        runCurrent()

        assertFalse(sut.canRequest("pubky$BEN"))
    }

    @Test
    fun `a contact that had an app is checked once after a start, whether it answers or not`() = test {
        save(ANNA, BEN)
        remember(ANNA, BEN)
        apps(ANNA, CONNECTED)
        noAnswer(BEN)
        val sut = createSut()

        repeat(2) { assertEquals(loaded(ANNA, BEN), sut.targets.settledForGood()) }
        assertTrue(sut.canRequest("pubky$BEN"))

        verifyLookUps(ANNA, 1)
        verifyLookUps(BEN, 1)
        createSut().targets.settledForGood()
        verifyLookUps(ANNA, 2)
        verifyLookUps(BEN, 2)
    }

    @Test
    fun `the contacts shown keep their place when the others arrive`() = test {
        save(ANNA, BEN, CARL)
        remember(BEN)
        listOf(ANNA, BEN, CARL).forEach { apps(it, CONNECTED) }
        val sut = createSut()

        sut.targets.test {
            assertEquals(loading(BEN), awaitItem())
            assertEquals(loaded(BEN, ANNA, CARL), awaitItem())
            // Also when the list is read again meanwhile.
            contacts.update { it.reversed() }
            assertEquals(loaded(BEN, ANNA, CARL), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals(loaded(CARL, BEN, ANNA), sut.targets.first())
    }

    @Test
    fun `loading the contacts again starts no look-up again`() = test {
        save(ANNA)
        val answer = CompletableDeferred<ByteArray>()
        whenever(pubkyService.fetchFile(any(), any())).doSuspendableAnswer { answer.await() }

        createSut().targets.test {
            assertEquals(loading(), awaitItem())
            isLoading.update { true }
            isLoading.update { false }
            answer.complete(CONNECTED.encodeToByteArray())
            assertEquals(loaded(ANNA), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }

        verifyLookUps(ANNA, 1)
    }

    @Test
    fun `a list left before its check ended keeps what was found by then`() = test {
        save(ANNA, BEN)
        apps(ANNA, CONNECTED)
        noAnswer(BEN)

        createSut().targets.test {
            assertEquals(loading(), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals(loading(ANNA), createSut().targets.first())
    }

    @Test
    fun `another pubky sees nothing of the contacts that had an app`() = test {
        save(BEN)
        remember(BEN, owner = CARL)
        noAnswer(BEN)

        assertEquals(loading(), createSut().targets.first())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `nothing is remembered of a contact removed or an identity signed out during its look-up`() = test {
        listOf<Pair<String, () -> Unit>>(
            "removed" to { save() },
            "saved again" to { contactSave++ },
            "signed out" to { signIn = PubkySignIn("pubky$ANNA", generation = 2L) },
        ).forEach { (case, change) ->
            save(BEN)
            val answer = CompletableDeferred<ByteArray>()
            whenever(pubkyService.fetchFile(any(), any())).doSuspendableAnswer { answer.await() }
            val check = async { createSut().canRequest("pubky$BEN") }
            runCurrent()

            change()
            answer.complete(CONNECTED.encodeToByteArray())
            check.await()

            assertEquals(emptySet(), stored.contactsWithApp.values.flatten().toSet(), case)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a failure in a look-up nobody waits for is logged, not left uncaught`() = test {
        save(BEN)
        remember(BEN)
        val sut = createSut()
        whenever(pubkyRepo.contactSave(any())).thenThrow(IllegalStateException("broken"))

        assertTrue(sut.canRequest("pubky$BEN"))
        runCurrent()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a slow check of a removed contact doesn't undo the check of it saved again`() = test {
        save(BEN)
        val answer = CompletableDeferred<ByteArray>()
        var isSlow = true
        whenever(pubkyService.fetchFile(any(), any())).doSuspendableAnswer {
            if (isSlow) answer.await() else CONNECTED.encodeToByteArray()
        }
        val sut = createSut()
        val check = async { sut.canRequest("pubky$BEN") }
        runCurrent()
        save()
        contactSave++
        save(BEN)
        isSlow = false
        assertTrue(sut.canRequest("pubky$BEN"))

        answer.complete(CONNECTED.encodeToByteArray())
        check.await()

        assertEquals(loaded(BEN), sut.targets.first())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a check begun before a sign-out doesn't count after the next sign-in`() = test {
        save(BEN)
        remember(BEN)
        val answer = CompletableDeferred<ByteArray>()
        whenever(pubkyService.fetchFile(any(), any())).doSuspendableAnswer { answer.await() }
        val sut = createSut()
        assertTrue(sut.canRequest("pubky$BEN"))
        runCurrent()

        signIn = PubkySignIn("pubky$ANNA", generation = 2L)
        answer.complete(CONNECTED.encodeToByteArray())
        runCurrent()
        assertTrue(sut.canRequest("pubky$BEN"))
        runCurrent()

        verifyLookUps(BEN, 2)
    }

    @Test
    fun `loads the contacts again only while they were never loaded`() = test {
        val sut = createSut()
        sut.loadContactsIfNeeded()
        verify(pubkyRepo, never()).loadContacts()

        loadVersion.update { 0L }
        sut.loadContactsIfNeeded()

        verify(pubkyRepo).loadContacts()
    }
}
