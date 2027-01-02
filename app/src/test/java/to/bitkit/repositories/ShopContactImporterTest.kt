package to.bitkit.repositories

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.ext.runSuspendCatching
import to.bitkit.services.PubkyService
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ShopContactImporterTest {
    private val buyer = "y".repeat(52)
    private val seller = "b".repeat(51) + "y"
    private val other = "n".repeat(51) + "y"
    private val root = "pubky://$buyer${ShopContactImporter.MARKER_PATH}"
    private val signIn = PubkySignIn("pubky$buyer", 1)

    @Test
    fun `pages revisit the directory but do not fetch imported sellers again`() = runTest {
        val service = mock<PubkyService>()
        val imports = FakeImports()
        val first = "$root$seller.json"
        val second = "$root$other.json"
        whenever(service.listPublicDirectoryPage(root, null, 10u)).thenReturn(listOf(first))
        whenever(service.listPublicDirectoryPage(root, first, 10u)).thenReturn(listOf(second))
        whenever(service.listPublicDirectoryPage(root, second, 10u)).thenReturn(emptyList())
        for (key in listOf(seller, other)) stubSeller(service, key)
        imports.answer = { it }
        val importer = ShopContactImporter(service, imports::invoke)

        repeat(4) { importer.importPage(PubkySignIn(signIn.publicKey, signIn.generation)) { true } }

        verify(service).fetchFile(first, ShopContactImporter.MARKER_MAX_BYTES)
        verify(service).fetchFile(second, ShopContactImporter.MARKER_MAX_BYTES)
        verify(service, times(2)).listPublicDirectoryPage(root, null, 10u)
        assertTrue(listOf("pubky$seller") in imports.calls)
        assertTrue(listOf("pubky$other") in imports.calls)
        // Each write is for the sign-in the page was read under.
        assertTrue(imports.signIns.all { it == signIn })
    }

    @Test
    fun `another encoding of the buyer or of a handled seller is skipped`() = runTest {
        val service = mock<PubkyService>()
        val imports = FakeImports()
        // The final character's unused bits differ, so each decodes to the same key.
        val buyerAlias = buyer.dropLast(1) + "b"
        val sellerAlias = seller.dropLast(1) + "b"
        val first = "$root$seller.json"
        val aliases = listOf("$root$buyerAlias.json", "$root$sellerAlias.json")
        whenever(service.listPublicDirectoryPage(root, null, 10u)).thenReturn(listOf(first))
        whenever(service.listPublicDirectoryPage(root, first, 10u)).thenReturn(aliases)
        whenever(service.listPublicDirectoryPage(root, aliases.last(), 10u)).thenReturn(emptyList())
        stubSeller(service, seller)
        imports.answer = { it }
        val importer = ShopContactImporter(service, imports::invoke)

        repeat(2) { importer.importPage(signIn) { true } }

        aliases.forEach { verify(service, never()).fetchFile(it, ShopContactImporter.MARKER_MAX_BYTES) }
        assertEquals(listOf(listOf("pubky$seller")), imports.calls)
    }

    @Test
    fun `invalid markers and storefronts are read once and failed reads can retry`() = runTest {
        val service = mock<PubkyService>()
        val imports = FakeImports()
        val uri = "$root$seller.json"
        val shopUri = "pubky://$seller${ShopContactImporter.SHOP_PATH}"
        val paths = listOf("pubky://$other${ShopContactImporter.MARKER_PATH}$seller.json", "$root$buyer.json", uri)
        whenever(service.listPublicDirectoryPage(root, null, 10u)).thenReturn(paths)
        whenever(service.listPublicDirectoryPage(root, uri, 10u)).thenReturn(emptyList())
        imports.answer = { emptyList() }
        val importer = ShopContactImporter(service, imports::invoke)
        // Each body is met by a new sign-in, which reads the markers again.
        var signIn = signIn
        for (body in listOf(
            "{}",
            "{\"seller\":\"$other\",\"completedAt\":1}",
            "{\"seller\":\"$seller\",\"completedAt\":0}",
        )) {
            signIn = PubkySignIn(signIn.publicKey, signIn.generation + 1)
            whenever(service.fetchFile(uri, ShopContactImporter.MARKER_MAX_BYTES)).thenReturn(body.toByteArray())
            clearInvocations(service)
            repeat(4) { assertFalse(importer.importPage(signIn) { true }) }
            verify(service).fetchFile(uri, ShopContactImporter.MARKER_MAX_BYTES)
        }
        verify(service, never()).fetchFile(shopUri, ShopContactImporter.SHOP_MAX_BYTES)
        stubSeller(service, seller)
        for (body in listOf(
            "{}",
            "{\"schemaVersion\":2,\"recordType\":\"shop\",\"ownerPubky\":\"$seller\"}",
            "{\"schemaVersion\":1,\"recordType\":\"listing\",\"ownerPubky\":\"$seller\"}",
            "{\"schemaVersion\":1,\"recordType\":\"shop\",\"ownerPubky\":\"$other\"}",
        )) {
            signIn = PubkySignIn(signIn.publicKey, signIn.generation + 1)
            whenever(service.fetchFile(shopUri, ShopContactImporter.SHOP_MAX_BYTES))
                .thenReturn(body.toByteArray())
            clearInvocations(service)
            repeat(4) { assertFalse(importer.importPage(signIn) { true }) }
            verify(service).fetchFile(uri, ShopContactImporter.MARKER_MAX_BYTES)
            verify(service).fetchFile(shopUri, ShopContactImporter.SHOP_MAX_BYTES)
        }
        signIn = PubkySignIn(signIn.publicKey, signIn.generation + 1)
        whenever(service.fetchFile(shopUri, ShopContactImporter.SHOP_MAX_BYTES))
            .thenThrow(IllegalStateException("offline"))
            .thenReturn("{\"schemaVersion\":1,\"recordType\":\"shop\",\"ownerPubky\":\"$seller\"}".toByteArray())
        assertFalse(importer.importPage(signIn) { true })
        importer.importPage(signIn) { true }
        imports.answer = { it }
        assertTrue(importer.importPage(signIn) { true })
    }

    @Test
    fun `overlapping polls coalesce and cancellation or identity change cannot import`() = runTest {
        val service = mock<PubkyService>()
        val imports = FakeImports()
        val gate = CompletableDeferred<Unit>()
        whenever(service.listPublicDirectoryPage(root, null, 10u)).doSuspendableAnswer {
            gate.await()
            listOf("$root$seller.json")
        }
        val importer = ShopContactImporter(service, imports::invoke)
        val first = async { importer.importPage(signIn) { true } }
        runCurrent()
        assertFalse(importer.importPage(signIn) { true })
        first.cancel()
        runCurrent()
        var current = true
        val next = async { runSuspendCatching { importer.importPage(signIn) { current } } }
        runCurrent()
        current = false
        gate.complete(Unit)
        assertEquals(PubkyContactError.SignInChanged, next.await().exceptionOrNull())
        assertTrue(imports.calls.isEmpty())
        assertFailsWith<PubkyContactError.SignInChanged> { importer.importPage(signIn) { false } }
    }

    @Test
    fun `committed import refresh retries before discovery after interruption`() = runTest {
        for (interruptedSave in listOf(false, true)) {
            val service = mock<PubkyService>()
            val imports = FakeImports()
            var offline = false
            whenever(service.listPublicDirectoryPage(root, null, 10u)).doSuspendableAnswer {
                if (offline) throw IOException("offline")
                listOf("$root$seller.json")
            }
            stubSeller(service, seller)
            var interrupted = false
            imports.answer = {
                if (interruptedSave && !interrupted) {
                    interrupted = true
                    throw CancellationException("Write completed before cancellation")
                }
                emptyList()
            }
            var refreshes = 0
            val refresh: suspend () -> Boolean = {
                refreshes++
                if (!interruptedSave && !interrupted) {
                    interrupted = true
                    false
                } else {
                    true
                }
            }
            val importer = ShopContactImporter(service, imports::invoke)
            if (interruptedSave) {
                assertFailsWith<CancellationException> { importer.importPage(signIn, refresh) { true } }
            } else {
                assertFalse(importer.importPage(signIn, refresh) { true })
            }
            val before = refreshes
            offline = true
            assertFailsWith<IOException> {
                importer.importPage(PubkySignIn(signIn.publicKey, signIn.generation), refresh) { true }
            }
            assertEquals(before + 1, refreshes)
            assertEquals(1, imports.calls.size)
            offline = false
            importer.importPage(signIn, refresh) { true }
            assertEquals(before + 2, refreshes)
        }
    }

    @Test
    fun `identity or generation change starts a fresh scan`() = runTest {
        for (next in listOf(PubkySignIn(signIn.publicKey, 2), PubkySignIn("pubky$other", 1))) {
            val service = mock<PubkyService>()
            val imports = FakeImports()
            val uri = "$root$seller.json"
            val nextRoot = "pubky://${next.publicKey.removePrefix("pubky")}${ShopContactImporter.MARKER_PATH}"
            whenever(service.listPublicDirectoryPage(root, null, 10u)).thenReturn(listOf(uri))
            whenever(service.listPublicDirectoryPage(nextRoot, null, 10u)).thenReturn(listOf("$nextRoot$seller.json"))
            stubSeller(service, seller)
            whenever(service.fetchFile("$nextRoot$seller.json", ShopContactImporter.MARKER_MAX_BYTES))
                .thenReturn("{\"seller\":\"$seller\",\"completedAt\":1}".toByteArray())
            imports.answer = { it }
            val importer = ShopContactImporter(service, imports::invoke)

            assertTrue(importer.importPage(signIn) { true })
            assertTrue(importer.importPage(next) { true })

            verify(service, times(2)).fetchFile(
                "pubky://$seller${ShopContactImporter.SHOP_PATH}",
                ShopContactImporter.SHOP_MAX_BYTES,
            )
            verify(service, never()).listPublicDirectoryPage(any(), eq(uri), any())
        }
    }

    private suspend fun stubSeller(service: PubkyService, key: String) {
        whenever { service.fetchFile("$root$key.json", ShopContactImporter.MARKER_MAX_BYTES) }
            .thenReturn("{\"seller\":\"$key\",\"completedAt\":1}".toByteArray())
        whenever {
            service.fetchFile("pubky://$key${ShopContactImporter.SHOP_PATH}", ShopContactImporter.SHOP_MAX_BYTES)
        }.thenReturn("{\"schemaVersion\":1,\"recordType\":\"shop\",\"ownerPubky\":\"$key\"}".toByteArray())
    }

    @Test
    fun `a seller whose key starts with the letters of the prefix is imported`() = runTest {
        val service = mock<PubkyService>()
        val imports = FakeImports()
        val seller = "pubky" + "b".repeat(46) + "y"
        whenever(service.listPublicDirectoryPage(root, null, 10u)).thenReturn(listOf("$root$seller.json"))
        stubSeller(service, seller)
        imports.answer = { it }

        ShopContactImporter(service, imports::invoke).importPage(signIn) { true }

        assertEquals(listOf(listOf("pubky$seller")), imports.calls)
    }

    @Test
    fun `an import reads every page of markers, not only the first`() = runTest {
        val service = mock<PubkyService>()
        val imports = FakeImports()
        val sellers = "bndrfg8ejkm".map { it.toString().repeat(51) + "y" }
        val uris = sellers.map { "$root$it.json" }
        whenever(service.listPublicDirectoryPage(root, null, 10u)).thenReturn(uris.take(10))
        whenever(service.listPublicDirectoryPage(root, uris[9], 10u)).thenReturn(uris.drop(10))
        for (key in sellers) stubSeller(service, key)
        imports.answer = { it }
        val importer = ShopContactImporter(service, imports::invoke)

        importer.importAll(signIn) { true }

        assertEquals(sellers.map { "pubky$it" }.toSet(), imports.calls.flatten().toSet())
        verify(service, times(1)).listPublicDirectoryPage(root, null, 10u)
    }

    @Test
    fun `the next full import starts over after a short page`() = runTest {
        val service = mock<PubkyService>()
        val imports = FakeImports()
        val later = "$root$seller.json"
        val earlier = "$root$other.json"
        whenever(service.listPublicDirectoryPage(root, null, 10u))
            .thenReturn(listOf(later))
            .thenReturn(listOf(earlier, later))
        for (key in listOf(seller, other)) stubSeller(service, key)
        imports.answer = { it }
        val importer = ShopContactImporter(service, imports::invoke)

        importer.importAll(signIn) { true }
        importer.importAll(signIn) { true }

        assertEquals(listOf(listOf("pubky$seller"), listOf("pubky$other")), imports.calls)
        verify(service, never()).listPublicDirectoryPage(root, later, 10u)
    }

    @Test
    fun `a concurrent full import returns at once and the first runs alone`() = runTest {
        val service = mock<PubkyService>()
        val imports = FakeImports()
        val gate = CompletableDeferred<Unit>()
        val uri = "$root$seller.json"
        whenever(service.listPublicDirectoryPage(root, null, 10u)).doSuspendableAnswer {
            gate.await()
            listOf(uri)
        }
        stubSeller(service, seller)
        imports.answer = { it }
        val importer = ShopContactImporter(service, imports::invoke)

        val first = async { importer.importAll(signIn) { true } }
        runCurrent()
        importer.importAll(signIn) { true }
        gate.complete(Unit)
        first.await()

        verify(service, times(1)).listPublicDirectoryPage(root, null, 10u)
        assertEquals(listOf(listOf("pubky$seller")), imports.calls)
    }

    @Test
    fun `a full import under a new generation restarts at the first page`() = runTest {
        val service = mock<PubkyService>()
        val imports = FakeImports()
        val sellers = "bndrfg8ejkm".map { it.toString().repeat(51) + "y" }
        val uris = sellers.map { "$root$it.json" }
        whenever(service.listPublicDirectoryPage(root, null, 10u)).thenReturn(uris.take(10))
        whenever(service.listPublicDirectoryPage(root, uris[9], 10u)).thenReturn(uris.drop(10))
        whenever(service.listPublicDirectoryPage(root, uris.last(), 10u)).thenReturn(emptyList())
        for (key in sellers) stubSeller(service, key)
        imports.answer = { it }
        val importer = ShopContactImporter(service, imports::invoke)
        val next = PubkySignIn(signIn.publicKey, signIn.generation + 1)

        importer.importAll(signIn) { true }
        importer.importAll(next) { true }

        verify(service, times(2)).listPublicDirectoryPage(root, null, 10u)
        val nextKeys = imports.calls.filterIndexed { i, _ -> imports.signIns[i] == next }.flatten()
        assertEquals(sellers.map { "pubky$it" }.toSet(), nextKeys.toSet())
        verify(service, times(2)).fetchFile(uris.first(), ShopContactImporter.MARKER_MAX_BYTES)
    }

    @Test
    fun `a new sign-in reads past the first page the last sign-in stopped after`() = runTest {
        val service = mock<PubkyService>()
        val imports = FakeImports()
        val sellers = "bndrfg8ejkm".map { it.toString().repeat(51) + "y" }
        val uris = sellers.map { "$root$it.json" }
        whenever(service.listPublicDirectoryPage(root, null, 10u)).thenReturn(uris.take(10))
        whenever(service.listPublicDirectoryPage(root, uris[9], 10u))
            .thenThrow(IllegalStateException("offline"))
            .thenReturn(uris.drop(10))
        whenever(service.listPublicDirectoryPage(root, uris.last(), 10u)).thenReturn(emptyList())
        for (key in sellers) stubSeller(service, key)
        imports.answer = { it }
        val importer = ShopContactImporter(service, imports::invoke)
        val next = PubkySignIn(signIn.publicKey, signIn.generation + 1)

        assertFailsWith<IllegalStateException> { importer.importAll(signIn) { true } }
        importer.importAll(next) { true }

        val nextKeys = imports.calls.filterIndexed { i, _ -> imports.signIns[i] == next }.flatten()
        assertEquals(sellers.map { "pubky$it" }.toSet(), nextKeys.toSet())
    }

    @Test
    fun `a page with no seller imports nothing`() = runTest {
        val service = mock<PubkyService>()
        val imports = FakeImports()
        val uri = "$root$buyer.json"
        whenever(service.listPublicDirectoryPage(root, null, 10u)).thenReturn(listOf(uri))
        whenever(service.listPublicDirectoryPage(root, uri, 10u)).thenReturn(emptyList())
        val importer = ShopContactImporter(service, imports::invoke)

        importer.importPage(signIn) { true }

        assertTrue(imports.calls.isEmpty())
    }

    private class FakeImports {
        val calls = mutableListOf<List<String>>()
        val signIns = mutableListOf<PubkySignIn>()
        var answer: suspend (List<String>) -> List<String> = { emptyList() }

        suspend fun invoke(signIn: PubkySignIn, publicKeys: List<String>): List<String> {
            signIns += signIn
            calls += publicKeys
            return answer(publicKeys)
        }
    }
}
