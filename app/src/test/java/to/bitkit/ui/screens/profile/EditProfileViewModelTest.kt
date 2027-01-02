package to.bitkit.ui.screens.profile

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import app.cash.turbine.test
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletException
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doReturn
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
import to.bitkit.models.PubkyAppLinkError
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyProfileLink
import to.bitkit.models.Toast
import to.bitkit.repositories.ProfileDeletion
import to.bitkit.repositories.ProfileEditBase
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyProfileChangedError
import to.bitkit.repositories.PubkyProfileTagsNotSavedError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.services.PubkyProfileIdentityChangedError
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.pausedWalletError
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.PAUSED_TOAST
import to.bitkit.utils.AppError
import java.io.ByteArrayInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class EditProfileViewModelTest : BaseUnitTest() {
    companion object {
        private const val TEST_PUBLIC_KEY = "pubkyalice"
        private const val IMAGE_URL = "https://example.com/avatar.jpg"
        private val SIGN_IN = PubkySignIn(publicKey = TEST_PUBLIC_KEY, generation = 0)
    }

    private val context: Context = mock()
    private val pubkyRepo: PubkyRepo = mock()
    private val isWalletPaused = MutableStateFlow(false)
    private val paykitWalletService: PaykitWalletService = mock {
        on { isPaused } doReturn isWalletPaused
        onBlocking { hasSubscriptionsToEnd() } doReturn false
    }
    private val signIn = MutableStateFlow<PubkySignIn?>(null)

    @Test
    fun `pending deletion blocks duplicate actions and clears progress on failure`() = test {
        val sut = createSut()
        advanceUntilIdle()
        val result = CompletableDeferred<Result<ProfileDeletion>>()
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any())).doSuspendableAnswer { result.await() }

        sut.showDeleteConfirmation()
        sut.deleteProfile()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isDeleting)
        assertFalse(sut.uiState.value.isSaving)
        assertTrue(sut.uiState.value.isBusy)
        assertFalse(sut.uiState.value.showDeleteDialog)

        sut.deleteProfile()
        sut.retryDeleteProfile()
        sut.save()
        sut.disconnectProfile()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        verify(pubkyRepo, times(1)).deleteProfileWithSessionRetry(anyOrNull(), any())
        verify(pubkyRepo, never()).saveProfile(any(), any(), any(), any(), anyOrNull(), any())
        verify(pubkyRepo, never()).signOut(anyOrNull(), any(), any())
        assertFalse(sut.uiState.value.showDeleteDialog)

        result.complete(Result.failure(TestAppError("Offline")))
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isDeleting)
        assertFalse(sut.uiState.value.isBusy)
        assertTrue(sut.uiState.value.showDeleteFailureDialog)
    }

    @Test
    fun `pending save shows only save progress and blocks other actions`() = test {
        val sut = createSut()
        advanceUntilIdle()
        val result = CompletableDeferred<Result<Unit>>()
        whenever(
            pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any())
        ).doSuspendableAnswer { result.await() }

        sut.save()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isSaving)
        assertFalse(sut.uiState.value.isDeleting)
        assertTrue(sut.uiState.value.isBusy)

        sut.save()
        sut.deleteProfile()
        sut.retryDeleteProfile()
        sut.disconnectProfile()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        verify(pubkyRepo, times(1)).saveProfile(any(), any(), any(), any(), anyOrNull(), any())
        verify(pubkyRepo, never()).deleteProfileWithSessionRetry(anyOrNull(), any())
        verify(pubkyRepo, never()).forgetUnrestoredIdentity()
        assertFalse(sut.uiState.value.showDeleteDialog)

        result.complete(Result.failure(TestAppError("Offline")))
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isSaving)
        assertFalse(sut.uiState.value.isBusy)
    }

    @Test
    fun `updateLinkUrl should update existing profile link`() = test {
        val sut = createSut()
        advanceUntilIdle()

        sut.updateLinkUrl(0, "https://updated.example.com")

        assertEquals("https://updated.example.com", sut.uiState.value.links.first().url)
    }

    @Test
    fun `save does not send an existing link edited to a non-web value`() = test {
        val sut = createSut()
        advanceUntilIdle()
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any()))
            .thenReturn(Result.success(Unit))

        sut.onNameChange("Alice Renamed")
        sut.updateLinkUrl(0, "me@example.com")
        sut.save()
        advanceUntilIdle()

        verify(pubkyRepo, never()).saveProfile(any(), any(), any(), any(), anyOrNull(), any())
    }

    @Test
    fun `stored links are not checked while they are unchanged`() = test {
        val sut = createSut(links = listOf(PubkyProfileLink("x".repeat(101), "https://example.com")))
        advanceUntilIdle()
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any()))
            .thenReturn(Result.success(Unit))

        sut.onNameChange("Alice Renamed")
        sut.save()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.linkErrors.isEmpty())
        verify(pubkyRepo).saveProfile(any(), any(), any(), any(), anyOrNull(), any())
    }

    @Test
    fun `a stored link pubky app refuses blocks the save once links change`() = test {
        val sut = createSut(links = listOf(PubkyProfileLink("x".repeat(101), "https://example.com")))
        advanceUntilIdle()

        sut.addLink("Blog", "blog.example.com")
        sut.save()
        advanceUntilIdle()

        assertEquals(mapOf(0 to PubkyAppLinkError.LABEL_TOO_LONG), sut.uiState.value.linkErrors)
        verify(pubkyRepo, never()).saveProfile(any(), any(), any(), any(), anyOrNull(), any())

        sut.removeLink(0)

        assertTrue(sut.uiState.value.linkErrors.isEmpty())
    }

    @Test
    fun `a url edit that normalizes to the stored link leaves stored links unchecked`() = test {
        val sut = createSut(links = listOf(PubkyProfileLink("x".repeat(101), "https://example.com")))
        advanceUntilIdle()

        sut.updateLinkUrl(0, "example.com")

        assertTrue(sut.uiState.value.linkErrors.isEmpty())
    }

    @Test
    fun `an added link is held to the publisher limits`() = test {
        val sut = createSut()
        advanceUntilIdle()

        sut.addLink("Site", "example.com/" + "a".repeat(281))

        assertEquals(mapOf(1 to PubkyAppLinkError.URL_TOO_LONG), sut.uiState.value.linkErrors)
    }

    @Test
    fun `a stored url the url parser accepts does not block the save`() = test {
        val sut = createSut(links = listOf(PubkyProfileLink("Search", "https://example.com/?q=a|b")))
        advanceUntilIdle()

        sut.addLink("Blog", "blog.example.com")

        assertTrue(sut.uiState.value.linkErrors.isEmpty())
    }

    @Test
    fun `profile created in Bitkit keeps delete copy`() = test {
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any()))
            .thenReturn(Result.success(ProfileDeletion.COMPLETE))
        val sut = createSut()
        advanceUntilIdle()

        assertEquals(ProfileRemoval.DELETE, sut.uiState.value.removal)

        sut.deleteProfile()
        advanceUntilIdle()
        verify(context).getString(R.string.profile__delete_success)
        verify(context, never()).getString(R.string.profile__unlink_success)
    }

    @Test
    fun `only a deleted profile whose withdrawal is unconfirmed shows the warning`() = test {
        whenever(pubkyRepo.deleteProfileWithSessionRetry(SIGN_IN))
            .thenReturn(Result.success(ProfileDeletion.ADDRESSES_UNCONFIRMED))

        ToastEventBus.events.test {
            val profile = createSut()
            advanceUntilIdle()
            profile.deleteProfile()
            advanceUntilIdle()
            assertEquals(Toast.ToastType.WARNING, awaitItem().type)
            verify(context).getString(R.string.profile__delete_addresses_unconfirmed)
            verify(context, never()).getString(R.string.profile__delete_success)

            val ring = createSut(isRingIdentity = true)
            advanceUntilIdle()
            assertEquals(ProfileRemoval.UNLINK, ring.uiState.value.removal)
            ring.deleteProfile()
            advanceUntilIdle()
            assertEquals(Toast.ToastType.SUCCESS, awaitItem().type)
            verify(context).getString(R.string.profile__unlink_success)
            verify(context, times(1)).getString(R.string.profile__delete_addresses_unconfirmed)
            expectNoEvents()
        }
    }

    @Test
    fun `ring identity keeps loading until unlink copy is resolved`() = test {
        val ringCheck = CompletableDeferred<Boolean>()
        val sut = createSut(ringCheck = ringCheck)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isLoading)

        ringCheck.complete(true)
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isLoading)
        assertEquals(ProfileRemoval.UNLINK, sut.uiState.value.removal)
    }

    @Test
    fun `a relaunch onto the screen loads the profile once initialized before filling the form`() = test {
        val sut = createSut(signIn = PubkySignIn(publicKey = TEST_PUBLIC_KEY, generation = 0), notLoadedFirst = true)
        advanceUntilIdle()

        verifyBlocking(pubkyRepo) { loadProfile() }
        assertEquals("Alice", sut.uiState.value.name)
    }

    @Test
    fun `a relaunch onto the screen without a sign-in loads no profile`() = test {
        val sut = createSut(signIn = null, notLoadedFirst = true)
        advanceUntilIdle()

        verifyBlocking(pubkyRepo, never()) { loadProfile() }
        verify(pubkyRepo, times(1)).profileEditBase()
        assertEquals("", sut.uiState.value.name)
    }

    @Test
    fun `the ring check waits until the repository has initialized`() = test {
        val initialized = CompletableDeferred<Unit>()
        whenever { pubkyRepo.awaitInitialization() }.doSuspendableAnswer { initialized.await() }
        val sut = createSut(isRingIdentity = true)
        advanceUntilIdle()

        verifyBlocking(pubkyRepo, never()) { isRingAdoptedIdentity() }
        assertTrue(sut.uiState.value.isLoading)

        initialized.complete(Unit)
        advanceUntilIdle()

        assertEquals(ProfileRemoval.UNLINK, sut.uiState.value.removal)
    }

    @Test
    fun `a deletion a sign-in change stops ends quietly without the failure dialog`() = test {
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any())).thenReturn(
            Result.failure(PubkyContactError.SignInChanged),
        )
        val sut = createSut()
        advanceUntilIdle()

        sut.effects.test {
            sut.deleteProfile()
            advanceUntilIdle()
            expectNoEvents()
        }

        assertFalse(sut.uiState.value.showDeleteFailureDialog)
        assertFalse(sut.uiState.value.isDeleting)
        verify(context, never()).getString(R.string.profile__delete_success)
    }

    @Test
    fun `a save a sign-out stops ends quietly`() = test {
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any()))
            .thenReturn(Result.failure(PubkyContactError.SignInChanged))
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.effects.test {
            sut.save()
            advanceUntilIdle()
            expectNoEvents()
        }

        assertFalse(sut.uiState.value.isSaving)
        assertTrue(toasts.isEmpty())
        collectJob.cancel()
    }

    @Test
    fun `a save begun without a sign-in reports its failure`() = test {
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any()))
            .thenReturn(Result.failure(PubkyContactError.SignInChanged))
        val sut = createSut(signIn = null, storedPublicKey = null)
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.save()
        advanceUntilIdle()

        verify(pubkyRepo).saveProfile(any(), any(), any(), any(), anyOrNull(), argThat { this.signIn == null })
        assertFalse(sut.uiState.value.isSaving)
        assertEquals(Toast.ToastType.ERROR, toasts.single().type)
        assertEquals(null, toasts.single().description)
        collectJob.cancel()
    }

    @Test
    fun `a profile deletion belongs to the sign-in the screen loaded`() = test {
        val signIn = PubkySignIn(publicKey = TEST_PUBLIC_KEY, generation = 0)
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any()))
            .thenReturn(Result.success(ProfileDeletion.COMPLETE))
        val sut = createSut(signIn = signIn)
        advanceUntilIdle()
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(publicKey = "pubkyother", generation = 1))

        sut.deleteProfile()
        advanceUntilIdle()

        verify(pubkyRepo).deleteProfileWithSessionRetry(signIn)
    }

    @Test
    fun `an avatar upload a sign-out stops ends quietly on the sign-in the screen loaded`() = test {
        val signIn = PubkySignIn(publicKey = TEST_PUBLIC_KEY, generation = 0)
        val uri: Uri = mock()
        val resolver: ContentResolver = mock()
        whenever(context.contentResolver).thenReturn(resolver)
        whenever(resolver.openInputStream(uri)).thenReturn(ByteArrayInputStream(byteArrayOf(1)))
        whenever(pubkyRepo.uploadAvatar(any(), anyOrNull(), eq(signIn)))
            .thenReturn(Result.failure(PubkyContactError.SignInChanged))
        val sut = createSut(signIn = signIn)
        advanceUntilIdle()
        sut.onAvatarSelected(uri)
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.effects.test {
            sut.save()
            advanceUntilIdle()
            expectNoEvents()
        }

        assertFalse(sut.uiState.value.isSaving)
        assertTrue(toasts.isEmpty())
        verify(pubkyRepo).uploadAvatar(any(), anyOrNull(), eq(signIn))
        verify(pubkyRepo, never()).saveProfile(any(), any(), any(), any(), anyOrNull(), any())
        collectJob.cancel()
    }

    @Test
    fun `save creates a profile again that is only left as a copy, once it looked what is left`() = test {
        for (tags in listOf(listOf("friend"), listOf("friend", "work"))) {
            reset(pubkyRepo)
            val steps = mutableListOf<String>()
            val sut = createSut(revision = null, isDeletionOpen = true)
            stubLook(steps) { Result.success(ProfileEditBase(createProfile(emptyList()), null, signIn = SIGN_IN)) }
            stubPhotoSaves(steps) { Result.success(Unit) }
            advanceUntilIdle()
            (tags - "friend").forEach(sut::addTag)

            sut.save()
            advanceUntilIdle()

            assertEquals(listOf("look", "save Alice $IMAGE_URL on null"), steps)
            verify(pubkyRepo).saveProfile(
                eq("Alice"),
                eq("Hello"),
                any(),
                eq(tags),
                eq(IMAGE_URL),
                argThat { revision == null && !keepsDeletion },
            )
        }
    }

    @Test
    fun `after a failed deletion the form keeps what the user changed and takes the rest from what is left`() = test {
        val left = ProfileEditBase(
            createProfile(emptyList()).copy(bio = "Left", imageUrl = null, tags = listOf("friend", "other")),
            revision = null,
            signIn = SIGN_IN,
        )
        val steps = mutableListOf<String>()
        val sut = createSut()
        stubLook(steps) { Result.success(left) }
        stubPhotoSaves(steps) { Result.success(Unit) }
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any()))
            .thenReturn(Result.failure(TestAppError("Offline")))
        advanceUntilIdle()
        sut.onNameChange("Alicia")
        sut.addTag("work")

        sut.deleteProfile()
        advanceUntilIdle()

        sut.uiState.value.let {
            assertEquals("Alicia" to "Left", it.name to it.bio)
            assertEquals(listOf("friend", "other", "work"), it.tags.toList())
            assertTrue(it.links.isEmpty())
            assertNull(it.imageUrl)
        }
        sut.save()
        advanceUntilIdle()
        assertEquals(listOf("look", "save Alicia null on null"), steps)
    }

    @Test
    fun `a save that can't tell what a failed deletion left says so and keeps the draft`() = test {
        val steps = mutableListOf<String>()
        val sut = createSut()
        stubLook(steps) { Result.failure(TestAppError("Offline")) }
        stubPhotoSaves(steps) { Result.success(Unit) }
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any()))
            .thenReturn(Result.failure(TestAppError("Offline")))
        advanceUntilIdle()
        sut.onNameChange("Alicia")
        sut.deleteProfile()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.save()
        advanceUntilIdle()

        assertEquals(listOf("look", "look"), steps)
        assertEquals(Toast.ToastType.ERROR, toasts.single().type)
        assertEquals("Alicia", sut.uiState.value.name)
        assertFalse(sut.uiState.value.isSaving)
        collectJob.cancel()
    }

    @Test
    fun `a save refused after a failed deletion keeps the draft and the photo`() = test {
        val live = ProfileEditBase(createProfile(emptyList()).copy(bio = "Live"), "live", signIn = SIGN_IN)
        val steps = mutableListOf<String>()
        val sut = createSut()
        stubLook(steps) { Result.success(live) }
        stubPhotoSaves(steps) {
            val isRefused = steps.count { it.startsWith("save") } == 1
            if (isRefused) Result.failure(PubkyProfileChangedError(TestAppError("Changed"))) else Result.success(Unit)
        }
        whenever(pubkyRepo.uploadAvatar(any(), anyOrNull(), eq(SIGN_IN))).thenReturn(Result.success("pubky://avatar"))
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any()))
            .thenReturn(Result.failure(TestAppError("Offline")))
        selectAvatar(sut)
        sut.onNameChange("Alicia")
        sut.deleteProfile()
        advanceUntilIdle()

        sut.save()
        advanceUntilIdle()

        sut.uiState.value.let {
            assertEquals("Alicia" to "Live", it.name to it.bio)
            assertTrue(it.newAvatarBytes != null)
        }
        verifyBlocking(pubkyRepo, never()) { loadProfile() }
        sut.save()
        advanceUntilIdle()
        assertEquals(
            listOf("look", "save Alicia pubky://avatar on revision", "look", "save Alicia pubky://avatar on live"),
            steps,
        )
    }

    @Test
    fun `a new photo that fails once the profile is gone brings no old picture back`() = test {
        val gone = ProfileEditBase(createProfile(emptyList()).copy(imageUrl = null), null, signIn = SIGN_IN)
        val steps = mutableListOf<String>()
        val sut = createSut()
        stubLook(steps) { Result.success(gone) }
        stubPhotoSaves(steps) { Result.success(Unit) }
        whenever(pubkyRepo.uploadAvatar(any(), anyOrNull(), eq(SIGN_IN)))
            .thenReturn(Result.failure(TestAppError("Offline")))
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any()))
            .thenReturn(Result.failure(TestAppError("Offline")))
        selectAvatar(sut)
        sut.deleteProfile()
        advanceUntilIdle()

        sut.save()
        advanceUntilIdle()

        assertEquals(listOf("look", "save Alice null on null"), steps)
    }

    @Test
    fun `a profile pubky app doesn't have yet is saved before its new photo`() = test {
        val created = ProfileEditBase(createProfile(emptyList()).copy(name = "Fitted"), "created", signIn = SIGN_IN)
        // The user is told about the tags only when the save with the photo leaves them out too.
        val tagError = PubkyProfileTagsNotSavedError(created)
        listOf(Result.success(Unit), Result.failure<Unit>(tagError)).forEach { firstSave ->
            reset(pubkyRepo)
            val steps = mutableListOf<String>()
            stubPhotoSaves(steps) { if (steps.size == 1) firstSave else Result.success(Unit) }
            whenever(pubkyRepo.uploadAvatar(any(), anyOrNull(), eq(SIGN_IN))).doSuspendableAnswer {
                steps += "upload"
                Result.success("pubky://avatar")
            }
            val sut = createSut(revision = null)
            selectAvatar(sut)
            whenever(pubkyRepo.profileEditBase()).thenReturn(created)

            sut.effects.test {
                sut.save()
                advanceUntilIdle()
                assertEquals(EditProfileEffect.SaveSuccess, awaitItem())
            }

            assertEquals(
                listOf("save Alice $IMAGE_URL on null", "upload", "save Fitted pubky://avatar on created"),
                steps,
            )
        }
    }

    @Test
    fun `a new photo takes out no tag another phone added to what a deletion left`() = test {
        val stored = createProfile(emptyList()).copy(tags = listOf("friend", "theirs"))
        val saves = mutableListOf<Pair<List<String>, List<String>?>>()
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any())).doSuspendableAnswer {
            saves += it.getArgument<List<String>>(3) to it.getArgument<ProfileEditBase>(5).profile?.tags
            Result.success(Unit)
        }
        whenever(pubkyRepo.uploadAvatar(any(), anyOrNull(), eq(SIGN_IN))).thenReturn(Result.success("pubky://avatar"))
        val sut = createSut(revision = null)
        selectAvatar(sut)
        whenever(pubkyRepo.profileEditBase()).thenReturn(ProfileEditBase(stored, "created", signIn = SIGN_IN))

        sut.save()
        advanceUntilIdle()

        assertEquals(2, saves.size)
        assertEquals(listOf("friend") to listOf("friend"), saves.last())
    }

    @Test
    fun `a photo that fails on a new profile is told, and the next save goes on from that profile`() = test {
        val created = ProfileEditBase(createProfile(emptyList()), "created", signIn = SIGN_IN)
        val steps = mutableListOf<String>()
        stubPhotoSaves(steps) { Result.success(Unit) }
        whenever(pubkyRepo.uploadAvatar(any(), anyOrNull(), eq(SIGN_IN))).thenReturn(
            Result.failure(TestAppError("Offline")),
            Result.success("pubky://avatar"),
        )
        val sut = createSut(revision = null)
        selectAvatar(sut)
        whenever(pubkyRepo.profileEditBase()).thenReturn(created)
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.effects.test {
            sut.save()
            advanceUntilIdle()
            expectNoEvents()
            assertEquals(Toast.ToastType.ERROR, toasts.single().type)
            assertFalse(sut.uiState.value.isSaving)

            sut.save()
            advanceUntilIdle()
            assertEquals(EditProfileEffect.SaveSuccess, awaitItem())
        }

        assertEquals(listOf("save Alice $IMAGE_URL on null", "save Alice pubky://avatar on created"), steps)
        collectJob.cancel()
    }

    @Test
    fun `a save tried again sends the fields as pubky app took them, and what was typed since`() = test {
        val long = List(6) { PubkyProfileLink("Link $it", "https://example.com/$it") }
        val taken = createProfile(long.take(5)).copy(bio = "Fitted")
        val created = ProfileEditBase(taken, "created", signIn = SIGN_IN)
        // Without a photo it is the tags that failed.
        listOf(true, false).forEach { hasPhoto ->
            reset(pubkyRepo)
            val sut = createSut(links = long, revision = null)
            if (hasPhoto) selectAvatar(sut)
            advanceUntilIdle()
            whenever(pubkyRepo.profileEditBase()).thenReturn(created)
            whenever(pubkyRepo.uploadAvatar(any(), anyOrNull(), eq(SIGN_IN)))
                .thenReturn(Result.failure(TestAppError("Offline")), Result.success("pubky://avatar"))
            val saves = mutableListOf<List<Any?>>()
            whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any())).doSuspendableAnswer {
                saves.add(it.arguments.take(3))
                if (saves.size == 1) sut.onNameChange("Alicia")
                val hasFailed = saves.size == 1 && !hasPhoto
                if (hasFailed) Result.failure<Unit>(PubkyProfileTagsNotSavedError(created)) else Result.success(Unit)
            }

            sut.save()
            advanceUntilIdle()
            assertFalse(sut.uiState.value.isSaving)
            sut.save()
            advanceUntilIdle()

            assertEquals<List<List<Any?>>>(
                listOf(listOf("Alice", "Hello", long), listOf("Alicia", "Fitted", long.take(5))),
                saves,
            )
        }
    }

    @Test
    fun `a new profile that can't be saved uploads no photo`() = test {
        val steps = mutableListOf<String>()
        stubPhotoSaves(steps) { Result.failure(TestAppError("Offline")) }
        val sut = createSut(revision = null)
        selectAvatar(sut)

        sut.save()
        advanceUntilIdle()

        assertEquals(listOf("save Alice $IMAGE_URL on null"), steps)
        verify(pubkyRepo, never()).uploadAvatar(any(), anyOrNull(), anyOrNull())
        assertFalse(sut.uiState.value.isSaving)
    }

    @Test
    fun `a new photo of a profile pubky app has goes out before the one save`() = test {
        val steps = mutableListOf<String>()
        stubPhotoSaves(steps) { Result.success(Unit) }
        whenever(pubkyRepo.uploadAvatar(any(), anyOrNull(), eq(SIGN_IN))).doSuspendableAnswer {
            steps += "upload"
            Result.success("pubky://avatar")
        }
        val sut = createSut()
        selectAvatar(sut)

        sut.save()
        advanceUntilIdle()

        assertEquals(listOf("upload", "save Alice pubky://avatar on revision"), steps)
    }

    @Test
    fun `a save with a new photo counts the profile deletions from before the upload`() = test {
        val saved = mutableListOf<Long>()
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any())).doSuspendableAnswer {
            saved += it.getArgument<ProfileEditBase>(5).deletionGeneration
            Result.success(Unit)
        }
        var generation = 2L
        whenever(pubkyRepo.profileDeletionGeneration(SIGN_IN)).thenAnswer { generation }
        whenever(pubkyRepo.uploadAvatar(any(), anyOrNull(), eq(SIGN_IN))).doSuspendableAnswer {
            generation = 4L
            Result.success("pubky://avatar")
        }
        val sut = createSut()
        selectAvatar(sut)

        sut.save()
        advanceUntilIdle()

        assertEquals(listOf(2L), saved)
    }

    @Test
    fun `a retry after a sign-out that kept the identity deletes on its new sign-in, never another identity's`() =
        test {
            val signIn = PubkySignIn(publicKey = TEST_PUBLIC_KEY, generation = 0)
            val kept = PubkySignIn(publicKey = TEST_PUBLIC_KEY, generation = 1)
            whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any()))
                .thenReturn(Result.failure(TestAppError("revocation failed")), Result.success(ProfileDeletion.COMPLETE))
            val sut = createSut(signIn = signIn)
            advanceUntilIdle()
            sut.deleteProfile()
            advanceUntilIdle()
            assertTrue(sut.uiState.value.showDeleteFailureDialog)
            whenever(pubkyRepo.currentSignIn()).thenReturn(kept)

            sut.retryDeleteProfile()
            advanceUntilIdle()

            verify(pubkyRepo).deleteProfileWithSessionRetry(signIn)
            verify(pubkyRepo).deleteProfileWithSessionRetry(kept)

            whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(publicKey = "pubkyother", generation = 2))
            sut.retryDeleteProfile()
            advanceUntilIdle()
            verify(pubkyRepo, times(2)).deleteProfileWithSessionRetry(signIn)
        }

    @Test
    fun `a delete after a sign-out that kept the identity deletes on its new sign-in`() = test {
        val signIn = PubkySignIn(publicKey = TEST_PUBLIC_KEY, generation = 0)
        val kept = PubkySignIn(publicKey = TEST_PUBLIC_KEY, generation = 1)
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any()))
            .thenReturn(Result.failure(TestAppError("revocation failed")), Result.success(ProfileDeletion.COMPLETE))
        val sut = createSut(signIn = signIn)
        advanceUntilIdle()
        sut.deleteProfile()
        advanceUntilIdle()
        sut.dismissDeleteFailureDialog()
        whenever(pubkyRepo.currentSignIn()).thenReturn(kept)

        sut.deleteProfile()
        advanceUntilIdle()

        verify(pubkyRepo).deleteProfileWithSessionRetry(signIn)
        verify(pubkyRepo).deleteProfileWithSessionRetry(kept)
    }

    @Test
    fun `a sign-out from the failure dialog signs out only the identity the screen loaded`() = test {
        val signIn = PubkySignIn(publicKey = TEST_PUBLIC_KEY, generation = 0)
        val kept = PubkySignIn(publicKey = TEST_PUBLIC_KEY, generation = 1)
        whenever(pubkyRepo.signOut(anyOrNull(), any(), any()))
            .thenReturn(Result.success(Unit), Result.failure(PubkyContactError.SignInChanged))
        val sut = createSut(signIn = signIn)
        advanceUntilIdle()

        sut.effects.test {
            whenever(pubkyRepo.currentSignIn()).thenReturn(kept)
            sut.disconnectProfile()
            advanceUntilIdle()
            assertEquals(EditProfileEffect.DisconnectSuccess, awaitItem())

            whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(publicKey = "pubkyother", generation = 2))
            sut.disconnectProfile()
            advanceUntilIdle()
            expectNoEvents()
        }

        verify(pubkyRepo, times(2)).profileEditBase()
        verifyBlocking(pubkyRepo) { signOut(kept, false) }
        verifyBlocking(pubkyRepo) { signOut(signIn, false) }
        verifyBlocking(pubkyRepo, never()) { signOut(null, false) }
        verifyBlocking(pubkyRepo, never()) { forgetUnrestoredIdentity() }
    }

    @Test
    fun `a sign-out from a screen loaded signed out stays on the identity signed in since and reloads it`() = test {
        whenever(pubkyRepo.signOut(anyOrNull(), any(), any()))
            .thenReturn(Result.failure(PubkyContactError.SignInChanged))
        val sut = createSut(signIn = null)
        advanceUntilIdle()
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(publicKey = "pubkyother", generation = 1))

        sut.effects.test {
            sut.disconnectProfile()
            advanceUntilIdle()
            expectNoEvents()
        }

        verify(pubkyRepo, times(2)).profileEditBase()
        verifyBlocking(pubkyRepo) { forgetUnrestoredIdentity() }
        verifyBlocking(pubkyRepo) { signOut(null, true) }
    }

    @Test
    fun `a disconnect or save paykit fails shows a retry hint`() = test {
        val failure = Result.failure<Unit>(WalletException.Storage(StorageException.InUse()))
        whenever(pubkyRepo.signOut(anyOrNull(), any(), any())).thenReturn(failure)
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any())).thenReturn(failure)
        val sut = createSut()
        whenever(context.getString(R.string.other__try_again)).thenReturn("Please try again.")
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.disconnectProfile()
        advanceUntilIdle()
        sut.save()
        advanceUntilIdle()

        assertEquals(List(2) { "Please try again." }, toasts.map { it.description })
        collectJob.cancel()
    }

    @Test
    fun `a save without a session of the identity says only that it failed`() = test {
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any()))
            .thenReturn(Result.failure(AppError(PubkyProfileIdentityChangedError())))
        val sut = createSut()
        whenever(context.getString(R.string.profile__edit_save_error)).thenReturn("Failed to save profile")
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.save()
        advanceUntilIdle()

        assertEquals(listOf("Failed to save profile" to null), toasts.map { it.title to it.description })
        collectJob.cancel()
    }

    @Test
    fun `a sign-out another identity overtook drops the edits made for the identity the screen loaded`() = test {
        val other = PubkySignIn(publicKey = "pubkyother", generation = 1)
        val uri: Uri = mock()
        val resolver: ContentResolver = mock()
        whenever(context.contentResolver).thenReturn(resolver)
        whenever(resolver.openInputStream(uri)).thenReturn(ByteArrayInputStream(byteArrayOf(1)))
        whenever(pubkyRepo.signOut(anyOrNull(), any(), any()))
            .thenReturn(Result.failure(PubkyContactError.SignInChanged))
        val sut = createSut()
        advanceUntilIdle()
        sut.onNameChange("Alice Renamed")
        sut.onAvatarSelected(uri)
        advanceUntilIdle()
        whenever(pubkyRepo.currentSignIn()).thenReturn(other)
        whenever(pubkyRepo.profileEditBase()).thenReturn(ProfileEditBase(null, null, signIn = other))
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow(other.publicKey))

        sut.disconnectProfile()
        advanceUntilIdle()

        val state = sut.uiState.value
        assertEquals(other.publicKey, state.publicKey)
        assertEquals("", state.name)
        assertTrue(state.links.isEmpty())
        assertNull(state.imageUrl)
        assertNull(state.newAvatarUri)
        assertNull(state.newAvatarBytes)
    }

    @Test
    fun `a sign-out another sign-out overtook leaves the screen once no one is signed in`() = test {
        whenever(pubkyRepo.signOut(anyOrNull(), any(), any()))
            .thenReturn(Result.failure(PubkyContactError.SignInChanged))
        val sut = createSut()
        advanceUntilIdle()
        whenever(pubkyRepo.currentSignIn()).thenReturn(null)

        sut.effects.test {
            sut.disconnectProfile()
            advanceUntilIdle()
            assertEquals(EditProfileEffect.DisconnectSuccess, awaitItem())
        }

        verify(pubkyRepo, times(1)).profileEditBase()
    }

    @Test
    fun `a sign-out from a screen loaded signed out forgets the unrestored identity and signs nothing out`() = test {
        val sut = createSut(signIn = null)
        advanceUntilIdle()
        whenever { pubkyRepo.forgetUnrestoredIdentity() }.thenReturn(Result.success(true))

        sut.effects.test {
            sut.disconnectProfile()
            advanceUntilIdle()
            assertEquals(EditProfileEffect.DisconnectSuccess, awaitItem())
        }

        verifyBlocking(pubkyRepo) { forgetUnrestoredIdentity() }
        verifyBlocking(pubkyRepo, never()) { signOut(anyOrNull(), any(), any()) }
    }

    @Test
    fun `a save after a sign-out that kept the identity saves on its new sign-in, never another identity's`() =
        test {
            val signIn = PubkySignIn(publicKey = TEST_PUBLIC_KEY, generation = 0)
            val kept = PubkySignIn(publicKey = TEST_PUBLIC_KEY, generation = 1)
            whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any()))
                .thenReturn(Result.success(Unit))
            val sut = createSut(signIn = signIn)
            advanceUntilIdle()

            whenever(pubkyRepo.currentSignIn()).thenReturn(kept)
            sut.save()
            advanceUntilIdle()
            whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(publicKey = "pubkyother", generation = 2))
            sut.save()
            advanceUntilIdle()

            verify(pubkyRepo).saveProfile(any(), any(), any(), any(), anyOrNull(), argThat { this.signIn == kept })
            verify(pubkyRepo).saveProfile(any(), any(), any(), any(), anyOrNull(), argThat { this.signIn == signIn })
        }

    @Test
    fun `a deletion an active subscription refuses leads to the subscriptions, and says when they end`() = test {
        val endsAt = Instant.fromEpochMilliseconds(1)
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any())).thenReturn(
            Result.failure(TestAppError("Offline")),
            Result.failure(PubkyContactError.ActiveSubscription(endsAt)),
            Result.failure(PubkyContactError.ActiveSubscription()),
        )
        val sut = createSut()
        advanceUntilIdle()
        sut.deleteProfile()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showDeleteFailureDialog)

        for (end in listOf(endsAt, null)) {
            sut.retryDeleteProfile()
            advanceUntilIdle()

            assertTrue(sut.uiState.value.showSubscriptionsDialog)
            assertEquals(end, sut.uiState.value.subscriptionsEndAt)
            assertFalse(sut.uiState.value.showDeleteFailureDialog)
        }

        sut.dismissSubscriptionsDialog()
        assertFalse(sut.uiState.value.showSubscriptionsDialog)
    }

    @Test
    fun `what a deletion ends is what the user was told, also when tried again`() = test {
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any()))
            .thenReturn(Result.failure(TestAppError("Offline")))
        whenever(paykitWalletService.hasSubscriptionsToEnd()).thenReturn(true)
        val sut = createSut()
        advanceUntilIdle()

        sut.showDeleteConfirmation()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showDeleteDialog)
        assertTrue(sut.uiState.value.endsSubscriptions)
        sut.deleteProfile()
        advanceUntilIdle()
        sut.retryDeleteProfile()
        advanceUntilIdle()
        verify(pubkyRepo, times(2)).deleteProfileWithSessionRetry(SIGN_IN, true)

        whenever(paykitWalletService.hasSubscriptionsToEnd()).thenReturn(false)
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.endsSubscriptions)
        sut.deleteProfile()
        advanceUntilIdle()
        verify(pubkyRepo).deleteProfileWithSessionRetry(SIGN_IN, false)
    }

    @Test
    fun `a subscription the user wasn't told of has the question asked again with it`() = test {
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any()))
            .thenReturn(Result.failure(PubkyContactError.SubscriptionsToEnd), Result.success(ProfileDeletion.COMPLETE))
        val sut = createSut()
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.endsSubscriptions)

        sut.deleteProfile()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.showDeleteDialog)
        assertTrue(sut.uiState.value.endsSubscriptions)
        assertFalse(sut.uiState.value.showDeleteFailureDialog)
        assertFalse(sut.uiState.value.isDeleting)

        sut.deleteProfile()
        advanceUntilIdle()
        verify(pubkyRepo).deleteProfileWithSessionRetry(SIGN_IN, true)
        assertFalse(sut.uiState.value.showDeleteDialog)
    }

    @Test
    fun `a tap on delete asks once, however long the wallet takes to say what runs`() = test {
        val answer = CompletableDeferred<Boolean>()
        whenever(paykitWalletService.hasSubscriptionsToEnd()).doSuspendableAnswer { answer.await() }
        val sut = createSut()
        advanceUntilIdle()

        sut.showDeleteConfirmation()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.showDeleteDialog)
        verify(paykitWalletService, times(1)).hasSubscriptionsToEnd()

        answer.complete(true)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showDeleteDialog)
    }

    @Test
    fun `a deletion is open from the tap on delete until its last question is answered`() = test {
        val answer = CompletableDeferred<Boolean>()
        whenever(paykitWalletService.hasSubscriptionsToEnd()).doSuspendableAnswer { answer.await() }
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any())).thenReturn(
            Result.failure(PubkyContactError.SubscriptionsToEnd),
            Result.failure(TestAppError("Offline")),
            Result.failure(PubkyContactError.ActiveSubscription()),
        )
        val sut = createSut()
        advanceUntilIdle()
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.uiState.map { it.isDeletionOpen }.distinctUntilChanged().toList(seen)
        }

        sut.showDeleteConfirmation()
        runCurrent()
        assertFalse(sut.uiState.value.showDeleteDialog)
        assertEquals(listOf(false, true), seen)

        answer.complete(false)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showDeleteDialog)
        sut.deleteProfile()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showDeleteDialog)
        sut.deleteProfile()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showDeleteFailureDialog)
        sut.retryDeleteProfile()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showSubscriptionsDialog)
        // Not for a moment in between.
        assertEquals(listOf(false, true), seen)

        sut.dismissSubscriptionsDialog()
        runCurrent()
        assertEquals(listOf(false, true, false), seen)
    }

    @Test
    fun `a check that a save overtook asks nothing, and leaves no deletion open`() = test {
        val answer = CompletableDeferred<Boolean>()
        whenever(paykitWalletService.hasSubscriptionsToEnd()).doSuspendableAnswer { answer.await() }
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any()))
            .doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        sut.save()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isSaving)

        answer.complete(true)
        advanceUntilIdle()

        assertFalse(sut.uiState.value.showDeleteDialog)
        assertFalse(sut.uiState.value.isDeletionOpen)
    }

    @Test
    fun `the deferred restore closes the way to the subscriptions too`() = test {
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any()))
            .thenReturn(Result.failure(PubkyContactError.ActiveSubscription()))
        val sut = createSut(signIn = null)
        advanceUntilIdle()
        sut.deleteProfile()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showSubscriptionsDialog)

        restoreWhileOpen()

        assertFalse(sut.uiState.value.showSubscriptionsDialog)
    }

    @Test
    fun `a paused phone says so instead of asking to confirm a deletion, and asks once it goes on here`() = test {
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }
        isWalletPaused.value = true

        sut.showDeleteConfirmation()
        advanceUntilIdle()

        assertEquals(PAUSED_TOAST, toasts.single().testTag)
        assertFalse(sut.uiState.value.showDeleteDialog)

        isWalletPaused.value = false
        advanceUntilIdle()
        assertFalse(sut.uiState.value.showDeleteDialog, "Only a tap asks")

        sut.showDeleteConfirmation()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.showDeleteDialog)
        assertEquals(1, toasts.size)
        verify(pubkyRepo, never()).deleteProfileWithSessionRetry(anyOrNull(), any())
        collectJob.cancel()
    }

    @Test
    fun `a deletion that finds the phone paused says so without the failure dialog, also when tried again`() = test {
        val paused = pausedWalletError()
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any())).thenReturn(
            Result.failure(TestAppError("Offline")),
            Result.failure(PaykitRequestsError.WalletPaused()),
            Result.failure(paused),
        )
        val sut = createSut()
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }
        sut.deleteProfile()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showDeleteFailureDialog)

        sut.retryDeleteProfile()
        advanceUntilIdle()
        sut.deleteProfile()
        advanceUntilIdle()

        assertEquals(listOf<String?>(PAUSED_TOAST, PAUSED_TOAST), toasts.map { it.testTag })
        assertFalse(sut.uiState.value.showDeleteFailureDialog)
        assertFalse(sut.uiState.value.isDeleting)
        collectJob.cancel()
    }

    @Test
    fun `a sign-out from a screen loaded before the deferred restore signs out the identity it restored`() = test {
        val sut = createSut(signIn = null)
        advanceUntilIdle()
        val restored = restoreWhileOpen()

        sut.effects.test {
            sut.disconnectProfile()
            advanceUntilIdle()
            assertEquals(EditProfileEffect.DisconnectSuccess, awaitItem())
        }

        verifyBlocking(pubkyRepo) { signOut(restored, false) }
        verifyBlocking(pubkyRepo, never()) { forgetUnrestoredIdentity() }
    }

    @Test
    fun `a save from a screen loaded before the deferred restore saves on the sign-in it restored`() = test {
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any()))
            .thenReturn(Result.success(Unit))
        val sut = createSut(signIn = null)
        advanceUntilIdle()
        val restored = restoreWhileOpen()

        sut.save()
        advanceUntilIdle()

        verify(pubkyRepo).saveProfile(any(), any(), any(), any(), anyOrNull(), argThat { this.signIn == restored })
    }

    @Test
    fun `edits wait for the deferred restore and start from the profile it loads`() = test {
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any()))
            .thenReturn(Result.success(Unit))
        val sut = createSut(signIn = null)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isRestoring)
        sut.onNameChange("Alice Renamed")
        sut.onBioChange("")
        sut.removeTag(0)
        sut.save()
        advanceUntilIdle()
        assertEquals("Alice", sut.uiState.value.name)
        assertEquals(1, sut.uiState.value.tags.size)
        verify(pubkyRepo, never()).saveProfile(any(), any(), any(), any(), anyOrNull(), any())

        val restored = restoreWhileOpen()
        assertFalse(sut.uiState.value.isRestoring)
        assertTrue(sut.uiState.value.links.isEmpty())
        sut.onNameChange("Alice Renamed")
        sut.save()
        advanceUntilIdle()

        verify(pubkyRepo).saveProfile(
            eq("Alice Renamed"),
            eq("Hello"),
            eq(emptyList()),
            eq(listOf("friend")),
            eq("https://example.com/avatar.jpg"),
            argThat { this.signIn == restored },
        )
    }

    @Test
    fun `the deferred restore closes the delete dialogs while its profile loads`() = test {
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any()))
            .thenReturn(Result.failure(TestAppError("Offline")))
        val sut = createSut(signIn = null)
        advanceUntilIdle()
        sut.deleteProfile()
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        assertTrue(sut.uiState.value.showDeleteFailureDialog)
        assertTrue(sut.uiState.value.showDeleteDialog)
        val profileLoad = CompletableDeferred<Unit>()
        whenever { pubkyRepo.loadProfile() }.doSuspendableAnswer { profileLoad.await() }
        val restored = PubkySignIn(publicKey = TEST_PUBLIC_KEY, generation = 1)
        whenever(pubkyRepo.profileEditBase()).thenReturn(ProfileEditBase(null, null, signIn = restored))

        signIn.value = restored
        advanceUntilIdle()
        sut.showDeleteConfirmation()

        assertTrue(sut.uiState.value.isLoading)
        assertFalse(sut.uiState.value.showDeleteDialog)
        assertFalse(sut.uiState.value.showDeleteFailureDialog)
        whenever(pubkyRepo.profileEditBase())
            .thenReturn(ProfileEditBase(createProfile(emptyList()), "revision", signIn = restored))
        profileLoad.complete(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLoading)
        assertFalse(sut.uiState.value.isRestoring)
        assertFalse(sut.uiState.value.showDeleteDialog)
    }

    @Test
    fun `a load the deferred restore replaced leaves the screen to the restored profile`() = test {
        val firstRingCheck = CompletableDeferred<Boolean>()
        val sut = createSut(signIn = null, ringCheck = firstRingCheck, laterRingCheck = false)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoading)

        restoreWhileOpen()
        assertFalse(sut.uiState.value.isLoading)
        assertFalse(sut.uiState.value.isRestoring)
        firstRingCheck.complete(true)
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isRestoring)
        assertEquals(ProfileRemoval.DELETE, sut.uiState.value.removal)
        assertTrue(sut.uiState.value.links.isEmpty())
    }

    @Test
    fun `dismissDeleteFailureDialog should hide retry dialog`() = test {
        whenever(pubkyRepo.deleteProfileWithSessionRetry(anyOrNull(), any())).thenReturn(
            Result.failure(TestAppError("expired session")),
        )

        val sut = createSut()
        advanceUntilIdle()
        sut.deleteProfile()
        advanceUntilIdle()

        sut.dismissDeleteFailureDialog()

        assertFalse(sut.uiState.value.showDeleteFailureDialog)
    }

    private fun createSut(
        isRingIdentity: Boolean = false,
        ringCheck: CompletableDeferred<Boolean>? = null,
        laterRingCheck: Boolean? = null,
        links: List<PubkyProfileLink> = listOf(PubkyProfileLink("Website", "https://example.com")),
        signIn: PubkySignIn? = SIGN_IN,
        revision: String? = "revision",
        notLoadedFirst: Boolean = false,
        storedPublicKey: String? = TEST_PUBLIC_KEY,
        isDeletionOpen: Boolean = false,
    ): EditProfileViewModel {
        whenever(context.getString(any<Int>())).thenReturn("")
        if (ringCheck != null) {
            val stub = whenever { pubkyRepo.isRingAdoptedIdentity() }.doSuspendableAnswer { ringCheck.await() }
            if (laterRingCheck != null) stub.thenReturn(laterRingCheck)
        } else {
            whenever { pubkyRepo.isRingAdoptedIdentity() }.thenReturn(isRingIdentity)
        }
        whenever { pubkyRepo.forgetUnrestoredIdentity() }.thenReturn(Result.success(false))
        whenever(pubkyRepo.profile).thenReturn(MutableStateFlow(createProfile(links)))
        val loaded = ProfileEditBase(createProfile(links), revision, signIn = signIn)
        if (notLoadedFirst) {
            whenever(pubkyRepo.profileEditBase()).thenReturn(ProfileEditBase(null, null, signIn = signIn), loaded)
        } else {
            whenever(pubkyRepo.profileEditBase()).thenReturn(loaded)
        }
        whenever(pubkyRepo.isProfileDeletionOpen).thenReturn(flowOf(isDeletionOpen))
        whenever { pubkyRepo.reloadAfterFailedDeletion(any()) }.thenReturn(Result.success(loaded))
        // A deferred restore clears the published key with the sign-in; the stored identity's key stays readable.
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow(signIn?.publicKey))
        whenever { pubkyRepo.storedIdentityPublicKey() }.thenReturn(storedPublicKey)
        whenever(pubkyRepo.signIn).thenReturn(this.signIn)

        return EditProfileViewModel(
            context = context,
            pubkyRepo = pubkyRepo,
            paykitWalletService = paykitWalletService,
        )
    }

    private fun stubLook(steps: MutableList<String>, look: () -> Result<ProfileEditBase>) {
        whenever { pubkyRepo.reloadAfterFailedDeletion(any()) }.doSuspendableAnswer {
            steps += "look"
            look()
        }
    }

    private suspend fun stubPhotoSaves(steps: MutableList<String>, save: () -> Result<Unit>) {
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any())).doSuspendableAnswer {
            steps += "save ${it.arguments[0]} ${it.arguments[4]} on ${it.getArgument<ProfileEditBase>(5).revision}"
            save()
        }
    }

    private fun TestScope.selectAvatar(sut: EditProfileViewModel) {
        advanceUntilIdle()
        val uri: Uri = mock()
        val resolver: ContentResolver = mock()
        whenever(context.contentResolver).thenReturn(resolver)
        whenever(resolver.openInputStream(uri)).thenReturn(ByteArrayInputStream(byteArrayOf(1)))
        sut.onAvatarSelected(uri)
        advanceUntilIdle()
    }

    // The deferred session restore signs the saved identity in while the screen is open.
    private fun TestScope.restoreWhileOpen(): PubkySignIn {
        val restored = PubkySignIn(publicKey = TEST_PUBLIC_KEY, generation = 1)
        whenever(pubkyRepo.profileEditBase())
            .thenReturn(ProfileEditBase(createProfile(emptyList()), "revision", signIn = restored))
        whenever(pubkyRepo.currentSignIn()).thenReturn(restored)
        signIn.value = restored
        advanceUntilIdle()
        return restored
    }

    private fun createProfile(links: List<PubkyProfileLink>) = PubkyProfile(
        publicKey = TEST_PUBLIC_KEY,
        name = "Alice",
        bio = "Hello",
        imageUrl = IMAGE_URL,
        links = links,
        tags = listOf("friend").toImmutableList(),
        status = null,
    )
}

private class TestAppError(message: String) : AppError(message)
