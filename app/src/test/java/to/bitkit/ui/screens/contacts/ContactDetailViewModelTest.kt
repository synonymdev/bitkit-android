package to.bitkit.ui.screens.contacts

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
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
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.PaykitRequestTargetsRepo
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.services.paykit.pausedWalletError
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ContactDetailViewModelTest : BaseUnitTest() {
    companion object {
        private const val TEST_PUBLIC_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val CANONICAL_PUBLIC_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
    }

    private val context: Context = mock()
    private val pubkyRepo: PubkyRepo = mock()
    private val requestTargetsRepo: PaykitRequestTargetsRepo = mock()
    private val signIn = PubkySignIn(publicKey = "pubkyowner", generation = 0)
    private val signInFlow = MutableStateFlow<PubkySignIn?>(signIn)
    private val isRingWalletPending = MutableStateFlow(false)

    @Test
    fun `deleting contact emits deleted effect`() = test {
        whenever(context.getString(any())).thenReturn("")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(pubkyRepo.removeContact(TEST_PUBLIC_KEY, signIn)).thenReturn(Result.success(Unit))
        val sut = createSut()
        advanceUntilIdle()

        sut.effects.test {
            sut.showDeleteConfirmation()
            assertTrue(sut.uiState.value.showDeleteDialog)

            sut.deleteContact()
            advanceUntilIdle()

            verify(pubkyRepo).removeContact(TEST_PUBLIC_KEY, signIn)
            assertFalse(sut.uiState.value.showDeleteDialog)
            assertEquals(ContactDetailEffect.ContactDeleted, awaitItem())
        }
    }

    @Test
    fun `a contact can be asked and paid once the wallet of a ring identity opened`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        val sut = createSut()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isWalletReady)

        isRingWalletPending.value = true
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isWalletReady)

        isRingWalletPending.value = false
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isWalletReady)
    }

    @Test
    fun `pay offers nothing until the wallet of a ring identity opened`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(requestTargetsRepo.canRequest(TEST_PUBLIC_KEY)).thenReturn(true)
        isRingWalletPending.value = true
        val sut = createSut()
        advanceUntilIdle()

        sut.onClickPay()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isPayLoading)
        assertFalse(sut.uiState.value.showRequestOrPaySheet)
        verify(requestTargetsRepo, never()).canRequest(any())

        isRingWalletPending.value = false
        advanceUntilIdle()
        sut.onClickPay()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showRequestOrPaySheet)
    }

    @Test
    fun `an open request or pay sheet and a check under way end with a wallet that is not ready`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        val check = CompletableDeferred<Boolean>()
        whenever(requestTargetsRepo.canRequest(TEST_PUBLIC_KEY)).doSuspendableAnswer { check.await() }
        val sut = createSut()
        advanceUntilIdle()

        sut.effects.test {
            sut.onClickPay()
            runCurrent()
            isRingWalletPending.value = true
            check.complete(false)
            advanceUntilIdle()
            assertFalse(sut.uiState.value.isPayLoading)
            expectNoEvents()
        }

        isRingWalletPending.value = false
        whenever(requestTargetsRepo.canRequest(TEST_PUBLIC_KEY)).thenReturn(true)
        advanceUntilIdle()
        sut.onClickPay()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showRequestOrPaySheet)
        isRingWalletPending.value = true
        advanceUntilIdle()
        assertFalse(sut.uiState.value.showRequestOrPaySheet)
    }

    @Test
    fun `pay tap shows request or pay sheet for an eligible contact`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        val check = CompletableDeferred<Boolean>()
        whenever(requestTargetsRepo.canRequest(TEST_PUBLIC_KEY)).doSuspendableAnswer { check.await() }
        val sut = createSut()
        advanceUntilIdle()

        sut.onClickPay()
        sut.onClickPay()
        runCurrent()
        assertTrue(sut.uiState.value.isPayLoading)
        assertFalse(sut.uiState.value.showRequestOrPaySheet)
        check.complete(true)
        advanceUntilIdle()

        verify(requestTargetsRepo).canRequest(TEST_PUBLIC_KEY)
        assertFalse(sut.uiState.value.isPayLoading)
        assertTrue(sut.uiState.value.showRequestOrPaySheet)
        sut.dismissRequestOrPaySheet()
        assertFalse(sut.uiState.value.showRequestOrPaySheet)
    }

    @Test
    fun `pay tap opens payment when the contact cannot receive requests`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(requestTargetsRepo.canRequest(TEST_PUBLIC_KEY)).thenReturn(false)
        val sut = createSut()
        advanceUntilIdle()

        sut.effects.test {
            sut.onClickPay()
            advanceUntilIdle()

            assertEquals(ContactDetailEffect.OpenPayment(TEST_PUBLIC_KEY), awaitItem())
            assertFalse(sut.uiState.value.isPayLoading)
            assertFalse(sut.uiState.value.showRequestOrPaySheet)
        }
    }

    @Test
    fun `leaving the screen while its request check runs opens nothing later`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        for (canRequest in listOf(true, false)) {
            val check = CompletableDeferred<Boolean>()
            whenever(requestTargetsRepo.canRequest(TEST_PUBLIC_KEY)).doSuspendableAnswer { check.await() }
            val sut = createSut()
            advanceUntilIdle()

            sut.effects.test {
                sut.onClickPay()
                runCurrent()
                sut.dismissRequestOrPaySheet()
                assertFalse(sut.uiState.value.isPayLoading)
                check.complete(canRequest)
                advanceUntilIdle()

                assertFalse(sut.uiState.value.showRequestOrPaySheet)
                expectNoEvents()
            }
        }
    }

    @Test
    fun `pay tap offers both when the check takes too long`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(requestTargetsRepo.canRequest(TEST_PUBLIC_KEY)).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        advanceUntilIdle()

        sut.onClickPay()
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isPayLoading)
        assertTrue(sut.uiState.value.showRequestOrPaySheet)
    }

    @Test
    fun `a second delete tap while deleting deletes once`() = test {
        whenever(context.getString(any())).thenReturn("")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        val removal = CompletableDeferred<Result<Unit>>()
        whenever(pubkyRepo.removeContact(TEST_PUBLIC_KEY, signIn)).doSuspendableAnswer { removal.await() }
        val sut = createSut()
        advanceUntilIdle()

        sut.deleteContact()
        sut.deleteContact()
        removal.complete(Result.success(Unit))
        advanceUntilIdle()

        verify(pubkyRepo, times(1)).removeContact(TEST_PUBLIC_KEY, signIn)
    }

    @Test
    fun `a deletion a sign-out stops ends quietly`() = test {
        whenever(context.getString(any())).thenReturn("")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(pubkyRepo.removeContact(TEST_PUBLIC_KEY, signIn))
            .thenReturn(Result.failure(PubkyContactError.SignInChanged))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.effects.test {
            sut.deleteContact()
            advanceUntilIdle()
            expectNoEvents()
        }
        assertFalse(sut.uiState.value.isLoading)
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
        assertFalse(sut.uiState.value.isLoading)
        collectJob.cancel()
    }

    @Test
    fun `a delete belongs to the sign-in the contact loaded under`() = test {
        whenever(context.getString(any())).thenReturn("")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(pubkyRepo.removeContact(eq(TEST_PUBLIC_KEY), any())).thenReturn(Result.success(Unit))
        val sut = createSut()
        advanceUntilIdle()
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(publicKey = "pubkyother", generation = 1))

        sut.deleteContact()
        advanceUntilIdle()

        verify(pubkyRepo).removeContact(TEST_PUBLIC_KEY, signIn)
    }

    @Test
    fun `a relaunch onto the screen deletes under the sign-in it restores`() = test {
        whenever(context.getString(any())).thenReturn("")
        val contacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        whenever(pubkyRepo.signIn).thenReturn(signInFlow)
        whenever(pubkyRepo.isRingWalletPending()).thenReturn(isRingWalletPending)
        val initialized = CompletableDeferred<Unit>()
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { initialized.await() }
        whenever(pubkyRepo.currentSignIn()).thenAnswer { signIn.takeIf { initialized.isCompleted } }
        whenever(pubkyRepo.loadContacts()).doSuspendableAnswer { contacts.value = listOf(createContact()) }
        whenever(pubkyRepo.removeContact(TEST_PUBLIC_KEY, signIn)).thenReturn(Result.success(Unit))
        val sut = ContactDetailViewModel(
            context = context,
            pubkyRepo = pubkyRepo,
            requestTargetsRepo = requestTargetsRepo,
            savedStateHandle = SavedStateHandle(mapOf("publicKey" to TEST_PUBLIC_KEY)),
        )
        runCurrent()
        initialized.complete(Unit)
        advanceUntilIdle()

        sut.deleteContact()
        advanceUntilIdle()

        verify(pubkyRepo).removeContact(TEST_PUBLIC_KEY, signIn)
    }

    @Test
    fun `a contact loaded across a sign-in change is never deleted`() = test {
        whenever(context.getString(any())).thenReturn("")
        val contacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        whenever(pubkyRepo.signIn).thenReturn(signInFlow)
        whenever(pubkyRepo.isRingWalletPending()).thenReturn(isRingWalletPending)
        var current: PubkySignIn? = signIn
        whenever(pubkyRepo.currentSignIn()).thenAnswer { current }
        whenever(pubkyRepo.loadContacts()).doSuspendableAnswer {
            current = PubkySignIn(publicKey = "pubkyother", generation = 1)
            contacts.value = listOf(createContact().copy(tags = listOf("next identity's tag")))
        }
        whenever(pubkyRepo.fetchContactProfile(TEST_PUBLIC_KEY))
            .thenReturn(Result.failure(ContactDetailTestError("offline")))
        val sut = ContactDetailViewModel(
            context = context,
            pubkyRepo = pubkyRepo,
            requestTargetsRepo = requestTargetsRepo,
            savedStateHandle = SavedStateHandle(mapOf("publicKey" to TEST_PUBLIC_KEY)),
        )
        advanceUntilIdle()

        // The next identity's saved contact never shows here.
        assertTrue(sut.uiState.value.tags.isEmpty())
        sut.deleteContact()
        advanceUntilIdle()

        verify(pubkyRepo, never()).removeContact(any(), anyOrNull())
    }

    @Test
    fun `a sign-out closes the delete dialog and the tag sheet and shows nothing of the next identity`() = test {
        val contacts = MutableStateFlow(listOf(createContact()))
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        val sut = createSut()
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        sut.showAddTagSheet()

        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(publicKey = "pubkyother", generation = 1))
        contacts.value = listOf(createContact(tags = listOf("other")))
        advanceUntilIdle()

        assertFalse(sut.uiState.value.showDeleteDialog)
        assertFalse(sut.uiState.value.showAddTagSheet)
        assertTrue(sut.uiState.value.tags.isEmpty())
    }

    @Test
    fun `a delete refused as another phone goes on with the wallet says so`() = test {
        whenever(context.getString(any())).thenReturn("")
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
        assertFalse(sut.uiState.value.isLoading)
        collectJob.cancel()
    }

    @Test
    fun `a delete Paykit hasn't confirmed says so and frees the screen`() = test {
        whenever(context.getString(any())).thenReturn("")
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
        assertFalse(sut.uiState.value.isLoading)
        collectJob.cancel()
    }

    @Test
    fun `failed contact deletion restores loading state and shows an error`() = test {
        whenever(context.getString(any())).thenReturn("")
        whenever(context.getString(R.string.contacts__delete_error)).thenReturn("Failed to delete contact")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        whenever(pubkyRepo.removeContact(TEST_PUBLIC_KEY, signIn))
            .thenReturn(Result.failure(ContactDetailTestError("delete failed")))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.effects.test {
            sut.showDeleteConfirmation()
            sut.deleteContact()
            advanceUntilIdle()

            verify(pubkyRepo).removeContact(TEST_PUBLIC_KEY, signIn)
            assertFalse(sut.uiState.value.showDeleteDialog)
            assertFalse(sut.uiState.value.isLoading)
            expectNoEvents()
        }
        assertEquals(Toast.ToastType.ERROR, toasts.single().type)
        assertEquals("Failed to delete contact", toasts.single().title)
        collectJob.cancel()
    }

    @Test
    fun `a tag added to a contact deleted meanwhile closes the sheet with an error and writes nothing`() = test {
        whenever(context.getString(any())).thenReturn("")
        val contacts = MutableStateFlow(listOf(createContact(tags = listOf("Friend"))))
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }
        sut.showAddTagSheet()
        contacts.value = emptyList()

        sut.addTag("Bitcoin")
        advanceUntilIdle()

        assertFalse(sut.uiState.value.showAddTagSheet)
        assertEquals(1, toasts.size)
        verify(pubkyRepo, never()).updateContact(any(), any(), any(), any(), anyOrNull(), any(), any())
        collectJob.cancel()
    }

    @Test
    fun `a tag write the repository finds unsaved closes the sheet with an error`() = test {
        whenever(context.getString(any())).thenReturn("")
        whenever(context.getString(R.string.contacts__not_saved)).thenReturn("Not saved")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact(tags = listOf("Friend")))))
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any()))
            .thenReturn(Result.failure(PubkyContactError.NotSaved))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }
        sut.showAddTagSheet()

        sut.addTag("Bitcoin")
        advanceUntilIdle()

        assertFalse(sut.uiState.value.showAddTagSheet)
        assertEquals("Not saved", toasts.single().description)
        collectJob.cancel()
    }

    @Test
    fun `adding a tag persists the updated contact and closes the sheet`() = test {
        whenever(context.getString(any())).thenReturn("")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact(tags = listOf("Friend")))))
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any()))
            .thenReturn(Result.success(Unit))
        val sut = createSut()
        advanceUntilIdle()

        sut.showAddTagSheet()
        sut.addTag("Bitcoin")
        advanceUntilIdle()

        assertEquals(listOf("Friend", "Bitcoin"), sut.uiState.value.tags)
        assertFalse(sut.uiState.value.showAddTagSheet)
        verify(pubkyRepo).updateContact(
            signIn = eq(signIn),
            publicKey = eq(TEST_PUBLIC_KEY),
            name = any(),
            bio = any(),
            imageUrl = anyOrNull(),
            links = any(),
            tags = eq(listOf("Friend", "Bitcoin")),
        )
    }

    @Test
    fun `a tag change starts from the saved tags, not the ones on screen`() = test {
        whenever(context.getString(any())).thenReturn("")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact(tags = listOf("Friend")))))
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any()))
            .thenReturn(Result.success(Unit))
        val sut = createSut()
        advanceUntilIdle()
        // Saved tags the screen has not collected yet.
        val saved = createContact(tags = listOf("Friend", "Saved"))
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(saved)))

        sut.addTag("Bitcoin")
        advanceUntilIdle()

        verify(pubkyRepo).updateContact(
            signIn = eq(signIn),
            publicKey = eq(TEST_PUBLIC_KEY),
            name = any(),
            bio = any(),
            imageUrl = anyOrNull(),
            links = any(),
            tags = eq(listOf("Friend", "Saved", "Bitcoin")),
        )
    }

    @Test
    fun `removing a tag persists the remaining contact tags`() = test {
        whenever(context.getString(any())).thenReturn("")
        whenever(pubkyRepo.contacts).thenReturn(
            MutableStateFlow(listOf(createContact(tags = listOf("Friend", "Bitcoin")))),
        )
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any()))
            .thenReturn(Result.success(Unit))
        val sut = createSut()
        advanceUntilIdle()

        sut.removeTag("Friend")
        advanceUntilIdle()

        assertEquals(listOf("Bitcoin"), sut.uiState.value.tags)
        verify(pubkyRepo).updateContact(
            signIn = eq(signIn),
            publicKey = eq(TEST_PUBLIC_KEY),
            name = any(),
            bio = any(),
            imageUrl = anyOrNull(),
            links = any(),
            tags = eq(listOf("Bitcoin")),
        )
    }

    @Test
    fun `rapid tag removals use stable tag identity`() = test {
        whenever(context.getString(any())).thenReturn("")
        val contacts = MutableStateFlow(listOf(createContact(tags = listOf("Friend", "Bitcoin"))))
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any())).doSuspendableAnswer {
            @Suppress("UNCHECKED_CAST")
            contacts.value = listOf(createContact(tags = it.arguments[6] as List<String>))
            Result.success(Unit)
        }
        val sut = createSut()
        advanceUntilIdle()

        sut.removeTag("Friend")
        sut.removeTag("Bitcoin")
        advanceUntilIdle()

        inOrder(pubkyRepo).apply {
            verify(pubkyRepo).updateContact(any(), any(), any(), any(), anyOrNull(), any(), eq(listOf("Bitcoin")))
            verify(pubkyRepo).updateContact(any(), any(), any(), any(), anyOrNull(), any(), eq(emptyList()))
        }
        assertEquals(emptyList(), sut.uiState.value.tags)
    }

    @Test
    fun `double tag removal does not remove a neighboring tag`() = test {
        whenever(context.getString(any())).thenReturn("")
        val contacts = MutableStateFlow(listOf(createContact(tags = listOf("Friend", "Bitcoin"))))
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any())).doSuspendableAnswer {
            @Suppress("UNCHECKED_CAST")
            contacts.value = listOf(createContact(tags = it.arguments[6] as List<String>))
            Result.success(Unit)
        }
        val sut = createSut()
        advanceUntilIdle()

        sut.removeTag("Friend")
        sut.removeTag("Friend")
        advanceUntilIdle()

        verify(pubkyRepo, times(1)).updateContact(
            any(),
            any(),
            any(),
            any(),
            anyOrNull(),
            any(),
            eq(listOf("Bitcoin")),
        )
        assertEquals(listOf("Bitcoin"), sut.uiState.value.tags)
    }

    @Test
    fun `adding a tag to a contact still showing its label waits for its profile`() = test {
        whenever(context.getString(any())).thenReturn("")
        val contacts = MutableStateFlow(listOf(createContact()))
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        val resolved = createContact().copy(name = "Alice", bio = "Hello", imageUrl = "https://example.com/a.jpg")
        val lookup = CompletableDeferred<Unit>()
        whenever(pubkyRepo.resolvePendingContactProfile(TEST_PUBLIC_KEY)).doSuspendableAnswer {
            lookup.await()
            contacts.value = listOf(resolved)
        }
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any()))
            .thenReturn(Result.success(Unit))
        val sut = createSut()
        advanceUntilIdle()

        sut.addTag("Bitcoin")
        advanceUntilIdle()
        verify(pubkyRepo, never()).updateContact(any(), any(), any(), any(), anyOrNull(), any(), any())
        lookup.complete(Unit)
        advanceUntilIdle()

        verify(pubkyRepo).updateContact(
            signIn = signIn,
            publicKey = TEST_PUBLIC_KEY,
            name = "Alice",
            bio = "Hello",
            imageUrl = "https://example.com/a.jpg",
            links = emptyList(),
            tags = listOf("Bitcoin"),
        )
    }

    @Test
    fun `adding a tag to a contact whose profile lookup failed saves it under its label`() = test {
        whenever(context.getString(any())).thenReturn("")
        val labelOnly = PubkyProfile.forDisplay(TEST_PUBLIC_KEY, "Alice", imageUrl = null)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(labelOnly)))
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any()))
            .thenReturn(Result.success(Unit))
        val sut = createSut()
        advanceUntilIdle()
        sut.showAddTagSheet()

        sut.addTag("Bitcoin")
        advanceUntilIdle()

        verify(pubkyRepo).updateContact(signIn, TEST_PUBLIC_KEY, "Alice", "", null, emptyList(), listOf("Bitcoin"))
        assertFalse(sut.uiState.value.showAddTagSheet)
        assertEquals(listOf("Bitcoin"), sut.uiState.value.tags)
        verify(pubkyRepo, times(2)).resolvePendingContactProfile(TEST_PUBLIC_KEY)
    }

    @Test
    fun `a tag change Paykit hasn't confirmed says so and closes the sheet`() = test {
        whenever(context.getString(any())).thenReturn("")
        whenever(context.getString(R.string.subscriptions__pending)).thenReturn("Pending")
        whenever(context.getString(R.string.subscriptions__unanswered_description)).thenReturn("Not confirmed yet")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact(tags = listOf("Friend")))))
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any()))
            .thenReturn(Result.failure(PubkyContactError.Unconfirmed()))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }
        sut.showAddTagSheet()

        sut.addTag("Bitcoin")
        advanceUntilIdle()

        assertEquals("Pending" to "Not confirmed yet", toasts.single().let { it.title to it.description })
        assertFalse(sut.uiState.value.showAddTagSheet)
        assertEquals(listOf("Friend"), sut.uiState.value.tags)
        collectJob.cancel()
    }

    @Test
    fun `failed tag addition stays open and can be retried`() = test {
        whenever(context.getString(any())).thenReturn("")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact(tags = listOf("Friend")))))
        whenever(pubkyRepo.updateContact(any(), any(), any(), any(), anyOrNull(), any(), any())).thenReturn(
            Result.failure(ContactDetailTestError("save failed")),
            Result.success(Unit),
        )
        val sut = createSut()
        advanceUntilIdle()
        sut.showAddTagSheet()

        sut.addTag("Bitcoin")
        advanceUntilIdle()

        assertTrue(sut.uiState.value.showAddTagSheet)
        assertEquals(listOf("Friend"), sut.uiState.value.tags)

        sut.addTag("Bitcoin")
        advanceUntilIdle()

        assertFalse(sut.uiState.value.showAddTagSheet)
        assertEquals(listOf("Friend", "Bitcoin"), sut.uiState.value.tags)
        verify(pubkyRepo, times(2)).updateContact(any(), any(), any(), any(), anyOrNull(), any(), any())
    }

    @Test
    fun `a lookup that returns after the saved contact arrived keeps the saved contact and its tags`() = test {
        val contacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        val lookup = CompletableDeferred<Result<PubkyProfile>>()
        whenever(pubkyRepo.fetchContactProfile(TEST_PUBLIC_KEY)).doSuspendableAnswer { lookup.await() }
        val sut = createSut()
        advanceUntilIdle()

        val saved = createContact(tags = listOf("vip")).copy(name = "Alice")
        contacts.value = listOf(saved)
        advanceUntilIdle()
        lookup.complete(Result.success(PubkyProfile.placeholder(TEST_PUBLIC_KEY).copy(name = "Remote")))
        advanceUntilIdle()

        assertEquals(saved, sut.uiState.value.profile)
        assertEquals(listOf("vip"), sut.uiState.value.tags)
        assertFalse(sut.uiState.value.isLoading)
    }

    @Test
    fun `a saved contact not yet loaded is read from the wallet with its tags, not looked up`() = test {
        val contacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        val saved = createContact(tags = listOf("vip")).copy(name = "Alice")
        whenever(pubkyRepo.loadContacts()).doSuspendableAnswer { contacts.value = listOf(saved) }
        val sut = createSut()
        advanceUntilIdle()

        assertEquals(saved, sut.uiState.value.profile)
        assertEquals(listOf("vip"), sut.uiState.value.tags)
        verify(pubkyRepo, never()).fetchContactProfile(any())
    }

    @Test
    fun `a sign-out that leaves the contacts unchanged still closes the delete dialog and the tag sheet`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(createContact())))
        val sut = createSut()
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        sut.showAddTagSheet()

        whenever(pubkyRepo.currentSignIn()).thenReturn(null)
        signInFlow.value = null
        advanceUntilIdle()

        assertFalse(sut.uiState.value.showDeleteDialog)
        assertFalse(sut.uiState.value.showAddTagSheet)
    }

    @Test
    fun `a saved contact is found under another form of its key`() = test {
        val saved = PubkyProfile.placeholder(CANONICAL_PUBLIC_KEY).copy(name = "Alice")
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(saved)))
        val sut = createSut()
        advanceUntilIdle()

        assertEquals(saved, sut.uiState.value.profile)
        verify(pubkyRepo, never()).fetchContactProfile(any())
    }

    private suspend fun createSut() = ContactDetailViewModel(
        context = context,
        pubkyRepo = pubkyRepo.also {
            whenever(it.currentSignIn()).thenReturn(signIn)
            whenever(it.isCurrent(signIn)).thenReturn(true)
            whenever(it.signIn).thenReturn(signInFlow)
            whenever(it.isRingWalletPending()).thenReturn(isRingWalletPending)
        },
        requestTargetsRepo = requestTargetsRepo,
        savedStateHandle = SavedStateHandle(mapOf("publicKey" to TEST_PUBLIC_KEY)),
    )

    private fun createContact(tags: List<String> = emptyList()) =
        PubkyProfile.placeholder(TEST_PUBLIC_KEY).copy(tags = tags)
}

private class ContactDetailTestError(message: String) : AppError(message)
