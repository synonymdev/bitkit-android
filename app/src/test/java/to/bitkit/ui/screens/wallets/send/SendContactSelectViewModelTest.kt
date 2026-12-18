package to.bitkit.ui.screens.wallets.send

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SendContactSelectViewModelTest : BaseUnitTest() {
    private val contactsFlow = MutableStateFlow<List<PubkyProfile>>(emptyList())
    private val loadingFlow = MutableStateFlow(true)
    private val startsInProgress = MutableStateFlow(0)
    private val signerTakeoverNeeded = MutableStateFlow(false)
    private val pubkyRepo = mock<PubkyRepo> {
        on { contacts } doReturn contactsFlow
        on { isLoadingContacts } doReturn loadingFlow
        onBlocking { isRingAdoptedIdentity() } doReturn false
    }
    private val paykitWalletService = mock<PaykitWalletService> {
        on { startsInProgress } doReturn startsInProgress
        on { signerTakeoverNeeded } doReturn signerTakeoverNeeded
    }

    private fun createSut() = SendContactSelectViewModel(pubkyRepo, paykitWalletService)

    @Test
    fun `contacts load on open and are listed by name`() = test {
        val sut = createSut()
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoading)

        contactsFlow.value = listOf(profile("key1", "bob"), profile("key2", "Alice"))
        loadingFlow.value = false
        advanceUntilIdle()

        verify(pubkyRepo).loadContacts()
        assertEquals(listOf("Alice", "bob"), sut.uiState.value.contacts.map { it.name })
        assertFalse(sut.uiState.value.isLoading)
    }

    @Test
    fun `contacts load only once the identity is known, and a wallet still opening shows as loading`() = test {
        val initialized = CompletableDeferred<Unit>()
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { initialized.await() }
        loadingFlow.value = false
        startsInProgress.value = 1
        val sut = createSut()
        advanceUntilIdle()

        verify(pubkyRepo, never()).loadContacts()
        assertFalse(sut.uiState.value.isIdentityChecked)
        assertTrue(sut.uiState.value.isLoading)

        initialized.complete(Unit)
        advanceUntilIdle()

        verify(pubkyRepo).loadContacts()
        assertTrue(sut.uiState.value.isIdentityChecked)
    }

    @Test
    fun `a Pubky Ring identity's contacts stay unavailable and ask no signer takeover`() = test {
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(true)
        signerTakeoverNeeded.value = true
        val sut = createSut()
        advanceUntilIdle()

        verify(pubkyRepo, never()).loadContacts()
        assertTrue(sut.uiState.value.isUnavailable)
        assertFalse(sut.uiState.value.showSignerTakeover)
    }

    @Test
    fun `a signer takeover asks the user and passes the answer on`() = test {
        val sut = createSut()
        advanceUntilIdle()

        signerTakeoverNeeded.value = true
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showSignerTakeover)

        sut.answerSignerTakeover(true)
        verify(paykitWalletService).answerSignerTakeover(true)
    }

    private fun profile(publicKey: String, name: String) = PubkyProfile.placeholder(publicKey).copy(name = name)
}
