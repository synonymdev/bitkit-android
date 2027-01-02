package to.bitkit.ui.screens.profile

import android.content.Context
import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.data.PubkyCachedProfile
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyProfileLink
import to.bitkit.models.Toast
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.repositories.ProfileEditBase
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyProfileDeletionOpenError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.repositories.RingSignInError
import to.bitkit.repositories.RingSignInRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.forEachCase
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SHOWN_KEY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
private val SIGN_IN = PubkySignIn(publicKey = "pubkyalice", generation = 0)

@OptIn(ExperimentalCoroutinesApi::class)
class ProfileViewModelTest : BaseUnitTest() {
    private val context: Context = mock()
    private val pubkyRepo: PubkyRepo = mock()
    private val paykitAppsRepo = mock<PaykitAppsRepo> { on { canListApps() } doReturn false }
    private val ringSignInRepo: RingSignInRepo = mock()

    @Test
    fun `saved public profile is shown without enabling edits while restoration waits`() = test {
        val profile = createProfile()
        val readOnly = MutableStateFlow<PubkyProfile?>(null)
        val authenticated = MutableStateFlow<PubkyProfile?>(null)
        val publicKey = MutableStateFlow<String?>(null)
        val restore = CompletableDeferred<Boolean>()
        var profileAvailable = false
        val sut = createSut(
            profileFlow = authenticated,
            publicKeyFlow = publicKey,
            readOnlyProfileFlow = readOnly,
            onLoadProfile = {
                if (profileAvailable) authenticated.value = profile else readOnly.value = profile
            },
            onRestore = { restore.await() },
        )
        sut.uiState.test {
            advanceUntilIdle()
            expectMostRecentItem().let {
                assertEquals(profile, it.profile)
                assertEquals(profile.publicKey, it.publicKey)
                assertFalse(it.canEdit)
            }
            sut.addTag("Bitcoin")
            sut.removeTag("Founder")
            advanceUntilIdle()
            verify(pubkyRepo, never()).saveProfile(any(), any(), any(), any(), any(), any())

            restore.complete(false)
            advanceUntilIdle()
            assertEquals(profile, expectMostRecentItem().profile)

            publicKey.value = profile.publicKey
            advanceUntilIdle()
            assertFalse(sut.uiState.value.canEdit)
            sut.loadProfile()
            advanceUntilIdle()
            assertEquals(profile, sut.uiState.value.profile)
            assertFalse(sut.uiState.value.canEdit)

            profileAvailable = true
            sut.loadProfile()
            advanceUntilIdle()
            assertTrue(expectMostRecentItem().canEdit)
        }
    }

    @Test
    fun `init loads the profile unless a profile load is in flight`() = test {
        val loaded = createProfile()
        listOf(
            InitLoadCase("none loaded", profile = null, isLoading = false, loads = 1),
            InitLoadCase("loaded for the current key", profile = loaded, isLoading = false, loads = 1),
            InitLoadCase("loaded for another key", loaded.copy(publicKey = "pubkybob"), isLoading = false, loads = 1),
            InitLoadCase("load in flight", profile = null, isLoading = true, loads = 0),
        ).forEachCase({ it.name }) { case ->
            clearInvocations(pubkyRepo)
            val sut = createSut(case.profile, isLoading = case.isLoading)
            advanceUntilIdle()

            verify(pubkyRepo, times(case.loads).description(case.name)).loadProfile()
            assertEquals(case.profile, sut.uiState.value.profile, case.name)
        }
    }

    @Test
    fun `init loads once more only when the in-flight load fails or lacks tags`() = test {
        listOf(
            Triple("succeeds", createProfile(), 0),
            Triple("fails", null, 1),
            Triple(LACKS_TAGS, createProfile(tags = emptyList()), 1),
        ).forEachCase({ it.first }) { (case, loaded, loads) ->
            clearInvocations(pubkyRepo)
            whenever(pubkyRepo.isMissingTags).thenReturn(case == LACKS_TAGS)
            val profileFlow = MutableStateFlow<PubkyProfile?>(null)
            val isLoadingFlow = MutableStateFlow(true)
            createSut(
                profileFlow = profileFlow,
                isLoadingFlow = isLoadingFlow,
                onLoadProfile = {
                    isLoadingFlow.value = true
                    isLoadingFlow.value = false
                },
            )
            advanceUntilIdle()

            profileFlow.value = loaded
            isLoadingFlow.value = false
            advanceUntilIdle()

            verify(pubkyRepo, times(loads).description(case)).loadProfile()
        }
    }

    @Test
    fun `retry loads the profile even when it is already loaded`() = test {
        val sut = createSut(createProfile())
        advanceUntilIdle()

        sut.loadProfile()
        advanceUntilIdle()

        verify(pubkyRepo, times(2)).loadProfile()
    }

    @Test
    fun `retry asks ring instead of loading the profile only when ring removed bitkit from it`() = test {
        val sut = createSut(createProfile())
        advanceUntilIdle()
        clearInvocations(pubkyRepo)

        whenever { ringSignInRepo.reconnectRemoved() }.thenReturn(Result.success(true))
        sut.retry()
        advanceUntilIdle()
        verify(pubkyRepo, never()).loadProfile()

        whenever { ringSignInRepo.reconnectRemoved() }.thenReturn(Result.success(false))
        sut.retry()
        advanceUntilIdle()
        verify(pubkyRepo).loadProfile()
    }

    @Test
    fun `a retry that finds the user ended the sign-in in ring asks ring in the same tap`() = test {
        var isAskedAgain = false
        var isRemoved = false
        val sut = createSut(
            publicKey = null,
            onRestore = {
                isRemoved = isAskedAgain
                false
            },
        )
        doAnswer { isAskedAgain = true }.whenever(pubkyRepo).askAgainForRevocation()
        val answers = mutableListOf<Boolean>()
        whenever { ringSignInRepo.reconnectRemoved() }
            .doSuspendableAnswer { Result.success(isRemoved.also { answers += it }) }
        advanceUntilIdle()

        sut.retry()
        advanceUntilIdle()

        assertEquals(listOf(false, true), answers)
        verifyBlocking(pubkyRepo, times(2)) { restoreSessionIfNeeded() }
    }

    @Test
    fun `how asking ring again failed is told once the app is unlocked`() = test {
        val sut = createSut(createProfile())
        whenever { ringSignInRepo.reconnectRemoved() }.thenReturn(Result.failure(RingSignInError()))
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }
        advanceUntilIdle()

        sut.retry()
        advanceUntilIdle()

        assertTrue(toasts.single().waitsForUnlock)
        collectJob.cancel()
    }

    @Test
    fun `initial state is seeded from the repository`() = test {
        val profile = createProfile()
        val sut = createSut(profile = profile, isLoading = true)

        assertEquals(profile, sut.uiState.value.profile)
        assertEquals("pubkyalice", sut.uiState.value.publicKey)
        assertTrue(sut.uiState.value.isLoading)
    }

    @Test
    fun `cached profile shows while loading only when its owner is the public key`() = test {
        listOf(
            Triple("same owner", "pubkyalice" to "pubkyalice", true),
            Triple("other owner", "pubkyalice" to "pubkybob", false),
            Triple("no public key", null to "pubkyalice", false),
        ).forEachCase({ it.first }) { (case, keys, shown) ->
            clearInvocations(pubkyRepo)
            val (publicKey, owner) = keys
            val cachedProfile = createCachedProfile(publicKey = owner)
            val sut = createSut(publicKey = publicKey, isLoading = true, cachedProfile = cachedProfile)

            assertEquals(cachedProfile.takeIf { shown }, sut.uiState.value.cachedProfile, case)
        }
    }

    @Test
    fun `first state shows the cached profile for the load started in init`() = test {
        val isLoadingFlow = MutableStateFlow(false)
        val cachedProfile = createCachedProfile(publicKey = "pubkyalice")
        val sut = createSut(
            isLoadingFlow = isLoadingFlow,
            cachedProfile = cachedProfile,
            onLoadProfile = { isLoadingFlow.value = true },
        )

        assertTrue(sut.uiState.value.isLoading)
        assertEquals(cachedProfile, sut.uiState.value.cachedProfile)
    }

    @Test
    fun `failed load hides the cached profile so the retry state shows`() = test {
        val isLoadingFlow = MutableStateFlow(true)
        val sut = createSut(
            isLoadingFlow = isLoadingFlow,
            cachedProfile = createCachedProfile(publicKey = "pubkyalice"),
        )

        sut.uiState.test {
            assertNotNull(awaitItem().cachedProfile)

            isLoadingFlow.value = false

            val state = awaitItem()
            assertNull(state.profile)
            assertFalse(state.isLoading)
            assertNull(state.cachedProfile)
        }
    }

    @Test
    fun `session restore keeps loading and shows the cached profile only once its key is known`() = test {
        val publicKeyFlow = MutableStateFlow<String?>(null)
        val isRestoringFlow = MutableStateFlow(true)
        val cachedProfile = createCachedProfile(publicKey = "pubkyalice")
        val sut = createSut(
            publicKeyFlow = publicKeyFlow,
            isRestoringFlow = isRestoringFlow,
            cachedProfile = cachedProfile,
        )
        advanceUntilIdle()

        sut.uiState.test {
            var state = awaitItem()
            assertTrue(state.isLoading)
            assertNull(state.cachedProfile)

            publicKeyFlow.value = "pubkyalice"
            state = awaitItem()
            assertTrue(state.isLoading)
            assertEquals(cachedProfile, state.cachedProfile)

            isRestoringFlow.value = false
            state = awaitItem()
            assertFalse(state.isLoading)
            assertNull(state.cachedProfile)
        }
    }

    @Test
    fun `profile retry stays loading until session and profile are available`() = test {
        val sut = createSut()
        advanceUntilIdle()
        val restore = CompletableDeferred<Unit>()
        val loaded = CompletableDeferred<Unit>()
        whenever(pubkyRepo.restoreSessionIfNeeded()).doSuspendableAnswer {
            restore.await()
            false
        }
        whenever(pubkyRepo.loadProfile()).doSuspendableAnswer { loaded.await() }
        clearInvocations(pubkyRepo)

        sut.uiState.test {
            awaitItem()
            sut.loadProfile()
            advanceUntilIdle()
            assertTrue(sut.uiState.value.isLoading)
            verify(pubkyRepo, never()).loadProfile()

            sut.loadProfile()
            restore.complete(Unit)
            advanceUntilIdle()
            assertTrue(sut.uiState.value.isLoading)
            verify(pubkyRepo, times(1)).restoreSessionIfNeeded()
            loaded.complete(Unit)
            advanceUntilIdle()
            assertFalse(sut.uiState.value.isLoading)
            whenever(pubkyRepo.restoreSessionIfNeeded()).thenReturn(true)
            clearInvocations(pubkyRepo)
            sut.loadProfile()
            advanceUntilIdle()
            verify(pubkyRepo, never()).loadProfile()
            assertFalse(sut.uiState.value.isLoading)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `cached profile keeps profile edits disabled until the profile loads`() = test {
        val sut = createSut(isLoading = true, cachedProfile = createCachedProfile(publicKey = "pubkyalice"))
        advanceUntilIdle()

        sut.addTag("Bitcoin")
        sut.removeTag("Founder")
        advanceUntilIdle()

        assertNull(sut.uiState.value.profile)
        verify(pubkyRepo, never()).saveProfile(any(), any(), any(), any(), any(), any())
    }

    @Test
    fun `tags never change while only the copy of a profile being deleted is left`() = test {
        val profile = createProfile()
        val isDeletionOpen = MutableStateFlow(true)
        val sut = createSut(
            profile = profile,
            publicKey = profile.publicKey,
            revision = null,
            isDeletionOpen = isDeletionOpen,
        )
        sut.uiState.test {
            advanceUntilIdle()
            expectMostRecentItem().let {
                assertTrue(it.canEdit)
                assertFalse(it.canEditTags)
            }
            isDeletionOpen.value = false
            advanceUntilIdle()
            assertTrue(expectMostRecentItem().canEditTags)
            sut.removeTag(profile.tags.first())
            advanceUntilIdle()
            // The save itself refuses once a deletion is open, also from a sheet opened before it began.
            verify(pubkyRepo).saveProfile(any(), any(), any(), any(), any(), argThat { keepsDeletion })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `tags can't change any more once a deletion left only the copy of the profile`() = test {
        val profile = createProfile()
        val isOnPubkyApp = MutableStateFlow(true)
        val sut = createSut(
            profile = profile,
            publicKey = profile.publicKey,
            isOnPubkyApp = isOnPubkyApp,
            isDeletionOpen = MutableStateFlow(true),
        )
        sut.uiState.test {
            advanceUntilIdle()
            assertTrue(expectMostRecentItem().canEditTags)

            isOnPubkyApp.value = false
            advanceUntilIdle()

            expectMostRecentItem().let {
                assertTrue(it.canEdit)
                assertFalse(it.canEditTags)
            }
        }
    }

    @Test
    fun `a tag refused as a deletion is still open says that the profile wasn't deleted yet`() = test {
        val sut = createSut(createProfile(), revision = null)
        whenever(context.getString(R.string.profile__delete_error_description)).thenReturn("Not deleted yet")
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any()))
            .thenReturn(Result.failure(PubkyProfileDeletionOpenError))
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.removeTag("Founder")
        advanceUntilIdle()

        assertEquals("Not deleted yet", toasts.single().description)
        collectJob.cancel()
    }

    @Test
    fun `tags of a profile that is still there change after a deletion that failed`() = test {
        val profile = createProfile()
        val sut = createSut(
            profile = profile,
            publicKey = profile.publicKey,
            isDeletionOpen = MutableStateFlow(true),
        )
        sut.uiState.test {
            advanceUntilIdle()
            assertTrue(expectMostRecentItem().canEditTags)
            sut.removeTag(profile.tags.first())
            advanceUntilIdle()
            verify(pubkyRepo).saveProfile(any(), any(), any(), any(), any(), any())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `adding an existing tag closes the sheet without saving`() = test {
        val sut = createSut(createProfile())
        advanceUntilIdle()

        sut.uiState.test {
            var state = awaitItem()
            while (state.profile == null) state = awaitItem()
            sut.showAddTagSheet()
            assertTrue(awaitItem().showAddTagSheet)

            sut.addTag("Founder")
            assertFalse(awaitItem().showAddTagSheet)
        }
        verify(pubkyRepo, never()).saveProfile(any(), any(), any(), any(), any(), any())
    }

    @Test
    fun `sign out signs out only the identity shown when its dialog opened`() = test {
        val shown = PubkySignIn(publicKey = SHOWN_KEY, generation = 0)
        val signIn = MutableStateFlow<PubkySignIn?>(shown)
        val sut = createSut(createProfile(), publicKey = SHOWN_KEY, signIn = signIn)
        advanceUntilIdle()
        whenever(pubkyRepo.signOut(anyOrNull(), any(), any())).thenReturn(Result.success(Unit))

        sut.effects.test {
            sut.showSignOutConfirmation()
            sut.signOut()
            advanceUntilIdle()
            assertEquals(ProfileEffect.SignedOut, awaitItem())

            sut.showSignOutConfirmation()
            val other = PubkySignIn(publicKey = "pubkyother", generation = 1)
            signIn.value = other
            advanceUntilIdle()
            assertFalse(sut.uiState.value.showSignOutDialog)
            whenever(pubkyRepo.signOut(anyOrNull(), any(), any()))
                .thenReturn(Result.failure(PubkyContactError.SignInChanged))
            sut.signOut()
            advanceUntilIdle()
            expectNoEvents()
        }

        verifyBlocking(pubkyRepo, times(2)) { signOut(shown, false) }
        verifyBlocking(pubkyRepo, never()) { forgetUnrestoredIdentity() }
        verifyBlocking(pubkyRepo, times(2)) { signOut(anyOrNull(), any(), any()) }
    }

    @Test
    fun `a tag added from a sheet opened for another identity is never saved`() = test {
        val signIn = MutableStateFlow<PubkySignIn?>(SIGN_IN)
        val sut = createSut(createProfile(tags = listOf("Founder")), signIn = signIn)
        advanceUntilIdle()
        sut.showAddTagSheet()
        val other = PubkySignIn(publicKey = "pubkyother", generation = 1)
        signIn.value = other
        whenever(pubkyRepo.profileEditBase()).thenReturn(ProfileEditBase(createProfile(), "revision", signIn = other))
        advanceUntilIdle()
        assertFalse(sut.uiState.value.showAddTagSheet)

        sut.addTag("Bitcoin")
        advanceUntilIdle()

        verify(pubkyRepo, never()).saveProfile(any(), any(), any(), any(), anyOrNull(), any())
    }

    @Test
    fun `a tag update a sign-out stops ends quietly`() = test {
        val sut = createSut(createProfile(tags = listOf("Founder", "Bitcoin")))
        // After createSut, whose own stub saves.
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any()))
            .thenReturn(Result.failure(PubkyContactError.SignInChanged))
        advanceUntilIdle()
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.removeTag("Founder")
        advanceUntilIdle()

        assertTrue(toasts.isEmpty())
        verify(pubkyRepo).saveProfile(any(), any(), any(), any(), anyOrNull(), any())
        collectJob.cancel()
    }

    @Test
    fun `removeTag saves the profile without the selected tag`() = test {
        val sut = createSut(createProfile(tags = listOf("Founder", "Bitcoin")))
        advanceUntilIdle()

        sut.removeTag("Founder")
        advanceUntilIdle()

        verify(pubkyRepo).saveProfile(
            name = eq("Alice"),
            bio = eq("Builder"),
            links = any(),
            tags = eq(listOf("Bitcoin")),
            imageUrl = eq("https://example.com/avatar.png"),
            editBase = any(),
        )
    }

    @Test
    fun `rapid tag removals are serialized against the latest profile`() = test {
        val profileFlow = MutableStateFlow<PubkyProfile?>(
            createProfile(tags = listOf("Founder", "Bitcoin")),
        )
        val sut = createSut(profileFlow = profileFlow)
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), any(), any())).doSuspendableAnswer {
            val tags = it.getArgument<List<String>>(3)
            profileFlow.value = requireNotNull(profileFlow.value).copy(tags = tags)
            Result.success(Unit)
        }
        advanceUntilIdle()

        sut.removeTag("Founder")
        sut.removeTag("Bitcoin")
        advanceUntilIdle()

        inOrder(pubkyRepo).apply {
            verify(pubkyRepo).saveProfile(any(), any(), any(), eq(listOf("Bitcoin")), any(), any())
            verify(pubkyRepo).saveProfile(any(), any(), any(), eq(emptyList()), any(), any())
        }
        assertEquals(emptyList(), profileFlow.value?.tags)
    }

    @Test
    fun `double tap removal does not remove a neighboring tag`() = test {
        val profileFlow = MutableStateFlow<PubkyProfile?>(
            createProfile(tags = listOf("Founder", "Bitcoin")),
        )
        val sut = createSut(profileFlow = profileFlow)
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), any(), any())).doSuspendableAnswer {
            val tags = it.getArgument<List<String>>(3)
            profileFlow.value = requireNotNull(profileFlow.value).copy(tags = tags)
            Result.success(Unit)
        }
        advanceUntilIdle()

        sut.removeTag("Founder")
        sut.removeTag("Founder")
        advanceUntilIdle()

        verify(pubkyRepo, times(1)).saveProfile(any(), any(), any(), eq(listOf("Bitcoin")), any(), any())
        assertEquals(listOf("Bitcoin"), profileFlow.value?.tags)
    }

    @Test
    fun `failed tag save keeps the add sheet open for retry`() = test {
        val sut = createSut(createProfile())
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), any(), any()))
            .thenReturn(Result.failure(ProfileTestAppError("save failed")))
        advanceUntilIdle()

        sut.uiState.test {
            var state = awaitItem()
            while (state.profile == null) state = awaitItem()
            sut.showAddTagSheet()
            assertTrue(awaitItem().showAddTagSheet)

            sut.addTag("Bitcoin")
            advanceUntilIdle()

            assertTrue(sut.uiState.value.showAddTagSheet)
        }
    }

    @Test
    fun `authorized apps are offered only while signed in with a wallet that can list them`() = test {
        val signIn = MutableStateFlow<PubkySignIn?>(SIGN_IN)
        val sut = createSut(profile = createProfile(), signIn = signIn)

        sut.uiState.test {
            advanceUntilIdle()
            assertFalse(expectMostRecentItem().showsAuthorizedApps)

            whenever { paykitAppsRepo.canListApps() }.thenReturn(true)
            signIn.value = PubkySignIn(publicKey = "pubkybob", generation = 1)
            advanceUntilIdle()
            assertTrue(expectMostRecentItem().showsAuthorizedApps)

            signIn.value = null
            advanceUntilIdle()
            assertFalse(expectMostRecentItem().showsAuthorizedApps)
        }
    }

    @Test
    fun `authorized apps are offered or not as the key was shared or removed while the user was away`() = test {
        val sut = createSut(profile = createProfile(), signIn = MutableStateFlow(SIGN_IN))

        sut.uiState.test {
            for (isListed in listOf(true, false)) {
                whenever { paykitAppsRepo.canListApps() }.thenReturn(isListed)
                sut.onResume()
                advanceUntilIdle()
                assertEquals(isListed, expectMostRecentItem().showsAuthorizedApps)
            }
        }
    }

    private fun createSut(
        profile: PubkyProfile? = null,
        profileFlow: MutableStateFlow<PubkyProfile?> = MutableStateFlow(profile),
        readOnlyProfileFlow: MutableStateFlow<PubkyProfile?> = MutableStateFlow(null),
        publicKey: String? = "pubkyalice",
        publicKeyFlow: MutableStateFlow<String?> = MutableStateFlow(publicKey),
        isLoading: Boolean = false,
        isLoadingFlow: MutableStateFlow<Boolean> = MutableStateFlow(isLoading),
        isRestoringFlow: MutableStateFlow<Boolean> = MutableStateFlow(false),
        cachedProfile: PubkyCachedProfile? = null,
        signIn: MutableStateFlow<PubkySignIn?> = MutableStateFlow(SIGN_IN),
        revision: String? = "revision",
        isOnPubkyApp: MutableStateFlow<Boolean> = MutableStateFlow(revision != null),
        isDeletionOpen: MutableStateFlow<Boolean> = MutableStateFlow(false),
        onLoadProfile: () -> Unit = {},
        onRestore: suspend () -> Boolean = { false },
    ): ProfileViewModel {
        whenever(context.getString(any<Int>())).thenReturn("")
        whenever { pubkyRepo.forgetUnrestoredIdentity() }.thenReturn(Result.success(false))
        whenever(pubkyRepo.profile).thenReturn(profileFlow)
        whenever(pubkyRepo.profileEditBase()).thenAnswer {
            ProfileEditBase(profileFlow.value, revision, signIn = signIn.value)
        }
        whenever(pubkyRepo.isProfileDeletionOpen).thenReturn(isDeletionOpen)
        whenever(pubkyRepo.isProfileOnPubkyApp).thenReturn(isOnPubkyApp)
        whenever(pubkyRepo.signIn).thenReturn(signIn)
        whenever(pubkyRepo.currentSignIn()).thenAnswer { signIn.value }
        whenever(pubkyRepo.readOnlyProfile).thenReturn(readOnlyProfileFlow)
        whenever(pubkyRepo.publicKey).thenReturn(publicKeyFlow)
        whenever(pubkyRepo.isLoadingProfile).thenReturn(isLoadingFlow)
        whenever(pubkyRepo.isRestoringSession).thenReturn(isRestoringFlow)
        whenever(pubkyRepo.cachedProfile).thenReturn(MutableStateFlow(cachedProfile))
        whenever { pubkyRepo.restoreSessionIfNeeded() }.doSuspendableAnswer { onRestore() }
        whenever { pubkyRepo.loadProfile() }.thenAnswer { onLoadProfile() }
        whenever { pubkyRepo.signOut() }.thenReturn(Result.success(Unit))
        whenever { pubkyRepo.saveProfile(any(), any(), any(), any(), any(), any()) }.thenReturn(Result.success(Unit))

        return ProfileViewModel(
            context = context,
            pubkyRepo = pubkyRepo,
            paykitAppsRepo = paykitAppsRepo,
            ringSignInRepo = ringSignInRepo,
        )
    }

    private fun createCachedProfile(publicKey: String) = PubkyCachedProfile(
        publicKey = publicKey,
        name = "Alice",
        imageUri = "pubky://avatar",
    )

    private fun createProfile(tags: List<String> = listOf("Founder")) = PubkyProfile(
        publicKey = "pubkyalice",
        name = "Alice",
        bio = "Builder",
        imageUrl = "https://example.com/avatar.png",
        links = listOf(PubkyProfileLink("Website", "https://example.com")),
        tags = tags,
        status = null,
    )
}

private const val LACKS_TAGS = "lacks tags"

private class InitLoadCase(val name: String, val profile: PubkyProfile?, val isLoading: Boolean, val loads: Int)

private class ProfileTestAppError(message: String) : AppError(message)
