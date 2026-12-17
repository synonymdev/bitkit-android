package to.bitkit.ui.screens.wallets.send

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.PubkyRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SendContactSelectViewModelTest : BaseUnitTest() {
    private val contactsFlow = MutableStateFlow<List<PubkyProfile>>(emptyList())
    private val loadingFlow = MutableStateFlow(true)
    private val pubkyRepo = mock<PubkyRepo> {
        on { contacts } doReturn contactsFlow
        on { isLoadingContacts } doReturn loadingFlow
    }

    @Test
    fun `contacts load on open and are listed by name`() = test {
        val sut = SendContactSelectViewModel(pubkyRepo)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoading)

        contactsFlow.value = listOf(profile("key1", "bob"), profile("key2", "Alice"))
        loadingFlow.value = false
        advanceUntilIdle()

        verify(pubkyRepo).loadContacts()
        assertEquals(listOf("Alice", "bob"), sut.uiState.value.contacts.map { it.name })
        assertFalse(sut.uiState.value.isLoading)
    }

    private fun profile(publicKey: String, name: String) = PubkyProfile.placeholder(publicKey).copy(name = name)
}
