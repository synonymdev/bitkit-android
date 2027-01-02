package to.bitkit.ui.screens.contacts

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.reset
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyProfileLink
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.services.paykit.pausedWalletError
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
    private val signIn = PubkySignIn(publicKey = "pubkyowner", generation = 0)
    private val signInFlow = MutableStateFlow<PubkySignIn?>(signIn)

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
    fun `a contact not yet loaded waits for the contacts load before it is called missing`() = test {
        val contacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        val loaded = CompletableDeferred<Unit>()
        whenever(pubkyRepo.loadContacts()).doSuspendableAnswer {
            loaded.await()
            contacts.value = listOf(createContact())
        }

        val sut = createSut()
        runCurrent()

        assertTrue(sut.uiState.value.isLoading)
        loaded.complete(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isMissing)
        assertEquals("Alice", sut.uiState.value.name)
    }

    @Test
    fun `a relaunch onto the screen loads the contact under the sign-in it restores`() = test {
        whenever(context.getString(any())).thenReturn("")
        val contacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        val initialized = CompletableDeferred<Unit>()
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { initialized.await() }
        whenever(pubkyRepo.loadContacts()).doSuspendableAnswer { contacts.value = listOf(createContact()) }
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any()))
            .thenReturn(Result.success(Unit))

        val sut = createSut(currentSignIn = { signIn.takeIf { initialized.isCompleted } })
        runCurrent()
        initialized.complete(Unit)
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isMissing)
        assertEquals("Alice", sut.uiState.value.name)
        sut.save()
        advanceUntilIdle()
        verify(pubkyRepo).updateContact(eq(signIn), any(), any(), any(), anyOrNull(), any(), any())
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
        whenever(pubkyRepo.removeContact(TEST_PUBLIC_KEY, signIn)).doSuspendableAnswer { removal.await() }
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
    fun `a delete refused as another phone goes on with the wallet says so`() = test {
        whenever(context.getString(R.string.subscriptions__phone_paused_title)).thenReturn("Paused")
        whenever(context.getString(R.string.subscriptions__phone_paused_description)).thenReturn("Another phone")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        val paused = pausedWalletError()
        whenever(pubkyRepo.removeContact(TEST_PUBLIC_KEY, signIn)).thenReturn(Result.failure(paused))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.deleteContact()
        advanceUntilIdle()

        assertEquals("Paused" to "Another phone", toasts.single().let { it.title to it.description })
        assertFalse(sut.uiState.value.isDeleting)
        collectJob.cancel()
    }

    @Test
    fun `a delete Paykit hasn't confirmed says so and frees the form`() = test {
        whenever(context.getString(R.string.subscriptions__pending)).thenReturn("Pending")
        whenever(context.getString(R.string.subscriptions__unanswered_description)).thenReturn("Not confirmed yet")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(pubkyRepo.removeContact(TEST_PUBLIC_KEY, signIn))
            .thenReturn(Result.failure(PubkyContactError.Unconfirmed()))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.deleteContact()
        advanceUntilIdle()

        assertEquals("Pending" to "Not confirmed yet", toasts.single().let { it.title to it.description })
        assertFalse(sut.uiState.value.isDeleting)
        collectJob.cancel()
    }

    @Test
    fun `a second save or delete tapped before the first runs does nothing`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any()))
            .doSuspendableAnswer { awaitCancellation() }
        whenever(pubkyRepo.removeContact(TEST_PUBLIC_KEY, signIn)).doSuspendableAnswer { awaitCancellation() }
        val saving = createSut()
        advanceUntilIdle()

        saving.save()
        saving.save()
        saving.deleteContact()
        runCurrent()

        verify(pubkyRepo, times(1)).updateContact(any(), any(), any(), any(), anyOrNull(), any(), any())
        verify(pubkyRepo, never()).removeContact(any(), anyOrNull())

        val deleting = createSut()
        advanceUntilIdle()
        deleting.deleteContact()
        deleting.deleteContact()
        deleting.save()
        runCurrent()

        verifyBlocking(pubkyRepo, times(1)) { removeContact(TEST_PUBLIC_KEY, this@EditContactViewModelTest.signIn) }
        verify(pubkyRepo, times(1)).updateContact(any(), any(), any(), any(), anyOrNull(), any(), any())
    }

    @Test
    fun `a retried load cancels the load still under way`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        var cancelled = 0
        whenever(pubkyRepo.loadContacts()).doSuspendableAnswer {
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                cancelled++
                throw e
            }
        }
        val sut = createSut()
        runCurrent()

        sut.retryLoadContact()
        runCurrent()

        assertEquals(1, cancelled)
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
    fun `a save Paykit hasn't confirmed says so and frees the form`() = test {
        whenever(context.getString(R.string.subscriptions__pending)).thenReturn("Pending")
        whenever(context.getString(R.string.subscriptions__unanswered_description)).thenReturn("Not confirmed yet")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(pubkyRepo.isCurrent(signIn)).thenReturn(true)
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any()))
            .thenReturn(Result.failure(PubkyContactError.Unconfirmed()))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.save()
        advanceUntilIdle()

        assertEquals("Pending" to "Not confirmed yet", toasts.single().let { it.title to it.description })
        assertFalse(sut.uiState.value.isSaving)
        collectJob.cancel()
    }

    @Test
    fun `a save stopped by a profile deletion while the sign-in lasts frees the form without a toast`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(pubkyRepo.isCurrent(signIn)).thenReturn(true)
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any()))
            .thenReturn(Result.failure(PubkyContactError.SignInChanged))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.save()
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isSaving)
        assertTrue(toasts.isEmpty())
        collectJob.cancel()
    }

    @Test
    fun `a save of a contact removed meanwhile says so in the user's language`() = test {
        whenever(context.getString(R.string.contacts__edit_save_error)).thenReturn("Failed to save contact")
        whenever(context.getString(R.string.contacts__not_saved)).thenReturn("Not saved")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any()))
            .thenReturn(Result.failure(PubkyContactError.NotSaved))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.save()
        advanceUntilIdle()

        assertEquals("Not saved", toasts.single().description)
        collectJob.cancel()
    }

    @Test
    fun `a contact load the sign-in changed under shows nothing of it`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        var current: PubkySignIn? = signIn
        whenever(pubkyRepo.resolvePendingContactProfile(TEST_PUBLIC_KEY)).doSuspendableAnswer {
            current = PubkySignIn(publicKey = "pubkyother", generation = 1)
        }

        val sut = createSut(currentSignIn = { current })
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isMissing)
        assertEquals("", sut.uiState.value.name)
    }

    @Test
    fun `a contact still listed while signed out, as in a sign-out's teardown, never shows`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))

        val sut = createSut(currentSignIn = { null })
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isMissing)
        assertEquals("", sut.uiState.value.name)
    }

    @Test
    fun `a contact of a sign-in made after the load never shows`() = test {
        val contacts = MutableStateFlow(listOf(createContact()))
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        var current: PubkySignIn? = signIn
        whenever(pubkyRepo.resolvePendingContactProfile(TEST_PUBLIC_KEY)).doSuspendableAnswer {
            current = PubkySignIn(publicKey = "pubkyother", generation = 1)
        }
        val sut = createSut(currentSignIn = { current })
        advanceUntilIdle()

        contacts.value = listOf(createContact().copy(name = "Other Alice"))
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isMissing)
        assertEquals("", sut.uiState.value.name)
    }

    @Test
    fun `a save and a delete belong to the sign-in the contact loaded under`() = test {
        whenever(context.getString(any())).thenReturn("")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any()))
            .thenReturn(Result.success(Unit))
        whenever(pubkyRepo.removeContact(TEST_PUBLIC_KEY, signIn)).thenReturn(Result.success(Unit))
        val editor = createSut()
        val deleter = createSut()
        advanceUntilIdle()
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(publicKey = "pubkyother", generation = 1))

        editor.onNameChange("Bob")
        editor.save()
        deleter.deleteContact()
        advanceUntilIdle()

        verify(pubkyRepo).updateContact(eq(signIn), any(), eq("Bob"), any(), anyOrNull(), any(), any())
        verifyBlocking(pubkyRepo) { removeContact(TEST_PUBLIC_KEY, this@EditContactViewModelTest.signIn) }
    }

    @Test
    fun `a deletion a sign-out stops ends quietly and frees the form`() = test {
        whenever(context.getString(any())).thenReturn("")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(pubkyRepo.removeContact(TEST_PUBLIC_KEY, signIn))
            .thenReturn(Result.failure(PubkyContactError.SignInChanged))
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
    fun `a contact an active subscription keeps says to end it first`() = test {
        whenever(context.getString(any())).thenReturn("")
        whenever(context.getString(R.string.contacts__delete_active_subscription)).thenReturn("End it first")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(pubkyRepo.removeContact(TEST_PUBLIC_KEY, signIn))
            .thenReturn(Result.failure(PubkyContactError.ActiveSubscription()))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.deleteContact()
        advanceUntilIdle()

        assertEquals(listOf("End it first"), toasts.map { it.title })
        assertFalse(sut.uiState.value.isDeleting)
        collectJob.cancel()
    }

    @Test
    fun `a sign-out or switch closes the open dialog and sheets`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        listOf(null, PubkySignIn(publicKey = "pubkyother", generation = 1)).forEachCase({ "to '$it'" }) { next ->
            signInFlow.value = signIn
            val sut = createSut()
            advanceUntilIdle()
            sut.showDeleteConfirmation()
            sut.showAddLinkSheet()
            sut.showAddTagSheet()

            signInFlow.value = next
            advanceUntilIdle()

            val state = sut.uiState.value
            assertFalse(state.showDeleteDialog)
            assertFalse(state.showAddLinkSheet)
            assertFalse(state.showAddTagSheet)
        }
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

    private fun createSut(
        publicKey: String = TEST_PUBLIC_KEY,
        currentSignIn: () -> PubkySignIn? = { signIn },
    ): EditContactViewModel {
        whenever(pubkyRepo.currentSignIn()).thenAnswer { currentSignIn() }
        whenever(pubkyRepo.signIn).thenReturn(signInFlow)
        whenever(pubkyRepo.isCurrent(signIn)).thenReturn(true)
        return EditContactViewModel(
            context = context,
            pubkyRepo = pubkyRepo,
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
