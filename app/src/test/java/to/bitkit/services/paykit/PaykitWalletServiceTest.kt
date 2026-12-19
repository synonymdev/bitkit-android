package to.bitkit.services.paykit

import com.synonym.paykit.AccountEvent
import com.synonym.paykit.AllowList
import com.synonym.paykit.AllowedPeer
import com.synonym.paykit.Amount
import com.synonym.paykit.BackupDevice
import com.synonym.paykit.FeedWake
import com.synonym.paykit.HomeserverException
import com.synonym.paykit.InboxEvent
import com.synonym.paykit.MethodException
import com.synonym.paykit.MethodPayment
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.OneTimeRequest
import com.synonym.paykit.OneTimeRequestStatus
import com.synonym.paykit.PaymentMethod
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.ReplyGrant
import com.synonym.paykit.RequestId
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletHostInterface
import com.synonym.paykit.WalletReceiveReport
import dagger.Lazy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.after
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.timeout
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.backup.PaykitWalletBackupRecord
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PublicPaykitRepo
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.services.PubkyService
import to.bitkit.test.BaseUnitTest
import to.bitkit.usecases.KeepContactPaymentsOnUseCase
import to.bitkit.utils.AppError
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitWalletServiceTest : BaseUnitTest() {
    companion object {
        private const val DISPATCH_ORIGIN = "https://dispatch.example"
        private const val SECRET_KEY = "aa"
        private val ALICE_BYTES = ByteArray(32) { 1 }
        private val BOB_BYTES = ByteArray(32) { 2 }
        private val CAROL_BYTES = ByteArray(32) { 3 }
        private val ALICE = checkNotNull(PubkyPublicKeyFormat.fromBytes(ALICE_BYTES))
        private val BOB = checkNotNull(PubkyPublicKeyFormat.fromBytes(BOB_BYTES))
        private val CAROL = checkNotNull(PubkyPublicKeyFormat.fromBytes(CAROL_BYTES))
    }

    private val store = mock<PaykitWalletStore>()
    private val keychain = mock<Keychain>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val publicEndpoints = mock<PublicPaykitRepo>()
    private val requestChanges = MutableSharedFlow<Unit>()
    private val allowanceChanges = MutableSharedFlow<Unit>()
    private val requests = mock<PaykitWalletRequests> {
        onBlocking { betweenOutcomes<Any?>(any()) } doSuspendableAnswer { it.getArgument<() -> Any?>(0)() }
        on { dataChanges } doReturn requestChanges
    }
    private val paymentChecks = mock<PaykitPaymentChecks>()
    private val usdtContacts = mock<PaykitUsdtContacts>()
    private val allowances = mock<PaykitWalletAllowances> { on { changes } doReturn allowanceChanges }
    private val reminders = mock<PaykitSubscriptionReminders>()
    private val backupStore = mock<PaykitWalletBackupStore>()
    private val pubkyService = mock<PubkyService>()
    private val restore = mock<PaykitWalletRestore>()
    private val push = mock<PaykitPush>()
    private val sut = createSut(Dispatchers.IO)

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `acknowledgement stops before the first event this layer does not handle`() {
        val events = listOf(
            WalletEvent(byteArrayOf(1), emptyList(), WalletEventData.Other),
            WalletEvent(byteArrayOf(2), emptyList(), WalletEventData.Inbox(mock<InboxEvent>())),
            WalletEvent(byteArrayOf(3), emptyList(), WalletEventData.Other),
        )

        assertContentEquals(byteArrayOf(1), PaykitWalletService.lastHandledId(events))
        assertNull(PaykitWalletService.lastHandledId(events.drop(1)))
        assertNull(PaykitWalletService.lastHandledId(emptyList()))
    }

    @Test
    fun `an error is described by its kind, never by its message`() {
        assertEquals("unexpected", PaykitWalletService.describe(IllegalStateException("secret aa")))
        assertEquals("homeserver timeout", PaykitWalletService.describe(HomeserverException.Timeout()))
    }

    @Test
    fun `a store with no enrollment of this identity is deleted before the wallet enrolls`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn("pubkyself")
        // Copied from another identity's enrollment: it is dropped, and the store with it.
        val copied = PaykitEnrollmentState(reference = "00", clientKey = "00", authSecret = "00", identity = "other")
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenReturn(Json.encodeToString(copied))
        whenever(store.exists).thenReturn(true)

        sut.start(DISPATCH_ORIGIN)

        verifyBlocking(keychain) { delete(Keychain.Key.PAYKIT_ENROLLMENT.name) }
        verify(store).delete()
    }

    @Test
    fun `sign-out and wipe each forget the identity's reminders, allowance and request state`() = test {
        sut.forgetIdentity()
        sut.wipe()

        verify(reminders, times(2)).removeAll()
        verify(allowances, times(2)).reset()
        verify(requests, times(2)).reset()
        verify(restore, times(2)).reset()
    }

    @Test
    fun `a shutdown before the revocation forgets none of the identity's state`() = test {
        sut.shutdown()

        verify(reminders, never()).removeAll()
        verify(allowances, never()).reset()
        verify(requests, never()).reset()
        verifyBlocking(backupStore, never()) { clear() }
        verifyBlocking(push, never()) { forget() }
        // Only the restore questions go: the reopened wallet reads them again.
        verify(restore).reset()
    }

    @Test
    fun `a device the user can't account for drops the waiting restore and enrolls anew`() = test {
        val waiting = PaykitWalletBackupRecord(PaykitWalletBackup(appId = "aa", state = "b2xk"), restorePending = true)
        whenever(backupStore.load()).thenReturn(waiting)
        sut.restoreAskedIn.set(0L)
        var started = false

        sut.answerRestoreDevice(BackupDevice.UNACCOUNTED_FOR) { started = true }

        assertTrue(started)
        verifyBlocking(backupStore) { save(waiting.copy(restorePending = false)) }
    }

    @Test
    fun `a waiting backup installs only under the identity it names`() = test {
        val other = PaykitWalletBackup(appId = "aa", state = "b2xk", identity = BOB)
        val waiting = PaykitWalletBackupRecord(other, restorePending = true)
        whenever(backupStore.load()).thenReturn(waiting)
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(BOB)
        whenever(pubkyService.publicKeyFromSecret("other")).thenReturn(ALICE)

        assertEquals(waiting, sut.pendingRestore(SECRET_KEY))
        assertNull(sut.pendingRestore("other"))
        verifyBlocking(backupStore) { save(waiting.copy(restorePending = false)) }
    }

    @Test
    fun `a device the user still has keeps the waiting restore for the start it triggers`() = test {
        sut.restoreAskedIn.set(0L)
        var started = false

        sut.answerRestoreDevice(BackupDevice.IN_POSSESSION) { started = true }

        assertTrue(started)
        verifyBlocking(backupStore, never()) { save(any()) }
    }

    @Test
    fun `a restore start that fails before the backup installs asks the question again`() = test {
        val waiting = PaykitWalletBackupRecord(PaykitWalletBackup(appId = "aa", state = "b2xk"), restorePending = true)
        whenever(backupStore.load()).thenReturn(waiting)
        val startedAt = sut.generation.get()
        sut.restoreAskedIn.set(startedAt)
        var started = false

        // As offline: the start gives up before the restore runs, and nothing asks again.
        sut.answerRestoreDevice(BackupDevice.IN_POSSESSION) { started = true }

        assertTrue(started)
        assertTrue(sut.restoreDeviceNeeded.value)
        assertEquals(startedAt, sut.restoreAskedIn.get())
    }

    @Test
    fun `a shutdown leaves no restore question from before it standing`() = test {
        val refusal = WalletException.Recovery(mock<WalletFailure> { on { code() } doReturn "backup_naming_key" })
        sut.noteRestoreFailure(refusal)
        var started = false

        sut.shutdown()
        sut.answerRestoreDevice(BackupDevice.UNACCOUNTED_FOR) { started = true }

        assertFalse(sut.isBackupNamingKeyRefused.value)
        assertFalse(sut.restoreDeviceNeeded.value)
        assertNull(sut.restoreAskedIn.get())
        assertFalse(started)
    }

    @Test
    fun `a start a shutdown overtook asks no restore question`() = test {
        val refusal = WalletException.Recovery(mock<WalletFailure> { on { code() } doReturn "backup_naming_key" })
        val startedAt = sut.generation.get()
        sut.shutdown()

        sut.noteRestoreFailure(refusal, startedAt)

        assertFalse(sut.isBackupNamingKeyRefused.value)
        assertNull(sut.restoreAskedIn.get())
    }

    @Test
    fun `a naming key refusal asks again, and Set Up as New answers it`() = test {
        val waiting = PaykitWalletBackupRecord(PaykitWalletBackup(appId = "aa", state = "b2xk"), restorePending = true)
        whenever(backupStore.load()).thenReturn(waiting)
        val refusal = WalletException.Recovery(mock<WalletFailure> { on { code() } doReturn "backup_naming_key" })
        var started = false

        sut.noteRestoreFailure(refusal)
        assertTrue(sut.isBackupNamingKeyRefused.value)
        sut.answerRestoreDevice(BackupDevice.UNACCOUNTED_FOR) { started = true }

        assertFalse(sut.isBackupNamingKeyRefused.value)
        assertTrue(started)
        verifyBlocking(backupStore) { save(waiting.copy(restorePending = false)) }
    }

    @Test
    fun `a restore from backup saves its outcome ledger before the restored wallet runs`() = test {
        whenever(store.file(any())).thenAnswer { File(folder.root, it.getArgument<String>(0)) }
        whenever(store.writeFile(any())).thenAnswer { it.getArgument<() -> Unit>(0)() }
        lateinit var service: PaykitWalletService
        // The app's own requests, whose ledger writes only while a wallet runs or the start restoring one counts.
        val walletRequests = PaykitWalletRequests(
            store = store,
            walletService = Lazy { service },
            stage = PaykitPaymentPlanStage(),
            effects = Lazy { mock<PaykitAppOutcomeEffects>() },
            usdtRail = Lazy { mock<PaykitUsdtLiveRail>() },
            usdtPreferences = Lazy { mock<UsdtPreferencesRepo>() },
            reminders = Lazy { reminders },
            receipts = Lazy { mock<PaykitReceipts>() },
            creditQuestions = PaykitCreditQuestions(),
            ioDispatcher = Dispatchers.Unconfined,
        )
        service = createSut(Dispatchers.IO, walletRequests)
        val ranks = mapOf("attempt" to PaykitOutcomeRank.PAID)
        val backup = PaykitWalletBackup(appId = "aa", state = "b2xk", outcomes = ranks, identity = ALICE)
        val record = PaykitWalletBackupRecord(backup, restorePending = true)
        val wallet = mock<NativeWallet>()
        val host = mock<WalletHostInterface>()
        whenever(host.restore(any(), any(), eq(BackupDevice.IN_POSSESSION))).thenReturn(wallet)
        val stateStore = mock<PaykitEnrollmentStateStore>()
        val startedAt = service.generation.get()
        service.restoreAskedIn.set(startedAt)
        var restored: NativeWallet? = null

        service.answerRestoreDevice(BackupDevice.IN_POSSESSION) {
            restored = service.restore(host, stateStore, record, ALICE, startedAt)
        }

        assertSame(wallet, restored)
        assertNull(service.nativeWallet)
        assertEquals(ranks, walletRequests.outcomeLedger())
        verifyBlocking(stateStore) { save(any()) }
        verifyBlocking(backupStore) { save(record.copy(restorePending = false)) }
        verifyBlocking(wallet, never()) { shutdown() }
    }

    @Test
    fun `an open wallet leaves no restore question standing`() = test {
        val refusal = WalletException.Recovery(mock<WalletFailure> { on { code() } doReturn "backup_naming_key" })
        sut.noteRestoreFailure(refusal)

        runningWallet()

        assertFalse(sut.isBackupNamingKeyRefused.value)
        assertFalse(sut.restoreDeviceNeeded.value)
        assertNull(sut.restoreAskedIn.get())
        sut.shutdown()
    }

    @Test
    fun `an abandoned sign-up's stop keeps the identity's wallet backup`() = test {
        sut.forgetIdentity(keepsBackup = true)

        verifyBlocking(backupStore, never()) { clear() }
    }

    @Test
    fun `an answer to a restore question a stop voided starts nothing`() = test {
        var started = false

        sut.answerRestoreDevice(BackupDevice.IN_POSSESSION) { started = true }

        assertFalse(started)
    }

    @Test
    fun `sign-out forgets the identity's wallet backup`() = test {
        sut.forgetIdentity()

        verifyBlocking(backupStore) { clear() }
    }

    @Test
    fun `a start while a backup restore is under way waits for its wallet backup`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)

        sut.start(DISPATCH_ORIGIN)

        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a closed wallet has no backup to take`() = test {
        assertNull(sut.backup())
    }

    @Test
    fun `a failed read of the open wallet fails the backup instead of passing for a closed one`() = test {
        runningWallet { whenever(it.appId()).thenAnswer { throw PaykitWalletClosedError() } }

        assertFails { sut.backup() }
        sut.shutdown()
    }

    @Test
    fun `a wallet closed while its backup is read carries the last backup`() = test {
        runningWallet {
            whenever(it.appId()).doSuspendableAnswer {
                sut.shutdown()
                throw mock<WalletException.Closed>()
            }
        }

        assertNull(sut.backup())
    }

    @Test
    fun `an adoption keeps only a waiting backup that names the adopted identity`() = test {
        val ofBob = PaykitWalletBackupRecord(PaykitWalletBackup(appId = "aa", state = "b2xk", identity = BOB))
        whenever(backupStore.load()).thenReturn(ofBob)
        sut.forgetBackupUnlessOf(BOB)
        verifyBlocking(backupStore, never()) { clear() }

        sut.forgetBackupUnlessOf(ALICE)
        verifyBlocking(backupStore, times(1)) { clear() }

        whenever(backupStore.load()).thenReturn(ofBob.copy(backup = ofBob.backup.copy(identity = null)))
        sut.forgetBackupUnlessOf(BOB)
        verifyBlocking(backupStore, times(2)) { clear() }
    }

    @Test
    fun `a wipe while the dispatch session is extended keeps the wallet closed`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer {
            sut.wipe()
            Result.success(Unit)
        }

        sut.start(DISPATCH_ORIGIN)

        verify(store).delete()
        verify(store, never()).exists
        verify(keychain, never()).loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a start during a wallet reset signs in to nothing and leaves the wallet closed`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        var isSessionCurrent: Boolean? = null
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer {
            isSessionCurrent = it.getArgument<() -> Boolean>(1)()
            Result.success(Unit)
        }

        sut.tearingDown {
            sut.wipe()
            sut.start(DISPATCH_ORIGIN)
        }

        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
        verify(keychain, never()).loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)
        assertNull(sut.nativeWallet)
        assertNull(isSessionCurrent)
    }

    @Test
    fun `a reset that begins while the session is extended stops the sign-in and the open`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        var isSessionCurrent: Boolean? = null
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer {
            sut.tearingDown { isSessionCurrent = it.getArgument<() -> Boolean>(1)() }
            Result.success(Unit)
        }

        sut.start(DISPATCH_ORIGIN)

        assertEquals(false, isSessionCurrent)
        verify(store, never()).exists
        verify(keychain, never()).loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a reset cancelled while it waits lets the next start sign in`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.failure(AppError("offline")))
        val waiting = CompletableDeferred<Unit>()
        val reset = launch {
            sut.tearingDown {
                waiting.complete(Unit)
                awaitCancellation()
            }
        }
        waiting.await()
        reset.cancelAndJoin()

        sut.start(DISPATCH_ORIGIN)

        verifyBlocking(pubkyRepo) { ensureDispatchSession(eq(SECRET_KEY), any()) }
    }

    @Test
    fun `a wallet a stop overtook while it opened is shut down, even by a cancelled start, and never runs`() = test {
        var isClosed = false
        val wallet = mock<NativeWallet>()
        whenever(wallet.shutdown()).doSuspendableAnswer {
            yield()
            isClosed = true
        }

        launch {
            currentCoroutineContext().cancel()
            sut.runIfCurrent(wallet, isCurrent = false)
        }.join()

        assertTrue(isClosed)
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a wallet whose start was cancelled as it opened is shut down and never runs`() = test {
        val wallet = mock<NativeWallet>()

        launch {
            currentCoroutineContext().cancel()
            sut.runIfCurrent(wallet, isCurrent = true)
        }.join()

        verifyBlocking(wallet) { shutdown() }
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a shutdown cancelled while the wallet closes still closes it`() = test {
        var isClosed = false
        val closing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val wallet = mock<NativeWallet>()
        whenever(wallet.shutdown()).doSuspendableAnswer {
            closing.complete(Unit)
            release.await()
            isClosed = true
        }
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        whenever(wallet.receive()).doSuspendableAnswer { awaitCancellation() }
        sut.runIfCurrent(wallet, isCurrent = true)

        val shutdown = launch { sut.shutdown() }
        closing.await()
        shutdown.cancel()
        release.complete(Unit)
        shutdown.join()

        assertTrue(isClosed)
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a wallet can open only with payments on, a dispatch set and bitkit's own key, and a key read error fails`() {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)

        assertFalse(sut.canOpen(paymentsAvailable = false, dispatchOrigin = DISPATCH_ORIGIN))
        assertFalse(sut.canOpen(paymentsAvailable = true, dispatchOrigin = null))
        assertTrue(sut.canOpen(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))

        whenever(keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(true)
        assertFalse(sut.canOpen(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))

        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name))
            .thenAnswer { throw KeychainError.FailedToLoad(Keychain.Key.PUBKY_SECRET_KEY.name) }
        assertFailsWith<KeychainError> { sut.canOpen(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN) }
    }

    @Test
    fun `a key that cannot be read leaves the wallet closed without failing`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name))
            .thenAnswer { throw KeychainError.FailedToLoad(Keychain.Key.PUBKY_SECRET_KEY.name) }

        sut.start(DISPATCH_ORIGIN)

        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `forgetIdentity stops the wallet and drops its enrollment and store`() = test {
        val wallet = runningWallet()

        sut.forgetIdentity()

        verifyBlocking(wallet) { shutdown() }
        verify(keychain).delete(Keychain.Key.PAYKIT_ENROLLMENT.name)
        verify(store).delete()
        verify(paymentChecks).reload()
        verify(usdtContacts).reload()
        // Once as the wallet closes and once as its store goes, so the lists drop its requests.
        verify(requests, times(3)).onReset()
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `shutdown returns only after the feed has stopped`() = test {
        val inReceive = CompletableDeferred<Unit>()
        var feedEnded = false
        val wallet = runningWallet(receive = {
            inReceive.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { delay(50) }
                feedEnded = true
            }
        })
        inReceive.await()

        sut.shutdown()

        assertTrue(feedEnded)
        verifyBlocking(wallet) { shutdown() }
    }

    @Test
    fun `a feed whose wallet was closed under it stops reading`() = test {
        // On the test's clock, so a feed that kept retrying would read again within the minute.
        val service = createSut(StandardTestDispatcher(testScheduler))
        var reads = 0
        val wallet = mock<NativeWallet>()
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        whenever(wallet.receive()).doSuspendableAnswer {
            reads++
            throw WalletException.Closed()
        }

        service.runWallet(wallet)
        advanceTimeBy(1.minutes)

        assertEquals(1, reads)
    }

    @Test
    fun `a yes counts its start as under way before the question closes`() = test {
        // The start the yes launches waits on this dispatcher, so the count is read before it runs.
        val service = createSut(StandardTestDispatcher(testScheduler))
        service.confirmSignerTakeover()
        assertTrue(service.signerTakeoverNeeded.value)
        val startsAsItCloses = mutableListOf<Int>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            service.signerTakeoverNeeded.drop(1).collect {
                if (!it) startsAsItCloses += service.startsInProgress.value
            }
        }

        service.answerSignerTakeover(true)

        assertEquals(listOf(1), startsAsItCloses)
        advanceUntilIdle()
        assertEquals(0, service.startsInProgress.value)
    }

    @Test
    fun `an opened wallet counts as a start until its contacts are read or it closes`() = test {
        runningWallet()

        assertEquals(1, sut.startsInProgress.value)
        sut.markContactsRead(sut.openToken.value)
        sut.markContactsRead(sut.openToken.value)
        assertEquals(0, sut.startsInProgress.value)

        sut.shutdown()
        assertEquals(0L, sut.openToken.value)
        runningWallet()
        assertEquals(1, sut.startsInProgress.value)
        sut.shutdown()
        assertEquals(0, sut.startsInProgress.value)
    }

    @Test
    fun `contacts read for an earlier open leave a reopened wallet counted until its own are read`() = test {
        runningWallet()
        val first = sut.openToken.value
        sut.shutdown()
        runningWallet()
        val second = sut.openToken.value

        sut.markContactsRead(first)
        assertEquals(1, sut.startsInProgress.value)
        sut.markContactsRead(0L)
        assertEquals(1, sut.startsInProgress.value)
        sut.markContactsRead(second)
        assertEquals(0, sut.startsInProgress.value)
    }

    @Test
    fun `a feed whose wallet was closed before it resumed payments reads nothing`() = test {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        whenever(wallet.resumePayments()).doSuspendableAnswer { throw WalletException.Closed() }

        service.runWallet(wallet)
        runCurrent()

        verifyBlocking(wallet) { resumePayments() }
        verifyBlocking(wallet, never()) { receive() }
    }

    @Test
    fun `a feed stopped at an event waits before it reads again`() = test {
        val wallet = mock<NativeWallet>()
        val report = mock<WalletReceiveReport> {
            on { stopped } doReturn true
            on { more } doReturn true
            on { events } doReturn emptyList()
        }
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
        whenever(wallet.notices()).thenReturn(emptyList())

        assertTrue(sut.readFeedOnce(wallet))
        verifyBlocking(wallet, never()) { feedWait(any()) }
    }

    @Test
    fun `an opened wallet tells the request lists to read it, and they count as synced only after its feed is read`() =
        test {
            val wallet = runningWallet(receive = { awaitCancellation() })

            verify(requests).onReset()
            verify(requests, never()).onSynced()

            sut.shutdown()
            verify(requests, times(2)).onReset()
            verifyBlocking(wallet) { shutdown() }
        }

    @Test
    fun `a feed read marks the request lists synced after it handled what the read brought`() = test {
        val wallet = mock<NativeWallet>()
        val report = mock<WalletReceiveReport> { on { events } doReturn emptyList() }
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
        whenever(wallet.notices()).thenReturn(emptyList())
        whenever(wallet.feedWait(any())).thenReturn(FeedWake.QUIET)

        sut.readFeedOnce(wallet)

        val order = inOrder(requests)
        order.verify(requests).afterReceive(wallet, hasEvents = false)
        order.verify(requests).onSynced()
    }

    @Test
    fun `a partial feed read, with more to come or stopped at an event, never marks the request lists synced`() =
        test {
            val wallet = mock<NativeWallet>()
            val reports = listOf(true to false, false to true).map { (hasMore, isStopped) ->
                mock<WalletReceiveReport> {
                    on { events } doReturn emptyList()
                    on { more } doReturn hasMore
                    on { stopped } doReturn isStopped
                }
            }
            whenever(wallet.receive()).thenReturn(reports[0], reports[1])
            whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
            whenever(wallet.notices()).thenReturn(emptyList())

            sut.readFeedOnce(wallet)
            sut.readFeedOnce(wallet)

            verify(requests, never()).onSynced()
        }

    @Test
    fun `a feed read tells the request lists to reload only when it brought events`() = test {
        val wallet = mock<NativeWallet>()
        val event = mock<WalletEvent> { on { data } doReturn mock<WalletEventData.Inbox>() }
        val reports = listOf(emptyList(), listOf(event)).map { events ->
            mock<WalletReceiveReport> {
                on { this.events } doReturn events
                on { more } doReturn true
            }
        }
        whenever(wallet.receive()).thenReturn(reports[0], reports[1])
        whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
        whenever(wallet.notices()).thenReturn(emptyList())

        sut.readFeedOnce(wallet)
        sut.readFeedOnce(wallet)

        verifyBlocking(requests) { afterReceive(wallet, hasEvents = false) }
        verifyBlocking(requests) { afterReceive(wallet, hasEvents = true) }
    }

    @Test
    fun `a sign-out cancelled during the withdrawal still closes the wallet and forgets the enrollment`() = test {
        val withdrawing = CompletableDeferred<Unit>()
        whenever { publicEndpoints.withdraw(any()) }.doSuspendableAnswer {
            withdrawing.complete(Unit)
            awaitCancellation()
        }
        val wallet = runningWallet()

        val signOut = launch { sut.forgetIdentity() }
        withdrawing.await()
        signOut.cancelAndJoin()

        verifyBlocking(wallet) { shutdown() }
        verify(keychain).delete(Keychain.Key.PAYKIT_ENROLLMENT.name)
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a shutdown tells the allowance screens to reload, as the open did`() = test {
        runningWallet()
        verify(allowances).reload()

        sut.shutdown()

        verify(allowances, times(2)).reload()
    }

    @Test
    fun `a shutdown leaves the public endpoints and their invoice up`() = test {
        val wallet = runningWallet()

        sut.shutdown()

        verifyBlocking(wallet) { shutdown() }
        verify(publicEndpoints, never()).withdraw(any())
        verify(publicEndpoints, never()).forgetOffer()
    }

    @Test
    fun `a node stop keeps push registered`() = test {
        val wallet = runningWallet()

        sut.shutdown()

        verifyBlocking(wallet) { shutdown() }
        verifyBlocking(push, never()) { unregister(any()) }
        verifyBlocking(push, never()) { forget() }
    }

    @Test
    fun `closing the sign-in unregisters push`() = test {
        val wallet = runningWallet()

        sut.close()

        verify(push).unregister(wallet)
    }

    @Test
    fun `closing withdraws the public endpoints before the wallet shuts down`() = test {
        val wallet = runningWallet()

        sut.close()

        val order = inOrder(publicEndpoints, wallet)
        order.verify(publicEndpoints).withdraw(wallet)
        order.verify(wallet).shutdown()
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a sign-out with no wallet open still drops the stored public invoice`() = test {
        sut.forgetIdentity()

        verify(publicEndpoints).forgetOffer()
        verify(publicEndpoints, never()).withdraw(any())
    }

    @Test
    fun `contacts are the kept peers of the allow list`() = test {
        val list = allowList(
            peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null), AllowedPeer(BOB_BYTES, false, null)),
        )
        runningWallet { whenever(it.allowList()).thenReturn(list) }

        assertEquals(listOf(ALICE), sut.contacts())
    }

    @Test
    fun `a contacts read the wallet shuts down under fails as a closed wallet`() = test {
        runningWallet { whenever(it.allowList()).thenAnswer { throw WalletException.Closed() } }

        assertFailsWith<PaykitWalletClosedError> { sut.contacts() }
    }

    @Test
    fun `a kept peer that is also blocked is no contact`() = test {
        val list = allowList(
            peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null), AllowedPeer(BOB_BYTES, true, null)),
            deny = listOf(BOB_BYTES.copyOf()),
        )
        runningWallet { whenever(it.allowList()).thenReturn(list) }

        assertEquals(listOf(ALICE), sut.contacts())
    }

    @Test
    fun `an enrollment for other scopes is dropped with its store so the identity enrolls anew`() = test {
        for (scopes in listOf(null, "pay")) {
            val stateStore =
                MemoryStateStore(PaykitEnrollmentState("ref", "key", "auth", appId = "app", scopes, identity = ALICE))
            whenever(store.exists).thenReturn(true)

            assertNull(sut.resumableEnrollment(stateStore, ALICE))
            assertNull(stateStore.load())
        }

        verify(store, times(2)).delete()
    }

    @Test
    fun `an installed enrollment whose store is gone is dropped so the identity enrolls anew`() = test {
        val stateStore = MemoryStateStore(
            PaykitEnrollmentState("ref", "key", "auth", appId = "app", PaykitEnrollmentState.SCOPES, identity = ALICE),
        )
        whenever(store.exists).thenReturn(false)

        assertNull(sut.resumableEnrollment(stateStore, ALICE))

        assertNull(stateStore.load())
    }

    @Test
    fun `an enrollment for bitkit's scopes resumes and keeps its store`() = test {
        val state =
            PaykitEnrollmentState("ref", "key", "auth", appId = "app", PaykitEnrollmentState.SCOPES, identity = ALICE)
        whenever(store.exists).thenReturn(true)

        assertEquals(state, sut.resumableEnrollment(MemoryStateStore(state), ALICE))

        verify(keychain, never()).delete(Keychain.Key.PAYKIT_ENROLLMENT.name)
        verify(store, never()).delete()
    }

    @Test
    fun `keeping contacts unblocks only a denied peer, then keeps it and lets it connect`() = test {
        val list = allowList(deny = listOf(BOB_BYTES.copyOf()))
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        sut.keepContacts(listOf(ALICE, BOB))

        val order = inOrder(wallet)
        order.verify(wallet).keepPeer(ALICE_BYTES)
        order.verify(wallet).allowConnect(ALICE_BYTES)
        order.verify(wallet).unblock(BOB_BYTES)
        order.verify(wallet).keepPeer(BOB_BYTES)
        order.verify(wallet).allowConnect(BOB_BYTES)
        verify(wallet, never()).unblock(ALICE_BYTES)
    }

    @Test
    fun `deleting a contact drops both reasons it was admitted and blocks it`() = test {
        val list = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = mock<ReplyGrant>())))
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        val version = sut.backupVersion.value

        sut.deleteContact(ALICE)

        val order = inOrder(wallet)
        order.verify(wallet).removeReply(ALICE_BYTES)
        order.verify(wallet).block(ALICE_BYTES)
        order.verify(wallet).removeKeptPeer(ALICE_BYTES)
        assertEquals(version + 1, sut.backupVersion.value)
    }

    @Test
    fun `a request or allowance change marks the backup changed`() = test {
        runningWallet()
        val version = sut.backupVersion.value
        // The collector runs on the feed's thread, so the waits are in real time.
        withContext(Dispatchers.Default) {
            withTimeout(5.seconds) { while (allowanceChanges.subscriptionCount.value == 0) yield() }
            requestChanges.emit(Unit)
            allowanceChanges.emit(Unit)
            withTimeout(5.seconds) { while (sut.backupVersion.value < version + 2) yield() }
        }
        sut.shutdown()
    }

    @Test
    fun `deleting all contacts again finishes a peer whose deletion failed after its reply went`() = test {
        val kept = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = mock<ReplyGrant>())))
        var blocks = 0
        val wallet = runningWallet {
            whenever(it.allowList()).thenReturn(kept)
            whenever(it.block(ALICE_BYTES)).thenAnswer { if (++blocks == 1) error("offline") }
        }

        assertFailsWith<IllegalStateException> { sut.deleteAllContacts() }
        verify(wallet, never()).removeKeptPeer(ALICE_BYTES)

        sut.deleteAllContacts()

        verify(wallet, times(2)).block(ALICE_BYTES)
        verify(wallet).removeKeptPeer(ALICE_BYTES)
    }

    @Test
    fun `deleting a peer calls only what it holds`() = test {
        val list = allowList(
            peers = listOf(AllowedPeer(ALICE_BYTES, kept = false, reply = null)),
            deny = listOf(BOB_BYTES),
        )
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        sut.deleteContact(ALICE)
        sut.deleteContact(BOB)

        verify(wallet).block(ALICE_BYTES)
        verify(wallet, never()).block(BOB_BYTES)
        verify(wallet, never()).removeKeptPeer(any())
        verify(wallet, never()).removeReply(any())
    }

    @Test
    fun `an import keeps only peers that are neither contacts nor blocked`() = test {
        val list = allowList(
            peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = mock<ReplyGrant>())),
            deny = listOf(BOB_BYTES),
        )
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        val carolUppercase = "pubky" + CAROL.removePrefix("pubky").uppercase()

        assertEquals(listOf(CAROL), sut.importContacts(listOf(ALICE, BOB, CAROL, carolUppercase)))

        verify(wallet, times(1)).keepPeer(CAROL_BYTES)
        verify(wallet, times(1)).allowConnect(CAROL_BYTES)
        verify(wallet, never()).keepPeer(ALICE_BYTES)
        verify(wallet, never()).keepPeer(BOB_BYTES)
    }

    @Test
    fun `an import finishes a peer kept without its connect grant`() = test {
        val list = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        assertEquals(listOf(ALICE), sut.importContacts(listOf(ALICE)))

        verify(wallet).allowConnect(ALICE_BYTES)
        verify(wallet, never()).keepPeer(ALICE_BYTES)
    }

    @Test
    fun `deleting all contacts deletes each kept peer and leaves other peers alone`() = test {
        val list = allowList(
            peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null), AllowedPeer(BOB_BYTES, false, null)),
        )
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        sut.deleteAllContacts()

        verify(wallet).removeKeptPeer(ALICE_BYTES)
        verify(wallet).block(ALICE_BYTES)
        verify(wallet, never()).removeReply(any())
        verify(wallet, never()).removeKeptPeer(BOB_BYTES)
        verify(wallet, never()).block(BOB_BYTES)
    }

    @Test
    fun `deleting all contacts stops once the wallet it began on is stopped`() = test {
        val list = allowList(
            peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null), AllowedPeer(BOB_BYTES, true, null)),
        )
        var reads = 0
        val wallet = runningWallet {
            whenever(it.allowList()).doSuspendableAnswer {
                // The second read is the first removal's: a sign-out stops the wallet right then.
                if (++reads == 2) sut.shutdown()
                list
            }
        }

        assertFailsWith<PaykitWalletClosedError> { sut.deleteAllContacts() }

        verify(wallet, never()).block(ALICE_BYTES)
        verify(wallet, never()).removeKeptPeer(ALICE_BYTES)
        verify(wallet, never()).block(BOB_BYTES)
    }

    @Test
    fun `contact calls on a closed wallet fail as closed`() = test {
        assertFailsWith<PaykitWalletClosedError> { sut.contacts() }
        assertFailsWith<PaykitWalletClosedError> { sut.keepContacts(listOf(ALICE)) }
        assertEquals(0L, sut.openToken.value)

        runningWallet()
        assertNotEquals(0L, sut.openToken.value)
        sut.shutdown()
        assertEquals(0L, sut.openToken.value)
    }

    @Test
    fun `signer takeover is asked for and allowed only in the start a yes triggers`() = test {
        assertFalse(sut.confirmSignerTakeover())
        assertTrue(sut.signerTakeoverNeeded.value)

        sut.answerSignerTakeover(false) { error("a no starts nothing") }
        assertFalse(sut.signerTakeoverNeeded.value)
        assertFalse(sut.confirmSignerTakeover())

        var confirmedInStart = false
        sut.answerSignerTakeover(true) { confirmedInStart = sut.confirmSignerTakeover(takeoverConsent = it) }
        assertTrue(confirmedInStart)
        assertFalse(sut.confirmSignerTakeover())
    }

    @Test
    fun `a start while the takeover question is open opens nothing, before or after the session is extended`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        sut.confirmSignerTakeover()

        sut.start(DISPATCH_ORIGIN)

        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }

        sut.answerSignerTakeover(false)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer {
            // A start ahead of this one asks meanwhile.
            sut.confirmSignerTakeover()
            Result.success(Unit)
        }

        sut.start(DISPATCH_ORIGIN)

        verify(keychain, never()).loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)
        assertNull(sut.nativeWallet)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a start right after a yes neither takes over nor asks again`() = test {
        // The start the yes launches waits on this dispatcher, so the other start checks before it runs.
        val service = createSut(StandardTestDispatcher(testScheduler))
        service.confirmSignerTakeover()

        service.answerSignerTakeover(true)

        assertFalse(service.confirmSignerTakeover())
        assertFalse(service.signerTakeoverNeeded.value)
    }

    @Test
    fun `only the start a yes launched takes over with it, and only once`() = test {
        sut.confirmSignerTakeover()
        var confirmedInOther = true
        var confirmedInYesStart = false
        var confirmedAgain = true

        sut.answerSignerTakeover(true) { consent ->
            // A reconnect or foreground start that reaches the takeover first.
            confirmedInOther = sut.confirmSignerTakeover()
            confirmedInYesStart = sut.confirmSignerTakeover(takeoverConsent = consent)
            confirmedAgain = sut.confirmSignerTakeover(takeoverConsent = consent)
        }

        assertFalse(confirmedInOther)
        assertTrue(confirmedInYesStart)
        assertFalse(confirmedAgain)
    }

    @Test
    fun `a second yes that ends first leaves the first start's yes in place`() = test {
        val firstStarted = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        var confirmedInFirst = false
        val first = launch {
            sut.answerSignerTakeover(true) {
                firstStarted.complete(Unit)
                finishFirst.await()
                confirmedInFirst = sut.confirmSignerTakeover(takeoverConsent = it)
            }
        }
        firstStarted.await()

        sut.answerSignerTakeover(true) {}
        finishFirst.complete(Unit)
        first.join()

        assertTrue(confirmedInFirst)
        assertFalse(sut.confirmSignerTakeover())
    }

    @Test
    fun `a yes whose start still runs after a sign-out holds for no later start`() = test {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val takeover = launch {
            sut.answerSignerTakeover(true) {
                started.complete(Unit)
                finish.await()
            }
        }
        started.await()

        sut.forgetIdentity()

        assertFalse(sut.confirmSignerTakeover())
        finish.complete(Unit)
        takeover.join()
        assertFalse(sut.confirmSignerTakeover())
    }

    @Test
    fun `a start that began before the answer does not ask again`() = test {
        val answersAtStart = sut.takeoverAnswers.get()

        sut.answerSignerTakeover(false) { error("a no starts nothing") }

        assertFalse(sut.confirmSignerTakeover(answersAtStart))
        assertFalse(sut.signerTakeoverNeeded.value)
    }

    @Test
    fun `a no counts once, so a start that begins right after it can still ask`() = test {
        sut.confirmSignerTakeover()

        sut.answerSignerTakeover(false)
        val answersAtStart = sut.takeoverAnswers.get()

        assertEquals(1L, answersAtStart)
        assertFalse(sut.confirmSignerTakeover(answersAtStart))
        assertTrue(sut.signerTakeoverNeeded.value)
    }

    @Test
    fun `an opened wallet drops a pending takeover question`() = test {
        sut.confirmSignerTakeover()
        assertTrue(sut.signerTakeoverNeeded.value)

        runningWallet()

        assertFalse(sut.signerTakeoverNeeded.value)
    }

    @Test
    fun `a wipe drops a pending takeover question`() = test {
        sut.confirmSignerTakeover()
        assertTrue(sut.signerTakeoverNeeded.value)

        sut.wipe()

        assertFalse(sut.signerTakeoverNeeded.value)
    }

    @Test
    fun `a failed start or a stop voids the yes`() = test {
        assertFailsWith<IllegalStateException> { sut.answerSignerTakeover(true) { error("offline") } }
        assertFalse(sut.confirmSignerTakeover())

        var confirmedAfterStop = true
        sut.answerSignerTakeover(true) {
            sut.shutdown()
            confirmedAfterStop = sut.confirmSignerTakeover(takeoverConsent = it)
        }
        assertFalse(confirmedAfterStop)
    }

    private class MemoryStateStore(private var state: PaykitEnrollmentState?) : PaykitEnrollmentStateStore {
        override fun load() = state

        override suspend fun save(state: PaykitEnrollmentState) = Unit

        override suspend fun delete() {
            state = null
        }
    }

    @Test
    fun `the feed waits for the receipt watch's start clear before its first pass`() = test {
        val released = CompletableDeferred<Unit>()
        whenever(publicEndpoints.watchReceipts(any())).doSuspendableAnswer {
            released.await()
            it.getArgument<() -> Unit>(0)()
            awaitCancellation()
        }

        val wallet = runningWallet()

        verify(wallet, after(200).never()).resumePayments()
        released.complete(Unit)
        verify(wallet, timeout(1_000)).resumePayments()
        sut.shutdown()
    }

    @Test
    fun `an own record conflict is a notice that never holds the feed, and a naming key refusal is told apart`() {
        val conflict = WalletEventData.Account(AccountEvent.OwnRecordConflict(1uL))
        val namingKey = WalletException.Recovery(mock<WalletFailure> { on { code() } doReturn "backup_naming_key" })
        val other = WalletException.Recovery(mock<WalletFailure> { on { code() } doReturn "not_now" })

        assertTrue(PaykitWalletService.isHandled(conflict))
        assertTrue(PaykitWalletService.isBackupNamingKey(namingKey))
        assertFalse(PaykitWalletService.isBackupNamingKey(other))
    }

    @Test
    fun `every own record conflict of a pass is raised once, so a dismissal holds`() {
        fun conflict(id: Byte) = WalletEvent(
            id = byteArrayOf(id),
            owners = emptyList(),
            data = WalletEventData.Account(AccountEvent.OwnRecordConflict(1uL)),
        )

        sut.raiseConflicts(listOf(conflict(1), conflict(2)))
        assertTrue(sut.hasOwnRecordConflict.value)
        sut.dismissOwnRecordConflict()
        sut.raiseConflicts(listOf(conflict(2)))

        assertFalse(sut.hasOwnRecordConflict.value)
    }

    @Test
    fun `a backup names the identity its wallet opened for, whatever the keychain holds since`() = test {
        whenever(requests.outcomeLedger()).thenReturn(emptyMap())
        runningWallet(identity = BOB) { wallet ->
            whenever(wallet.appId()).thenReturn(byteArrayOf(1))
            whenever(wallet.backup()).thenReturn(byteArrayOf(2))
        }

        assertEquals(BOB, sut.backup()?.identity)
        verifyBlocking(pubkyService, never()) { publicKeyFromSecret(any()) }
        sut.shutdown()
    }

    @Test
    fun `resumed payment outcomes are handed to the request flows`() = test {
        val outcome = PaymentOutcome.Pending("attempt")
        val wallet = runningWallet { whenever(it.resumePayments()).thenReturn(listOf(outcome)) }

        verify(requests, timeout(1_000)).handleOutcomes(listOf(outcome), wallet)
        sut.shutdown()
    }

    @Test
    fun `a homeserver that never answers the withdrawal gives up so the sign-out still shuts the wallet down`() = test {
        val wallet = runningWallet()
        whenever(publicEndpoints.withdraw(wallet)).doSuspendableAnswer { awaitCancellation() }

        sut.close()

        // Push unregisters beside the withdrawal, under the same deadline, never after it.
        verify(push).unregister(wallet)
        verify(wallet).shutdown()
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a sign-out withdraws and unregisters push, then forgets the kept token`() = test {
        val wallet = runningWallet()

        sut.forgetIdentity()

        // The withdrawal and the unregistering run at once, in no set order; the forget comes after both.
        verify(publicEndpoints).withdraw(wallet)
        inOrder(push) {
            verify(push).unregister(wallet)
            verify(push).forget()
        }
    }

    private fun allowList(peers: List<AllowedPeer> = emptyList(), deny: List<ByteArray> = emptyList()) =
        AllowList(peers = peers, deny = deny, flagged = emptyList(), inviteCodes = emptyList())

    // Stubs land before the feed starts calling the wallet on another thread.
    private suspend fun runningWallet(
        receive: suspend () -> Nothing = { awaitCancellation() },
        identity: String? = null,
        stub: suspend (NativeWallet) -> Unit = {},
    ): NativeWallet {
        val wallet = mock<NativeWallet>()
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        whenever(wallet.receive()).doSuspendableAnswer { receive() }
        stub(wallet)
        sut.runWallet(wallet, identity)
        return wallet
    }

    @Test
    fun `a wake returns the payable requests and shuts down without paying or acknowledging`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val report = mock<WalletReceiveReport> { on { events } doReturn emptyList() }
        whenever(wallet.receive()).thenReturn(report)
        val open = request(BOB_BYTES, OneTimeRequestStatus.OPEN)
        val held = listOf(open, request(CAROL_BYTES, OneTimeRequestStatus.PAID))
        whenever(wallet.requests()).thenReturn(held)
        var loaded: ByteArray? = null

        val requests = sut.openForWake { appId -> wallet.also { loaded = appId } }

        assertEquals(listOf(BOB), requests?.map { it.payee })
        assertContentEquals(byteArrayOf(1, 2), loaded)
        verifyBlocking(wallet) { shutdown() }
        verifyBlocking(wallet, never()) { resumePayments() }
        verifyBlocking(wallet, never()) { acknowledgeEvents(any()) }
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a wake while the app holds the wallet or with the store in use opens nothing`() = test {
        stubWakeEnrollment()
        sut.runWallet(mock<NativeWallet>())
        var loads = 0

        assertNull(
            sut.openForWake {
                loads++
                mock<NativeWallet>()
            },
        )
        assertEquals(0, loads)

        sut.shutdown()
        assertNull(sut.openForWake { throw StorageException.InUse() })
    }

    @Test
    fun `a wake for an identity not enrolled here opens nothing and drops nothing`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
        val other = PaykitEnrollmentState("ref", "key", "auth", "0102", PaykitEnrollmentState.SCOPES, identity = BOB)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenReturn(Json.encodeToString(other))
        whenever(store.exists).thenReturn(true)
        var loads = 0

        assertNull(
            sut.openForWake {
                loads++
                mock<NativeWallet>()
            },
        )

        assertEquals(0, loads)
        verify(keychain, never()).delete(Keychain.Key.PAYKIT_ENROLLMENT.name)
        verify(store, never()).delete()
    }

    @Test
    fun `a wake's payment method refuses every payment and answers lookups as the wallet's own`() = test {
        val method = mock<PaymentMethod>()
        whenever(method.payment("attempt")).thenReturn(null)
        val wake = PaykitWakePaymentMethod(method)

        assertFailsWith<MethodException.NotSubmitted> { wake.pay(mock<MethodPayment>()) }
        assertFailsWith<MethodException.NotSubmitted> { wake.transfer("endpoint", "payload", mock<Amount>()) }
        assertNull(wake.payment("attempt"))
        verifyBlocking(method) { payment("attempt") }
        verifyBlocking(method, never()) { pay(any()) }
    }

    private suspend fun stubWakeEnrollment() {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        val state = PaykitEnrollmentState("ref", "key", "auth", "0102", PaykitEnrollmentState.SCOPES, identity = ALICE)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenReturn(Json.encodeToString(state))
        whenever(store.exists).thenReturn(true)
    }

    private fun request(payee: ByteArray, status: OneTimeRequestStatus): OneTimeRequest {
        val id = mock<RequestId> { on { this.payee } doReturn payee }
        return mock<OneTimeRequest> {
            on { this.id } doReturn id
            on { amount } doReturn mock<Amount>()
            on { paymentReference } doReturn ""
            on { this.status } doReturn status
        }
    }

    private fun createSut(
        ioDispatcher: CoroutineDispatcher,
        walletRequests: PaykitWalletRequests = requests,
    ) = PaykitWalletService(
        store = store,
        pubkyService = pubkyService,
        keychain = keychain,
        json = Json,
        pubkyRepo = Lazy { pubkyRepo },
        lightningRepo = Lazy { mock<LightningRepo>() },
        requests = Lazy { walletRequests },
        rails = Lazy { mock<PaykitLivePaymentRails>() },
        usdtRail = Lazy { mock<PaykitUsdtLiveRail>() },
        paymentChecks = Lazy { paymentChecks },
        usdtContacts = Lazy { usdtContacts },
        publicEndpoints = Lazy { publicEndpoints },
        allowances = Lazy { allowances },
        reminders = Lazy { reminders },
        keepContactPaymentsOn = Lazy { mock<KeepContactPaymentsOnUseCase>() },
        backupStore = backupStore,
        restore = Lazy { restore },
        push = Lazy { push },
        receipts = Lazy { mock<PaykitReceipts>() },
        ioDispatcher = ioDispatcher,
    )
}
