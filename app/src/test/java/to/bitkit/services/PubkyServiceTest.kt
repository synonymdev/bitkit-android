package to.bitkit.services

import com.synonym.bitkitcore.PubkyAuthDetails
import com.synonym.bitkitcore.parsePubkyAuthUrl
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PubkyServiceTest : BaseUnitTest() {
    companion object {
        private const val AUTH_URL = "pubkyauth://signin_grant?caps=/pub/example/:rw"

        /** The JVM class holding bitkit-core's top-level functions, which Kotlin cannot name. */
        private const val CORE_FUNCTIONS_CLASS = "com.synonym.bitkitcore.Bitkitcore_androidKt"
    }

    private val sut = PubkyService(keychain = mock(), pubkyStore = mock())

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
}
