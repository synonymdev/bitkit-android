package to.bitkit.ui.screens.contacts

import android.content.Context
import com.synonym.paykit.HomeserverException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.RingSignInError
import to.bitkit.repositories.RingSignInRepo
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ContactsViewModelTest : BaseUnitTest() {
    private companion object {
        const val CONTACT_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
    }

    private val context: Context = mock()
    private val pubkyRepo: PubkyRepo = mock()
    private val pendingImportContacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
    private val paykitWalletService: PaykitWalletService = mock()
    private val ringSignInRepo: RingSignInRepo = mock()
    private val openToken = MutableStateFlow(0L)
    private val contacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
    private val isLoadingContacts = MutableStateFlow(false)
    private val walletStarts = MutableStateFlow(0)
    private val contactsLoadVersion = MutableStateFlow(0L)

    @Before
    fun setUp() {
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        whenever(pubkyRepo.isLoadingContacts).thenReturn(isLoadingContacts)
        whenever(pubkyRepo.contactsLoadVersion).thenReturn(contactsLoadVersion)
        whenever(pubkyRepo.profile).thenReturn(MutableStateFlow(null))
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow(null))
        whenever(pubkyRepo.displayName).thenReturn(MutableStateFlow(null))
        whenever(pubkyRepo.displayImageUri).thenReturn(MutableStateFlow(null))
        whenever(paykitWalletService.startsInProgress).thenReturn(walletStarts)
        whenever(paykitWalletService.openToken).thenReturn(openToken)
        whenever { pubkyRepo.isRingAdoptedIdentity() }.thenReturn(false)
        whenever { ringSignInRepo.needsApproval() }.thenReturn(false)
        whenever(pubkyRepo.pendingImportContacts).thenReturn(pendingImportContacts)
        whenever(context.getString(R.string.common__error)).thenReturn("Error")
        whenever(context.getString(R.string.profile__auth_error_title)).thenReturn("Authorization Failed")
    }

    @Test
    fun `full screen loading stays while the wallet opens after a load it closed`() = test {
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        backgroundScope.launch { sut.uiState.collect {} }
        walletStarts.value = 1
        isLoadingContacts.value = false
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoading)
        assertFalse(sut.uiState.value.isEmpty)

        walletStarts.value = 0
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isEmpty)
    }

    @Test
    fun `full screen loading shows only until the saved records first load`() = test {
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        backgroundScope.launch { sut.uiState.collect {} }
        isLoadingContacts.value = true
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoading)
        assertFalse(sut.uiState.value.isEmpty)

        contactsLoadVersion.value = 1L
        isLoadingContacts.value = false
        advanceUntilIdle()
        isLoadingContacts.value = true
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isLoading)
        assertTrue(sut.uiState.value.isEmpty)

        contacts.value = listOf(PubkyProfile.placeholder("pubkyalice"))
        advanceUntilIdle()
        assertEquals(listOf("pubkyalice"), sut.uiState.value.contacts.map { it.publicKey })
    }

    @Test
    fun `an empty list counts as unread until the contacts were read once`() = test {
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        backgroundScope.launch { sut.uiState.collect {} }
        walletStarts.value = 1
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isUnread)

        walletStarts.value = 0
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isEmpty)
        assertTrue(sut.uiState.value.isUnread)

        contactsLoadVersion.value = 1L
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isEmpty)
        assertFalse(sut.uiState.value.isUnread)
    }

    @Test
    fun `search keeps the spaces typed and matches without them`() = test {
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        backgroundScope.launch { sut.uiState.collect {} }
        contacts.value = listOf(PubkyProfile.placeholder("pubkyalice").copy(name = "Alice Smith"))

        sut.onSearchTextChange("alice ")
        advanceUntilIdle()

        assertEquals("alice ", sut.uiState.value.searchText)
        assertEquals(listOf("pubkyalice"), sut.uiState.value.contacts.map { it.publicKey })
    }

    @Test
    fun `refresh reloads contacts, which readies the wallet, and starts none itself`() = test {
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)

        sut.refresh()
        advanceUntilIdle()

        verify(paykitWalletService, never()).launchStart()
        verify(pubkyRepo).loadContacts()
    }

    @Test
    fun `the identity counts as checked only once refresh checks it`() = test {
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        backgroundScope.launch { sut.uiState.collect {} }
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isIdentityChecked)

        sut.refresh()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isIdentityChecked)
    }

    @Test
    fun `refresh shows loading, never the empty state, from the identity check until contacts load`() = test {
        val load = CompletableDeferred<Unit>()
        whenever { pubkyRepo.loadContacts() }.doSuspendableAnswer { load.await() }
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        backgroundScope.launch { sut.uiState.collect {} }

        sut.refresh()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isIdentityChecked)
        assertTrue(sut.uiState.value.isLoadingScreen)
        assertFalse(sut.uiState.value.canAddContact)
        contactsLoadVersion.value = 1L
        load.complete(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLoadingScreen)
        assertTrue(sut.uiState.value.isEmpty)
    }

    @Test
    fun `refresh checks for a Ring identity only once the repository has initialized`() = test {
        val initialized = CompletableDeferred<Unit>()
        whenever { pubkyRepo.awaitInitialization() }.doSuspendableAnswer { initialized.await() }
        whenever { pubkyRepo.isRingAdoptedIdentity() }.thenReturn(true)
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        backgroundScope.launch { sut.uiState.collect {} }

        sut.refresh()
        advanceUntilIdle()
        verifyBlocking(pubkyRepo, never()) { isRingAdoptedIdentity() }
        initialized.complete(Unit)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isIdentityChecked)
    }

    @Test
    fun `a pubky ring identity loads the contacts bitkit keeps`() = test {
        whenever { pubkyRepo.isRingAdoptedIdentity() }.thenReturn(true)
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        backgroundScope.launch { sut.uiState.collect {} }

        sut.refresh()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isIdentityChecked)
        assertTrue(sut.uiState.value.canAddContact)
        verify(pubkyRepo).loadContacts()
    }

    @Test
    fun `a contact is added only once checked and loaded`() {
        val ready = ContactsUiState(isIdentityChecked = true)

        assertTrue(ready.canAddContact)
        assertFalse(ContactsUiState().canAddContact)
        assertFalse(ready.copy(isLoading = true).canAddContact)
    }

    @Test
    fun `a ring identity imports from pubky and opens the import once its follows are found`() = test {
        whenever { pubkyRepo.isRingAdoptedIdentity() }.thenReturn(true)
        whenever { pubkyRepo.prepareImport() }.doSuspendableAnswer {
            pendingImportContacts.value = listOf(PubkyProfile.placeholder(CONTACT_KEY))
            Result.success(Unit)
        }
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        backgroundScope.launch { sut.uiState.collect {} }
        val effects = mutableListOf<ContactsEffect>()
        backgroundScope.launch { sut.effects.collect { effects.add(it) } }
        sut.refresh()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.canImportFromPubky)

        sut.importFromPubky()
        advanceUntilIdle()

        assertEquals(listOf<ContactsEffect>(ContactsEffect.OpenImport), effects)
        assertFalse(sut.uiState.value.isPreparingImport)
    }

    @Test
    fun `an import paykit fails to prepare shows a retry hint`() = test {
        whenever(context.getString(R.string.common__error)).thenReturn("Error")
        whenever(context.getString(R.string.other__try_again)).thenReturn("Please try again.")
        whenever { pubkyRepo.prepareImport() }.thenReturn(Result.failure(HomeserverException.Unavailable()))
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        val toasts = mutableListOf<Toast>()
        backgroundScope.launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.importFromPubky()
        advanceUntilIdle()

        assertEquals("Please try again.", toasts.single().description)
    }

    @Test
    fun `only a ring identity whose wallet is closed can open it again`() = test {
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        backgroundScope.launch { sut.uiState.collect {} }
        sut.refresh()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.canRetryWallet)

        whenever { pubkyRepo.isRingAdoptedIdentity() }.thenReturn(true)
        sut.refresh()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.canRetryWallet)
        verifyBlocking(ringSignInRepo, never()) { retryPaykitWallet() }

        openToken.value = 1L
        advanceUntilIdle()
        assertFalse(sut.uiState.value.canRetryWallet)
    }

    @Test
    fun `the contacts of a ring identity stay with the retry until ring has approved bitkit`() = test {
        contacts.value = listOf(PubkyProfile.placeholder(CONTACT_KEY))
        whenever { pubkyRepo.isRingAdoptedIdentity() }.thenReturn(true)
        whenever { ringSignInRepo.retryPaykitWallet() }
            .thenReturn(Result.failure(AppError("not installed")), Result.success(true))
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        backgroundScope.launch { sut.uiState.collect {} }
        sut.refresh()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.needsApproval)

        // The first start finds out that another installation signs.
        walletStarts.value = 1
        advanceUntilIdle()
        whenever { ringSignInRepo.needsApproval() }.thenReturn(true)
        walletStarts.value = 0
        advanceUntilIdle()
        assertTrue(sut.uiState.value.needsApproval)

        repeat(2) {
            sut.retryWallet()
            advanceUntilIdle()
            assertTrue(sut.uiState.value.needsApproval)
            assertEquals(listOf(CONTACT_KEY), sut.uiState.value.contacts.map { it.publicKey })
        }

        openToken.value = 1L
        advanceUntilIdle()
        assertFalse(sut.uiState.value.needsApproval)
        assertEquals(listOf(CONTACT_KEY), sut.uiState.value.contacts.map { it.publicKey })
    }

    @Test
    fun `a pubky made in bitkit gets the retry once ring manages it, and no import`() = test {
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        backgroundScope.launch { sut.uiState.collect {} }
        sut.refresh()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.canRetryWallet || sut.uiState.value.needsApproval)

        walletStarts.value = 1
        advanceUntilIdle()
        whenever { ringSignInRepo.needsApproval() }.thenReturn(true)
        walletStarts.value = 0
        advanceUntilIdle()
        assertTrue(sut.uiState.value.canRetryWallet && sut.uiState.value.needsApproval)
        assertFalse(sut.uiState.value.canImportFromPubky)

        openToken.value = 1L
        advanceUntilIdle()
        assertFalse(sut.uiState.value.canRetryWallet || sut.uiState.value.needsApproval)
    }

    @Test
    fun `opening the wallet again tells when ring refused, and asks again while it waits`() = test {
        var refusal: Throwable? = null
        whenever { ringSignInRepo.retryPaykitWallet() }.doSuspendableAnswer {
            refusal?.let { Result.failure(it) } ?: awaitCancellation()
        }
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        val toasts = mutableListOf<Toast>()
        backgroundScope.launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.retryWallet()
        advanceUntilIdle()
        assertTrue(toasts.isEmpty())

        refusal = RingSignInError()
        sut.retryWallet()
        advanceUntilIdle()

        assertEquals("Authorization Failed", toasts.single().title)
        assertNull(toasts.single().description)
    }

    @Test
    fun `a wallet that can't open again says so`() = test {
        whenever(context.getString(R.string.contacts__error_loading)).thenReturn("Failed to load contacts")
        whenever(context.getString(R.string.contacts__error_unavailable)).thenReturn("Try again later")
        whenever { ringSignInRepo.retryPaykitWallet() }.thenReturn(Result.success(true), Result.success(false))
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        val toasts = mutableListOf<Toast>()
        backgroundScope.launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.retryWallet()
        advanceUntilIdle()
        assertTrue(toasts.isEmpty())

        sut.retryWallet()
        advanceUntilIdle()

        assertEquals("Failed to load contacts", toasts.single().title)
        assertEquals("Try again later", toasts.single().description)
    }

    @Test
    fun `going on to another screen ends the retry, which then opens no ring over it`() = test {
        var isRetrying = false
        whenever { ringSignInRepo.retryPaykitWallet() }.doSuspendableAnswer {
            isRetrying = true
            try {
                awaitCancellation()
            } finally {
                isRetrying = false
            }
        }
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        sut.retryWallet()
        advanceUntilIdle()
        assertTrue(isRetrying)

        sut.stopWalletRetry()
        advanceUntilIdle()

        assertFalse(isRetrying)
    }

    @Test
    fun `a failed follows lookup opens no import`() = test {
        whenever { pubkyRepo.prepareImport() }.thenReturn(Result.failure(AppError("follows failed")))
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        val effects = mutableListOf<ContactsEffect>()
        backgroundScope.launch { sut.effects.collect { effects.add(it) } }
        val toasts = mutableListOf<Toast>()
        backgroundScope.launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.importFromPubky()
        advanceUntilIdle()

        assertTrue(effects.isEmpty())
        assertEquals("follows failed", toasts.single().description)
    }

    @Test
    fun `a follows lookup ended by the sign-in moving on shows no toast`() = test {
        whenever { pubkyRepo.prepareImport() }.thenReturn(Result.failure(PubkyContactError.SignInChanged))
        val sut = ContactsViewModel(context, pubkyRepo, paykitWalletService, ringSignInRepo)
        val effects = mutableListOf<ContactsEffect>()
        backgroundScope.launch { sut.effects.collect { effects.add(it) } }
        val toasts = mutableListOf<Toast>()
        backgroundScope.launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.importFromPubky()
        advanceUntilIdle()

        assertTrue(effects.isEmpty())
        assertTrue(toasts.isEmpty())
        assertFalse(sut.uiState.value.isPreparingImport)
    }
}
