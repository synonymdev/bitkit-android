package to.bitkit.ui.screens.contacts

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import coil3.ImageLoader
import com.synonym.bitkitcore.PubkyProfileSnapshot
import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.withContext
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.PubkyImageCacheEpoch
import to.bitkit.data.PubkyStore
import to.bitkit.data.PubkyStoreData
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.VssBackupClient
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyContactEdits
import to.bitkit.models.Toast
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.PaykitLegacyImport
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import com.synonym.bitkitcore.PubkyProfile as SdkPubkyProfile

/**
 * A contact save started on a contact's screen must not land on the identity signed in after the one it was started
 * in. Runs the real [PubkyRepo] under the contact screens, with the Paykit wallet faked: it keeps the contacts of the
 * identity whose session it holds.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class ContactSaveSessionChangeTest : BaseUnitTest() {
    companion object {
        private const val OWNER_A = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val OWNER_B = "pubky1rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val CONTACT = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
    }

    private val context = mock<Context>()
    private val pubkyService = mock<PubkyService>()
    private val paykitWalletService = mock<PaykitWalletService>()
    private val keychain = mock<Keychain>()
    private val pubkyStore = mock<PubkyStore>()
    private val settingsStore = mock<SettingsStore>()
    private val storeData = MutableStateFlow(PubkyStoreData())
    private val settings = MutableStateFlow(SettingsData())
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(testDispatcher.scheduler.currentTime)
    }

    private var walletIdentity: String? = null
    private val walletContacts = mutableMapOf<String, List<String>>()
    private var heldEditWrite: CompletableDeferred<Unit>? = null

    private lateinit var repo: PubkyRepo

    @Before
    fun setUp() {
        whenever(context.getString(any())).thenReturn("")
        whenever(pubkyStore.data).thenReturn(storeData)
        whenever { pubkyStore.update(any()) }.doSuspendableAnswer {
            val transform = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)
            // The write of an edit may be held; it applies to the store as it is once released, as the real store does.
            val held = heldEditWrite
            if (held != null && transform(storeData.value).contactEdits != storeData.value.contactEdits) {
                heldEditWrite = null
                held.await()
            }
            storeData.value = transform(storeData.value)
            Unit
        }
        whenever { pubkyStore.reset() }.thenAnswer {
            storeData.value = storeData.value.signedOut()
            Unit
        }
        whenever(settingsStore.data).thenReturn(settings)
        whenever(settingsStore.isPubkyProfileSetupPending).thenReturn(MutableStateFlow(false))
        whenever(settingsStore.deletedPubkyProfile).thenReturn(flowOf(null))
        whenever { settingsStore.update(any()) }.thenAnswer {
            settings.value = it.getArgument<(SettingsData) -> SettingsData>(0)(settings.value)
            Unit
        }
        whenever { pubkyService.initializeAndImportSession(any()) }.doSuspendableAnswer {
            runSuspendCatching { pubkyService.importSession(it.getArgument(0)) }
        }
        whenever { pubkyService.signOut() }.thenAnswer {
            walletIdentity = null
            Unit
        }
        whenever { paykitWalletService.untilSilent<Any>(any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Any>(0)()
        }
        whenever(paykitWalletService.openToken).thenReturn(MutableStateFlow(0L))
        whenever(paykitWalletService.isPaused).thenReturn(MutableStateFlow(false))
        whenever(paykitWalletService.launchStart()).thenReturn(Job().apply { complete() })
        whenever { paykitWalletService.contacts() }.thenAnswer { walletContacts[walletIdentity].orEmpty() }
        repo = PubkyRepo(
            ioDispatcher = testDispatcher,
            pubkyService = pubkyService,
            keychain = keychain,
            sharedPubkyClient = mock<SharedPubkyClient>(),
            imageLoader = mock<ImageLoader>(),
            imageCacheEpoch = PubkyImageCacheEpoch(),
            pubkyStore = pubkyStore,
            profileRemovalStore = ProfileRemovalStore.inMemoryForTesting(),
            settingsStore = settingsStore,
            httpClient = mock<HttpClient>(),
            paykitWalletService = paykitWalletService,
            clock = clock,
            vssBackupClient = mock<VssBackupClient>(),
            paykitLegacyImport = mock<PaykitLegacyImport>(),
            backupRepo = { mock<BackupRepo>() },
        )
    }

    /**
     * Two tag changes wait for the contact's held profile lookup, the user signs out and signs in with another
     * identity, and only then does the lookup finish. The next identity has saved the same contact.
     */
    @Test
    fun `tag changes queued before a sign-out save nothing for the next identity's same contact`() = test {
        assertQueuedTagChangesSaveNothingAfterSignIn(nextOwner = OWNER_B, nextOwnerHasContact = true)
    }

    /** As above, but the next identity has not saved the contact. */
    @Test
    fun `tag changes queued before a sign-out save nothing when the next identity lacks the contact`() = test {
        assertQueuedTagChangesSaveNothingAfterSignIn(nextOwner = OWNER_B, nextOwnerHasContact = false)
    }

    /** Signing straight back in starts a new sign-in, so the changes still stop and write no edit. */
    @Test
    fun `tag changes queued before a sign-out save nothing when the same identity signs back in`() = test {
        assertQueuedTagChangesSaveNothingAfterSignIn(nextOwner = OWNER_A, nextOwnerHasContact = true)
    }

    /** Sign-out stops the contact's lookup at once, so the queued changes go on while no identity is signed in. */
    @Test
    fun `tag changes waiting for a lookup that sign-out stops save nothing and show no toast`() = test {
        val toasts = collectToasts()
        whenever { pubkyService.fetchPubkyProfileWithRevision(CONTACT) }.doSuspendableAnswer { awaitCancellation() }
        signIn(OWNER_A, hasContact = true)
        val screen = contactScreen()
        screen.addTag("friend")
        screen.addTag("work")

        assertTrue(repo.signOut().isSuccess)
        advanceUntilIdle()

        assertEquals(Outcome(rows = emptyList()), observedOutcome(toasts))
    }

    /**
     * An edit-contact save whose write is held while the user signs out and another identity, which saved
     * the same contact, signs in: the write lands for neither identity.
     */
    @Test
    fun `an edit-contact save that a session change overtakes leaves the next identity alone`() = test {
        val toasts = collectToasts()
        stubContactProfile(name = "Alice")
        signIn(OWNER_A, hasContact = true)
        advanceUntilIdle()
        val screen = EditContactViewModel(
            context = context,
            pubkyRepo = repo,
            savedStateHandle = SavedStateHandle(mapOf("publicKey" to CONTACT)),
        )
        advanceUntilIdle()
        val write = CompletableDeferred<Unit>()
        heldEditWrite = write
        screen.onNameChange("Alice edited")
        screen.save()
        advanceUntilIdle()

        assertTrue(repo.signOut().isSuccess)
        signIn(OWNER_B, hasContact = true)
        write.complete(Unit)
        advanceUntilIdle()

        assertEquals(Outcome(rows = listOf("Alice" to emptyList())), observedOutcome(toasts))
    }

    private suspend fun TestScope.assertQueuedTagChangesSaveNothingAfterSignIn(
        nextOwner: String,
        nextOwnerHasContact: Boolean,
    ) {
        val toasts = collectToasts()
        val lookup = CompletableDeferred<Unit>()
        // Sign-out cancels the lookup, but the read under it still finishes, as one already sent may.
        whenever { pubkyService.fetchPubkyProfileWithRevision(CONTACT) }.doSuspendableAnswer {
            withContext(NonCancellable) { lookup.await() }
            snapshot(CONTACT, "Alice")
        }
        signIn(OWNER_A, hasContact = true)
        val screen = contactScreen()
        screen.addTag("friend")
        screen.addTag("work")

        assertTrue(repo.signOut().isSuccess)
        signIn(nextOwner, hasContact = nextOwnerHasContact)
        lookup.complete(Unit)
        advanceUntilIdle()

        // The next identity's own background lookup may show the profile, but never the earlier identity's tags.
        assertEquals(
            Outcome(rows = if (nextOwnerHasContact) listOf("Alice" to emptyList()) else emptyList()),
            observedOutcome(toasts),
        )
    }

    private suspend fun signIn(owner: String, hasContact: Boolean) {
        val session = "session-$owner"
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(session)
        whenever(pubkyService.importSession(session)).doSuspendableAnswer {
            walletIdentity = owner
            owner
        }
        whenever(pubkyService.fetchPubkyProfileWithRevision(owner)).thenReturn(snapshot(owner, "Owner"))
        walletContacts[owner] = if (hasContact) listOf(CONTACT) else emptyList()
        repo.initialize()
    }

    private fun stubContactProfile(name: String) {
        whenever { pubkyService.fetchPubkyProfileWithRevision(CONTACT) }.thenReturn(snapshot(CONTACT, name))
    }

    private fun contactScreen() = ContactDetailViewModel(
        context = context,
        pubkyRepo = repo,
        requestTargetsRepo = mock(),
        savedStateHandle = SavedStateHandle(mapOf("publicKey" to CONTACT)),
    )

    private fun TestScope.collectToasts(): List<Toast> {
        val toasts = mutableListOf<Toast>()
        backgroundScope.launch { ToastEventBus.events.collect { toasts += it } }
        return toasts
    }

    private fun observedOutcome(toasts: List<Toast>) = Outcome(
        edits = storeData.value.contactEdits,
        rows = repo.contacts.value.map { it.name to it.tags },
        toasts = toasts.map { "${it.type}: ${it.description}" },
    )

    private fun snapshot(publicKey: String, name: String) = PubkyProfileSnapshot(
        publicKey = publicKey,
        profile = SdkPubkyProfile(name = name, bio = "", image = null, links = emptyList(), status = null),
        revision = "revision",
        fetchedAt = "2026-01-01T00:00:00Z",
    )

    private data class Outcome(
        val edits: PubkyContactEdits = emptyMap(),
        val rows: List<Pair<String, List<String>>>,
        val toasts: List<String> = emptyList(),
    )
}
