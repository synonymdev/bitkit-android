package to.bitkit.ui.screens.contacts

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.reset
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyProfileLink
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.forEachCase
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EditContactViewModelTest : BaseUnitTest() {
    private val context: Context = mock()
    private val pubkyRepo: PubkyRepo = mock()
    private val paykitWalletService: PaykitWalletService = mock()
    private val signerTakeoverNeeded = MutableStateFlow(false)
    private val signIn = PubkySignIn(publicKey = "pubkyowner", generation = 0)

    @Test
    fun `missing local contact triggers refresh path`() = test {
        val contacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        whenever(pubkyRepo.loadContacts()).thenReturn(Unit)

        createSut()
        advanceUntilIdle()

        verify(pubkyRepo).loadContacts()
    }

    @Test
    fun `a contact not yet loaded starts the wallet and waits for it before it is called missing`() = test {
        val contacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        val walletOpen = CompletableDeferred<Boolean>()
        whenever(pubkyRepo.awaitContactsAvailable()).doSuspendableAnswer { walletOpen.await() }
        whenever(pubkyRepo.loadContacts()).doSuspendableAnswer {
            contacts.value = listOf(createContact())
        }

        val sut = createSut()
        runCurrent()

        verify(paykitWalletService).launchStart()
        assertTrue(sut.uiState.value.isLoading)
        verify(pubkyRepo, never()).loadContacts()
        walletOpen.complete(true)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isMissing)
        assertEquals("Alice", sut.uiState.value.name)
    }

    @Test
    fun `a contact not yet loaded starts no wallet while the takeover question is open`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        signerTakeoverNeeded.value = true

        val sut = createSut()
        advanceUntilIdle()

        verify(paykitWalletService, never()).launchStart()
        assertTrue(sut.uiState.value.isMissing)
    }

    @Test
    fun `contact arriving from repo populates form`() = test {
        val contacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        whenever(pubkyRepo.loadContacts()).thenReturn(Unit)
        val sut = createSut()

        advanceUntilIdle()
        contacts.value = listOf(createContact())
        advanceUntilIdle()

        val state = sut.uiState.value
        assertFalse(state.isLoading)
        assertFalse(state.isMissing)
        assertEquals("Alice", state.name)
        assertEquals("Hello", state.bio)
        assertEquals("https://example.com/avatar.jpg", state.imageUrl)
        assertEquals(listOf("Website"), state.links.map { it.label })
        assertEquals(listOf("friend"), state.tags)
    }

    @Test
    fun `updateLinkUrl should update existing contact link`() = test {
        val contacts = MutableStateFlow<List<PubkyProfile>>(listOf(createContact()))
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        whenever(pubkyRepo.loadContacts()).thenReturn(Unit)
        val sut = createSut()

        advanceUntilIdle()
        sut.updateLinkUrl(0, "https://updated.example.com")

        assertEquals("https://updated.example.com", sut.uiState.value.links.first().url)
    }

    @Test
    fun `a profile update of this or another contact keeps unsaved edits`() = test {
        val alice = createContact()
        val bob = createContact().copy(publicKey = "pubkyother", name = "Bob")
        listOf(
            Triple("same contact", listOf(alice), listOf(alice.copy(name = "Alice Resolved", bio = "Updated"))),
            Triple("another contact", listOf(alice, bob), listOf(alice, bob.copy(name = "Bob Resolved"))),
        ).forEachCase({ it.first }) { (case, initial, updated) ->
            reset(pubkyRepo)
            val contacts = MutableStateFlow(initial)
            whenever(pubkyRepo.contacts).thenReturn(contacts)
            val sut = createSut()
            advanceUntilIdle()

            sut.onNameChange("Alice Edited")
            contacts.value = updated
            advanceUntilIdle()

            assertEquals("Alice Edited", sut.uiState.value.name, case)
            assertEquals("Hello", sut.uiState.value.bio, case)
        }
    }

    @Test
    fun `form waits for the profile of a contact still showing its label`() = test {
        val labelOnly = PubkyProfile.forDisplay(TEST_PUBLIC_KEY, "Alice", imageUrl = null)
        val contacts = MutableStateFlow(listOf(labelOnly))
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        val lookup = CompletableDeferred<Unit>()
        whenever(pubkyRepo.resolvePendingContactProfile(TEST_PUBLIC_KEY)).doSuspendableAnswer {
            lookup.await()
            contacts.value = listOf(createContact())
        }
        val sut = createSut()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isLoading)
        lookup.complete(Unit)
        advanceUntilIdle()

        val state = sut.uiState.value
        assertFalse(state.isLoading)
        assertEquals("Hello", state.bio)
        assertEquals("https://example.com/avatar.jpg", state.imageUrl)
        assertEquals(listOf("Website"), state.links.map { it.label })
    }

    @Test
    fun `a contact whose profile lookup failed shows its label in the form and saves`() = test {
        whenever(context.getString(any())).thenReturn("")
        val labelOnly = PubkyProfile.forDisplay(TEST_PUBLIC_KEY, "Alice", imageUrl = null)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(labelOnly)))
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any()))
            .thenReturn(Result.success(Unit))
        val sut = createSut()
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isMissing)
        assertEquals("Alice", sut.uiState.value.name)
        sut.onBioChange("Met at a meetup")
        sut.save()
        advanceUntilIdle()

        verify(pubkyRepo).updateContact(
            signIn,
            TEST_PUBLIC_KEY,
            "Alice",
            "Met at a meetup",
            null,
            emptyList(),
            emptyList(),
        )
    }

    @Test
    fun `a delete in progress blocks save, and a failed delete shows an error and frees the form`() = test {
        whenever(context.getString(R.string.contacts__delete_error)).thenReturn("Failed to delete contact")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        val removal = CompletableDeferred<Result<Unit>>()
        whenever(pubkyRepo.removeContact(TEST_PUBLIC_KEY)).doSuspendableAnswer { removal.await() }
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.deleteContact()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isDeleting)
        sut.save()
        advanceUntilIdle()
        verify(pubkyRepo, never()).updateContact(any(), any(), any(), any(), anyOrNull(), any(), any())

        removal.complete(Result.failure(AppError("network")))
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isDeleting)
        assertEquals(Toast.ToastType.ERROR, toasts.single().type)
        assertEquals("Failed to delete contact", toasts.single().title)
        collectJob.cancel()
    }

    @Test
    fun `a failed save shows an error and frees the form`() = test {
        whenever(context.getString(R.string.contacts__edit_save_error)).thenReturn("Failed to save contact")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(pubkyRepo.isCurrent(signIn)).thenReturn(true)
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any()))
            .thenReturn(Result.failure(AppError("network")))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.save()
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isSaving)
        assertEquals(Toast.ToastType.ERROR, toasts.single().type)
        assertEquals("Failed to save contact", toasts.single().title)
        collectJob.cancel()
    }

    @Test
    fun `a deletion a sign-out stops ends quietly and frees the form`() = test {
        whenever(context.getString(any())).thenReturn("")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(pubkyRepo.removeContact(TEST_PUBLIC_KEY)).thenReturn(Result.failure(PubkyContactError.SignInChanged))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.deleteContact()
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isDeleting)
        assertTrue(toasts.isEmpty())
        collectJob.cancel()
    }

    @Test
    fun `contact still missing after refresh produces missing state`() = test {
        val contacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        whenever(pubkyRepo.loadContacts()).thenReturn(Unit)
        val sut = createSut()

        advanceUntilIdle()

        val state = sut.uiState.value
        assertFalse(state.isLoading)
        assertTrue(state.isMissing)
        assertEquals("", state.name)
    }

    private fun createSut(publicKey: String = TEST_PUBLIC_KEY): EditContactViewModel {
        whenever(pubkyRepo.currentSignIn()).thenReturn(signIn)
        whenever(pubkyRepo.isCurrent(signIn)).thenReturn(true)
        whenever(paykitWalletService.signerTakeoverNeeded).thenReturn(signerTakeoverNeeded)
        return EditContactViewModel(
            context = context,
            pubkyRepo = pubkyRepo,
            paykitWalletService = paykitWalletService,
            savedStateHandle = SavedStateHandle(mapOf("publicKey" to publicKey)),
        )
    }

    private fun createContact(publicKey: String = TEST_PUBLIC_KEY) = PubkyProfile(
        publicKey = publicKey,
        name = "Alice",
        bio = "Hello",
        imageUrl = "https://example.com/avatar.jpg",
        links = listOf(PubkyProfileLink("Website", "https://example.com")),
        tags = listOf("friend"),
        status = null,
    )

    companion object {
        private const val TEST_PUBLIC_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
    }
}
