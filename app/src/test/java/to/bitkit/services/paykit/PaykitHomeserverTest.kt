package to.bitkit.services.paykit

import com.synonym.bitkitcore.PubkyException
import com.synonym.bitkitcore.fetchPubkyFileBounded
import com.synonym.bitkitcore.pubkyPublicKeyFromBytes
import com.synonym.bitkitcore.pubkySessionGet
import com.synonym.paykit.HomeserverException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.eq
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PaykitHomeserverTest {
    @Test
    fun `a read over the size limit is too large and other invalid input is refused`() {
        val tooLarge = PaykitHomeserver.readError(
            PubkyException.InvalidInput("fetch Pubky file: response exceeds 5242880 bytes"),
        )
        assertEquals(PaykitHomeserver.MAX_READ_BYTES, assertIs<HomeserverException.TooLarge>(tooLarge).limit)

        val malformed = PaykitHomeserver.readError(PubkyException.InvalidInput("Invalid Pubky path"))
        assertIs<HomeserverException.Refused>(malformed)
    }

    @Test
    fun `a delete answered 404 is a file already gone, and any other failed delete is not`() {
        val missing = PubkyException.WriteFailed(
            "delete failed: Request failed: Server responded with an error: 404 Not Found - file not found",
        )
        assertTrue(PaykitHomeserver.isMissingFile(missing))

        val failed = PubkyException.WriteFailed("delete failed: Request failed: Server responded with an error: 500 x")
        assertFalse(PaykitHomeserver.isMissingFile(failed))
        assertFalse(PaykitHomeserver.isMissingFile(PubkyException.Transport("404 ")))
    }

    @Test
    fun `only a refused write is refused, and any other failed write may have applied`() {
        val refused = listOf(
            PubkyException.Identity("rejected"),
            PubkyException.AuthFailed("expired"),
            PubkyException.Refused("refused"),
        )
        refused.forEach { assertIs<HomeserverException.Refused>(PaykitHomeserver.writeError(it)) }

        val unsure = listOf(
            PubkyException.Transport("reset"),
            PubkyException.WriteFailed("500"),
            IllegalStateException("x"),
        )
        unsure.forEach { assertIs<HomeserverException.Timeout>(PaykitHomeserver.writeError(it)) }

        val passed = HomeserverException.Unavailable()
        assertSame(passed, PaykitHomeserver.writeError(passed))
    }

    @Test
    fun `the own identity reads through its session, another reads only its public files, publicly`() = runTest {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { pubkyPublicKeyFromBytes(OWN) }.thenReturn("pubky$OWN_KEY")
            core.`when`<String> { pubkyPublicKeyFromBytes(OTHER) }.thenReturn("pubky$OTHER_KEY")
            core.`when`<Any> { runBlocking { pubkySessionGet(eq("secret"), eq(PATH), eq(MAX)) } }
                .thenReturn(byteArrayOf(1))
            core.`when`<Any> { runBlocking { fetchPubkyFileBounded(eq("pubky://$OTHER_KEY$PATH"), eq(MAX)) } }
                .thenReturn(byteArrayOf(2))
            val sut = PaykitHomeserver { key -> "secret".takeIf { key == "pubky$OWN_KEY" } }

            assertContentEquals(byteArrayOf(1), sut.get(OWN, PATH))
            assertContentEquals(byteArrayOf(2), sut.get(OTHER, PATH))
            assertFailsWith<HomeserverException.Refused> { sut.get(OTHER, "/private/file") }
            assertFailsWith<HomeserverException.Refused> { sut.put(OTHER, PATH, byteArrayOf(3)) }
            assertFailsWith<HomeserverException.Refused> { sut.delete(OTHER, PATH) }
        }
    }

    private companion object {
        const val OWN_KEY = "3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        const val OTHER_KEY = "1rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        const val PATH = "/pub/paykit/file"
        val MAX = PaykitHomeserver.MAX_READ_BYTES
        val OWN = ByteArray(32) { 1 }
        val OTHER = ByteArray(32) { 2 }
    }
}
