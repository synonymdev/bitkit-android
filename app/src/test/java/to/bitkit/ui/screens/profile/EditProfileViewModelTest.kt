package to.bitkit.ui.screens.profile

import android.content.Context
import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import com.synonym.paykit.PaykitException
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.ext.toLocalizedTimestamp
import to.bitkit.models.PubkyAppLinkError
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyProfileLink
import to.bitkit.models.Toast
import to.bitkit.repositories.ProfileEditBase
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyProfileOwner
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.services.PaykitProfileLogout
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EditProfileViewModelTest : BaseUnitTest() {
    companion object { private const val TEST_PUBLIC_KEY = "pubkyalice" }
    private val context: Context = mock()
    private val pubkyRepo: PubkyRepo = mock()
    private val fixture = ProfileRemovalUiFixture(pubkyRepo)

    @Test
    fun `fixed term refusal preserves expiry and offers only fresh local confirmation`() = test {
        val previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val sut = createSut()
            val endsAt = 1_800_000_000_000L
            whenever(pubkyRepo.prepareProfileDeletion(fixture.original))
                .thenReturn(Result.failure(PubkyContactError.ActiveProfileSubscriptions(endsAt)))
            advanceUntilIdle()
            ToastEventBus.events.test {
                sut.showDeleteConfirmation()
                advanceUntilIdle()
                awaitItem()
            }
            verify(context).getString(R.string.subscriptions__expires_date, endsAt.toLocalizedTimestamp())
            assertFalse(sut.uiState.value.showDeleteDialog)
            assertFalse(sut.uiState.value.showDeleteFailureDialog)
            assertTrue(sut.uiState.value.canDisconnectLocally)
            assertNull(fixture.store.pendingAttempt())
            verify(fixture.privateRepo, never()).withProfileDeletionPaused<Unit>(any())
            verify(pubkyRepo, never()).deleteProfile(any(), any())
            sut.showLocalDisconnectConfirmation()
            advanceUntilIdle()
            assertTrue(sut.uiState.value.showDeleteDialog)
            assertTrue(sut.uiState.value.isLocalDisconnect)
            assertNull(fixture.store.pendingAttempt())
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun `active subscriptions refuse confirmation without starting cleanup`() = test {
        val sut = createSut()
        whenever(pubkyRepo.prepareProfileDeletion(fixture.original))
            .thenReturn(Result.failure(PubkyContactError.ActiveSubscription))
        advanceUntilIdle()
        ToastEventBus.events.test {
            sut.showDeleteConfirmation()
            advanceUntilIdle()
            assertEquals("End active subscriptions first", awaitItem().description)
        }
        assertFalse(sut.uiState.value.showDeleteDialog)
        assertFalse(sut.uiState.value.showDeleteFailureDialog)
        assertTrue(sut.uiState.value.canDisconnectLocally)
        assertNull(fixture.store.pendingAttempt())
        verify(fixture.privateRepo, never()).withProfileDeletionPaused<Unit>(any())
        verify(pubkyRepo, never()).deleteProfile(any(), any())
    }

    @Test
    fun `subscription refusal offers fresh local confirmation without remote cleanup`() = test {
        val sut = createSut()
        whenever(pubkyRepo.prepareProfileDeletion(fixture.original))
            .thenReturn(Result.failure(PubkyContactError.ActiveSubscription))
        advanceUntilIdle()
        sut.showLocalDisconnectConfirmation()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.showDeleteDialog)
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        sut.showLocalDisconnectConfirmation()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showDeleteDialog)
        assertTrue(sut.uiState.value.isLocalDisconnect)
        assertNull(fixture.store.pendingAttempt())
        sut.dismissDeleteDialog()
        sut.deleteProfile()
        advanceUntilIdle()
        verify(pubkyRepo, never()).finishProfileRemovalLocally()
        sut.showLocalDisconnectConfirmation()
        advanceUntilIdle()
        sut.effects.test {
            sut.deleteProfile()
            advanceUntilIdle()
            assertIs<EditProfileEffect.RemovalCompleted>(awaitItem())
        }
        verify(pubkyRepo, times(1)).prepareProfileDeletion(fixture.original)
        verify(pubkyRepo, never()).deleteProfile(any(), any())
        verify(pubkyRepo, never()).removeBitkitPaymentEndpointsForRemoval(any(), any(), any(), any())
        verify(pubkyRepo, never()).executeProfileLogout(any())
        verify(fixture.privateRepo, never()).removePublishedEndpointsForProfileRemoval(any())
        assertNull(fixture.store.pendingAttempt())
    }

    @Test
    fun `fresh local disconnect never recaptures the replacement screen owner`() = test {
        val sut = createSut()
        whenever(pubkyRepo.prepareProfileDeletion(fixture.original))
            .thenReturn(Result.failure(PubkyContactError.ActiveSubscription))
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        fixture.current = PubkyProfileOwner(PubkySignIn(TEST_PUBLIC_KEY, 3), 3)
        sut.showLocalDisconnectConfirmation()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.showDeleteDialog)
        assertNull(fixture.store.pendingAttempt())
        verify(pubkyRepo, never()).finishProfileRemovalLocally()
    }

    @Test
    fun `subscription beginning after confirmation prevents endpoint withdrawal and marker`() = test {
        val sut = createSut()
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        doAnswer { throw PubkyContactError.ActiveSubscription }
            .whenever(pubkyRepo).validateProfileDeletion(fixture.deletion)
        ToastEventBus.events.test {
            sut.deleteProfile()
            advanceUntilIdle()
            assertEquals("End active subscriptions first", awaitItem().description)
        }
        assertNull(fixture.store.pendingAttempt())
        assertFalse(sut.uiState.value.showDeleteFailureDialog)
        assertTrue(sut.uiState.value.canDisconnectLocally)
        verify(fixture.privateRepo, never()).removePublishedEndpointsForProfileRemoval(any())
        verify(pubkyRepo, never()).deleteProfile(any(), any())
    }

    @Test
    fun `late subscription rejection retains durable removal and explicit review`() = test {
        val sut = createSut()
        whenever(pubkyRepo.deleteProfile(eq(fixture.deletion), any()))
            .thenReturn(Result.failure(PubkyContactError.ActiveSubscription))
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        sut.deleteProfile()
        advanceUntilIdle()
        assertNotNull(fixture.store.pendingAttempt())
        assertTrue(sut.uiState.value.showDeleteFailureDialog)
        verify(pubkyRepo, never()).executeProfileLogout(any())
        sut.retryDeleteProfile()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showDeleteDialog)
        verify(pubkyRepo, times(1)).deleteProfile(eq(fixture.deletion), any())
    }

    @Test
    fun `confirmation is required and consumed once`() = test {
        val sut = createSut()
        advanceUntilIdle()
        sut.deleteProfile()
        advanceUntilIdle()
        verify(pubkyRepo, never()).deleteProfile(any(), any())
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showDeleteDialog)
        sut.effects.test {
            sut.deleteProfile()
            sut.deleteProfile()
            advanceUntilIdle()
            val effect = assertIs<EditProfileEffect.RemovalCompleted>(awaitItem())
            assertTrue(sut.isRemovalCurrent(effect))
            fixture.current = PubkyProfileOwner(PubkySignIn(TEST_PUBLIC_KEY, 3), 3)
            assertFalse(sut.isRemovalCurrent(effect))
            expectNoEvents()
        }
        verify(pubkyRepo, times(1)).deleteProfile(eq(fixture.deletion), any())
        assertNull(fixture.store.pendingAttempt())
    }

    @Test
    fun `completed removal shows success only for its ended owner`() = test {
        val sut = createSut()
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        ToastEventBus.events.test {
            sut.deleteProfile()
            advanceUntilIdle()
            val toast = expectMostRecentItem()
            assertEquals(Toast.ToastType.SUCCESS, toast.type)
            assertEquals("Profile deleted", toast.title)
        }
    }

    @Test
    fun `uncertain deletion review reads state and requires fresh confirmation`() = test {
        val sut = createSut()
        whenever(
            pubkyRepo.deleteProfile(eq(fixture.deletion), any())
        ).thenReturn(Result.failure(TestAppError("lost response")))
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        sut.deleteProfile()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showDeleteFailureDialog)
        assertNotNull(fixture.store.pendingAttempt())
        sut.retryDeleteProfile()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showDeleteDialog)
        verify(pubkyRepo, times(2)).prepareProfileDeletion(fixture.original)
        verify(pubkyRepo, times(1)).deleteProfile(eq(fixture.deletion), any())
        sut.dismissDeleteDialog()
        assertTrue(sut.uiState.value.showDeleteFailureDialog)
        sut.deleteProfile()
        advanceUntilIdle()
        verify(pubkyRepo, times(1)).deleteProfile(eq(fixture.deletion), any())
    }

    @Test
    fun `failed review removes retired grant action and preserves local confirmation`() = test {
        val sut = createSut()
        whenever(pubkyRepo.deleteProfile(eq(fixture.deletion), any()))
            .thenReturn(Result.failure(TestAppError("lost response")))
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        sut.deleteProfile()
        advanceUntilIdle()
        val attempt = assertNotNull(fixture.store.pendingAttempt())
        assertTrue(sut.uiState.value.canReviewRemoval)

        whenever(pubkyRepo.validateProfileLogout(any())).thenAnswer {
            it.getArgument<PaykitProfileLogout>(0).revoke()
            throw TestAppError("Original grant no longer active")
        }
        ToastEventBus.events.test {
            sut.retryDeleteProfile()
            advanceUntilIdle()
            assertEquals(Toast.ToastType.ERROR, awaitItem().type)
            expectNoEvents()
        }

        assertFalse(sut.uiState.value.canReviewRemoval)
        assertTrue(sut.uiState.value.showDeleteFailureDialog)
        assertFalse(sut.uiState.value.showDeleteDialog)
        assertEquals(attempt, fixture.store.pendingAttempt())
        verify(pubkyRepo, times(1)).deleteProfile(eq(fixture.deletion), any())
        verify(pubkyRepo, never()).executeProfileLogout(any())
        verify(pubkyRepo, never()).finishProfileRemovalLocally()

        sut.disconnectProfile()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showDeleteDialog)
        assertTrue(sut.uiState.value.isLocalDisconnect)
        assertEquals(attempt, fixture.store.pendingAttempt())
        sut.dismissDeleteDialog()
        sut.deleteProfile()
        advanceUntilIdle()
        verify(pubkyRepo, never()).finishProfileRemovalLocally()
        assertEquals(attempt, fixture.store.pendingAttempt())
    }

    @Test
    fun `failure disconnect asks again and never replays remote cleanup`() = test {
        val sut = createSut()
        whenever(
            pubkyRepo.deleteProfile(eq(fixture.deletion), any())
        ).thenReturn(Result.failure(TestAppError("lost response")))
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        sut.deleteProfile()
        advanceUntilIdle()
        sut.disconnectProfile()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showDeleteDialog)
        assertTrue(sut.uiState.value.isLocalDisconnect)
        verify(pubkyRepo, never()).finishProfileRemovalLocally()
        ToastEventBus.events.test {
            sut.effects.test {
                sut.deleteProfile()
                advanceUntilIdle()
                assertIs<EditProfileEffect.RemovalCompleted>(awaitItem())
            }
            assertEquals("Pubky unlinked", expectMostRecentItem().title)
        }
        verify(pubkyRepo, times(1)).deleteProfile(eq(fixture.deletion), any())
        verify(pubkyRepo, never()).executeProfileLogout(any())
        verify(fixture.privateRepo, times(1)).removePublishedEndpointsForProfileRemoval(any())
        assertNull(fixture.store.pendingAttempt())
    }

    @Test
    fun `failed private cleanup retains marker and stops profile deletion`() = test {
        val sut = createSut()
        whenever(fixture.privateRepo.removePublishedEndpointsForProfileRemoval(any()))
            .thenReturn(Result.failure(TestAppError("pending cleanup")))
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        sut.effects.test {
            sut.deleteProfile()
            advanceUntilIdle()
            expectNoEvents()
        }
        assertTrue(sut.uiState.value.showDeleteFailureDialog)
        assertNotNull(fixture.store.pendingAttempt())
        verify(pubkyRepo, never()).deleteProfile(any(), any())
        verify(fixture.privateRepo, never()).finishProfileRemoval(any())
    }

    @Test
    fun `local cleanup failure offers only local completion and retains safety state`() = test {
        val sut = createSut()
        whenever(fixture.privateRepo.finishProfileRemoval(fixture.pause))
            .thenReturn(Result.failure(TestAppError("disk unavailable")))
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        sut.effects.test {
            sut.deleteProfile()
            advanceUntilIdle()
            expectNoEvents()
        }
        assertTrue(sut.uiState.value.showDeleteFailureDialog)
        assertFalse(sut.uiState.value.canReviewRemoval)
        assertNotNull(fixture.store.pendingAttempt())
        sut.retryDeleteProfile()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.showDeleteDialog)
        sut.disconnectProfile()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLocalDisconnect)
        assertTrue(sut.uiState.value.showDeleteDialog)
    }

    @Test
    fun `cancelled screen preserves pending removal without success`() = test {
        val sut = createSut()
        val cleanup = CompletableDeferred<Result<Unit>>()
        whenever(fixture.privateRepo.removePublishedEndpointsForProfileRemoval(any()))
            .doSuspendableAnswer { cleanup.await() }
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        sut.deleteProfile()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isDeleting)
        sut.deleteProfile()
        sut.disconnectProfile()
        sut.save()
        advanceUntilIdle()
        verify(pubkyRepo, never()).saveProfile(any(), any(), any(), any(), anyOrNull(), any())
        sut.viewModelScope.cancel()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isBusy)
        assertNotNull(fixture.store.pendingAttempt())
        verify(pubkyRepo, never()).deleteProfile(any(), any())
        verify(fixture.privateRepo, never()).finishProfileRemoval(any())
    }

    @Test
    fun `replacement identity cannot be removed from an older profile screen`() = test {
        val sut = createSut()
        advanceUntilIdle()
        fixture.current = PubkyProfileOwner(PubkySignIn(TEST_PUBLIC_KEY, 3), 3)
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.showDeleteDialog)
        verify(pubkyRepo, never()).prepareProfileDeletion(any())
        verify(pubkyRepo, never()).deleteProfile(any(), any())
    }

    @Test
    fun `dismissal or replacement during preparation cannot reopen confirmation`() = test {
        val sut = createSut()
        val snapshot = CompletableDeferred<Result<to.bitkit.repositories.PubkyProfileDeletion>>()
        whenever(pubkyRepo.prepareProfileDeletion(fixture.original)).doSuspendableAnswer { snapshot.await() }
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isPreparingRemoval)
        sut.dismissDeleteDialog()
        snapshot.complete(Result.success(fixture.deletion))
        advanceUntilIdle()
        assertFalse(sut.uiState.value.showDeleteDialog)
        sut.deleteProfile()
        verify(pubkyRepo, never()).deleteProfile(any(), any())
    }

    @Test
    fun `delayed Ring lookup does not install a replaced profile`() = test {
        val ring = CompletableDeferred<Boolean>()
        val sut = createSut(ringCheck = ring)
        advanceUntilIdle()
        fixture.current = PubkyProfileOwner(PubkySignIn("replacement", 2), 2)
        ring.complete(true)
        advanceUntilIdle()
        assertEquals("", sut.uiState.value.name)
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.showDeleteDialog)
    }

    @Test
    fun `managed and Ring identity keep distinct removal copy`() = test {
        val sut = createSut(isRingIdentity = true)
        advanceUntilIdle()
        assertEquals(ProfileRemoval.UNLINK, sut.uiState.value.removal)
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLocalDisconnect)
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
        verify(pubkyRepo, never()).deleteProfile(any(), any())
        verify(pubkyRepo, never()).prepareProfileDeletion(any())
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
    fun `a pubky app refusal stays on its link until that link changes`() = test {
        val sut = createSut(
            links = listOf(
                PubkyProfileLink("Site", "https://example.com"),
                PubkyProfileLink("Email", "mailto:a@example.com"),
            )
        )
        advanceUntilIdle()
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any())).thenReturn(
            Result.failure(
                PaykitException.Protocol(
                    "protocol_error",
                    "Pubky profile link URL must be a canonical http or https URL",
                )
            )
        )
        sut.addLink("Blog", "https://blog.example.com")
        sut.save()
        advanceUntilIdle()

        sut.updateLinkUrl(2, "https://blog.example.org")
        assertEquals(mapOf(1 to PubkyAppLinkError.URL_INVALID), sut.uiState.value.linkErrors)

        sut.removeLink(0)
        assertEquals(mapOf(0 to PubkyAppLinkError.URL_INVALID), sut.uiState.value.linkErrors)

        sut.updateLinkUrl(0, "https://example.org")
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
    fun `a link rejection from pubky app points to the stored non-web link`() = test {
        val sut = createSut(
            links = listOf(
                PubkyProfileLink("Local", "https://localhost"),
                PubkyProfileLink("Email", "mailto:a@example.com"),
            )
        )
        advanceUntilIdle()
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any())).thenReturn(
            Result.failure(
                PaykitException.Protocol(
                    "protocol_error",
                    "Pubky profile link URL must be a canonical http or https URL",
                )
            )
        )

        sut.addLink("Site", "https://example.com")
        assertTrue(sut.uiState.value.linkErrors.isEmpty())
        sut.save()
        advanceUntilIdle()

        assertEquals("mailto:a@example.com", sut.uiState.value.rejectedLink?.url)
        assertEquals(mapOf(1 to PubkyAppLinkError.URL_INVALID), sut.uiState.value.linkErrors)
        verify(context).getString(R.string.profile__edit_link_error, "Email")
    }

    @Test
    fun `another link refusal from pubky app marks no row`() = test {
        val sut = createSut(links = listOf(PubkyProfileLink("Email", "mailto:a@example.com")))
        advanceUntilIdle()
        whenever(pubkyRepo.saveProfile(any(), any(), any(), any(), anyOrNull(), any())).thenReturn(
            Result.failure(PaykitException.Protocol("protocol_error", "Pubky profile link URL must be a valid URI"))
        )

        sut.addLink("Site", "https://example.com")
        sut.save()
        advanceUntilIdle()

        assertEquals(null, sut.uiState.value.rejectedLink)
        assertTrue(sut.uiState.value.linkErrors.isEmpty())
    }

    @Test
    fun `a stored url the url parser accepts does not block the save`() = test {
        val sut = createSut(links = listOf(PubkyProfileLink("Search", "https://example.com/?q=a|b")))
        advanceUntilIdle()

        sut.addLink("Blog", "blog.example.com")

        assertTrue(sut.uiState.value.linkErrors.isEmpty())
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
    fun `dismissed failure flow cannot reopen after a delayed review`() = test {
        val sut = createSut()
        whenever(
            pubkyRepo.deleteProfile(eq(fixture.deletion), any())
        ).thenReturn(Result.failure(TestAppError("lost response")))
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        sut.deleteProfile()
        advanceUntilIdle()
        val snapshot = CompletableDeferred<Result<to.bitkit.repositories.PubkyProfileDeletion>>()
        whenever(pubkyRepo.prepareProfileDeletion(fixture.original)).doSuspendableAnswer { snapshot.await() }
        sut.retryDeleteProfile()
        advanceUntilIdle()
        sut.dismissDeleteFailureDialog()
        snapshot.complete(Result.success(fixture.deletion))
        advanceUntilIdle()
        assertFalse(sut.uiState.value.showDeleteDialog)
        assertFalse(sut.uiState.value.showDeleteFailureDialog)
        verify(pubkyRepo, times(1)).deleteProfile(eq(fixture.deletion), any())
    }

    @Test
    fun `early local-only failure offers disconnect without remote review`() = test {
        val sut = createSut()
        whenever(pubkyRepo.deleteProfile(eq(fixture.deletion), any()))
            .thenReturn(Result.failure(TestAppError("Unknown response")))
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        sut.deleteProfile()
        advanceUntilIdle()
        sut.disconnectProfile()
        advanceUntilIdle()
        whenever { fixture.privateRepo.withProfileDeletionPaused<Unit>(any()) }.thenAnswer {
            throw IllegalStateException("Pause unavailable")
        }
        sut.deleteProfile()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showDeleteFailureDialog)
        assertFalse(sut.uiState.value.canReviewRemoval)
        verify(pubkyRepo, times(1)).deleteProfile(eq(fixture.deletion), any())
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
    fun `cancelled local completion retains its owner through a later admission failure`() = test {
        val sut = createSut()
        org.mockito.kotlin.doAnswer {
            fixture.current = fixture.ended
            throw CancellationException("Cancelled after acknowledged credential removal")
        }.whenever(pubkyRepo).finishProfileRemovalLocally()
        advanceUntilIdle()
        sut.showDeleteConfirmation()
        advanceUntilIdle()
        sut.effects.test {
            sut.deleteProfile()
            advanceUntilIdle()
            expectNoEvents()
            assertNotNull(fixture.store.pendingAttempt())
            verify(fixture.privateRepo, never()).finishProfileRemoval(any())
            sut.disconnectProfile()
            advanceUntilIdle()
            fixture.admissionFailure = IllegalStateException("Temporarily busy")
            sut.deleteProfile()
            advanceUntilIdle()
            expectNoEvents()
            assertNotNull(fixture.store.pendingAttempt())
            fixture.admissionFailure = null
            org.mockito.kotlin.doAnswer { fixture.current = fixture.ended }.whenever(
                pubkyRepo
            ).finishProfileRemovalLocally()
            sut.disconnectProfile()
            advanceUntilIdle()
            sut.deleteProfile()
            advanceUntilIdle()
            assertIs<EditProfileEffect.RemovalCompleted>(awaitItem())
            assertNull(fixture.store.pendingAttempt())
        }
        verify(pubkyRepo, times(1)).executeProfileLogout(any())
    }

    private fun createSut(
        isRingIdentity: Boolean = false,
        ringCheck: CompletableDeferred<Boolean>? = null,
        links: List<PubkyProfileLink> = listOf(PubkyProfileLink("Website", "https://example.com")),
    ): EditProfileViewModel {
        whenever(context.getString(any<Int>())).thenReturn("")
        whenever(context.getString(R.string.profile__delete_success)).thenReturn("Profile deleted")
        whenever(context.getString(R.string.profile__delete_active_subscription))
            .thenReturn("End active subscriptions first")
        whenever(context.getString(R.string.profile__unlink_success)).thenReturn("Pubky unlinked")
        if (ringCheck != null) {
            whenever { pubkyRepo.isRingAdoptedIdentity() }.doSuspendableAnswer { ringCheck.await() }
        } else {
            whenever { pubkyRepo.isRingAdoptedIdentity() }.thenReturn(isRingIdentity)
        }
        fixture.setup()
        whenever(pubkyRepo.profile).thenReturn(MutableStateFlow(createProfile(links)))
        whenever(pubkyRepo.profileEditBase()).thenReturn(ProfileEditBase(createProfile(links), "revision"))
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow(TEST_PUBLIC_KEY))

        return EditProfileViewModel(
            context = context,
            pubkyRepo = pubkyRepo,
            removalCoordinator = fixture.coordinator,
        )
    }

    private fun createProfile(links: List<PubkyProfileLink>) = PubkyProfile(
        publicKey = TEST_PUBLIC_KEY,
        name = "Alice",
        bio = "Hello",
        imageUrl = "https://example.com/avatar.jpg",
        links = links,
        tags = listOf("friend").toImmutableList(),
        status = null,
    )
}

private class TestAppError(message: String) : AppError(message)
