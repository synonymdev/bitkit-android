package to.bitkit.ui.screens.contacts

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.PubkyRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ContactImportSelectViewModelTest : BaseUnitTest() {
    private val pubkyRepo: PubkyRepo = mock()
    private val isImportingContacts = MutableStateFlow(false)

    @Test
    fun `missing pending import redirects to the profile`() = test {
        stubPendingImport(profile = null, contacts = emptyList())
        val sut = createSut()

        advanceUntilIdle()

        assertTrue(sut.uiState.value.shouldRedirectToPayContacts)
    }

    @Test
    fun `importSelected clears pending import when nothing is selected`() = test {
        stubPendingImport(
            profile = createProfile(publicKey = "pubkyself"),
            contacts = listOf(createProfile(publicKey = "pubkyalice")),
        )
        val sut = createSut()

        val effects = mutableListOf<ContactImportSelectEffect>()
        val effectsJob = launch { sut.effects.collect { effects.add(it) } }
        advanceUntilIdle()

        sut.selectNone()
        sut.importSelected()
        advanceUntilIdle()

        verify(pubkyRepo).clearPendingImport()
        assertEquals(ContactImportSelectEffect.ImportComplete, effects.last())

        effectsJob.cancel()
    }

    @Test
    fun `importSelected completes once the import succeeds`() = test {
        val contacts = listOf(createProfile(publicKey = "pubkyalice"), createProfile(publicKey = "pubkybob"))
        stubPendingImport(profile = createProfile(publicKey = "pubkyself"), contacts = contacts)
        whenever(pubkyRepo.importContacts(contacts)).thenReturn(Result.success(Unit))
        val sut = createSut()

        val effects = mutableListOf<ContactImportSelectEffect>()
        val effectsJob = launch { sut.effects.collect { effects.add(it) } }
        advanceUntilIdle()

        sut.importSelected()
        advanceUntilIdle()

        verify(pubkyRepo).importContacts(contacts)
        assertEquals(ContactImportSelectEffect.ImportComplete, effects.last())

        effectsJob.cancel()
    }

    @Test
    fun `continue is ignored while an import runs`() = test {
        val contacts = listOf(createProfile(publicKey = "pubkyalice"))
        stubPendingImport(profile = createProfile(publicKey = "pubkyself"), contacts = contacts)
        isImportingContacts.value = true
        val sut = createSut()
        val effects = mutableListOf<ContactImportSelectEffect>()
        val effectsJob = launch { sut.effects.collect { effects.add(it) } }
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isImporting)

        sut.importSelected()
        advanceUntilIdle()

        assertTrue(effects.isEmpty())
        verify(pubkyRepo, never()).importContacts(any())
        verify(pubkyRepo, never()).clearPendingImport()

        effectsJob.cancel()
    }

    @Test
    fun `the selection is kept while an import runs`() = test {
        val contacts = listOf(createProfile(publicKey = "pubkyalice"), createProfile(publicKey = "pubkybob"))
        stubPendingImport(profile = createProfile(publicKey = "pubkyself"), contacts = contacts)
        val sut = createSut()
        advanceUntilIdle()
        sut.toggleContact("pubkybob")
        isImportingContacts.value = true
        advanceUntilIdle()

        sut.toggleContact("pubkyalice")
        sut.selectAll()
        sut.selectNone()

        assertEquals(listOf(true, false), sut.uiState.value.contacts.map { it.isSelected })
    }

    @Test
    fun `a profile found later changes neither the order nor the selection`() = test {
        val alice = createProfile(publicKey = "pubkyalice")
        val bob = createProfile(publicKey = "pubkybob")
        stubPendingImport(profile = createProfile(publicKey = "pubkyself"), contacts = listOf(alice, bob))
        val pending = MutableStateFlow(listOf(alice, bob))
        whenever(pubkyRepo.pendingImportContacts).thenReturn(pending)
        val sut = createSut()
        advanceUntilIdle()
        sut.toggleContact("pubkybob")

        val found = bob.copy(name = "Aaron")
        pending.value = listOf(found, alice)
        advanceUntilIdle()
        val expected = listOf(SelectableContact(alice, isSelected = true), SelectableContact(found, isSelected = false))
        assertEquals(expected, sut.uiState.value.contacts)

        // The import ended, with nothing pending any more.
        pending.value = emptyList()
        advanceUntilIdle()
        assertEquals(expected, sut.uiState.value.contacts)
    }

    private fun createSut() = ContactImportSelectViewModel(
        pubkyRepo = pubkyRepo,
    )

    private fun stubPendingImport(profile: PubkyProfile?, contacts: List<PubkyProfile>) {
        whenever(pubkyRepo.pendingImportProfile).thenReturn(MutableStateFlow(profile))
        whenever(pubkyRepo.pendingImportContacts).thenReturn(MutableStateFlow(contacts))
        whenever(pubkyRepo.isImportingContacts).thenReturn(isImportingContacts)
    }

    private fun createProfile(publicKey: String) = PubkyProfile(
        publicKey = publicKey,
        name = publicKey,
        bio = "",
        imageUrl = null,
        links = emptyList(),
        tags = emptyList(),
        status = null,
    )
}
