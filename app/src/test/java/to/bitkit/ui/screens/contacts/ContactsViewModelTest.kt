package to.bitkit.ui.screens.contacts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ContactsViewModelTest : BaseUnitTest() {
    private val pubkyRepo: PubkyRepo = mock()
    private val paykitWalletService: PaykitWalletService = mock()
    private val signerTakeoverNeeded = MutableStateFlow(false)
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
        whenever(paykitWalletService.signerTakeoverNeeded).thenReturn(signerTakeoverNeeded)
        whenever(paykitWalletService.startsInProgress).thenReturn(walletStarts)
        whenever { pubkyRepo.isRingAdoptedIdentity() }.thenReturn(false)
    }

    @Test
    fun `full screen loading stays while the wallet opens after a load it closed`() = test {
        val sut = ContactsViewModel(pubkyRepo, paykitWalletService)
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
        val sut = ContactsViewModel(pubkyRepo, paykitWalletService)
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
    fun `search keeps the spaces typed and matches without them`() = test {
        val sut = ContactsViewModel(pubkyRepo, paykitWalletService)
        backgroundScope.launch { sut.uiState.collect {} }
        contacts.value = listOf(PubkyProfile.placeholder("pubkyalice").copy(name = "Alice Smith"))

        sut.onSearchTextChange("alice ")
        advanceUntilIdle()

        assertEquals("alice ", sut.uiState.value.searchText)
        assertEquals(listOf("pubkyalice"), sut.uiState.value.contacts.map { it.publicKey })
    }

    @Test
    fun `signer takeover asks while the wallet waits and passes the answer on`() = test {
        val sut = ContactsViewModel(pubkyRepo, paykitWalletService)
        backgroundScope.launch { sut.uiState.collect {} }
        advanceUntilIdle()
        assertFalse(sut.uiState.value.showSignerTakeover)

        signerTakeoverNeeded.value = true
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showSignerTakeover)

        sut.answerSignerTakeover(false)
        sut.answerSignerTakeover(true)
        advanceUntilIdle()

        val order = inOrder(paykitWalletService)
        order.verify(paykitWalletService).answerSignerTakeover(false)
        order.verify(paykitWalletService).answerSignerTakeover(true)
    }

    @Test
    fun `refresh reloads contacts, which readies the wallet, and starts none itself`() = test {
        signerTakeoverNeeded.value = true
        val sut = ContactsViewModel(pubkyRepo, paykitWalletService)

        sut.refresh()
        advanceUntilIdle()

        verify(paykitWalletService, never()).launchStart()
        verify(pubkyRepo).loadContacts()
    }

    @Test
    fun `the identity counts as checked only once refresh checks it`() = test {
        val sut = ContactsViewModel(pubkyRepo, paykitWalletService)
        backgroundScope.launch { sut.uiState.collect {} }
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isIdentityChecked)

        sut.refresh()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isIdentityChecked)
        assertFalse(sut.uiState.value.isUnavailable)
    }

    @Test
    fun `refresh checks for a Ring identity only once the repository has initialized`() = test {
        val initialized = CompletableDeferred<Unit>()
        whenever { pubkyRepo.awaitInitialization() }.doSuspendableAnswer { initialized.await() }
        whenever { pubkyRepo.isRingAdoptedIdentity() }.thenReturn(true)
        val sut = ContactsViewModel(pubkyRepo, paykitWalletService)
        backgroundScope.launch { sut.uiState.collect {} }

        sut.refresh()
        advanceUntilIdle()
        verifyBlocking(pubkyRepo, never()) { isRingAdoptedIdentity() }
        initialized.complete(Unit)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isUnavailable)
    }

    @Test
    fun `a pubky ring identity shows contacts as unavailable and starts nothing`() = test {
        whenever { pubkyRepo.isRingAdoptedIdentity() }.thenReturn(true)
        signerTakeoverNeeded.value = true
        val sut = ContactsViewModel(pubkyRepo, paykitWalletService)
        backgroundScope.launch { sut.uiState.collect {} }

        sut.refresh()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isUnavailable)
        assertTrue(sut.uiState.value.isIdentityChecked)
        assertFalse(sut.uiState.value.showSignerTakeover)
        verify(paykitWalletService, never()).launchStart()
        verify(pubkyRepo, never()).loadContacts()
    }

    @Test
    fun `a contact is added only once checked, loaded and with no signer takeover asked`() {
        val ready = ContactsUiState(isIdentityChecked = true)

        assertTrue(ready.canAddContact)
        assertFalse(ContactsUiState().canAddContact)
        assertFalse(ready.copy(isLoading = true).canAddContact)
        assertFalse(ready.copy(showSignerTakeover = true).canAddContact)
        assertFalse(ready.copy(isUnavailable = true).canAddContact)
    }
}
