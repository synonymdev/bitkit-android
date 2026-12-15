package to.bitkit.services

import com.synonym.bitkitcore.PubkyAuthDetails
import com.synonym.bitkitcore.PubkyException
import com.synonym.bitkitcore.PubkyGrantSession
import com.synonym.bitkitcore.parsePubkyAuthUrl
import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.invocation.InvocationOnMock
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.mockito.stubbing.Answer
import to.bitkit.async.ServiceQueue
import to.bitkit.data.PubkyStore
import to.bitkit.data.PubkyStoreData
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PubkyServiceTest : BaseUnitTest() {
    companion object {
        private const val PUBLIC_KEY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val AUTH_URL = "pubkyauth://signin_grant?caps=/pub/example/:rw"

        /** The JVM class holding bitkit-core's top-level functions, which Kotlin cannot name. */
        private const val CORE_FUNCTIONS_CLASS = "com.synonym.bitkitcore.Bitkitcore_androidKt"
        private const val REVOKE = "pubkyRevokeGrantSession"
    }

    private val keychain = mock<Keychain>()
    private val pubkyStore = mock<PubkyStore>()
    private val sut = PubkyService(keychain = keychain, pubkyStore = pubkyStore)

    @Test
    fun `sign-out keeps the session when the revocation fails so a retry revokes it`() = test {
        val session = mock<PubkyGrantSession>()
        whenever(session.sessionSecret).thenReturn("session-secret")
        whenever(session.publicKey).thenReturn(PUBLIC_KEY)
        whenever(pubkyStore.data).thenReturn(flowOf(PubkyStoreData()))
        sut.activateRegisteredIdentity(session, "secret")

        // Static mocks hold only on the thread that made them, so this runs on the queue signOut uses.
        ServiceQueue.PUBKY.background {
            mockCoreFunctions { if (it.method.name == REVOKE) throw PubkyException.Transport("offline") }
                .use { assertFailsWith<AppError> { sut.signOut() } }
        }

        assertEquals("session-secret", sut.sessionSecret(PUBLIC_KEY))
        verify(keychain, never()).delete(Keychain.Key.PAYKIT_SESSION.name)
        verify(keychain, never()).delete(Keychain.Key.PUBKY_SECRET_KEY.name)
    }

    @Test
    fun `identity republish retries after a miss and waits after a success`() = test {
        val results = ArrayDeque(listOf(false, false, true))
        var calls = 0

        mockCoreFunctions {
            calls++
            results.removeFirst()
        }.use { repeat(4) { sut.republishIdentityIfNeeded(PUBLIC_KEY) } }

        assertEquals(3, calls)
    }

    @Test
    fun `approval accepts an http relay and the client the user approved`() {
        withAuthDetails(relay = "https://relay.example/inbox/", clientId = "example.app") {
            assertEquals("example.app", sut.validatedApprovalClientId(AUTH_URL, "example.app"))
        }
    }

    @Test
    fun `approval refuses a relay that is not an http url`() {
        withAuthDetails(relay = "ftp://relay.example/inbox/", clientId = "example.app") {
            assertFailsWith<PubkyAuthRequestError.InvalidUrl> {
                sut.validatedApprovalClientId(AUTH_URL, "example.app")
            }
        }
    }

    @Test
    fun `approval refuses a request whose client changed since the user approved it`() {
        withAuthDetails(relay = "https://relay.example/inbox/", clientId = "other.app") {
            assertFailsWith<PubkyAuthRequestError.RequesterChanged> {
                sut.validatedApprovalClientId(AUTH_URL, "example.app")
            }
        }
    }

    private fun withAuthDetails(relay: String, clientId: String, block: () -> Unit) {
        val details = mock<PubkyAuthDetails>()
        whenever(details.relay).thenReturn(relay)
        whenever(details.clientId).thenReturn(clientId)
        mockStatic(Class.forName(CORE_FUNCTIONS_CLASS)).use {
            it.`when`<PubkyAuthDetails> { parsePubkyAuthUrl(AUTH_URL) }.thenReturn(details)
            block()
        }
    }

    /** bitkit-core's functions are static on the JVM; [answer] stands in for each one called on this thread. */
    private fun mockCoreFunctions(answer: (InvocationOnMock) -> Any?) =
        mockStatic(Class.forName(CORE_FUNCTIONS_CLASS), Answer { answer(it) })
}
