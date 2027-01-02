package to.bitkit.ui.screens.contacts

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.UsdtDestination
import com.synonym.bitkitcore.UsdtTransfer
import com.synonym.bitkitcore.UsdtTransferStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.withContext
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class ContactActivityViewModelTest : BaseUnitTest() {
    companion object {
        private const val CONTACT = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
    }

    private val activityRepo = mock<ActivityRepo>()
    private val pubkyRepo = mock<PubkyRepo>()

    @Test
    fun `contact activity includes only USDT transfers linked to this contact in the current identity`() = test {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(PubkyProfile.placeholder(CONTACT))))
        whenever(activityRepo.activitiesChanged).thenReturn(MutableStateFlow(0L))
        whenever(activityRepo.contactActivities(CONTACT)).thenReturn(Result.success(emptyList()))
        val sut = ContactActivityViewModel(
            context = mock<Context>(),
            activityRepo = activityRepo,
            pubkyRepo = pubkyRepo,
            savedStateHandle = SavedStateHandle(mapOf("publicKey" to CONTACT)),
        )
        val received = UsdtTransfer(
            sender = null,
            id = "0xAbCd",
            txHash = "0xAbCd",
            userOperationHash = null,
            bridgeGuid = null,
            orchestra = null,
            recipient = "0x1234",
            destination = UsdtDestination.ARBITRUM,
            amount = 1_000_000u,
            receivedAmount = 1_000_000u,
            fee = null,
            isIncoming = true,
            status = UsdtTransferStatus.CONFIRMED,
            timestamp = 1u,
        )
        val sent = received.copy(id = "Quote", isIncoming = false, txHash = "0x5678", timestamp = 2u)
        val other = sent.copy(id = "quote")
        val unlinked = received.copy(id = "unknown")
        val transfers = listOf(sent, other, received, unlinked)
        val links = mapOf(
            "Quote" to CONTACT,
            "quote" to "pubky8pinxras7i1dn6qgyqp1xa4ksxnm9yupmbzpf8ec6aqmqhw6t8o",
            "0xabcd" to CONTACT.removePrefix("pubky"),
        )

        assertEquals(listOf(sent, received), sut.usdtActivities(transfers, links).toList())
        assertEquals(emptyList(), sut.usdtActivities(transfers, emptyMap()).toList())
    }

    @Test
    fun `a load that finishes after a newer one never replaces its activity`() = test {
        val stale = mock<Activity>()
        val fresh = mock<Activity>()
        val firstLoad = CompletableDeferred<Unit>()
        var loads = 0
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(PubkyProfile.placeholder(CONTACT))))
        whenever(activityRepo.activitiesChanged).thenReturn(MutableStateFlow(0L))
        // The first read is already under way when the next load starts; like the repo's own context switch, it
        // returns only to a load still active.
        whenever { activityRepo.contactActivities(CONTACT) }.doSuspendableAnswer {
            if (++loads == 1) {
                withContext(NonCancellable) { firstLoad.await() }
                currentCoroutineContext().ensureActive()
                Result.success(listOf(stale))
            } else {
                Result.success(listOf(fresh))
            }
        }
        val sut = ContactActivityViewModel(
            context = mock<Context>(),
            activityRepo = activityRepo,
            pubkyRepo = pubkyRepo,
            savedStateHandle = SavedStateHandle(mapOf("publicKey" to CONTACT)),
        )
        advanceUntilIdle()

        sut.loadActivities()
        advanceUntilIdle()
        firstLoad.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(fresh), sut.uiState.value.activities?.toList())
    }

    @Test
    fun `a profile lookup that fails after the saved contact arrived keeps the contact`() = test {
        val contacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
        val lookup = CompletableDeferred<Unit>()
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        whenever(activityRepo.activitiesChanged).thenReturn(MutableStateFlow(0L))
        whenever { activityRepo.contactActivities(CONTACT) }.thenReturn(Result.success(emptyList()))
        whenever { pubkyRepo.fetchContactProfile(CONTACT) }.doSuspendableAnswer {
            lookup.await()
            Result.failure(IllegalStateException("offline"))
        }
        val sut = ContactActivityViewModel(
            context = mock<Context>(),
            activityRepo = activityRepo,
            pubkyRepo = pubkyRepo,
            savedStateHandle = SavedStateHandle(mapOf("publicKey" to CONTACT)),
        )
        advanceUntilIdle()

        contacts.value = listOf(PubkyProfile.placeholder(CONTACT).copy(name = "Alice"))
        advanceUntilIdle()
        lookup.complete(Unit)
        advanceUntilIdle()

        assertEquals("Alice", sut.uiState.value.profile?.name)
    }

    @Test
    fun `a saved contact not yet loaded is read from the wallet and resolved, not looked up`() = test {
        val contacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        whenever(activityRepo.activitiesChanged).thenReturn(MutableStateFlow(0L))
        whenever { activityRepo.contactActivities(CONTACT) }.thenReturn(Result.success(emptyList()))
        whenever(pubkyRepo.loadContacts()).doSuspendableAnswer {
            contacts.value = listOf(PubkyProfile.placeholder(CONTACT).copy(name = "Alice"))
        }
        val sut = ContactActivityViewModel(
            context = mock<Context>(),
            activityRepo = activityRepo,
            pubkyRepo = pubkyRepo,
            savedStateHandle = SavedStateHandle(mapOf("publicKey" to CONTACT)),
        )
        advanceUntilIdle()

        assertEquals("Alice", sut.uiState.value.profile?.name)
        verifyBlocking(pubkyRepo) { resolvePendingContactProfile(CONTACT) }
        verifyBlocking(pubkyRepo, never()) { fetchContactProfile(any()) }
    }
}
