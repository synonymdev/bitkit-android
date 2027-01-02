package to.bitkit.services.paykit

import com.synonym.paykit.KeyEvent
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletHeldMessages
import com.synonym.paykit.WalletNotice
import com.synonym.paykit.WalletNoticeKind
import com.synonym.paykit.WalletReceiveReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.backup.PaykitStoreBackupStore
import to.bitkit.data.backup.PaykitStoreTooLarge
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.ext.toBase64
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitStoreCopy
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import to.bitkit.utils.AppError
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitStoreBackupsTest : BaseUnitTest() {
    companion object {
        private val IDENTITY = ByteArray(32) { 1 }
        private val APP_ID = ByteArray(16) { 2 }
        private val OTHER_APP_ID = ByteArray(16) { 7 }
        private val BYTES = byteArrayOf(3)
    }

    private val remote = mock<PaykitStoreBackupStore> { onBlocking { save(any(), any()) } doReturn true }

    @get:Rule
    val folder = TemporaryFolder()

    private val keychainValues = mutableMapOf<String, String>()
    private val keychain = memoryKeychain(keychainValues)

    private val sut by lazy { createSut() }

    private val sentFile by lazy { File(folder.root, "backed-up.json") }

    private fun createSut() = PaykitStoreBackups(
        remote,
        PaykitStoreBackups.sentFile(sentFile),
        keychain,
        testDispatcher,
    )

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
        sendersAwaited = 0u,
        events = events,
        applied = emptyList(),
        heldMessages = WalletHeldMessages(released = 0u, withdrawn = 0u, stillHeld = null),
        resends = 0uL,
        resendRefused = null,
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
            val stored = mutableListOf<List<Byte>>()
            whenever(remote.save(any(), any())).thenAnswer {
                stored.add(it.getArgument<PaykitStoreCopy>(1).data.toList())
            }
            sut.onRead(wallet(), report(4uL))
            sut.upload()
            val wake = wallet()
            whenever(wake.backup()).thenAnswer { throw WalletException.Closed() }
            val rotated = WalletEvent(byteArrayOf(1), emptyList(), WalletEventData.Key(KeyEvent.Rotated(2uL)))

            assertEquals(true, isAsked { sut.onRead(wake, report(4uL, events = listOf(rotated))) })
            // The stored copy is still the one without the new key, so the change must not count as backed up.
            assertFailsWith<PaykitStoreNotBackedUp> { sut.upload() }
            assertEquals(listOf(BYTES.toList()), stored)

            val withNewKey = byteArrayOf(4)
            val next = wallet()
            whenever(next.backup()).thenReturn(withNewKey)
            assertEquals(true, isAsked { sut.onRead(next, report(4uL)) })
            sut.upload()
            assertEquals(listOf(BYTES.toList(), withNewKey.toList()), stored)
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
    fun `a new notice of a payment Paykit credits nothing for asks for a backup once`() = test {
        fun notice(id: String, kind: WalletNoticeKind) = mock<WalletNotice> {
            on { this.id } doReturn id
            on { this.kind } doReturn kind
        }
        val other = notice("other", WalletNoticeKind.POSSIBLY_DELIVERED)
        val elsewhere = notice("elsewhere", WalletNoticeKind.SETTLEMENT_CREDITED_ELSEWHERE)
        val duplicate = notice("duplicate", WalletNoticeKind.DUPLICATE_PAYMENT_PROOF)

        assertEquals(false, isAsked { sut.onNotices(emptyList()) })
        assertEquals(false, isAsked { sut.onNotices(listOf(other)) }, "No news of a credit")
        assertEquals(true, isAsked { sut.onNotices(listOf(other, elsewhere)) })
        assertEquals(false, isAsked { sut.onNotices(listOf(other, elsewhere)) }, "It still stands")
        assertEquals(true, isAsked { sut.onNotices(listOf(elsewhere, duplicate)) })

        sut.forgetReads()
        assertEquals(true, isAsked { sut.onNotices(listOf(elsewhere)) }, "Of another store")
    }

    @Test
    fun `a read that ends after another phone took over leaves no store to back up`() = test {
        val wallet = wallet()
        val appId = CompletableDeferred<ByteArray>()
        whenever(wallet.appId()).doSuspendableAnswer { appId.await() }
        var isPaused = true
        val before = sut.changes.value
        val read = launch { sut.onRead(wallet, report(4uL)) { isPaused } }
        runCurrent()
        sut.forgetReads()

        appId.complete(APP_ID)
        read.join()

        assertFalse(sut.isReady.value)
        assertEquals(before, sut.changes.value)

        isPaused = false
        assertEquals(true, isAsked { sut.onRead(wallet, report(4uL)) { isPaused } }, "This phone goes on again")
        assertTrue(sut.isReady.value)
    }

    @Test
    fun `the backup of an app that ended goes after an upload under way, and no later one brings it back`() = test {
        val order = mutableListOf<String>()
        val uploading = CompletableDeferred<Unit>()
        whenever { remote.save(any(), any()) }.doSuspendableAnswer {
            uploading.await()
            order.add("saved")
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
        assertFailsWith<PaykitStoreBackupDeferred> { sut.upload() }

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
    fun `no wallet read to its end uploads nothing and says so`() = test {
        assertFailsWith<PaykitStoreBackupDeferred> { sut.upload() }
        sut.onRead(wallet(), report(4uL, more = true))
        assertFailsWith<PaykitStoreBackupDeferred> { sut.upload() }
        assertFalse(sut.isReady.value)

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
        assertFailsWith<PaykitStoreNotBackedUp> { sut.upload() }

        assertEquals(true, isAsked { sut.onRead(wallet(), report(4uL)) })
        verifyBlocking(remote, never()) { save(any(), any()) }
    }

    @Test
    fun `nothing of a deleted store counts for the next one, also when that ends at the same place`() = test {
        val wallet = wallet()
        sut.onRead(wallet, report(4uL))

        assertTrue(sut.isReady.value)
        sut.forgetReads()

        assertFalse(sut.isReady.value)
        assertFailsWith<PaykitStoreBackupDeferred> { sut.upload() }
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

            assertFailsWith<PaykitStoreBackupDeferred> { sut.upload() }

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
    fun `only a store that was too large is backed up again once older payments moved out of it`() = test {
        sut.onRead(wallet(), report(4uL))
        val errors = listOf(PaykitStoreTooLarge(1) to 1L, AppError("offline") to 0L, null to 0L)
        for ((error, asks) in errors) {
            whenever(remote.save(any(), any())).thenAnswer { error?.let { throw it } ?: true }
            assertEquals(error, runCatching { sut.upload() }.exceptionOrNull())

            val before = sut.changes.value
            sut.onHistoryMoved()

            assertEquals(before + asks, sut.changes.value, "$error")
        }
    }

    @Test
    fun `a store that was too large counts for nothing once another one took its place`() = test {
        sut.onRead(wallet(), report(4uL))
        whenever(remote.save(any(), any())).thenAnswer { throw PaykitStoreTooLarge(1) }
        assertFailsWith<PaykitStoreTooLarge> { sut.upload() }

        sut.forgetReads()

        assertEquals(false, isAsked { sut.onHistoryMoved() })
    }

    @Test
    fun `a store found too large once its wallet closed counts for nothing in the next one`() = test {
        sut.onRead(wallet(), report(4uL))
        whenever(remote.save(any(), any())).thenAnswer {
            sut.forgetReads()
            throw PaykitStoreTooLarge(1)
        }
        assertFailsWith<PaykitStoreTooLarge> { sut.upload() }

        assertEquals(false, isAsked { sut.onHistoryMoved() })
    }

    @Test
    fun `a store found too large after older payments moved out of it is backed up again once`() = test {
        val wallet = wallet()
        sut.onRead(wallet, report(4uL))
        whenever(remote.save(any(), any())).thenAnswer { throw PaykitStoreTooLarge(1) }
        whenever(wallet.backup()).thenAnswer {
            sut.onHistoryMoved()
            BYTES
        }
        val before = sut.changes.value

        assertFailsWith<PaykitStoreTooLarge> { sut.upload() }
        assertEquals(before + 1, sut.changes.value)

        doReturn(BYTES).whenever(wallet).backup()
        assertFailsWith<PaykitStoreTooLarge> { sut.upload() }
        assertEquals(before + 1, sut.changes.value)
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
            true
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

    private fun copy(bytes: ByteArray, appId: ByteArray = APP_ID) = PaykitStoreCopy(appId, 1uL, 4uL, bytes)

    /** Uploads [bytes] to a server that answers as [save] does. */
    private suspend fun upload(bytes: ByteArray, appId: ByteArray = APP_ID, save: suspend () -> Boolean) {
        val wallet = wallet(appId)
        whenever(wallet.backup()).thenReturn(bytes)
        sut.onRead(wallet, report(4uL))
        whenever(remote.save(any(), any())).doSuspendableAnswer { save() }
        runCatching { sut.upload() }
    }

    @Test
    fun `only the copy this phone stored last is its own, also after a restart`() = test {
        assertFalse(sut.isOwn(copy(BYTES)))

        upload(BYTES) { true }
        assertTrue(sut.isOwn(copy(BYTES)))
        assertTrue(createSut().isOwn(copy(BYTES)))
        // Another phone that read nothing new since ends at the same place of the feed.
        assertFalse(sut.isOwn(copy(byteArrayOf(4))))
        assertTrue(sut.isOwn(copy(BYTES.toBase64().encodeToByteArray())), "As version 1 of the backup held it")
        assertFalse(sut.isOwn(copy(byteArrayOf(4).toBase64().encodeToByteArray())))

        upload(byteArrayOf(5)) { true }
        assertTrue(sut.isOwn(copy(byteArrayOf(5))))
        assertFalse(sut.isOwn(copy(BYTES)))
    }

    @Test
    fun `a copy whose upload got no answer may be stored, so it is this phone's own as the one before is`() = test {
        upload(BYTES) { true }

        upload(byteArrayOf(5)) { throw AppError("offline") }

        assertTrue(createSut().isOwn(copy(byteArrayOf(5))))
        assertTrue(sut.isOwn(copy(BYTES)))

        // However many get none.
        repeat(60) { upload(byteArrayOf(6, it.toByte())) { throw AppError("offline") } }
        assertTrue(sut.isOwn(copy(byteArrayOf(6, 59))) && sut.isOwn(copy(BYTES)))
        assertFalse(sut.isOwn(copy(byteArrayOf(5))))
    }

    @Test
    fun `a copy is noted before it is sent, and not kept when it gave way to another phone's`() = test {
        var wasOwn = false

        upload(BYTES) {
            wasOwn = createSut().isOwn(copy(BYTES))
            false
        }

        assertTrue(wasOwn)
        assertFalse(sut.isOwn(copy(BYTES)))
    }

    @Test
    fun `no stored copy is this phone's own once another phone goes on, or when its note can't be read`() = test {
        upload(BYTES) { true }
        sut.forgetSent()
        assertFalse(createSut().isOwn(copy(BYTES)))

        upload(BYTES) { true }
        sentFile.writeText("not a note")
        assertFalse(sut.isOwn(copy(BYTES)))
        var isSent = false
        upload(byteArrayOf(5)) { true.also { isSent = true } }
        assertTrue(isSent, "A backup never waits for its note")
    }

    @Test
    fun `what this phone stored of a deleted profile is told apart from another phone's, until a wipe`() = test {
        upload(BYTES) { true }
        assertFalse(sut.isOfDeletedProfile(copy(BYTES)))

        sut.onProfileDeleted(APP_ID.toHex())
        // Its store goes with it.
        sentFile.delete()
        upload(byteArrayOf(5)) { true }

        for (sut in listOf(sut, createSut())) {
            assertTrue(sut.isOfDeletedProfile(copy(BYTES)))
            assertTrue(sut.isOfDeletedProfile(copy(BYTES.toBase64().encodeToByteArray())), "As version 1 held it")
            assertFalse(sut.isOfDeletedProfile(copy(byteArrayOf(4))), "Another phone's")
            assertFalse(sut.isOfDeletedProfile(copy(byteArrayOf(5))), "The next profile's")
        }

        sut.onProfileDeleted(APP_ID.toHex())
        assertTrue(sut.isOfDeletedProfile(copy(BYTES)) && sut.isOfDeletedProfile(copy(byteArrayOf(5))))

        // As a wipe, a reset or a reinstall leaves it.
        keychainValues.clear()
        assertFalse(sut.isOfDeletedProfile(copy(BYTES)))
    }

    @Test
    fun `a deletion counts only the copies of its app, also with another one's in the note`() = test {
        val answers = listOf<suspend () -> Boolean>({ true }, { throw AppError("offline") })
        for (answer in answers) {
            sentFile.delete()
            keychainValues.clear()
            upload(BYTES) { true }

            sut.onProfileDeleted(OTHER_APP_ID.toHex())
            assertFalse(sut.isOfDeletedProfile(copy(BYTES)), "Nothing of its own app was stored")

            upload(byteArrayOf(5), OTHER_APP_ID, answer)
            sut.onProfileDeleted(OTHER_APP_ID.toHex())
            assertTrue(sut.isOfDeletedProfile(copy(byteArrayOf(5), OTHER_APP_ID)))
            assertFalse(sut.isOfDeletedProfile(copy(BYTES)), "The other app's")
        }
    }

    @Test
    fun `a note that names no app tells this phone's own copy, and counts for a deletion once it names one`() = test {
        val appId = APP_ID.toHex()
        val hash = MessageDigest.getInstance("SHA-256").digest(BYTES).toHex()
        sentFile.writeText("""["$hash"]""")
        assertTrue(sut.isOwn(copy(BYTES)))

        sut.onProfileDeleted(appId)
        assertFalse(sut.isOfDeletedProfile(copy(BYTES)))

        upload(byteArrayOf(5)) { throw AppError("offline") }
        assertTrue(sut.isOwn(copy(BYTES)) && sut.isOwn(copy(byteArrayOf(5))), "Either may be stored")
        sut.onProfileDeleted(appId)
        assertFalse(sut.isOfDeletedProfile(copy(BYTES)))

        upload(byteArrayOf(6)) { true }
        sut.onProfileDeleted(appId)
        assertTrue(sut.isOfDeletedProfile(copy(byteArrayOf(6))))
        assertFalse(sut.isOfDeletedProfile(copy(BYTES)))
    }

    @Test
    fun `an answer that comes once another app was restored leaves that one's copy this phone's own`() = test {
        for (isStored in listOf(true, false)) {
            val answer = CompletableDeferred<Boolean>()
            val underWay = launch { upload(BYTES) { answer.await() } }
            runCurrent()
            sut.forgetReads()
            val other = copy(byteArrayOf(5), OTHER_APP_ID)
            sut.onRestored(other)

            answer.complete(isStored)
            underWay.join()

            assertTrue(createSut().isOwn(other), "$isStored")
        }
    }

    @Test
    fun `an upload under way or without an answer counts as stored once the profile is deleted`() = test {
        upload(BYTES) { true }
        upload(byteArrayOf(5)) { throw AppError("offline") }
        val answer = CompletableDeferred<Boolean>()
        val wallet = wallet()
        whenever(wallet.backup()).thenReturn(byteArrayOf(6))
        whenever(remote.save(any(), any())).doSuspendableAnswer { answer.await() }
        sut.onRead(wallet, report(5uL))
        val underWay = launch { sut.upload() }
        runCurrent()

        sut.onProfileDeleted(APP_ID.toHex())
        answer.complete(true)
        underWay.join()

        for (bytes in listOf(BYTES, byteArrayOf(5), byteArrayOf(6))) {
            assertTrue(sut.isOfDeletedProfile(copy(bytes)), "${bytes.toList()}")
        }
    }

    @Test
    fun `nothing of a deleted profile's store is uploaded any more, also when its backup was being made`() = test {
        val wallet = wallet()
        val made = CompletableDeferred<ByteArray>()
        whenever(wallet.backup()).doSuspendableAnswer { made.await() }
        sut.onRead(wallet, report(4uL))
        val underWay = launch { assertFailsWith<PaykitStoreBackupDeferred> { sut.upload() } }
        runCurrent()

        sut.onProfileDeleted(APP_ID.toHex())
        made.complete(BYTES)
        underWay.join()
        assertFailsWith<PaykitStoreBackupDeferred> { sut.upload() }

        verifyBlocking(wallet) { backup() }
        verifyBlocking(remote, never()) { save(any(), any()) }
    }

    @Test
    fun `an upload of a closed wallet ends once another one was read, which is backed up instead`() = test {
        for (between in listOf<suspend () -> Unit>({ sut.onProfileDeleted(APP_ID.toHex()) }, {})) {
            val made = CompletableDeferred<ByteArray>()
            val (closed, next) = List(2) { wallet() }
            whenever(closed.backup()).doSuspendableAnswer { made.await() }
            sut.onRead(closed, report(4uL))
            val underWay = launch { sut.upload() }
            runCurrent()

            between()
            sut.onRead(next, report(4uL))
            val isAsked = isAsked {
                made.complete(BYTES)
                underWay.join()
            }

            verifyBlocking(remote, never()) { save(any(), any()) }
            assertTrue(isAsked)
            sut.upload()
            verifyBlocking(next) { backup() }
            clearInvocations(remote)
        }
    }

    @Test
    fun `a copy restored here is this phone's own until another phone goes on with the app`() = test {
        upload(byteArrayOf(5)) { true }
        sut.onRestored(copy(BYTES))
        assertTrue(createSut().isOwn(copy(BYTES)))
        assertFalse(sut.isOwn(copy(byteArrayOf(5))), "Not the stored one any more")

        sut.forgetSent()
        sut.onProfileDeleted(APP_ID.toHex())
        assertFalse(sut.isOfDeletedProfile(copy(BYTES)))

        sut.onRestored(copy(BYTES))
        sut.onProfileDeleted(APP_ID.toHex())
        assertTrue(sut.isOfDeletedProfile(copy(BYTES)))
    }

    @Test
    fun `a deletion whose note can't be read or written goes on`() = test {
        upload(BYTES) { true }
        whenever(keychain.upsertString(any(), any()))
            .thenAnswer { throw KeychainError.FailedToSave(it.getArgument(0)) }
        sut.onProfileDeleted(APP_ID.toHex())

        whenever(keychain.loadString(any())).thenAnswer { throw KeychainError.FailedToLoad(it.getArgument(0)) }
        sut.onProfileDeleted(APP_ID.toHex())

        verifyBlocking(keychain) { upsertString(eq(Keychain.Key.PAYKIT_DELETED_PROFILE_BACKUPS.name), any()) }
        // Else a wallet could go on with the app of a deleted profile.
        assertFailsWith<KeychainError> { sut.isOfDeletedProfile(copy(BYTES)) }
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
