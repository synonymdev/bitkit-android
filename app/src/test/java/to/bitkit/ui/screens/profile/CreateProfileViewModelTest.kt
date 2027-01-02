package to.bitkit.ui.screens.profile

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.withContext
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.ProfileEditBase
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyProfileChangedError
import to.bitkit.repositories.PubkyProfileTagsNotSavedError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PublicPaykitRepo
import to.bitkit.services.PubkyProfileIdentityChangedError
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class CreateProfileViewModelTest : BaseUnitTest() {
    private val context: Context = mock()
    private val pubkyRepo: PubkyRepo = mock()
    private val publicPaykitRepo: PublicPaykitRepo = mock()
    private var clockSetBack = Duration.ZERO
    private val clock = object : Clock {
        override fun now(): Instant =
            Instant.fromEpochMilliseconds(testDispatcher.scheduler.currentTime) - clockSetBack
    }

    private lateinit var sut: CreateProfileViewModel

    @Before
    fun setUp() {
        whenever(context.getString(R.string.profile__auth_error_title)).thenReturn("Authorization Failed")
        whenever(context.getString(R.string.profile__create_error)).thenReturn("Create failed")
        whenever(context.getString(R.string.common__error)).thenReturn("Error")
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow(null))
        whenever { pubkyRepo.deriveKeys() }.thenReturn(Result.success("pubkyalice" to "secret"))
        whenever { pubkyRepo.hasStoredSecretKey() }.thenReturn(false)
        whenever { pubkyRepo.prepareSignUp(any()) }.thenReturn(Result.success(false))
        whenever { pubkyRepo.fetchRemoteProfile(any()) }.thenReturn(Result.success(null))
        whenever { publicPaykitRepo.enableForNewProfile() }.thenReturn(Result.success(Unit))

        sut = CreateProfileViewModel(
            context = context,
            pubkyRepo = pubkyRepo,
            publicPaykitRepo = publicPaykitRepo,
            clock = clock,
            savedStateHandle = SavedStateHandle(),
        )
    }

    @Test
    fun `save should emit success effect without toast`() = test {
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), any(), anyOrNull()))
            .thenReturn(Result.success(Unit))

        val effects = mutableListOf<CreateProfileEffect>()
        val toasts = mutableListOf<Toast>()
        val effectsJob = launch { sut.effects.collect { effects.add(it) } }
        val toastJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.onNameChange("Alice")
        advanceUntilIdle()

        sut.save()
        advanceUntilIdle()

        assertEquals(1, effects.size)
        assertEquals(CreateProfileEffect.CreateSuccess, effects.single())
        verify(publicPaykitRepo).enableForNewProfile()
        assertTrue(toasts.isEmpty())

        effectsJob.cancel()
        toastJob.cancel()
    }

    @Test
    fun `a second save while one is under way creates and navigates once`() = test {
        whenever(context.getString(R.string.profile__edit_tags_error)).thenReturn("Tags not saved")
        listOf(false, true).forEach { tagsUnsaved ->
            clearInvocations(pubkyRepo, publicPaykitRepo)
            val created = CompletableDeferred<Unit>()
            val enabled = CompletableDeferred<Unit>()
            whenever(
                pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull(), anyOrNull()),
            ).doSuspendableAnswer {
                created.await()
                if (tagsUnsaved) {
                    Result.failure(PubkyProfileTagsNotSavedError(ProfileEditBase(null, "revision")))
                } else {
                    Result.success(Unit)
                }
            }
            whenever { publicPaykitRepo.enableForNewProfile() }.doSuspendableAnswer {
                enabled.await()
                Result.success(Unit)
            }
            val effects = mutableListOf<CreateProfileEffect>()
            val effectsJob = launch { sut.effects.collect { effects.add(it) } }

            sut.save()
            sut.save()
            created.complete(Unit)
            advanceUntilIdle()
            assertTrue(sut.uiState.value.isSaving)
            sut.save()
            enabled.complete(Unit)
            advanceUntilIdle()

            assertEquals(listOf<CreateProfileEffect>(CreateProfileEffect.CreateSuccess), effects)
            assertFalse(sut.uiState.value.isSaving)
            verify(pubkyRepo, times(1)).createIdentity(any(), any(), any(), any(), anyOrNull(), anyOrNull())
            verify(publicPaykitRepo, times(1)).enableForNewProfile()

            effectsJob.cancel()
        }
    }

    @Test
    fun `save works again after a failure`() = test {
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull(), anyOrNull()))
            .thenReturn(Result.failure(CreateProfileTestAppError("offline")), Result.success(Unit))
        val effects = mutableListOf<CreateProfileEffect>()
        val effectsJob = launch { sut.effects.collect { effects.add(it) } }

        sut.save()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isSaving)
        assertTrue(effects.isEmpty())
        sut.save()
        advanceUntilIdle()

        assertEquals(listOf<CreateProfileEffect>(CreateProfileEffect.CreateSuccess), effects)
        verify(pubkyRepo, times(2)).createIdentity(any(), any(), any(), any(), anyOrNull(), anyOrNull())

        effectsJob.cancel()
    }

    @Test
    fun `save works again after it was cancelled at its end`() = test {
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull(), anyOrNull()))
            .thenReturn(Result.success(Unit))
        var isCancelled = true
        whenever { publicPaykitRepo.enableForNewProfile() }.doSuspendableAnswer {
            if (isCancelled) throw CancellationException("cancelled")
            Result.success(Unit)
        }
        val effects = mutableListOf<CreateProfileEffect>()
        val effectsJob = launch { sut.effects.collect { effects.add(it) } }

        sut.save()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isSaving)
        assertTrue(effects.isEmpty())
        isCancelled = false
        sut.save()
        advanceUntilIdle()

        assertEquals(listOf<CreateProfileEffect>(CreateProfileEffect.CreateSuccess), effects)

        effectsJob.cancel()
    }

    @Test
    fun `save finishes setup and warns when tags could not be saved`() = test {
        val warning = "Your profile was saved. Try saving the tags again."
        whenever(context.getString(R.string.profile__edit_tags_error)).thenReturn(warning)
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull(), anyOrNull()))
            .thenReturn(Result.failure(PubkyProfileTagsNotSavedError(ProfileEditBase(null, "revision"))))
        val effects = mutableListOf<CreateProfileEffect>()
        val toasts = mutableListOf<Toast>()
        val effectsJob = launch { sut.effects.collect { effects.add(it) } }
        val toastJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.onNameChange("Alice")
        advanceUntilIdle()
        sut.save()
        advanceUntilIdle()

        assertEquals(CreateProfileEffect.CreateSuccess, effects.single())
        assertEquals(warning, toasts.single().title)

        effectsJob.cancel()
        toastJob.cancel()
    }

    @Test
    fun `save ends quietly and shares nothing once the sign-in it made ended`() = test {
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull(), anyOrNull()))
            .thenReturn(Result.failure(PubkyContactError.SignInChanged))
        val effects = mutableListOf<CreateProfileEffect>()
        val toasts = mutableListOf<Toast>()
        val effectsJob = launch { sut.effects.collect { effects.add(it) } }
        val toastJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.onNameChange("Alice")
        advanceUntilIdle()
        sut.save()
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isSaving)
        assertTrue(effects.isEmpty())
        assertTrue(toasts.isEmpty())
        verify(publicPaykitRepo, never()).enableForNewProfile()

        effectsJob.cancel()
        toastJob.cancel()
    }

    @Test
    fun `save should not publish after a failed lookup for a signed-in pubky`() = test {
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow("pubkyalice"))
        whenever(pubkyRepo.fetchRemoteProfile(any())).thenReturn(Result.failure(CreateProfileTestAppError("timeout")))
        sut = CreateProfileViewModel(
            context = context,
            pubkyRepo = pubkyRepo,
            publicPaykitRepo = publicPaykitRepo,
            clock = clock,
            savedStateHandle = SavedStateHandle(),
        )

        sut.onNameChange("Alice")
        advanceUntilIdle()
        sut.save()
        advanceUntilIdle()

        verify(pubkyRepo, never()).createIdentity(any(), any(), any(), any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `a page opened for a signed-in pubky saves for that one alone`() = test {
        val publicKey = MutableStateFlow<String?>("pubkyring")
        whenever(pubkyRepo.publicKey).thenReturn(publicKey)
        whenever(pubkyRepo.fetchRemoteProfile(any()))
            .thenReturn(Result.failure(CreateProfileTestAppError("timeout")), Result.success(null))
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull(), eq("pubkyring")))
            .thenReturn(Result.failure(PubkyProfileIdentityChangedError()))
        val savedStateHandle = SavedStateHandle()
        val createPage = { CreateProfileViewModel(context, pubkyRepo, publicPaykitRepo, clock, savedStateHandle) }
        sut = createPage()
        sut.onNameChange("Alice")
        advanceUntilIdle()
        publicKey.value = null
        val effects = mutableListOf<CreateProfileEffect>()
        val toasts = mutableListOf<Toast>()
        val effectsJob = launch { sut.effects.collect { effects.add(it) } }
        val toastJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        // Looks the profile up again, then saves.
        sut.save()
        advanceUntilIdle()
        verify(pubkyRepo, times(2)).fetchRemoteProfile("pubkyring")
        sut.save()
        advanceUntilIdle()

        verify(pubkyRepo).createIdentity(any(), any(), any(), any(), anyOrNull(), eq("pubkyring"))
        assertEquals("Create failed" to null, toasts.single().run { title to description })
        assertTrue(effects.isEmpty())
        assertFalse(sut.uiState.value.isSaving)
        verify(publicPaykitRepo, never()).enableForNewProfile()
        // Also once Android restored the page.
        assertEquals("pubkyring", createPage().uiState.value.derivedPublicKey)

        effectsJob.cancel()
        toastJob.cancel()
    }

    @Test
    fun `a page opened with nobody signed in stays the wallet's own`() = test {
        clearInvocations(pubkyRepo)
        val publicKey = MutableStateFlow<String?>(null)
        whenever(pubkyRepo.publicKey).thenReturn(publicKey)
        whenever(pubkyRepo.hasStoredSecretKey()).thenReturn(true)
        whenever(pubkyRepo.fetchRemoteProfile(any()))
            .thenReturn(Result.failure(CreateProfileTestAppError("timeout")), Result.success(null))
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull(), anyOrNull()))
            .thenReturn(Result.failure(PubkyProfileIdentityChangedError()))
        val savedStateHandle = SavedStateHandle()
        val createPage = { CreateProfileViewModel(context, pubkyRepo, publicPaykitRepo, clock, savedStateHandle) }
        sut = createPage()
        sut.onNameChange("Alice")
        advanceUntilIdle()
        // A pubky Ring approved late.
        publicKey.value = "pubkyring"

        // Looks the profile up again, then saves.
        sut.save()
        advanceUntilIdle()
        sut.save()
        advanceUntilIdle()

        verify(pubkyRepo).createIdentity(any(), any(), any(), any(), anyOrNull(), isNull())
        // Also once Android restored the page.
        assertEquals("pubkyalice", createPage().uiState.value.derivedPublicKey)
        verify(pubkyRepo, times(3)).fetchRemoteProfile("pubkyalice")
        verify(pubkyRepo, never()).fetchRemoteProfile("pubkyring")
    }

    @Test
    fun `save should not publish after a failed lookup for a stored pubky`() = test {
        whenever(pubkyRepo.hasStoredSecretKey()).thenReturn(true)
        whenever(pubkyRepo.fetchRemoteProfile(any())).thenReturn(Result.failure(CreateProfileTestAppError("timeout")))
        sut = CreateProfileViewModel(
            context = context,
            pubkyRepo = pubkyRepo,
            publicPaykitRepo = publicPaykitRepo,
            clock = clock,
            savedStateHandle = SavedStateHandle(),
        )

        sut.onNameChange("Alice")
        advanceUntilIdle()
        sut.save()
        advanceUntilIdle()

        verify(pubkyRepo, never()).createIdentity(any(), any(), any(), any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `save should still create a new pubky when the lookup fails before sign-up`() = test {
        whenever(pubkyRepo.prepareSignUp(any()))
            .thenReturn(Result.failure(CreateProfileTestAppError("no relay")))
        whenever(pubkyRepo.fetchRemoteProfile(any()))
            .thenReturn(Result.failure(CreateProfileTestAppError("no homeserver")))
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull(), anyOrNull()))
            .thenReturn(Result.success(Unit))
        sut = CreateProfileViewModel(
            context = context,
            pubkyRepo = pubkyRepo,
            publicPaykitRepo = publicPaykitRepo,
            clock = clock,
            savedStateHandle = SavedStateHandle(),
        )

        sut.onNameChange("Alice")
        advanceUntilIdle()
        sut.save()
        advanceUntilIdle()

        verify(pubkyRepo).createIdentity(any(), any(), any(), any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `a new pubky without a record shows the form without reading a profile`() = test {
        clearInvocations(pubkyRepo)
        whenever(pubkyRepo.prepareSignUp(any())).thenReturn(Result.success(true))

        sut = createPage()
        advanceUntilIdle()

        verify(pubkyRepo).prepareSignUp("pubkyalice")
        verify(pubkyRepo, never()).fetchRemoteProfile(any())
        assertFalse(sut.uiState.value.isLoading)
        assertFalse(sut.uiState.value.isRestoring)
    }

    @Test
    fun `a new pubky with a record has its profile read and offered for restore`() = test {
        clearInvocations(pubkyRepo)
        whenever(pubkyRepo.fetchRemoteProfile(any()))
            .thenReturn(Result.success(PubkyProfile.placeholder("pubkyalice").copy(name = "Alice")))

        sut = createPage()
        advanceUntilIdle()

        verify(pubkyRepo).prepareSignUp("pubkyalice")
        verify(pubkyRepo).fetchRemoteProfile("pubkyalice")
        assertTrue(sut.uiState.value.isRestoring)
        assertEquals("Alice", sut.uiState.value.name)
    }

    @Test
    fun `a new pubky whose record can't be looked up has its profile read`() = test {
        clearInvocations(pubkyRepo)
        whenever(pubkyRepo.prepareSignUp(any()))
            .thenReturn(Result.failure(CreateProfileTestAppError("no relay")))

        sut = createPage()
        advanceUntilIdle()

        verify(pubkyRepo).prepareSignUp("pubkyalice")
        verify(pubkyRepo).fetchRemoteProfile("pubkyalice")
    }

    @Test
    fun `a stored pubky's record is not looked up ahead`() = test {
        clearInvocations(pubkyRepo)
        whenever(pubkyRepo.hasStoredSecretKey()).thenReturn(true)

        sut = createPage()
        advanceUntilIdle()

        verify(pubkyRepo, never()).prepareSignUp(any())
        verify(pubkyRepo).fetchRemoteProfile("pubkyalice")
    }

    @Test
    fun `an old look is renewed once while the user types`() = test {
        clearInvocations(pubkyRepo)
        whenever(pubkyRepo.prepareSignUp(any())).thenReturn(Result.success(true))
        sut = createPage()
        advanceUntilIdle()

        advanceTimeBy(CreateProfileViewModel.LOOK_RENEW_AFTER - 1.seconds)
        sut.onNameChange("A")
        advanceUntilIdle()
        verify(pubkyRepo).prepareSignUp(any())

        advanceTimeBy(1.seconds)
        sut.onNameChange("Al")
        sut.onNameChange("Ali")
        advanceTimeBy(CreateProfileViewModel.LOOK_RENEW_AFTER * 2)
        sut.onNameChange("Alic")
        advanceUntilIdle()
        verify(pubkyRepo, times(2)).prepareSignUp(any())
        verify(pubkyRepo).forgetRestoreBase()
    }

    @Test
    fun `a look is renewed after the clock went back`() = test {
        clearInvocations(pubkyRepo)
        whenever(pubkyRepo.prepareSignUp(any())).thenReturn(Result.success(true))
        advanceTimeBy(CreateProfileViewModel.LOOK_RENEW_AFTER)
        sut = createPage()
        advanceUntilIdle()

        clockSetBack = 1.seconds
        sut.onNameChange("A")
        advanceUntilIdle()

        verify(pubkyRepo, times(2)).prepareSignUp(any())
    }

    @Test
    fun `a new pubky with a record that can't be read is held until the profile is read`() = test {
        clearInvocations(pubkyRepo)
        // A second look would miss the record.
        whenever(pubkyRepo.prepareSignUp(any())).thenReturn(Result.success(false), Result.success(true))
        whenever(pubkyRepo.fetchRemoteProfile(any()))
            .thenReturn(Result.failure(CreateProfileTestAppError("timeout")))
        val toasts = mutableListOf<Toast>()
        val toastJob = launch { ToastEventBus.events.collect { toasts.add(it) } }
        sut = createPage()
        sut.onNameChange("Alice")
        advanceUntilIdle()

        repeat(2) {
            sut.save()
            advanceUntilIdle()
        }

        verify(pubkyRepo).prepareSignUp("pubkyalice")
        verify(pubkyRepo, times(3)).fetchRemoteProfile("pubkyalice")
        verify(pubkyRepo, never()).createIdentity(any(), any(), any(), any(), anyOrNull(), anyOrNull())
        assertTrue(sut.uiState.value.remoteLookupFailed)
        assertEquals("Error", toasts.last().title)

        toastJob.cancel()
    }

    @Test
    fun `a profile that turned up at save is read again without a look`() = test {
        clearInvocations(pubkyRepo)
        // A second look would miss the record.
        whenever(pubkyRepo.prepareSignUp(any())).thenReturn(Result.success(false), Result.success(true))
        whenever(pubkyRepo.fetchRemoteProfile(any()))
            .thenReturn(Result.success(null), Result.failure(CreateProfileTestAppError("timeout")))
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull(), anyOrNull()))
            .thenReturn(Result.failure(PubkyProfileChangedError(CreateProfileTestAppError("conflict"))))
        sut = createPage()
        sut.onNameChange("Alice")
        advanceUntilIdle()

        sut.save()
        advanceUntilIdle()

        verify(pubkyRepo).prepareSignUp(any())
        verify(pubkyRepo, times(2)).fetchRemoteProfile("pubkyalice")
        assertTrue(sut.uiState.value.remoteLookupFailed)
    }

    @Test
    fun `an answer that comes after the page was left is discarded`() = test {
        clearInvocations(pubkyRepo)
        val answered = CompletableDeferred<Unit>()
        whenever(pubkyRepo.prepareSignUp(any())).doSuspendableAnswer {
            withContext(NonCancellable) { answered.await() }
            Result.success(true)
        }
        val store = ViewModelStore()
        store.put("page", createPage())
        advanceUntilIdle()
        store.clear()
        verify(pubkyRepo).discardPreparedSignUp()

        answered.complete(Unit)
        advanceUntilIdle()

        verify(pubkyRepo, times(2)).discardPreparedSignUp()
    }

    @Test
    fun `a renewal that answers after the profile was saved is discarded`() = test {
        clearInvocations(pubkyRepo)
        val renewed = CompletableDeferred<Unit>()
        var looks = 0
        whenever(pubkyRepo.prepareSignUp(any())).doSuspendableAnswer {
            if (++looks > 1) renewed.await()
            Result.success(true)
        }
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull(), anyOrNull()))
            .thenReturn(Result.success(Unit))
        sut = createPage()
        advanceUntilIdle()
        advanceTimeBy(CreateProfileViewModel.LOOK_RENEW_AFTER)
        sut.onNameChange("Alice")
        advanceUntilIdle()
        sut.save()
        advanceUntilIdle()
        verify(pubkyRepo).discardPreparedSignUp()

        renewed.complete(Unit)
        advanceUntilIdle()

        verify(pubkyRepo, times(2)).discardPreparedSignUp()
    }

    @Test
    fun `leaving the page discards the look`() = test {
        clearInvocations(pubkyRepo)
        val store = ViewModelStore()
        store.put("page", createPage())
        advanceUntilIdle()

        store.clear()

        verify(pubkyRepo).discardPreparedSignUp()
    }

    private fun createPage() = CreateProfileViewModel(context, pubkyRepo, publicPaykitRepo, clock, SavedStateHandle())
}

private class CreateProfileTestAppError(message: String) : AppError(message)
