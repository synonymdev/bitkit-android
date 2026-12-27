package to.bitkit.services.paykit

import com.synonym.bitkitcore.PubkyException
import com.synonym.bitkitcore.fetchPubkyFileBounded
import com.synonym.bitkitcore.pubkyPublicKeyFromBytes
import com.synonym.bitkitcore.pubkySessionDelete
import com.synonym.bitkitcore.pubkySessionGet
import com.synonym.bitkitcore.pubkySessionIsCurrent
import com.synonym.bitkitcore.pubkySessionListFiles
import com.synonym.bitkitcore.pubkySessionPut
import com.synonym.paykit.HomeserverException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.times
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import kotlin.concurrent.thread
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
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
    fun `a read that ended at its limit had no answer in time, and any other failed one is unavailable`() {
        val ended = PubkyException.Transport("Pubky read exceeded its time limit of 2000 ms")
        assertIs<HomeserverException.Timeout>(PaykitHomeserver.readError(ended))

        val lost = PaykitHomeserver.readError(PubkyException.Transport("read Pubky file (request timeout)"))
        assertIs<HomeserverException.Unavailable>(lost)
    }

    @Test
    fun `the public read after a refused session has only the time the session left`() = runTest {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { pubkyPublicKeyFromBytes(OWN) }.thenReturn("pubky$OWN_KEY")
            val waits = ArrayDeque(listOf(1_500L, 2_000L))
            core.`when`<Any> { runBlocking { pubkySessionGet(eq("secret"), eq(PATH), eq(MAX), eq(LIMIT)) } }
                .doSuspendableAnswer {
                    delay(waits.removeFirst())
                    throw PubkyException.Identity("Pubky session rejected (HTTP 401)")
                }
            val limits = mutableListOf<ULong?>()
            core.`when`<Any> {
                runBlocking { fetchPubkyFileBounded(eq("pubky://$OWN_KEY$PATH"), eq(MAX), anyOrNull()) }
            }.thenAnswer {
                limits += it.getArgument<ULong?>(2)
                throw PubkyException.Transport("Pubky read exceeded its time limit of ${limits.last()} ms")
            }
            val sut = PaykitHomeserver(appScope(), sessionSecret = { "secret" }, timeSource = testTimeSource)

            repeat(2) { assertFailsWith<HomeserverException.Timeout> { sut.get(OWN, PATH, LIMIT) } }

            assertEquals(listOf<ULong?>(500uL), limits, "None begins without any time left")
        }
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
            core.`when`<Any> { runBlocking { pubkySessionGet(eq("secret"), eq(PATH), eq(MAX), eq(LIMIT)) } }
                .thenReturn(byteArrayOf(1))
            core.`when`<Any> {
                runBlocking { fetchPubkyFileBounded(eq("pubky://$OTHER_KEY$PATH"), eq(MAX), eq(LIMIT)) }
            }.thenReturn(byteArrayOf(2))
            val sut = PaykitHomeserver(
                appScope(),
                sessionSecret = { key -> "secret".takeIf { key == "pubky$OWN_KEY" } },
                timeSource = testTimeSource,
            )

            assertContentEquals(byteArrayOf(1), sut.get(OWN, PATH, LIMIT))
            assertContentEquals(byteArrayOf(2), sut.get(OTHER, PATH, LIMIT))
            assertFailsWith<HomeserverException.Unavailable> { sut.get(OTHER, PRIVATE_PATH, LIMIT) }
            assertFailsWith<HomeserverException.Unavailable> { sut.put(OTHER, PATH, byteArrayOf(3)) }
            assertFailsWith<HomeserverException.Unavailable> { sut.delete(OTHER, PATH) }
        }
    }

    @Test
    fun `only what a session alone can do waits for one that is being restored`() = runTest {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { pubkyPublicKeyFromBytes(OWN) }.thenReturn("pubky$OWN_KEY")
            core.`when`<Any> { runBlocking { fetchPubkyFileBounded(eq("pubky://$OWN_KEY$PATH"), eq(MAX), eq(LIMIT)) } }
                .thenReturn(byteArrayOf(2))
            core.`when`<Any> { runBlocking { pubkySessionGet(eq("secret"), eq(PRIVATE_PATH), eq(MAX), eq(LIMIT)) } }
                .thenReturn(byteArrayOf(1))
            val restored = CompletableDeferred<String?>()
            val sut = PaykitHomeserver(appScope(), sessionSecret = { null }, timeSource = testTimeSource) {
                restored.await()
            }

            assertContentEquals(byteArrayOf(2), sut.get(OWN, PATH, LIMIT))
            val calls = listOf(
                async { sut.get(OWN, PRIVATE_PATH, LIMIT) },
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
            core.`when`<Any> { runBlocking { pubkySessionGet(eq("secret"), eq(PATH), eq(MAX), eq(LIMIT)) } }
                .thenAnswer { throw PubkyException.Identity("Pubky session rejected (HTTP 401)") }
                .thenAnswer { throw PubkyException.AuthFailed("restore Pubky session (HTTP 401)") }
            core.`when`<Any> { runBlocking { fetchPubkyFileBounded(eq("pubky://$OWN_KEY$PATH"), eq(MAX), eq(LIMIT)) } }
                .thenReturn(byteArrayOf(2))
            val sut = PaykitHomeserver(appScope(), sessionSecret = { "secret" }, timeSource = testTimeSource)

            assertContentEquals(byteArrayOf(2), sut.get(OWN, PATH, LIMIT))
            assertContentEquals(byteArrayOf(2), sut.get(OWN, PATH, LIMIT))
        }
    }

    @Test
    fun `a read waits no longer than its limit for a session that is being restored`() = runTest {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { pubkyPublicKeyFromBytes(OWN) }.thenReturn("pubky$OWN_KEY")
            val sut = PaykitHomeserver(appScope(), sessionSecret = { null }, timeSource = testTimeSource) {
                awaitCancellation()
            }

            val read = async { runCatching { sut.get(OWN, PRIVATE_PATH, LIMIT) } }
            advanceTimeBy(LIMIT.toLong())
            assertFalse(read.isCompleted)
            runCurrent()

            assertTrue(read.isCompleted)
            assertIs<HomeserverException.Timeout>(read.await().exceptionOrNull())
        }
    }

    @Test
    fun `an own private file is never read publicly`() = runTest {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { pubkyPublicKeyFromBytes(OWN) }.thenReturn("pubky$OWN_KEY")
            core.`when`<Any> { runBlocking { pubkySessionGet(eq("secret"), eq(PRIVATE_PATH), eq(MAX), eq(LIMIT)) } }
                .thenAnswer { throw PubkyException.Identity("Pubky session rejected (HTTP 403)") }
                .thenAnswer { throw PubkyException.AuthFailed("restore Pubky session (HTTP 401)") }
            core.`when`<Any> {
                runBlocking { fetchPubkyFileBounded(eq("pubky://$OWN_KEY$PRIVATE_PATH"), eq(MAX), eq(LIMIT)) }
            }.thenReturn(byteArrayOf(2))
            val sut = PaykitHomeserver(appScope(), sessionSecret = { "secret" }, timeSource = testTimeSource)

            assertFailsWith<HomeserverException.Refused> { sut.get(OWN, PRIVATE_PATH, LIMIT) }
            assertFailsWith<HomeserverException.Unavailable> { sut.get(OWN, PRIVATE_PATH, LIMIT) }
        }
    }

    @Test
    fun `any other failed read of an own public file stays an error`() = runTest {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { pubkyPublicKeyFromBytes(OWN) }.thenReturn("pubky$OWN_KEY")
            core.`when`<Any> { runBlocking { pubkySessionGet(eq("secret"), eq(PATH), eq(MAX), eq(LIMIT)) } }
                .thenAnswer { throw PubkyException.Transport("read Pubky file (request timeout)") }
                .thenAnswer { throw PubkyException.FetchFailed("read Pubky file (HTTP 400)") }
            core.`when`<Any> { runBlocking { fetchPubkyFileBounded(eq("pubky://$OWN_KEY$PATH"), eq(MAX), eq(LIMIT)) } }
                .thenReturn(byteArrayOf(2))
            val sut = PaykitHomeserver(appScope(), sessionSecret = { "secret" }, timeSource = testTimeSource)

            assertFailsWith<HomeserverException.Unavailable> { sut.get(OWN, PATH, LIMIT) }
            assertFailsWith<HomeserverException.Unavailable> { sut.get(OWN, PATH, LIMIT) }
        }
    }

    @Test
    fun `a folder is listed as a whole, and one that can't be is never shorter or empty`() = runTest {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { pubkyPublicKeyFromBytes(OWN) }.thenReturn("pubky$OWN_KEY")
            core.`when`<String> { pubkyPublicKeyFromBytes(OTHER) }.thenReturn("pubky$OTHER_KEY")
            core.`when`<Any> { runBlocking { pubkySessionListFiles(eq("secret"), eq(FOLDER), eq(LOOKUP)) } }
                .thenReturn(listOf("1", "2"))
                .thenReturn(emptyList<String>())
                .thenAnswer { throw PubkyException.Identity("Pubky session rejected (HTTP 403)") }
                .thenAnswer { throw PubkyException.Identity("Pubky session rejected (HTTP 401)") }
                .thenAnswer { throw PubkyException.AuthFailed("restore Pubky session (HTTP 403)") }
                .thenAnswer { throw PubkyException.Transport("list Pubky files (request timeout)") }
                .thenAnswer { throw PubkyException.FetchFailed("list Pubky files (HTTP 500)") }
                .thenAnswer {
                    throw PubkyException.InvalidInput("list Pubky directory: response exceeds 4096000 bytes")
                }
            val sut = PaykitHomeserver(
                appScope(),
                sessionSecret = { key -> "secret".takeIf { key == "pubky$OWN_KEY" } },
                timeSource = testTimeSource,
            )

            assertEquals(listOf("1", "2"), sut.list(OWN, FOLDER))
            assertEquals(emptyList(), sut.list(OWN, FOLDER))
            assertFailsWith<HomeserverException.Refused> { sut.list(OWN, FOLDER) }
            repeat(5) { assertFailsWith<HomeserverException.Unavailable> { sut.list(OWN, FOLDER) } }
            assertFailsWith<HomeserverException.Unavailable> { sut.list(OTHER, FOLDER) }
            core.verify({ runBlocking { pubkySessionListFiles(any(), any(), eq(LOOKUP)) } }, times(8))
        }
    }

    @Test
    fun `whether the session's homeserver is still the identity's is never guessed`() = runTest {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { pubkyPublicKeyFromBytes(OWN) }.thenReturn("pubky$OWN_KEY")
            core.`when`<String> { pubkyPublicKeyFromBytes(OTHER) }.thenReturn("pubky$OTHER_KEY")
            core.`when`<Any> { runBlocking { pubkySessionIsCurrent(eq("secret"), eq(LOOKUP)) } }
                .thenReturn(true)
                .thenReturn(false)
                .thenAnswer { throw PubkyException.Transport("look up the homeserver (request timeout)") }
                .thenAnswer { throw PubkyException.Identity("Pubky session rejected (HTTP 403)") }
            val sut = PaykitHomeserver(
                appScope(),
                sessionSecret = { key -> "secret".takeIf { key == "pubky$OWN_KEY" } },
                timeSource = testTimeSource,
            )

            assertTrue(sut.sessionIsCurrent(OWN))
            assertFalse(sut.sessionIsCurrent(OWN))
            repeat(2) { assertFailsWith<HomeserverException.Unavailable> { sut.sessionIsCurrent(OWN) } }
            assertFailsWith<HomeserverException.Unavailable> { sut.sessionIsCurrent(OTHER) }
            core.verify({ runBlocking { pubkySessionIsCurrent(any(), eq(LOOKUP)) } }, times(4))
        }
    }

    @Test
    fun `a lookup has only the time that the wait for its session left`() = runTest {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { pubkyPublicKeyFromBytes(OWN) }.thenReturn("pubky$OWN_KEY")
            val left = LOOKUP - 3_000uL
            core.`when`<Any> { runBlocking { pubkySessionListFiles(eq("secret"), eq(FOLDER), eq(left)) } }
                .thenReturn(listOf("1"))
            core.`when`<Any> { runBlocking { pubkySessionIsCurrent(eq("secret"), eq(left)) } }.thenReturn(true)
            val sut = PaykitHomeserver(appScope(), sessionSecret = { null }, timeSource = testTimeSource) {
                delay(3_000)
                "secret"
            }

            assertEquals(listOf("1"), sut.list(OWN, FOLDER))
            assertTrue(sut.sessionIsCurrent(OWN))
        }
    }

    @Test
    fun `a lookup waits no longer than its limit for a session that is being restored`() = runTest {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { pubkyPublicKeyFromBytes(OWN) }.thenReturn("pubky$OWN_KEY")
            val sut = PaykitHomeserver(appScope(), sessionSecret = { null }, timeSource = testTimeSource) {
                awaitCancellation()
            }

            val lookups = listOf(
                async { runCatching { sut.list(OWN, FOLDER) } },
                async { runCatching { sut.sessionIsCurrent(OWN) } },
            )
            advanceTimeBy(LOOKUP.toLong())
            assertTrue(lookups.none { it.isCompleted })
            runCurrent()

            assertTrue(lookups.all { it.isCompleted })
            lookups.awaitAll().forEach { assertIs<HomeserverException.Unavailable>(it.exceptionOrNull()) }
        }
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
            core.`when`<Any> { runBlocking { pubkySessionGet(eq("secret"), eq(PATH), eq(MAX), anyOrNull()) } }
                .doSuspendableAnswer { hang() }
            core.`when`<Any> { runBlocking { pubkySessionPut(eq("secret"), eq(PATH), eq(BYTES)) } }
                .doSuspendableAnswer { hang() }
            core.`when`<Any> { runBlocking { pubkySessionDelete(eq("secret"), eq(PATH)) } }
                .doSuspendableAnswer { hang() }
            val sut = PaykitHomeserver(appScope(), sessionSecret = { "secret" })
            val calls = listOf<suspend () -> Unit>(
                { sut.get(OWN, PATH, LIMIT) },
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
        const val FOLDER = "/priv/paykit/"
        const val LIMIT: ULong = 2_000uL

        /** Below the 10 seconds that Paykit waits for a lookup. */
        const val LOOKUP: ULong = 8_000uL
        val MAX = PaykitHomeserver.MAX_READ_BYTES
        val BYTES = byteArrayOf(3)
        val OWN = ByteArray(32) { 1 }
        val OTHER = ByteArray(32) { 2 }
    }
}
