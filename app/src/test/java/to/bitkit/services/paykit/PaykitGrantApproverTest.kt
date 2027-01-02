package to.bitkit.services.paykit

import android.util.Log
import com.synonym.bitkitcore.PubkyException
import com.synonym.paykit.GrantException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.stubbing.Answer
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitGrantApproverTest : BaseUnitTest() {
    // Like the app's scopes: a call that fails ends neither the scope nor its other calls.
    private val scope = CoroutineScope(testDispatcher + SupervisorJob())

    @Test
    fun `a grant is made once with the values Paykit names`() = test {
        val calls = mutableListOf<List<String>>()
        val sut = PaykitGrantApprover(scope, { "key" }) { link, clientId, capabilities, secretKeyHex ->
            calls += listOf(link, clientId, capabilities, secretKeyHex)
        }

        sut.approveGrant("link", "shop.test", "caps")

        assertEquals(listOf(listOf("link", "shop.test", "caps", "key")), calls)
    }

    @Test
    fun `only a failure that left nothing behind counts as not sent`() {
        val notSent = listOf(
            PubkyException.InvalidInput("x"),
            PubkyException.Refused("x"),
            PubkyException.InvalidCapabilities("x"),
            PubkyException.AuthFailed("x"),
            PubkyException.KeyException("x"),
        )
        notSent.forEach { assertIs<GrantException.NotSent>(PaykitGrantApprover.grantError(it), "$it") }

        val unknown = listOf(
            PubkyException.Transport("x"),
            PubkyException.Identity("x"),
            PubkyException.WriteFailed("x"),
            PubkyException.ResolutionFailed("x"),
            AppError("x"),
            IllegalStateException("x"),
        )
        unknown.forEach { assertIs<GrantException.Unknown>(PaykitGrantApprover.grantError(it), "$it") }
    }

    @Test
    fun `a failed grant is not tried again`() = test {
        var calls = 0
        val sut = PaykitGrantApprover(scope, { "key" }) { _, _, _, _ ->
            calls++
            throw PubkyException.Transport("lost")
        }

        assertFailsWith<GrantException.Unknown> { sut.approveGrant("link", "shop.test", "caps") }

        assertEquals(1, calls)
    }

    @Test
    fun `a grant that takes too long is given up well under a minute, as unknown`() = test {
        val sut = PaykitGrantApprover(scope, { "key" }) { _, _, _, _ -> awaitCancellation() }

        assertFailsWith<GrantException.Unknown> { sut.approveGrant("link", "shop.test", "caps") }

        assertEquals(30_000, currentTime)
    }

    @Test
    fun `the log of a failed grant names the failure and never the link it quotes`() = test {
        val logged = mutableListOf<String>()
        val sut = PaykitGrantApprover(scope, { "key" }) { link, _, _, _ ->
            throw PubkyException.InvalidInput("bad $link")
        }

        mockStatic(Log::class.java, Answer { it.arguments.mapTo(logged) { argument -> "$argument" }.size }).use {
            assertFailsWith<GrantException.NotSent> { sut.approveGrant("link?secret=1", "shop.test", "caps") }
        }

        assertTrue(logged.any { "InvalidInput" in it }, "$logged")
        assertTrue(logged.none { "secret=1" in it }, "$logged")
    }

    @Test
    fun `without the identity's key nothing is sent`() = test {
        val sut = PaykitGrantApprover(scope, { null }) { _, _, _, _ -> error("sent") }

        assertFailsWith<GrantException.NotSent> { sut.approveGrant("link", "shop.test", "caps") }
    }
}
