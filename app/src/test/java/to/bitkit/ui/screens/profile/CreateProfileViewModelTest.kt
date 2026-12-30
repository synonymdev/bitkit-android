package to.bitkit.ui.screens.profile

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.Toast
import to.bitkit.repositories.ProfileEditBase
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyProfileTagsNotSavedError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PublicPaykitRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CreateProfileViewModelTest : BaseUnitTest() {
    private val context: Context = mock()
    private val pubkyRepo: PubkyRepo = mock()
    private val publicPaykitRepo: PublicPaykitRepo = mock()

    private lateinit var sut: CreateProfileViewModel

    @Before
    fun setUp() {
        whenever(context.getString(R.string.profile__auth_error_title)).thenReturn("Authorization Failed")
        whenever(context.getString(R.string.profile__create_error)).thenReturn("Create failed")
        whenever(context.getString(R.string.common__error)).thenReturn("Error")
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow(null))
        whenever { pubkyRepo.deriveKeys() }.thenReturn(Result.success("pubkyalice" to "secret"))
        whenever { pubkyRepo.hasStoredSecretKey() }.thenReturn(false)
        whenever { pubkyRepo.fetchRemoteProfile(any()) }.thenReturn(Result.success(null))
        whenever { publicPaykitRepo.enableForNewProfile() }.thenReturn(Result.success(Unit))

        sut = CreateProfileViewModel(
            context = context,
            pubkyRepo = pubkyRepo,
            publicPaykitRepo = publicPaykitRepo,
        )
    }

    @Test
    fun `save should emit success effect without toast`() = test {
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), any())).thenReturn(Result.success(Unit))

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
            whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull())).doSuspendableAnswer {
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
            verify(pubkyRepo, times(1)).createIdentity(any(), any(), any(), any(), anyOrNull())
            verify(publicPaykitRepo, times(1)).enableForNewProfile()

            effectsJob.cancel()
        }
    }

    @Test
    fun `save works again after a failure`() = test {
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull()))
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
        verify(pubkyRepo, times(2)).createIdentity(any(), any(), any(), any(), anyOrNull())

        effectsJob.cancel()
    }

    @Test
    fun `save works again after it was cancelled at its end`() = test {
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull())).thenReturn(Result.success(Unit))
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
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull()))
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
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull()))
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
        )

        sut.onNameChange("Alice")
        advanceUntilIdle()
        sut.save()
        advanceUntilIdle()

        verify(pubkyRepo, never()).createIdentity(any(), any(), any(), any(), anyOrNull())
    }

    @Test
    fun `save should not publish after a failed lookup for a stored pubky`() = test {
        whenever(pubkyRepo.hasStoredSecretKey()).thenReturn(true)
        whenever(pubkyRepo.fetchRemoteProfile(any())).thenReturn(Result.failure(CreateProfileTestAppError("timeout")))
        sut = CreateProfileViewModel(
            context = context,
            pubkyRepo = pubkyRepo,
            publicPaykitRepo = publicPaykitRepo,
        )

        sut.onNameChange("Alice")
        advanceUntilIdle()
        sut.save()
        advanceUntilIdle()

        verify(pubkyRepo, never()).createIdentity(any(), any(), any(), any(), anyOrNull())
    }

    @Test
    fun `save should still create a new pubky when the lookup fails before sign-up`() = test {
        whenever(pubkyRepo.fetchRemoteProfile(any()))
            .thenReturn(Result.failure(CreateProfileTestAppError("no homeserver")))
        whenever(pubkyRepo.createIdentity(any(), any(), any(), any(), anyOrNull())).thenReturn(Result.success(Unit))
        sut = CreateProfileViewModel(
            context = context,
            pubkyRepo = pubkyRepo,
            publicPaykitRepo = publicPaykitRepo,
        )

        sut.onNameChange("Alice")
        advanceUntilIdle()
        sut.save()
        advanceUntilIdle()

        verify(pubkyRepo).createIdentity(any(), any(), any(), any(), anyOrNull())
    }
}

private class CreateProfileTestAppError(message: String) : AppError(message)
