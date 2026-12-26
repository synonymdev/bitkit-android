package to.bitkit.services.paykit

import com.synonym.bitkitcore.PubkyException
import com.synonym.bitkitcore.fetchPubkyFileBounded
import com.synonym.bitkitcore.pubkyPublicKeyFromBytes
import com.synonym.bitkitcore.pubkySessionDelete
import com.synonym.bitkitcore.pubkySessionGet
import com.synonym.bitkitcore.pubkySessionPut
import com.synonym.paykit.HomeserverException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import kotlin.concurrent.thread
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PaykitHomeserverTest {
    @Test
    fun `a read over the size limit is too large and other invalid input is no refusal`() {
        val tooLarge = PaykitHomeserver.readError(
            PubkyException.InvalidInput("fetch Pubky file: response exceeds 5242880 bytes"),
        )
        assertEquals(PaykitHomeserver.MAX_READ_BYTES, assertIs<HomeserverException.TooLarge>(tooLarge).limit)

        val malformed = PaykitHomeserver.readError(PubkyException.InvalidInput("Invalid Pubky path"))
        assertIs<HomeserverException.Unavailable>(malformed)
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
    fun `only a session that doesn't cover the path is refused, and one to open again is asked for later`() {
        val forbidden = PubkyException.Identity("Pubky session rejected (HTTP 403)")
        assertIs<HomeserverException.Refused>(PaykitHomeserver.readError(forbidden))
        assertIs<HomeserverException.Refused>(PaykitHomeserver.writeError(forbidden))

        val ended = listOf(
            PubkyException.Identity("Pubky session rejected (HTTP 401)"),
            PubkyException.Identity("renew Pubky grant session (HTTP 403)"),
            PubkyException.AuthFailed("restore Pubky session (HTTP 403)"),
            PubkyException.Refused("refused"),
        )
        ended.forEach {
            assertIs<HomeserverException.Unavailable>(PaykitHomeserver.readError(it))
            assertIs<HomeserverException.Unavailable>(PaykitHomeserver.writeError(it))
        }
    }

    @Test
    fun `a failed write the homeserver didn't refuse may have applied`() {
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
            core.`when`<Any> { runBlocking { pubkySessionGet(eq("secret"), eq(PATH), eq(MAX), isNull()) } }
                .thenReturn(byteArrayOf(1))
            core.`when`<Any> { runBlocking { fetchPubkyFileBounded(eq("pubky://$OTHER_KEY$PATH"), eq(MAX), isNull()) } }
                .thenReturn(byteArrayOf(2))
            val sut = PaykitHomeserver(
                appScope(),
                sessionSecret = { key -> "secret".takeIf { key == "pubky$OWN_KEY" } },
            )

            assertContentEquals(byteArrayOf(1), sut.get(OWN, PATH))
            assertContentEquals(byteArrayOf(2), sut.get(OTHER, PATH))
            assertFailsWith<HomeserverException.Unavailable> { sut.get(OTHER, PRIVATE_PATH) }
            assertFailsWith<HomeserverException.Unavailable> { sut.put(OTHER, PATH, byteArrayOf(3)) }
            assertFailsWith<HomeserverException.Unavailable> { sut.delete(OTHER, PATH) }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `only what a session alone can do waits for one that is being restored`() = runTest {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { pubkyPublicKeyFromBytes(OWN) }.thenReturn("pubky$OWN_KEY")
            core.`when`<Any> { runBlocking { fetchPubkyFileBounded(eq("pubky://$OWN_KEY$PATH"), eq(MAX), isNull()) } }
                .thenReturn(byteArrayOf(2))
            core.`when`<Any> { runBlocking { pubkySessionGet(eq("secret"), eq(PRIVATE_PATH), eq(MAX), isNull()) } }
                .thenReturn(byteArrayOf(1))
            val restored = CompletableDeferred<String?>()
            val sut = PaykitHomeserver(appScope(), sessionSecret = { null }) { restored.await() }

            assertContentEquals(byteArrayOf(2), sut.get(OWN, PATH))
            val calls = listOf(
                async { sut.get(OWN, PRIVATE_PATH) },
                async { sut.put(OWN, PATH, BYTES) },
                async { sut.delete(OWN, PATH) },
            )
            runCurrent()
            assertTrue(calls.none { it.isCompleted })

            restored.complete("secret")
            calls.awaitAll()
            assertContentEquals(byteArrayOf(1), calls.first().await() as ByteArray?)
            core.verify { runBlocking { pubkySessionPut(eq("secret"), eq(PATH), eq(BYTES)) } }
            core.verify { runBlocking { pubkySessionDelete(eq("secret"), eq(PATH)) } }
        }
    }

    @Test
    fun `an own public file is read publicly once the homeserver refuses the session`() = runTest {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { pubkyPublicKeyFromBytes(OWN) }.thenReturn("pubky$OWN_KEY")
            core.`when`<Any> { runBlocking { pubkySessionGet(eq("secret"), eq(PATH), eq(MAX), isNull()) } }
                .thenAnswer { throw PubkyException.Identity("Pubky session rejected (HTTP 401)") }
                .thenAnswer { throw PubkyException.AuthFailed("restore Pubky session (HTTP 401)") }
            core.`when`<Any> { runBlocking { fetchPubkyFileBounded(eq("pubky://$OWN_KEY$PATH"), eq(MAX), isNull()) } }
                .thenReturn(byteArrayOf(2))
            val sut = PaykitHomeserver(appScope(), sessionSecret = { "secret" })

            assertContentEquals(byteArrayOf(2), sut.get(OWN, PATH))
            assertContentEquals(byteArrayOf(2), sut.get(OWN, PATH))
        }
    }

    @Test
    fun `an own private file is never read publicly`() = runTest {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { pubkyPublicKeyFromBytes(OWN) }.thenReturn("pubky$OWN_KEY")
            core.`when`<Any> { runBlocking { pubkySessionGet(eq("secret"), eq(PRIVATE_PATH), eq(MAX), isNull()) } }
                .thenAnswer { throw PubkyException.Identity("Pubky session rejected (HTTP 403)") }
                .thenAnswer { throw PubkyException.AuthFailed("restore Pubky session (HTTP 401)") }
            core.`when`<Any> {
                runBlocking { fetchPubkyFileBounded(eq("pubky://$OWN_KEY$PRIVATE_PATH"), eq(MAX), isNull()) }
            }.thenReturn(byteArrayOf(2))
            val sut = PaykitHomeserver(appScope(), sessionSecret = { "secret" })

            assertFailsWith<HomeserverException.Refused> { sut.get(OWN, PRIVATE_PATH) }
            assertFailsWith<HomeserverException.Unavailable> { sut.get(OWN, PRIVATE_PATH) }
        }
    }

    @Test
    fun `any other failed read of an own public file stays an error`() = runTest {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { pubkyPublicKeyFromBytes(OWN) }.thenReturn("pubky$OWN_KEY")
            core.`when`<Any> { runBlocking { pubkySessionGet(eq("secret"), eq(PATH), eq(MAX), isNull()) } }
                .thenAnswer { throw PubkyException.Transport("read Pubky file (request timeout)") }
                .thenAnswer { throw PubkyException.FetchFailed("read Pubky file (HTTP 400)") }
            core.`when`<Any> { runBlocking { fetchPubkyFileBounded(eq("pubky://$OWN_KEY$PATH"), eq(MAX), isNull()) } }
                .thenReturn(byteArrayOf(2))
            val sut = PaykitHomeserver(appScope(), sessionSecret = { "secret" })

            assertFailsWith<HomeserverException.Unavailable> { sut.get(OWN, PATH) }
            assertFailsWith<HomeserverException.Unavailable> { sut.get(OWN, PATH) }
        }
    }

    @Test
    fun `what can't be told yet is asked for later, never guessed`() = runTest {
        val sut = PaykitHomeserver(appScope(), sessionSecret = { "secret" })

        assertFailsWith<HomeserverException.Unavailable> { sut.list(OWN, "/pub/paykit/") }
        assertFailsWith<HomeserverException.Unavailable> { sut.sessionIsCurrent(OWN) }
    }

    @Test
    fun `a call Paykit gives up is cancelled by the app, never on Paykit's thread`() = runBlocking {
        val started = Channel<Unit>(Channel.UNLIMITED)
        val cancelledOn = Channel<Thread>(Channel.UNLIMITED)
        suspend fun hang(): Nothing = suspendCancellableCoroutine { call ->
            call.invokeOnCancellation { cancelledOn.trySend(Thread.currentThread()) }
            started.trySend(Unit)
        }
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { pubkyPublicKeyFromBytes(OWN) }.thenReturn("pubky$OWN_KEY")
            core.`when`<Any> { runBlocking { pubkySessionGet(eq("secret"), eq(PATH), eq(MAX), isNull()) } }
                .doSuspendableAnswer { hang() }
            core.`when`<Any> { runBlocking { pubkySessionPut(eq("secret"), eq(PATH), eq(BYTES)) } }
                .doSuspendableAnswer { hang() }
            core.`when`<Any> { runBlocking { pubkySessionDelete(eq("secret"), eq(PATH)) } }
                .doSuspendableAnswer { hang() }
            val sut = PaykitHomeserver(appScope(), sessionSecret = { "secret" })
            val calls = listOf<suspend () -> Unit>(
                { sut.get(OWN, PATH) },
                { sut.put(OWN, PATH, BYTES) },
                { sut.delete(OWN, PATH) },
            )

            calls.forEach { call ->
                val running = launch(start = CoroutineStart.UNDISPATCHED) { call() }
                started.receive()
                val paykit = thread { running.cancel() }

                assertNotSame(paykit, cancelledOn.receive())
                running.join()
            }
        }
    }

    private suspend fun appScope() = CoroutineScope(currentCoroutineContext() + SupervisorJob())

    private companion object {
        const val OWN_KEY = "3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        const val OTHER_KEY = "1rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        const val PATH = "/pub/paykit/file"
        const val PRIVATE_PATH = "/private/file"
        val MAX = PaykitHomeserver.MAX_READ_BYTES
        val BYTES = byteArrayOf(3)
        val OWN = ByteArray(32) { 1 }
        val OTHER = ByteArray(32) { 2 }
    }
}
