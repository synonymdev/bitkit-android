package to.bitkit.data.backup

import com.synonym.paykit.WalletException
import com.synonym.vssclient.VssException
import com.synonym.vssclient.VssItem
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitStoreBackup
import to.bitkit.models.PaykitStoreCopy
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

class PaykitStoreBackupStoreTest : BaseUnitTest() {
    companion object {
        private val identity = ByteArray(32) { 1 }
        private val other = ByteArray(32) { 2 }
        private val appId = ByteArray(16) { 3 }
    }

    private val client = mock<VssBackupClient>()
    private val clock = mock<Clock> { on { now() } doReturn Instant.fromEpochMilliseconds(5) }
    private var stored: VssItem? = null
    private var beforeWrite: () -> Unit = {}
    private var writeError: Exception? = null
    private val merged = mutableSetOf<MergedCopy>()
    private var writes = 0
    private val sut = PaykitStoreBackupStore(client, clock)

    @Before
    fun setUp() = test {
        whenever { client.setup(any()) }.thenReturn(Result.success(Unit))
        whenever { client.getObject(PaykitStoreBackup.KEY) }.doSuspendableAnswer { Result.success(stored) }
        // As the client does: a stored copy that isn't the one seen is merged before the write, and only once, also
        // when that write then fails.
        whenever { client.putMerged(eq(PaykitStoreBackup.KEY), any(), any(), any()) }.doSuspendableAnswer {
            runSuspendCatching {
                beforeWrite()
                val seen = it.getArgument<MergedCopy>(1)
                stored?.takeIf { copy ->
                    val held = MergedCopy.of(copy.value, copy.version)
                    held != seen && merged.add(held)
                }?.let { copy -> it.getArgument<suspend (ByteArray) -> Unit>(2)(copy.value) }
                val value = it.getArgument<suspend () -> ByteArray>(3)()
                writeError?.let { error -> throw error }
                store(value)
                writes++
                MergedCopy.of(value, checkNotNull(stored).version)
            }
        }
    }

    private fun store(value: ByteArray) {
        stored = VssItem(PaykitStoreBackup.KEY, value, (stored?.version ?: 0) + 1)
    }

    private fun copy(sequence: ULong, data: ByteArray = byteArrayOf(9)) = PaykitStoreCopy(appId, 1uL, sequence, data)

    @Test
    fun `a stored copy is found again for its identity`() = test {
        sut.save(identity, copy(4uL))

        val loaded = assertNotNull(sut.load(identity))
        assertContentEquals(appId, loaded.appId)
        assertEquals(4uL, loaded.sequence)
        assertContentEquals(byteArrayOf(9), loaded.data)
        assertNull(sut.load(other))
    }

    @Test
    fun `a backup that can't be reached is no missing one, and nothing is written over it`() = test {
        whenever { client.getObject(PaykitStoreBackup.KEY) }.thenReturn(Result.failure(AppError("offline")))
        assertFailsWith<AppError> { sut.load(identity) }
        assertFailsWith<AppError> { sut.save(identity, copy(1uL)) }

        whenever { client.setup(any()) }.thenReturn(Result.failure(AppError("no server")))
        assertFailsWith<AppError> { sut.load(identity) }
        assertEquals(0, writes)
    }

    @Test
    fun `a backup that is too much for the phone to read is no missing one, and nothing is written over it`() = test {
        store("[".repeat(1_000_000).encodeToByteArray())

        assertFailsWith<StackOverflowError> { sut.load(identity) }
        assertFailsWith<StackOverflowError> { sut.loadOrRequireUpdate(identity) }
        assertFailsWith<StackOverflowError> { sut.save(identity, copy(1uL)) }

        assertEquals(0, writes)
    }

    @Test
    fun `a stored copy that can't be decrypted counts as none and is written over`() = test {
        whenever { client.getObject(PaykitStoreBackup.KEY) }
            .thenReturn(Result.failure(VssException.GetException("undecryptable")))

        assertNull(sut.load(identity))
        sut.save(identity, copy(1uL))

        assertEquals(1, writes)
    }

    @Test
    fun `an upload keeps what another phone stored for other identities, also right before it`() = test {
        sut.save(other, copy(7uL))
        beforeWrite = {
            beforeWrite = {}
            store(PaykitStoreBackup.decode(stored?.value).with(other, copy(8uL)).encode(1))
        }

        sut.save(identity, copy(1uL))

        assertEquals(8uL, sut.load(other)?.sequence)
        assertEquals(1uL, sut.load(identity)?.sequence)
    }

    @Test
    fun `older bytes never replace newer ones of the same app, also when those come right before the write`() = test {
        sut.save(identity, copy(5uL))
        sut.save(identity, copy(4uL, data = byteArrayOf(1)))
        assertEquals(5uL, sut.load(identity)?.sequence)

        beforeWrite = { store(PaykitStoreBackup.decode(stored?.value).with(identity, copy(9uL)).encode(1)) }
        sut.save(identity, copy(6uL))
        assertEquals(9uL, sut.load(identity)?.sequence)
        assertEquals(1, writes)
    }

    @Test
    fun `an upload tried again after its write failed still holds the copy merged before that`() = test {
        sut.save(identity, copy(3uL))
        beforeWrite = {
            beforeWrite = {}
            val theirs = PaykitStoreBackup.decode(stored?.value).with(other, copy(8uL)).with(identity, copy(5uL))
            store(theirs.encode(1))
        }
        writeError = AppError("offline")
        assertFailsWith<AppError> { sut.save(identity, copy(6uL)) }
        assertEquals(1, merged.size)
        writeError = null

        sut.save(identity, copy(4uL))
        assertEquals(5uL, sut.load(identity)?.sequence)

        sut.save(identity, copy(6uL))
        assertEquals(6uL, sut.load(identity)?.sequence)
        assertEquals(8uL, sut.load(other)?.sequence)
        assertEquals(1, merged.size)
    }

    @Test
    fun `what a later version stored is never replaced and restores nothing`() = test {
        val later = """{"version":3,"stores":[]}""".encodeToByteArray()
        store(later)

        sut.save(identity, copy(1uL))

        assertContentEquals(later, stored?.value)
        assertNull(sut.load(identity))
        assertEquals(0, writes)
    }

    @Test
    fun `an entry that makes no sense counts as none, and the next upload replaces it`() = test {
        val stores = """"stores":{"${identity.toHex()}":{}}"""
        for (text in listOf("", "{", "{$stores}", """{"version":0,$stores}""", """{"version":2}""")) {
            store(text.encodeToByteArray())

            assertNull(sut.load(identity), text)
            assertNull(sut.loadOrRequireUpdate(identity), text)
            assertTrue(sut.save(identity, copy(1uL)), text)

            assertEquals(1uL, sut.load(identity)?.sequence, text)
        }
    }

    @Test
    fun `a copy of version 1 is no missing one, and the next upload replaces them all`() = test {
        val base64 = "/+8="
        val theirs = """{"appId":"${appId.toHex()}","generation":9,"sequence":9,"data":"$base64"}"""
        val third = ByteArray(32) { 4 }
        val stores = listOf(identity, other, third).joinToString(",") { """"${it.toHex()}":$theirs""" }
        store("""{"version":1,"createdAt":1,"stores":{$stores}}""".encodeToByteArray())

        // Not decoded, so Paykit refuses them as it does what an earlier Paykit backed up.
        assertContentEquals(base64.encodeToByteArray(), sut.load(identity)?.data)
        assertContentEquals(base64.encodeToByteArray(), sut.loadOrRequireUpdate(identity)?.data)
        sut.remove(third, appId, 9uL, 9uL)
        assertNull(sut.load(third))
        assertContentEquals(base64.encodeToByteArray(), sut.load(other)?.data)

        assertTrue(sut.save(identity, copy(1uL)))

        assertEquals(1uL, sut.load(identity)?.sequence)
        assertNull(sut.load(other))
    }

    @Test
    fun `an upload tells whether its copy is the stored one`() = test {
        assertTrue(sut.save(identity, copy(5uL)))
        assertFalse(sut.save(identity, copy(4uL)))

        store("""{"version":3,"stores":[]}""".encodeToByteArray())
        assertFalse(sut.save(identity, copy(6uL)))
    }

    @Test
    fun `a backup only a later version can read is no missing one where the store depends on it`() = test {
        assertNull(sut.loadOrRequireUpdate(identity))
        sut.save(identity, copy(5uL))
        assertEquals(5uL, sut.loadOrRequireUpdate(identity)?.sequence)

        store("""{"version":3,"stores":[]}""".encodeToByteArray())

        assertFailsWith<WalletException.UpdateRequired> { sut.loadOrRequireUpdate(identity) }
    }

    @Test
    fun `a store that is too large for the server, or no text, fails, and the last one stays`() = test {
        sut.save(identity, copy(1uL))

        val large = ByteArray(15_000_000) { 'a'.code.toByte() }
        assertFailsWith<PaykitStoreTooLarge> { sut.save(identity, copy(2uL, data = large)) }
        assertFailsWith<CharacterCodingException> { sut.save(identity, copy(2uL, data = byteArrayOf(-1))) }

        assertEquals(1uL, sut.load(identity)?.sequence)
        assertEquals(1, writes)
    }

    @Test
    fun `the copy of an app that ended is removed, and the other identities' stay`() = test {
        sut.save(identity, copy(1uL))
        sut.save(other, copy(2uL))

        sut.remove(identity, appId, 1uL, 1uL)

        assertNull(sut.load(identity))
        assertEquals(2uL, sut.load(other)?.sequence)
        assertEquals(3, writes)
        sut.remove(identity, appId, 1uL, 1uL)
        assertEquals(3, writes, "There is nothing left to remove")
    }

    @Test
    fun `the copy another phone's app stored stays, also when it comes right before the removal`() = test {
        val theirs = PaykitStoreCopy(ByteArray(16), 1uL, 5uL, byteArrayOf(1))
        sut.save(identity, copy(1uL))
        beforeWrite = {
            beforeWrite = {}
            store(PaykitStoreBackup.decode(stored?.value).with(identity, theirs).encode(1))
        }

        repeat(2) { sut.remove(identity, appId, 1uL, 9uL) }

        assertEquals(5uL, sut.load(identity)?.sequence)
        assertEquals(1, writes)
    }

    @Test
    fun `the copy another phone stored of the same app stays, also when it comes right before the removal`() = test {
        sut.save(identity, copy(1uL))
        beforeWrite = {
            beforeWrite = {}
            store(PaykitStoreBackup.decode(stored?.value).with(identity, copy(2uL)).encode(1))
        }

        repeat(2) { sut.remove(identity, appId, 1uL, 1uL) }

        assertEquals(2uL, sut.load(identity)?.sequence)
        assertEquals(1, writes)
    }

    @Test
    fun `a failed upload fails, and nothing deletes the entry`() = test {
        whenever { client.putMerged(any(), any(), any(), any()) }.thenReturn(Result.failure(AppError("offline")))

        assertFailsWith<AppError> { sut.save(identity, copy(1uL)) }

        verifyBlocking(client, never()) { deleteObject(any()) }
    }
}
