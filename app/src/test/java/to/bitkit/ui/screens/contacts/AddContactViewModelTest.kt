package to.bitkit.ui.screens.contacts

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import com.synonym.paykit.WalletException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.withContext
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitDestination
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.pausedWalletError
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AddContactViewModelTest : BaseUnitTest() {
    private val context: Context = mock()
    private val pubkyRepo: PubkyRepo = mock()
    private val requests: PaykitWalletRequests = mock {
        on { isUsdtEnabled } doReturn { false }
    }

    @Test
    fun `self add failure should show dedicated error`() = test {
        whenever(context.getString(R.string.contacts__add_error_self)).thenReturn("self error")
        whenever(pubkyRepo.fetchContactProfile(any()))
            .thenReturn(Result.failure(PubkyContactError.CannotAddSelf))

        val sut = createSut()
        advanceUntilIdle()

        assertEquals("self error", sut.uiState.value.error)
        assertNull(sut.uiState.value.fetchedProfile)
    }

    @Test
    fun `invalid format failure should show dedicated error`() = test {
        whenever(context.getString(R.string.contacts__add_error_invalid_key)).thenReturn("invalid key")
        whenever(pubkyRepo.fetchContactProfile(any()))
            .thenReturn(Result.failure(PubkyContactError.InvalidFormat))

        val sut = createSut()
        advanceUntilIdle()

        assertEquals("invalid key", sut.uiState.value.error)
        assertNull(sut.uiState.value.fetchedProfile)
    }

    @Test
    fun `existing contact failure should show dedicated error`() = test {
        whenever(context.getString(R.string.contacts__add_error_existing)).thenReturn("existing contact")
        whenever(pubkyRepo.fetchContactProfile(any()))
            .thenReturn(Result.failure(PubkyContactError.AlreadyExists))

        val sut = createSut()
        advanceUntilIdle()

        assertEquals("existing contact", sut.uiState.value.error)
        assertNull(sut.uiState.value.fetchedProfile)
    }

    @Test
    fun `successful fetch should populate profile`() = test {
        val profile = PubkyProfile.placeholder(TEST_PUBLIC_KEY)
        whenever(pubkyRepo.fetchContactProfile(TEST_PUBLIC_KEY)).thenReturn(Result.success(profile))

        val sut = createSut()
        advanceUntilIdle()

        assertEquals(profile, sut.uiState.value.fetchedProfile)
        assertNull(sut.uiState.value.error)
        // A blocked contact's link opens here too: only a save lifts the block.
        verify(pubkyRepo, never()).addContact(any(), anyOrNull())
    }

    @Test
    fun `a contact is shown at once, and can be paid only once its payment details are found`() = test {
        val profile = PubkyProfile.placeholder(TEST_PUBLIC_KEY)
        whenever(pubkyRepo.fetchContactProfile(TEST_PUBLIC_KEY)).thenReturn(Result.success(profile))
        val payable = PaykitDestination(
            appId = "aa",
            endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
            payload = "lnbcrt1",
            payloadHash = "bb",
            amount = PaykitBitcoin.amount(1uL),
            isPublic = true,
        )
        val amount = PaykitBitcoin.amount(1uL)
        val lookUps = mapOf(
            "payable" to Result.success(listOf(payable)),
            "not payable" to Result.success(emptyList()),
            "failed" to Result.failure(PaykitRequestsError.NoAnswer()),
        )
        for ((name, found) in lookUps) {
            val lookUp = CompletableDeferred<Unit>()
            whenever {
                requests.contactDestinations(TEST_PUBLIC_KEY, amount, isPublic = true, isEntered = false)
            }.doSuspendableAnswer {
                lookUp.await()
                found.getOrThrow()
            }

            val sut = createSut()
            advanceUntilIdle()
            assertEquals(profile, sut.uiState.value.fetchedProfile, name)
            assertFalse(sut.uiState.value.isLoading, name)
            assertFalse(sut.uiState.value.hasPayableEndpoint, name)

            lookUp.complete(Unit)
            advanceUntilIdle()
            assertEquals(found.getOrDefault(emptyList()).isNotEmpty(), sut.uiState.value.hasPayableEndpoint, name)
            assertNull(sut.uiState.value.error, name)
        }
    }

    @Test
    fun `a relaunch onto the screen checks the key only once the wallet's contacts are read`() = test {
        val read = CompletableDeferred<Unit>()
        whenever(pubkyRepo.awaitContactsRead()).doSuspendableAnswer { read.await() }
        whenever(pubkyRepo.fetchContactProfile(TEST_PUBLIC_KEY))
            .thenReturn(Result.success(PubkyProfile.placeholder(TEST_PUBLIC_KEY)))

        val sut = createSut()
        advanceUntilIdle()

        verify(pubkyRepo, never()).fetchContactProfile(any())
        assertTrue(sut.uiState.value.isLoading)

        read.complete(Unit)
        advanceUntilIdle()

        verify(pubkyRepo).fetchContactProfile(TEST_PUBLIC_KEY)
        assertFalse(sut.uiState.value.isLoading)
    }

    @Test
    fun `late profile result cannot replace a newer contact preview`() = test {
        val oldProfile = PubkyProfile.placeholder(TEST_PUBLIC_KEY)
        val newProfile = PubkyProfile.placeholder("pubky-new-contact")
        val oldFetch = CompletableDeferred<Result<PubkyProfile>>()
        whenever(pubkyRepo.fetchContactProfile(TEST_PUBLIC_KEY)).doSuspendableAnswer {
            withContext(NonCancellable) { oldFetch.await() }
        }
        whenever(pubkyRepo.fetchContactProfile(newProfile.publicKey)).thenReturn(Result.success(newProfile))
        val sut = createSut()
        sut.fetchProfile(newProfile.publicKey)
        oldFetch.complete(Result.success(oldProfile))
        advanceUntilIdle()

        assertEquals(newProfile, sut.uiState.value.fetchedProfile)
        assertFalse(sut.uiState.value.isLoading)
    }

    @Test
    fun `a second save tap while saving saves once`() = test {
        val profile = PubkyProfile.placeholder(TEST_PUBLIC_KEY)
        val save = CompletableDeferred<Result<Unit>>()
        whenever(pubkyRepo.fetchContactProfile(TEST_PUBLIC_KEY)).thenReturn(Result.success(profile))
        whenever(pubkyRepo.addContact(TEST_PUBLIC_KEY, profile)).doSuspendableAnswer { save.await() }
        val sut = createSut()
        advanceUntilIdle()
        sut.effects.test {
            sut.saveContact()
            sut.saveContact()
            advanceUntilIdle()
            try {
                assertTrue(sut.uiState.value.isLoading)
            } finally {
                save.complete(Result.success(Unit))
            }
            assertEquals(AddContactEffect.ContactSaved(TEST_PUBLIC_KEY), awaitItem())
            verify(pubkyRepo, times(1)).addContact(TEST_PUBLIC_KEY, profile)
        }
    }

    @Test
    fun `saving emits saved contact key`() = test {
        val profile = PubkyProfile.placeholder(TEST_PUBLIC_KEY)
        whenever(pubkyRepo.fetchContactProfile(TEST_PUBLIC_KEY)).thenReturn(Result.success(profile))
        whenever { pubkyRepo.addContact(TEST_PUBLIC_KEY, profile) }.thenReturn(Result.success(Unit))
        val sut = createSut()
        advanceUntilIdle()

        sut.effects.test {
            sut.saveContact()
            advanceUntilIdle()

            assertEquals(AddContactEffect.ContactSaved(TEST_PUBLIC_KEY), awaitItem())
        }
    }

    @Test
    fun `failed save keeps the profile and shows an error`() = test {
        val profile = PubkyProfile.placeholder(TEST_PUBLIC_KEY)
        whenever(context.getString(R.string.contacts__edit_save_error)).thenReturn("Failed to save contact")
        whenever(pubkyRepo.fetchContactProfile(TEST_PUBLIC_KEY)).thenReturn(Result.success(profile))
        whenever { pubkyRepo.addContact(TEST_PUBLIC_KEY, profile) }
            .thenReturn(Result.failure(IllegalStateException("closed")))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.saveContact()
        advanceUntilIdle()

        assertEquals(profile, sut.uiState.value.fetchedProfile)
        assertFalse(sut.uiState.value.isLoading)
        assertEquals(Toast.ToastType.ERROR, toasts.single().type)
        assertEquals("Failed to save contact", toasts.single().title)
        collectJob.cancel()
    }

    @Test
    fun `a save a sign-out stops ends quietly`() = test {
        val profile = PubkyProfile.placeholder(TEST_PUBLIC_KEY)
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(publicKey = "pubkyowner", generation = 0))
        whenever(pubkyRepo.fetchContactProfile(TEST_PUBLIC_KEY)).thenReturn(Result.success(profile))
        whenever { pubkyRepo.addContact(TEST_PUBLIC_KEY, profile) }
            .thenReturn(Result.failure(PubkyContactError.SignInChanged))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.effects.test {
            sut.saveContact()
            advanceUntilIdle()

            assertFalse(sut.uiState.value.isLoading)
            assertTrue(toasts.isEmpty())
            expectNoEvents()
        }
        collectJob.cancel()
    }

    @Test
    fun `a save while signed out shows an error`() = test {
        val profile = PubkyProfile.placeholder(TEST_PUBLIC_KEY)
        whenever(context.getString(R.string.contacts__edit_save_error)).thenReturn("Failed to save contact")
        whenever(pubkyRepo.fetchContactProfile(TEST_PUBLIC_KEY)).thenReturn(Result.success(profile))
        whenever { pubkyRepo.addContact(TEST_PUBLIC_KEY, profile) }
            .thenReturn(Result.failure(PubkyContactError.SignInChanged))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.saveContact()
        advanceUntilIdle()

        assertEquals("Failed to save contact", toasts.single().title)
        assertNull(toasts.single().description)
        collectJob.cancel()
    }

    @Test
    fun `a save paykit fails shows a retry hint`() = test {
        val profile = PubkyProfile.placeholder(TEST_PUBLIC_KEY)
        whenever(context.getString(R.string.contacts__edit_save_error)).thenReturn("Failed to save contact")
        whenever(context.getString(R.string.other__try_again)).thenReturn("Please try again.")
        whenever(pubkyRepo.fetchContactProfile(TEST_PUBLIC_KEY)).thenReturn(Result.success(profile))
        whenever { pubkyRepo.addContact(TEST_PUBLIC_KEY, profile) }
            .thenReturn(Result.failure(WalletException.Closed()))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.saveContact()
        advanceUntilIdle()

        assertEquals("Please try again.", toasts.single().description)
        collectJob.cancel()
    }

    @Test
    fun `a save Paykit hasn't confirmed says so and frees the screen`() = test {
        val profile = PubkyProfile.placeholder(TEST_PUBLIC_KEY)
        whenever(context.getString(R.string.subscriptions__pending)).thenReturn("Pending")
        whenever(context.getString(R.string.subscriptions__unanswered_description)).thenReturn("Not confirmed yet")
        whenever(pubkyRepo.fetchContactProfile(TEST_PUBLIC_KEY)).thenReturn(Result.success(profile))
        whenever { pubkyRepo.addContact(TEST_PUBLIC_KEY, profile) }
            .thenReturn(Result.failure(PubkyContactError.Unconfirmed()))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.saveContact()
        advanceUntilIdle()

        assertEquals("Pending" to "Not confirmed yet", toasts.single().let { it.title to it.description })
        assertFalse(sut.uiState.value.isLoading)
        collectJob.cancel()
    }

    @Test
    fun `a save refused as another phone goes on with the wallet says so`() = test {
        val profile = PubkyProfile.placeholder(TEST_PUBLIC_KEY)
        whenever(context.getString(R.string.subscriptions__phone_paused_title)).thenReturn("Paused")
        whenever(context.getString(R.string.subscriptions__phone_paused_description)).thenReturn("Another phone")
        whenever(pubkyRepo.fetchContactProfile(TEST_PUBLIC_KEY)).thenReturn(Result.success(profile))
        val paused = pausedWalletError()
        whenever { pubkyRepo.addContact(TEST_PUBLIC_KEY, profile) }.thenReturn(Result.failure(paused))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.saveContact()
        advanceUntilIdle()

        assertEquals("Paused" to "Another phone", toasts.single().let { it.title to it.description })
        assertFalse(sut.uiState.value.isLoading)
        collectJob.cancel()
    }

    private fun createSut(publicKey: String = TEST_PUBLIC_KEY): AddContactViewModel {
        return AddContactViewModel(
            context = context,
            pubkyRepo = pubkyRepo,
            requests = requests,
            savedStateHandle = SavedStateHandle(mapOf("publicKey" to publicKey)),
        )
    }

    companion object {
        private const val TEST_PUBLIC_KEY = "pubkytest-contact"
    }
}
