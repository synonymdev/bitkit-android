package to.bitkit.services.paykit

import com.synonym.paykit.KeyEvent
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletHeldMessages
import com.synonym.paykit.WalletReceiveReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.backup.PaykitStoreBackupStore
import to.bitkit.models.PaykitStoreCopy
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitStoreBackupsTest : BaseUnitTest() {
    companion object {
        private val IDENTITY = ByteArray(32) { 1 }
        private val APP_ID = ByteArray(16) { 2 }
        private val BYTES = byteArrayOf(3)
    }

    private val remote = mock<PaykitStoreBackupStore>()
    private val sut = PaykitStoreBackups(remote, testDispatcher)

    private suspend fun wallet(appId: ByteArray = APP_ID) = mock<NativeWallet>().also {
        whenever(it.appId()).thenReturn(appId)
        whenever(it.identity()).thenReturn(IDENTITY)
        whenever(it.backup()).thenReturn(BYTES)
    }

    private fun report(
        sequence: ULong,
        generation: ULong = 1uL,
        more: Boolean = false,
        stopped: Boolean = false,
        unlisted: String? = null,
        events: List<WalletEvent> = emptyList(),
    ) = WalletReceiveReport(
        generation = generation,
        sequence = sequence,
        stopped = stopped,
        more = more,
        heldCursor = null,
        events = events,
        applied = emptyList(),
        heldMessages = WalletHeldMessages(released = 0u, withdrawn = 0u, stillHeld = null),
        resends = 0uL,
        resendRefused = null,
        certificateRefused = null,
        recordsUnlisted = unlisted,
        scopeKeysAwaited = false,
        keyEpochsAwaited = emptyList(),
        accountGone = false,
        divergent = emptyList(),
        appRecordOwed = null,
    )

    private suspend fun isAsked(block: suspend () -> Unit): Boolean {
        val before = sut.changes.value
        block()
        return sut.changes.value > before
    }

    @Test
    fun `a backup is due when a read ended at a new place, not when it ended at the last one`() = test {
        val wallet = wallet()

        assertEquals(true, isAsked { sut.onRead(wallet, report(4uL)) }, "The first since the app started")
        assertEquals(false, isAsked { sut.onRead(wallet, report(4uL)) }, "Nothing new")
        assertEquals(true, isAsked { sut.onRead(wallet, report(5uL)) }, "A new sequence")
        assertEquals(true, isAsked { sut.onRead(wallet, report(5uL, generation = 2uL)) }, "A new generation")
        assertEquals(false, isAsked { sut.onRead(wallet(), report(5uL, generation = 2uL)) }, "Closed and opened")
        val otherApp = wallet(ByteArray(16))
        assertEquals(true, isAsked { sut.onRead(otherApp, report(5uL, generation = 2uL)) }, "Another app")
    }

    @Test
    fun `a read that didn't reach the end asks for no backup`() = test {
        val wallet = wallet()

        val partial = listOf(report(4uL, more = true), report(4uL, stopped = true), report(4uL, unlisted = "owed"))
        for (report in partial) assertEquals(false, isAsked { sut.onRead(wallet, report) })
        assertEquals(true, isAsked { sut.onRead(wallet, report(4uL)) })
    }

    @Test
    fun `a new receive key asks for a backup, also in a read with more to come`() = test {
        val wallet = wallet()
        sut.onRead(wallet, report(4uL))
        val rotated = WalletEvent(byteArrayOf(1), emptyList(), WalletEventData.Key(KeyEvent.Rotated(2uL)))
        val other = WalletEvent(byteArrayOf(1), emptyList(), WalletEventData.Key(KeyEvent.KeysThrough(2uL)))

        assertEquals(false, isAsked { sut.onRead(wallet, report(4uL, events = listOf(other))) })
        assertEquals(true, isAsked { sut.onRead(wallet, report(4uL, more = true, events = listOf(rotated))) })
    }

    @Test
    fun `a new receive key read by a wallet closed since is backed up by the next one, where nothing new was read`() =
        test {
            sut.onRead(wallet(), report(4uL))
            val wake = wallet()
            whenever(wake.backup()).thenAnswer { throw WalletException.Closed() }
            val rotated = WalletEvent(byteArrayOf(1), emptyList(), WalletEventData.Key(KeyEvent.Rotated(2uL)))

            assertEquals(true, isAsked { sut.onRead(wake, report(4uL, events = listOf(rotated))) })
            sut.upload()
            verifyBlocking(remote, never()) { save(any(), any()) }

            assertEquals(true, isAsked { sut.onRead(wallet(), report(4uL)) })
            sut.upload()
            verifyBlocking(remote) { save(any(), any()) }
        }

    @Test
    fun `a read that reports late never puts an older place in a newer one's`() = test {
        val wallet = wallet()
        sut.onRead(wallet, report(3uL, generation = 2uL))

        assertEquals(false, isAsked { sut.onRead(wallet, report(2uL, generation = 2uL)) }, "An older sequence")
        assertEquals(false, isAsked { sut.onRead(wallet, report(9uL, generation = 1uL)) }, "An older generation")
        sut.upload()

        val copy = argumentCaptor<PaykitStoreCopy>()
        verifyBlocking(remote) { save(any(), copy.capture()) }
        assertEquals(2uL to 3uL, copy.firstValue.generation to copy.firstValue.sequence)
    }

    @Test
    fun `an own change asks for a backup`() = test {
        assertEquals(true, isAsked { sut.onChanged() })
    }

    @Test
    fun `the backup of an app that ended goes after an upload under way, and no later one brings it back`() = test {
        val order = mutableListOf<String>()
        val uploading = CompletableDeferred<Unit>()
        whenever { remote.save(any(), any()) }.doSuspendableAnswer {
            uploading.await()
            order += "saved"
        }
        whenever { remote.remove(IDENTITY, APP_ID, 1uL, 4uL) }.doSuspendableAnswer { order += "removed" }
        sut.onRead(wallet(), report(4uL))
        val upload = launch { sut.upload() }
        runCurrent()

        val removal = launch { sut.remove(IDENTITY, APP_ID) }
        runCurrent()
        assertEquals(emptyList(), order)
        uploading.complete(Unit)
        upload.join()
        removal.join()
        sut.upload()

        assertEquals(listOf("saved", "removed"), order)
    }

    @Test
    fun `the backup of an app that ended stays while nothing tells whether another phone made it`() = test {
        sut.remove(IDENTITY, APP_ID)
        sut.onRead(wallet(), report(4uL))
        sut.forgetReads()
        sut.remove(IDENTITY, APP_ID)
        sut.onRead(wallet(ByteArray(16)), report(4uL))
        sut.remove(IDENTITY, APP_ID)

        verifyBlocking(remote, never()) { remove(any(), any(), any(), any()) }
    }

    @Test
    fun `an upload names the app, its identity and where its last whole read ended`() = test {
        val wallet = wallet()
        sut.onRead(wallet, report(4uL, generation = 3uL))
        sut.onRead(wallet, report(9uL, generation = 3uL, more = true))

        sut.upload()

        val copy = argumentCaptor<PaykitStoreCopy>()
        verifyBlocking(remote) { save(eq(IDENTITY), copy.capture()) }
        assertContentEquals(APP_ID, copy.firstValue.appId)
        assertEquals(3uL to 4uL, copy.firstValue.generation to copy.firstValue.sequence)
        assertContentEquals(BYTES, copy.firstValue.data)
    }

    @Test
    fun `no wallet read to its end uploads nothing`() = test {
        sut.upload()
        sut.onRead(wallet(), report(4uL, more = true))
        sut.upload()

        verifyBlocking(remote, never()) { save(any(), any()) }
    }

    @Test
    fun `a backup paykit can't make now keeps the last one and counts as failed, so it is made again`() = test {
        val errors = listOf(
            WalletException.RetryLater(mock<WalletFailure>()),
            WalletException.NotSent(mock<WalletFailure>()),
            WalletException.OutcomeUnknown(mock<WalletFailure>()),
            WalletException.Storage(StorageException.Unavailable()),
        )
        for (error in errors) {
            val wallet = wallet()
            sut.onRead(wallet, report(4uL))
            whenever(wallet.backup()).thenAnswer { throw error }

            assertFailsWith<PaykitStoreNotBackedUp>("$error") { sut.upload() }
        }
        verifyBlocking(remote, never()) { save(any(), any()) }
    }

    @Test
    fun `a wallet closed before its backup leaves that to the next one, where nothing new was read`() = test {
        val closed = wallet()
        sut.onRead(closed, report(4uL))
        whenever(closed.backup()).thenAnswer { throw WalletException.Closed() }
        sut.upload()

        assertEquals(true, isAsked { sut.onRead(wallet(), report(4uL)) })
        verifyBlocking(remote, never()) { save(any(), any()) }
    }

    @Test
    fun `nothing of a deleted store counts for the next one, also when that ends at the same place`() = test {
        val wallet = wallet()
        sut.onRead(wallet, report(4uL))

        sut.forgetReads()

        sut.upload()
        verifyBlocking(wallet, never()) { backup() }
        assertEquals(true, isAsked { sut.onRead(wallet(), report(4uL)) })
    }

    @Test
    fun `a backup paykit refuses keeps the last one and waits for the next change`() = test {
        val wallet = wallet()
        sut.onRead(wallet, report(4uL))
        whenever(wallet.backup()).thenAnswer { throw WalletException.Recovery(mock<WalletFailure>()) }

        sut.upload()

        assertEquals(false, isAsked { sut.onRead(wallet, report(4uL)) })
        assertEquals(true, isAsked { sut.onRead(wallet, report(5uL)) })
        verifyBlocking(remote, never()) { save(any(), any()) }
    }

    @Test
    fun `a backup made before another phone was found to go on with the wallet isn't uploaded over that phone's`() =
        test {
            val wallet = wallet()
            sut.onRead(wallet, report(4uL))
            whenever(wallet.backup()).thenAnswer {
                sut.forgetReads()
                byteArrayOf(1)
            }

            sut.upload()

            verifyBlocking(wallet) { backup() }
            verifyBlocking(remote, never()) { save(any(), any()) }
        }

    @Test
    fun `an upload the server didn't take fails`() = test {
        sut.onRead(wallet(), report(4uL))
        whenever(remote.save(any(), any())).thenAnswer { throw AppError("offline") }

        assertFailsWith<AppError> { sut.upload() }
    }

    @Test
    fun `an upload whose caller ended goes on, and the next one waits for it`() = test {
        val wallet = wallet()
        sut.onRead(wallet, report(4uL))
        val underWay = CompletableDeferred<Unit>()
        var ended = 0
        whenever(remote.save(any(), any())).doSuspendableAnswer {
            underWay.await()
            ended += 1
        }
        val first = launch { sut.upload() }
        runCurrent()
        first.cancelAndJoin()

        val last = launch { sut.upload() }
        runCurrent()
        verifyBlocking(wallet, times(1)) { backup() }

        underWay.complete(Unit)
        last.join()
        assertEquals(2, ended)
        verifyBlocking(wallet, times(2)) { backup() }
    }

    @Test
    fun `no backup starts while the pay screen is open`() = test {
        val wallet = wallet()
        sut.onRead(wallet, report(4uL))
        sut.setPayScreenOpen(true)

        val upload = launch { sut.upload() }
        runCurrent()
        verifyBlocking(wallet, never()) { backup() }

        sut.setPayScreenOpen(false)
        upload.join()
        verifyBlocking(wallet) { backup() }
        verifyBlocking(remote) { save(any(), any()) }
    }
}
