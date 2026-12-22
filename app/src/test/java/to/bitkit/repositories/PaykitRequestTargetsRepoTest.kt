package to.bitkit.repositories

import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runCurrent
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
import to.bitkit.data.SettingsStore
import to.bitkit.models.PaykitPaymentRequestTarget
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.PubkyProfile
import to.bitkit.services.PubkyFileNotFoundError
import to.bitkit.services.PubkyService
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
    private val pubkyService = mock<PubkyService>()
    private val isPaykitSwitchOn = MutableStateFlow(true)
    private val settingsStore = mock<SettingsStore> { on { isPaykitSwitchOn } doReturn isPaykitSwitchOn }

    @Before
    fun setUp() {
        whenever { pubkyRepo.isRingAdoptedIdentity() }.thenReturn(false)
        whenever { pubkyRepo.hasIdentity() }.thenReturn(true)
        whenever(pubkyRepo.contactSave(any())).thenAnswer { call ->
            contactSave.takeIf { contacts.value.any { it.publicKey == call.getArgument<String>(0) } }
        }
    }

    private fun createSut(arePaymentsAvailable: Boolean = true) = PaykitRequestTargetsRepo(
        pubkyRepo = pubkyRepo,
        pubkyService = pubkyService,
        settingsStore = settingsStore,
        ioDispatcher = testDispatcher,
        arePaymentsAvailable = arePaymentsAvailable,
    )

    private fun save(vararg keys: String) = contacts.update { keys.map { PubkyProfile.placeholder("pubky$it") } }

    private suspend fun apps(key: String, json: String) =
        whenever(pubkyService.fetchFile(eq("pubky://$key/pub/pubky-dispatch/v1/identity.json"), any()))
            .thenReturn(json.encodeToByteArray())

    private fun targets(vararg keys: String) = keys.map { PaykitPaymentRequestTarget("pubky$it") }

    private suspend fun settled(sut: PaykitRequestTargetsRepo) =
        sut.targets.first { it.status != PaykitPaymentRequestTargetsStatus.Loading }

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
    fun `offers nobody without Paykit payments, without an identity or under a Pubky Ring identity`() = test {
        save(ANNA)
        assertEquals(NONE, settled(createSut(arePaymentsAvailable = false)))

        isPaykitSwitchOn.value = false
        assertEquals(NONE, settled(createSut()))
        isPaykitSwitchOn.value = true

        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(true)
        assertEquals(NONE, settled(createSut()))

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
