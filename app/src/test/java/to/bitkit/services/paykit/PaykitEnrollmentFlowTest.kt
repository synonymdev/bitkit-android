package to.bitkit.services.paykit

import com.synonym.paykit.AccountLoss
import com.synonym.paykit.AccountLossReason
import com.synonym.paykit.AccountStart
import com.synonym.paykit.EnrollmentInfo
import com.synonym.paykit.EnrollmentRequest
import com.synonym.paykit.LocalSigner
import com.synonym.paykit.SelfEnrollmentApproval
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.di.json
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class PaykitEnrollmentFlowTest : BaseUnitTest() {
    companion object {
        private const val CLIENT_ID = "staging.bitkit.to"
        private const val ORIGIN = "https://dispatch.example"
        private const val CAPABILITIES = "/pub/app/record:rw,/priv/app/payer/:rw"
        private val APP_ID = ByteArray(16) { 7 }
        private const val IDENTITY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val OTHER_IDENTITY = "pubky8pinxras6zsc3sbqsn3qf55pibmzu3hehk7ojynbcg3mzr7xq9oh"
        private val IDENTITY_BYTES = checkNotNull(PubkyPublicKeyFormat.toBytes(IDENTITY))
        private val OTHER_IDENTITY_BYTES = checkNotNull(PubkyPublicKeyFormat.toBytes(OTHER_IDENTITY))
        private val IDENTITY_SECRET = ByteArray(32) { 9 }
        private val SAVED_SIGNER_ID = byteArrayOf(1)
        private val NEW_SIGNER_ID = byteArrayOf(2)
        private val LOSS = AccountLoss("https://lost.example", 3uL, AccountLossReason.DATA_LOST)
        private val FOUND_LOSS = AccountLoss("https://lost.example", 4uL, AccountLossReason.DATA_CONTRADICTS)

        private fun recovery(code: String) =
            WalletException.Recovery(mock<WalletFailure> { on { code() } doReturn code })
    }

    private val stateStore = MemoryStateStore()
    private val walletBackup = PaykitWalletBackupStore(memoryKeychain(), json)
    private val steps = FakeSteps()
    private var randomCalls = 0
    private var mayRestoreSigner = true
    private val sut = PaykitEnrollmentFlow(steps, stateStore, walletBackup, CLIENT_ID, { 0 }) { size ->
        randomCalls++
        ByteArray(size) { randomCalls.toByte() }
    }

    @Test
    fun `a kill after approval resumes with the saved reference and auth values`() = test {
        steps.failAccept = true

        assertFailsWith<IllegalStateException> { sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false } }
        val saved = checkNotNull(stateStore.state)
        assertNull(saved.appId)

        steps.failAccept = false
        assertEquals("wallet", sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false })

        assertEquals(3, randomCalls)
        assertEquals(setOf(saved.reference), steps.references.toSet())
        assertEquals(setOf(saved.clientKey), steps.clientKeys.toSet())
        assertEquals(setOf(saved.authSecret), steps.authSecrets.toSet())
        assertEquals(setOf(CAPABILITIES), steps.capabilities.toSet())
        assertEquals(APP_ID.toHex(), stateStore.state?.appId)
        assertEquals(PaykitEnrollmentState.SCOPES, stateStore.state?.scopes)
    }

    @Test
    fun `the app after one whose store can't be read doesn't take that one for removed`() = test {
        val given = PaykitEnrollmentState("aa", "bb", "cc", "0102", PaykitEnrollmentState.SCOPES, IDENTITY)
        stateStore.state = given.removed().replaced()
        assertTrue(assertNotNull(stateStore.state).isRemoved)

        assertEquals("wallet", sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false })

        val next = assertNotNull(stateStore.state)
        assertEquals(APP_ID.toHex() to null, next.appId to next.removedAppId)
        assertTrue(next.isReplacement)
        // One removed for real after it opened again is named.
        assertEquals("0102", next.after(given.replaced().removed()).removedAppId)
        assertEquals("0102", next.after(given.replaced().revoked()).removedAppId)
    }

    @Test
    fun `an app that was removed never comes back by what was read of it before, and the next one is saved`() = test {
        val saved = PaykitEnrollmentState("aa", "bb", "cc", "0102", PaykitEnrollmentState.SCOPES, IDENTITY)
        for (ended in listOf(saved.removed(), saved.revoked(), saved.removed().replaced())) {
            val keychain = memoryKeychain()
            val store = KeychainPaykitEnrollmentStateStore(keychain, json)
            store.save { saved }
            // Another caller's.
            KeychainPaykitEnrollmentStateStore(keychain, json).save { ended }

            val changes = listOf<(PaykitEnrollmentState) -> PaykitEnrollmentState>(
                { it.installed(APP_ID) },
                { it.read() },
                { it.replaced() },
            )
            for (change in changes) assertFailsWith<IllegalStateException> { store.change(saved, change) }
            assertEquals(json.encodeToString(ended), json.encodeToString(store.load()))

            assertNull(store.change(ended) { it.withoutRingSession() }.ringSession)
            val next = store.saveNew { PaykitEnrollmentState.fresh(IDENTITY).after(it).installed(APP_ID) }
            assertEquals(next.reference to false, store.load()?.let { it.reference to it.isRemoved })
            assertFailsWith<IllegalStateException> { store.change(ended) { it.read() } }
            assertEquals(true, store.load()?.isEnrolledUnread)
        }
    }

    @Test
    fun `changes of an enrollment at the same time are all kept`() = test {
        val values = mutableMapOf<String, String>()
        val keychain = memoryKeychain(values)
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer {
            delay(1.seconds)
            values[it.getArgument(0)] = it.getArgument(1)
        }
        val store = KeychainPaykitEnrollmentStateStore(keychain, json)
        store.save { PaykitEnrollmentState.fresh(IDENTITY).withRingSession("ring_session").installed(APP_ID) }
        val changes = listOf<(PaykitEnrollmentState) -> PaykitEnrollmentState>(
            { it.withoutRingSession() },
            { it.read() },
            { it.reconciled() },
        )

        // Each caller makes its own store.
        changes.map { launch { KeychainPaykitEnrollmentStateStore(keychain, json).update(change = it) } }.joinAll()

        val kept = assertNotNull(store.load())
        assertNull(kept.ringSession)
        assertFalse(kept.isEnrolledUnread)
        assertFalse(kept.isUnreconciled)
    }

    @Test
    fun `a change begun before a wipe is waited for, and one that comes later changes nothing`() = test {
        val values = mutableMapOf<String, String>()
        val keychain = memoryKeychain(values)
        val store = KeychainPaykitEnrollmentStateStore(keychain, json)
        store.save { PaykitEnrollmentState.fresh(IDENTITY).installed(APP_ID) }
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer {
            delay(1.seconds)
            values[it.getArgument(0)] = it.getArgument(1)
        }
        val wipesBefore = store.wipes
        launch { store.update(wipesBefore) { it.read() } }
        yield()

        KeychainPaykitEnrollmentStateStore.beginWipe()

        assertEquals(false, store.load()?.isEnrolledUnread)
        assertNull(store.update(wipesBefore) { it.reconciled() })
        assertEquals(true, store.load()?.isUnreconciled)
        // The wipe's own do, as those of a wallet it left as it was.
        assertEquals(false, store.update { it.reconciled() }?.isUnreconciled)
    }

    @Test
    fun `that ring manages an identity stays known with the next enrollment, until bitkit signs for it`() = test {
        val given = PaykitEnrollmentState("aa", "bb", "cc", "0102", PaykitEnrollmentState.SCOPES, IDENTITY)
        val next = PaykitEnrollmentState.fresh(IDENTITY)
        assertFalse(next.after(null).isManagedByRing)
        assertFalse(next.after(given.removed()).isManagedByRing)
        val signedOut = given.withRingSession("session").withoutRingSession()
        for (earlier in listOf(signedOut, given.signedElsewhere(), next.revoked())) {
            assertTrue(next.after(earlier).isManagedByRing)
        }
        val ended = next.after(next.signedElsewhere().revoked())
        assertEquals(true to false, ended.isManagedByRing to ended.isRemoved)

        stateStore.state = next.signedElsewhere()
        assertEquals("wallet", sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false })
        assertFalse(assertNotNull(stateStore.state).isManagedByRing)
    }

    @Test
    fun `an identity whose app was removed enrolls a new one, which a kill resumes`() = test {
        val removed = PaykitEnrollmentState("aa", "bb", "cc", "0102", PaykitEnrollmentState.SCOPES, IDENTITY).removed()
        stateStore.state = removed
        steps.failAccept = true

        assertFailsWith<IllegalStateException> { sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false } }
        steps.failAccept = false
        assertEquals("wallet", sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false })

        assertEquals(3, randomCalls)
        assertEquals(1, steps.references.toSet().size)
        assertTrue(removed.reference !in steps.references)
        assertEquals(APP_ID.toHex(), stateStore.state?.appId)
        // What the removed app left is in the same store.
        assertEquals("0102", stateStore.state?.removedAppId)
        assertEquals(false, stateStore.state?.isRemoved)
    }

    @Test
    fun `an enrollment left by another identity, or naming none, is dropped and never resumed`() = test {
        val left = listOf(
            PaykitEnrollmentState("aa", "bb", "cc", APP_ID.toHex(), identity = OTHER_IDENTITY),
            PaykitEnrollmentState("aa", "bb", "cc", APP_ID.toHex()),
        )
        for (state in left) {
            stateStore.state = state

            assertNull(stateStore.loadFor(IDENTITY))
            assertNull(stateStore.state)
        }
        stateStore.state = left.first()

        assertEquals("wallet", sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false })
        assertTrue("aa" !in steps.references)
        assertEquals(IDENTITY, stateStore.state?.identity)
        assertEquals(stateStore.state, stateStore.loadFor(IDENTITY))
    }

    @Test
    fun `an identity whose signer isn't on this device is restored and enrolled in one start`() = test {
        saveSignerId()
        steps.signerRestoreRequired = true

        assertEquals("wallet", sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { true })

        assertEquals(listOf(SAVED_SIGNER_ID.toHex()), steps.signerRestores)
        assertEquals(2, steps.approvals)
        assertEquals(APP_ID.toHex(), stateStore.state?.appId)
        assertContentEquals(NEW_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
    }

    @Test
    fun `an enrollment keeps the signer id its approval names, also when it is cut short after it`() = test {
        steps.failAccept = true

        assertFailsWith<IllegalStateException> { sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false } }

        assertContentEquals(SAVED_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
    }

    @Test
    fun `without its own saved signer id an identity takes no signer over and keeps the restore for later`() = test {
        walletBackup.update { it.withSignerId(OTHER_IDENTITY_BYTES, SAVED_SIGNER_ID) }
        steps.signerRestoreRequired = true

        assertFailsWith<WalletException.SignerRestoreRequired> {
            sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { error("asked for a restore") }
        }

        assertTrue(steps.signerRestores.isEmpty())
        assertNull(walletBackup.load().signerId(IDENTITY_BYTES))
    }

    @Test
    fun `an identity opened again after another one restores its own signer`() = test {
        sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false }
        steps.signerId = byteArrayOf(9)
        sut.enroll(OTHER_IDENTITY, IDENTITY_SECRET, ORIGIN) { false }
        // Opening the other identity removed the store this one's signer was in.
        steps.signerRestoreRequired = true

        assertEquals("wallet", sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { true })

        assertEquals(listOf(SAVED_SIGNER_ID.toHex()), steps.signerRestores)
        assertContentEquals(NEW_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
        assertContentEquals(byteArrayOf(9), walletBackup.load().signerId(OTHER_IDENTITY_BYTES))
    }

    @Test
    fun `a signer another installation holds is never taken back, and the saved signer id stays`() = test {
        saveSignerId()
        steps.signerRestoreRequired = true
        steps.restoreError = WalletException.NotSigner()

        assertFailsWith<WalletException.NotSigner> { sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { true } }

        assertEquals(1, steps.approvals)
        assertContentEquals(SAVED_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
    }

    @Test
    fun `an enrollment that may not restore the signer fails without restoring it`() = test {
        saveSignerId()
        steps.signerRestoreRequired = true

        assertFailsWith<PaykitSignerRestoreUsed> {
            sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false }
        }

        assertTrue(steps.signerRestores.isEmpty())
        assertEquals(1, steps.approvals)
    }

    @Test
    fun `an enrollment restores the signer once, even when the approval asks for it again`() = test {
        saveSignerId()
        steps.signerRestoreRequired = true
        steps.restoreIsLost = true

        assertFailsWith<PaykitSignerRestoreUsed> {
            sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { true }
        }

        assertEquals(1, steps.signerRestores.size)
        assertEquals(2, steps.approvals)
    }

    @Test
    fun `a restore paykit can safely repeat runs again at the next start`() = test {
        saveSignerId()
        steps.signerRestoreRequired = true
        val errors = listOf(
            WalletException.NotSent(mock<WalletFailure>()) to false,
            WalletException.RetryLater(mock<WalletFailure>()) to false,
            WalletException.NotSigner() to true,
        )
        for ((error, isManagedElsewhere) in errors) {
            steps.restoreError = error
            steps.restoreAttempts = 0

            repeat(3) {
                val failure = assertNotNull(startAgain().exceptionOrNull())
                assertEquals<Any>(error::class, failure::class)
                assertEquals(isManagedElsewhere, PaykitWalletService.isManagedElsewhere(failure))
            }

            assertEquals(3, steps.restoreAttempts, "$error")
        }
        steps.restoreError = null
        assertEquals("wallet", startAgain().getOrThrow())
    }

    @Test
    fun `a restore that failed any other way is used up, which names no other signer`() = test {
        saveSignerId()
        steps.signerRestoreRequired = true
        val errors = listOf(
            WalletException.OutcomeUnknown(mock<WalletFailure>()),
            WalletException.Recovery(mock<WalletFailure>()),
            WalletException.Storage(StorageException.Unavailable()),
            CancellationException("stopped"),
        )
        for (error in errors) {
            mayRestoreSigner = true
            steps.restoreError = error
            steps.restoreAttempts = 0

            assertEquals<Any?>(error::class, startAgain().exceptionOrNull()?.let { it::class })
            repeat(2) {
                val failure = assertIs<PaykitSignerRestoreUsed>(startAgain().exceptionOrNull(), "$error")
                assertFalse(PaykitWalletService.isManagedElsewhere(failure))
            }

            assertEquals(1, steps.restoreAttempts, "$error")
        }
    }

    @Test
    fun `a restore that went through is used up, also when the approval after it fails`() = test {
        saveSignerId()
        steps.signerRestoreRequired = true
        steps.restoredApprovalError = WalletException.RetryLater(mock<WalletFailure>())
        assertIs<WalletException.RetryLater>(startAgain().exceptionOrNull())

        // Another device takes signing over, so this one's records are behind.
        steps.restoredApprovalError = null
        steps.restoreIsLost = true

        assertIs<PaykitSignerRestoreUsed>(startAgain().exceptionOrNull())
        assertEquals(1, steps.restoreAttempts)
    }

    @Test
    fun `an approval that fails for another reason neither restores the signer nor uses up the restore`() = test {
        saveSignerId()
        steps.approvalError = WalletException.ApprovalRefused()

        assertFailsWith<WalletException.ApprovalRefused> {
            sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { error("asked for a restore") }
        }

        assertTrue(steps.signerRestores.isEmpty())
    }

    @Test
    fun `an approval that waits for an account start that was cut off finishes it, and is made again as it was`() =
        test {
            saveSignerId()
            steps.isStartUnfinished = true
            steps.approvalError = WalletException.NotSent(mock<WalletFailure>())

            assertFailsWith<WalletException.NotSent> {
                sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { error("asked for a restore") }
            }

            val start = steps.accountStarts.single()
            assertContentEquals(SAVED_SIGNER_ID, start.signerId)
            assertEquals(ORIGIN to null, start.dispatchOrigin to start.loss)
            assertContentEquals(NEW_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES), "Kept at once")
            assertEquals(2, steps.signedRequests.size)
            assertEquals(1, steps.signedRequests.toSet().size)

            steps.approvalError = null
            assertEquals("wallet", sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { error("asked for a restore") })
            assertEquals(1, steps.accountStarts.size)
            assertEquals(0, steps.restoreAttempts + steps.surveys.size)
        }

    // Paykit would take signing over from whichever installation signs by now.
    @Test
    fun `without a saved signer id no approval finishes an account start that was cut off`() = test {
        steps.isStartUnfinished = true

        val error = assertFailsWith<WalletException.Recovery> {
            sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { error("asked for a restore") }
        }

        assertTrue(PaykitWalletService.isStartUnfinished(error))
        assertEquals(1, steps.approvals)
        assertEquals(0, steps.accountStarts.size + steps.restoreAttempts + steps.surveys.size)
        assertNull(walletBackup.load().signerId(IDENTITY_BYTES))
    }

    @Test
    fun `an account start that can't be finished ends the approval, and the next one goes on with it`() = test {
        saveSignerId()
        steps.isStartUnfinished = true
        for (error in listOf(WalletException.RetryLater(mock<WalletFailure>()), recovery("stopped"))) {
            steps.startError = error
            val thrown = assertFailsWith<WalletException> { sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false } }
            assertSame(error, thrown)
        }
        assertEquals(2, steps.approvals)
        assertTrue(steps.surveys.isEmpty(), "Only the user starts it for a loss")
        assertContentEquals(SAVED_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))

        steps.startError = null
        assertEquals("wallet", sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false })
        assertEquals(3, steps.accountStarts.size)
    }

    @Test
    fun `a restore that waits for an account start that was cut off ends with that start`() = test {
        val restores = listOf<suspend () -> Unit>(
            { sut.repairSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { true } },
            {
                restoreApp()
                sut.restoreMissingSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { true }
            },
        )
        for (restore in restores) {
            saveSignerId()
            steps.accountStarts.clear()
            steps.isStartUnfinished = true

            restore()

            val start = steps.accountStarts.single()
            assertContentEquals(SAVED_SIGNER_ID, start.signerId)
            assertEquals(ORIGIN to null, start.dispatchOrigin to start.loss)
            assertContentEquals(NEW_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
            assertNull(stateStore.state?.missingSignerId)
        }
        assertEquals(restores.size, steps.restoreAttempts)

        var isGivenBack = false
        steps.isStartUnfinished = true
        steps.startError = WalletException.RetryLater(mock<WalletFailure>())
        assertFailsWith<WalletException.RetryLater> {
            sut.repairSigner(IDENTITY, IDENTITY_SECRET, ORIGIN, giveBackSignerRestore = { isGivenBack = true }) { true }
        }
        assertTrue(isGivenBack)
    }

    @Test
    fun `the signer of a restored app comes back by its saved id, without an approval`() = test {
        saveSignerId()
        restoreApp()

        sut.restoreMissingSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { true }

        assertEquals(listOf(SAVED_SIGNER_ID.toHex()), steps.signerRestores)
        assertContentEquals(NEW_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
        assertEquals(0, steps.approvals)
        // The next open has none to bring back.
        sut.restoreMissingSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { error("asked for a restore") }
        assertEquals(APP_ID.toHex(), stateStore.state?.appId)
    }

    @Test
    fun `a signer restore of a restored app that failed keeps the saved id for a later start`() = test {
        saveSignerId()
        restoreApp()
        var isGivenBack = false
        steps.restoreError = WalletException.NotSent(mock<WalletFailure>())

        val giveBack = { isGivenBack = true }
        assertFailsWith<WalletException.NotSent> {
            sut.restoreMissingSigner(IDENTITY, IDENTITY_SECRET, ORIGIN, giveBack) { true }
        }

        assertTrue(isGivenBack)
        assertContentEquals(SAVED_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
        assertFailsWith<PaykitSignerRestoreUsed> {
            sut.restoreMissingSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { false }
        }
        assertEquals(1, steps.restoreAttempts)
    }

    @Test
    fun `an app restored without a saved signer id takes no signer over, also when one is saved later`() = test {
        restoreApp(signerId = null)
        saveSignerId()

        sut.restoreMissingSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { error("asked for a restore") }

        assertEquals(0, steps.restoreAttempts)
    }

    @Test
    fun `a restored app goes by the signer id it was restored with, not by one another device saved since`() = test {
        restoreApp()
        walletBackup.update { it.withSignerId(IDENTITY_BYTES, byteArrayOf(8)) }

        sut.restoreMissingSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { true }

        assertEquals(listOf(SAVED_SIGNER_ID.toHex()), steps.signerRestores)
    }

    @Test
    fun `damaged signer records are replaced by the saved id, and the id signed by from then on is kept`() = test {
        saveSignerId()
        stateStore.state = PaykitEnrollmentState.fresh(IDENTITY).installed(APP_ID)
        steps.answer = LocalSigner(NEW_SIGNER_ID, cutOff = listOf(APP_ID), recordsReplaced = true)

        sut.repairSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { true }

        assertEquals(listOf(SAVED_SIGNER_ID.toHex()), steps.signerRestores)
        assertContentEquals(NEW_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
        assertEquals(0, steps.approvals)
        // An app that was cut off is told so by its feed, so nothing changes here.
        assertEquals(false, stateStore.state?.isRemoved)
    }

    @Test
    fun `a repair takes nothing over without a saved id, and is made once`() = test {
        assertFailsWith<WalletException.SignerRestoreRequired> {
            sut.repairSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { error("asked for a restore") }
        }

        saveSignerId()
        assertFailsWith<PaykitSignerRestoreUsed> { sut.repairSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { false } }

        assertEquals(0, steps.restoreAttempts)
    }

    @Test
    fun `a repair of a restored app goes by the signer id it was restored with`() = test {
        walletBackup.update { it.withSignerId(IDENTITY_BYTES, byteArrayOf(5)) }
        restoreApp()

        sut.repairSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { true }

        assertEquals(listOf(SAVED_SIGNER_ID.toHex()), steps.signerRestores)
        assertNull(stateStore.state?.missingSignerId)
    }

    @Test
    fun `a repair the busy signer didn't start on can be made again`() = test {
        saveSignerId()
        steps.restoreError = WalletException.Storage(StorageException.InUse())
        var returned = 0

        assertFailsWith<WalletException.Storage> {
            sut.repairSigner(IDENTITY, IDENTITY_SECRET, ORIGIN, giveBackSignerRestore = { returned++ }) { true }
        }

        assertEquals(1, returned)
    }

    @Test
    fun `a restored app leaves signing to another installation that signs, for good`() = test {
        saveSignerId()
        restoreApp()
        steps.restoreError = WalletException.NotSigner()

        sut.restoreMissingSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { true }
        sut.restoreMissingSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { error("asked for a restore") }

        assertEquals(1, steps.restoreAttempts)
        assertContentEquals(SAVED_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
    }

    @Test
    fun `an app ring approved stays so where another installation signs, until this phone does`() = test {
        val given = PaykitEnrollmentState.fresh(IDENTITY).ringApproved().restored(APP_ID, SAVED_SIGNER_ID)
        for ((error, isRingApproved) in listOf(WalletException.NotSigner() to true, null to false)) {
            stateStore.state = given
            steps.restoreError = error

            sut.restoreMissingSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { true }

            val kept = assertNotNull(stateStore.state)
            assertNull(kept.missingSignerId)
            assertEquals(isRingApproved, kept.isRingApproved)
        }
    }

    @Test
    fun `an enrollment that went or was replaced while the signer came back stays as it is`() = test {
        for (current in listOf(null, PaykitEnrollmentState.fresh(IDENTITY))) {
            saveSignerId()
            restoreApp()
            steps.onSignerRestore = { stateStore.state = current }

            sut.restoreMissingSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { true }

            assertSame(current, stateStore.state)
        }
        assertEquals(2, steps.restoreAttempts)
    }

    @Test
    fun `an account starts again with its loss as it came and the saved id, and keeps the new id`() = test {
        saveSignerId()
        stateStore.state = PaykitEnrollmentState.fresh(IDENTITY).installed(APP_ID)
        val losses = AccountLossReason.entries.map { AccountLoss("https://lost.example", 3uL, it) } + null

        for (loss in losses) {
            saveSignerId()
            sut.startAccountAgain(IDENTITY, IDENTITY_SECRET, ORIGIN, loss) { true }

            val start = steps.accountStarts.last()
            assertSame(loss, start.loss)
            assertEquals(ORIGIN, start.dispatchOrigin)
            assertContentEquals(SAVED_SIGNER_ID, start.signerId)
            assertContentEquals(NEW_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
        }
        assertEquals(losses.size, steps.accountStarts.size)
        assertEquals(0, steps.restoreAttempts)
    }

    @Test
    fun `an account of a restored app starts again by the id it was restored with, and nothing is left to restore`() =
        test {
            walletBackup.update { it.withSignerId(IDENTITY_BYTES, byteArrayOf(5)) }
            restoreApp()

            sut.startAccountAgain(IDENTITY, IDENTITY_SECRET, ORIGIN, LOSS) { true }
            sut.restoreMissingSigner(IDENTITY, IDENTITY_SECRET, ORIGIN) { error("asked for a restore") }

            assertContentEquals(SAVED_SIGNER_ID, steps.accountStarts.single().signerId)
            assertContentEquals(NEW_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
            assertNull(stateStore.state?.missingSignerId)
            assertEquals(APP_ID.toHex(), stateStore.state?.appId)
        }

    @Test
    fun `a failed start of the account changes nothing, so the same call goes on with it`() = test {
        restoreApp()
        steps.startError = WalletException.OutcomeUnknown(mock<WalletFailure>())
        assertFailsWith<WalletException.OutcomeUnknown> {
            sut.startAccountAgain(IDENTITY, IDENTITY_SECRET, ORIGIN, LOSS) { true }
        }
        assertNull(walletBackup.load().signerId(IDENTITY_BYTES))
        assertEquals(SAVED_SIGNER_ID.toHex(), stateStore.state?.missingSignerId)

        steps.startError = null
        sut.startAccountAgain(IDENTITY, IDENTITY_SECRET, ORIGIN, LOSS) { true }

        assertEquals(List(2) { SAVED_SIGNER_ID.toHex() }, steps.accountStarts.map { it.signerId?.toHex() })
        assertEquals(List(2) { LOSS }, steps.accountStarts.map { it.loss })
    }

    @Test
    fun `an account whose signer stopped starts by the loss found then, whether the wallet named one or not`() = test {
        steps.isStopped = true

        for (named in listOf(null, LOSS)) {
            saveSignerId()
            sut.startAccountAgain(IDENTITY, IDENTITY_SECRET, ORIGIN, named) { true }

            assertEquals(listOf(named, FOUND_LOSS), steps.accountStarts.takeLast(2).map { it.loss })
            assertContentEquals(NEW_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
        }
        assertEquals(4, steps.accountStarts.size)
        assertEquals(2, steps.surveys.size)
        val calls = steps.accountStarts + steps.surveys
        assertEquals(setOf(SAVED_SIGNER_ID.toHex()), calls.map { it.signerId?.toHex() }.toSet())
        assertEquals(setOf(ORIGIN), calls.map { it.dispatchOrigin }.toSet())
    }

    @Test
    fun `a start that fails after the signer stopped keeps nothing, and the next one looks for the loss anew`() = test {
        restoreApp()
        steps.isStopped = true

        steps.surveyError = WalletException.RetryLater(mock<WalletFailure>())
        assertFailsWith<WalletException.RetryLater> { startWithoutLoss() }
        assertEquals(listOf<AccountLoss?>(null), steps.accountStarts.map { it.loss })

        steps.surveyError = null
        steps.foundStartError = WalletException.OutcomeUnknown(mock<WalletFailure>())
        assertFailsWith<WalletException.OutcomeUnknown> { startWithoutLoss() }
        assertNull(walletBackup.load().signerId(IDENTITY_BYTES))
        assertEquals(SAVED_SIGNER_ID.toHex(), stateStore.state?.missingSignerId)

        steps.foundStartError = null
        startWithoutLoss()

        assertEquals(listOf(null, null, FOUND_LOSS, null, FOUND_LOSS), steps.accountStarts.map { it.loss })
        assertEquals(3, steps.surveys.size)
        assertContentEquals(NEW_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
        assertNull(stateStore.state?.missingSignerId)
    }

    @Test
    fun `a loss is looked for only where the signer stopped`() = test {
        saveSignerId()
        val errors = listOf(
            WalletException.RetryLater(mock<WalletFailure>()),
            WalletException.OutcomeUnknown(mock<WalletFailure>()),
            recovery("dispatch_recovery_required"),
            WalletException.NotSigner(),
            WalletException.UpdateRequired(),
        )

        for (error in errors) {
            steps.startError = error
            assertSame(error, assertFailsWith<WalletException> { startWithoutLoss() })
        }

        assertEquals(errors.size, steps.accountStarts.size)
        assertTrue(steps.surveys.isEmpty())
    }

    @Test
    fun `no account starts again without the id it signed by, as that would take signing over`() = test {
        restoreApp(signerId = null)

        assertFailsWith<WalletException.SignerRestoreRequired> {
            sut.startAccountAgain(IDENTITY, IDENTITY_SECRET, ORIGIN, LOSS) { true }
        }

        assertTrue(steps.accountStarts.isEmpty())
    }

    @Test
    fun `signing is taken over without an id, whichever was saved, and the new one is kept`() = test {
        val phones = listOf<suspend () -> Unit>(
            { stateStore.state = null },
            { saveSignerId() },
            { restoreApp() },
            // Ring approved the app, whose session ended since.
            { stateStore.state = PaykitEnrollmentState.fresh(IDENTITY).installed(APP_ID).ringApproved() },
        )
        for (phone in phones) {
            walletBackup.update { PaykitWalletBackup() }
            phone()
            val state = stateStore.state

            sut.takeOverSigning(IDENTITY, IDENTITY_SECRET, ORIGIN) { true }

            assertContentEquals(NEW_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
            assertEquals(state?.reference, stateStore.state?.reference)
            assertNull(stateStore.state?.missingSignerId)
            assertEquals(false, stateStore.state?.isRingApproved ?: false)
        }
        assertEquals(phones.size, steps.accountStarts.size)
        for (start in steps.accountStarts) {
            assertNull(start.signerId)
            assertNull(start.loss)
            assertEquals(ORIGIN, start.dispatchOrigin)
        }
    }

    @Test
    fun `a takeover that fails or may not start keeps everything as it was, and is made once`() = test {
        restoreApp()
        saveSignerId()
        val errors = listOf(
            WalletException.RetryLater(mock<WalletFailure>()),
            WalletException.OutcomeUnknown(mock<WalletFailure>()),
            recovery("stopped"),
            recovery("dispatch_recovery_required"),
        )
        for (error in errors) {
            steps.startError = error
            val thrown = assertFailsWith<WalletException> {
                sut.takeOverSigning(IDENTITY, IDENTITY_SECRET, ORIGIN) { true }
            }
            assertSame(error, thrown)
        }
        steps.startError = null
        assertFailsWith<PaykitWalletClosedError> {
            sut.takeOverSigning(IDENTITY, IDENTITY_SECRET, ORIGIN) { false }
        }

        assertEquals(errors.size, steps.accountStarts.size)
        assertTrue(steps.surveys.isEmpty())
        assertContentEquals(SAVED_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
        assertEquals(SAVED_SIGNER_ID.toHex(), stateStore.state?.missingSignerId)
    }

    @Test
    fun `an enrollment that ends right after a takeover goes on with it at the next start`() = test {
        assertFailsWith<IllegalStateException> {
            sut.enroll(
                IDENTITY,
                IDENTITY_SECRET,
                ORIGIN,
                beforeApproval = {
                    // Paykit answered, and the ID it signs by wasn't saved yet.
                    steps.startAccountAgain(IDENTITY_SECRET, signerId = null, ORIGIN, loss = null)
                    error("killed")
                },
            ) { false }
        }
        assertEquals(0, steps.approvals)
        val reference = assertNotNull(stateStore.state).reference

        assertEquals("wallet", sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false })

        assertEquals(setOf(reference), steps.references.toSet())
        assertEquals(1, steps.accountStarts.size)
        assertContentEquals(NEW_SIGNER_ID, walletBackup.load().signerId(IDENTITY_BYTES))
    }

    @Test
    fun `a wallet whose enrollment can't be saved is closed, not left open`() = test {
        stateStore.failInstalled = true

        assertFailsWith<IllegalStateException> { sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false } }

        assertEquals(listOf("wallet"), steps.closed)
    }

    @Test
    fun `a wallet whose enrollment save is cancelled is closed, not left open`() = test {
        stateStore.holdInstalled = CompletableDeferred()

        var thrown: Throwable? = null
        val enrolling = launch {
            thrown = runCatching { sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false } }.exceptionOrNull()
        }
        stateStore.savingInstalled.await()
        enrolling.cancelAndJoin()

        assertIs<CancellationException>(thrown)
        assertEquals(listOf("wallet"), steps.closed)
    }

    @Test
    fun `an app that joined as its start was cancelled opens at the next start, without another approval`() = test {
        stateStore.holdInstalled = CompletableDeferred()
        val enrolling = launch { sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false } }
        stateStore.savingInstalled.await()
        enrolling.cancelAndJoin()
        val saved = checkNotNull(stateStore.state)
        assertNull(saved.appId)

        stateStore.holdInstalled = null
        assertEquals("wallet", sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false })

        assertEquals(setOf(saved.reference), steps.references.toSet())
        assertEquals(1, steps.approvals)
        assertEquals(APP_ID.toHex(), stateStore.state?.appId)
        assertEquals(true, stateStore.state?.isEnrolledUnread)
    }

    @Test
    fun `bitkit asks once for every scope its paykit flows use`() {
        val scopes = bitkitWalletScopes

        assertTrue(scopes.pay && scopes.request && scopes.allowance && scopes.allowanceExecute)
        assertTrue(scopes.contacts && scopes.manageContacts && scopes.recovery)
        assertTrue(scopes.requestLabels.isEmpty() && scopes.extensions.isEmpty())
        assertEquals(
            "pay,request,allowance,allowanceExecute,contacts,manageContacts,recovery",
            PaykitEnrollmentState.SCOPES,
        )
    }

    // As the wallet service starts it: the restore is taken once, and is there again once it is given back.
    private suspend fun startAgain(): Result<String> = runCatching {
        sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN, giveBackSignerRestore = { mayRestoreSigner = true }) {
            mayRestoreSigner.also { mayRestoreSigner = false }
        }
    }

    private suspend fun startWithoutLoss() =
        sut.startAccountAgain(IDENTITY, IDENTITY_SECRET, ORIGIN, loss = null) { true }

    private fun restoreApp(signerId: ByteArray? = SAVED_SIGNER_ID) {
        stateStore.state = PaykitEnrollmentState.fresh(IDENTITY).restored(APP_ID, signerId)
    }

    private fun PaykitEnrollmentState.ringApproved() = withRingSession("ring_session").withoutRingSession()

    private suspend fun saveSignerId() = walletBackup.update { it.withSignerId(IDENTITY_BYTES, SAVED_SIGNER_ID) }

    private class MemoryStateStore : PaykitEnrollmentStateStore {
        var state: PaykitEnrollmentState? = null

        override fun load() = state

        override suspend fun delete() {
            state = null
        }

        var failInstalled = false
        var holdInstalled: CompletableDeferred<Unit>? = null
        val savingInstalled = CompletableDeferred<Unit>()

        override suspend fun save(
            wipesBefore: Int,
            make: (PaykitEnrollmentState?) -> PaykitEnrollmentState?,
        ): PaykitEnrollmentState? = make(state)?.also {
            check(!failInstalled || it.appId == null) { "keychain" }
            if (it.appId != null) {
                savingInstalled.complete(Unit)
                holdInstalled?.await()
            }
            state = it
        }
    }

    private class StartCall(val signerId: ByteArray?, val dispatchOrigin: String, val loss: AccountLoss? = null)

    private class FakeSteps : PaykitEnrollmentSteps<String> {
        var startError: WalletException? = null

        // A start of the account that was cut off here, before which the signer signs nothing.
        var isStartUnfinished = false
        val accountStarts = mutableListOf<StartCall>()

        // A signer that stopped starts by [FOUND_LOSS] alone, which only a survey tells.
        var isStopped = false
        var foundStartError: WalletException? = null
        var surveyError: WalletException? = null
        val surveys = mutableListOf<StartCall>()
        val closed = mutableListOf<String>()
        var failAccept = false
        var signerRestoreRequired = false
        var restoreIsLost = false
        var approvalError: WalletException? = null
        var restoredApprovalError: WalletException? = null
        var restoreError: Exception? = null
        var restoreAttempts = 0
        var onSignerRestore: () -> Unit = {}
        var signerId = SAVED_SIGNER_ID
        var answer = LocalSigner(NEW_SIGNER_ID, cutOff = emptyList(), recordsReplaced = false)
        val signerRestores = mutableListOf<String>()
        var approvals = 0
        val signedRequests = mutableListOf<String>()
        val references = mutableListOf<String>()
        val clientKeys = mutableListOf<String>()
        val authSecrets = mutableListOf<String>()
        val capabilities = mutableListOf<String>()

        // What Paykit's store keeps as joined, also when nobody got the wallet.
        private val joined = mutableSetOf<String>()

        override suspend fun begin(reference: ByteArray): EnrollmentInfo {
            references += reference.toHex()
            return EnrollmentInfo(APP_ID, CAPABILITIES)
        }

        override suspend fun prepare(
            reference: ByteArray,
            clientId: String,
            clientKey: ByteArray,
            capabilities: String,
            authSecret: ByteArray,
        ): EnrollmentRequest {
            references += reference.toHex()
            clientKeys += clientKey.toHex()
            authSecrets += authSecret.toHex()
            this.capabilities += capabilities
            if (reference.toHex() in joined) throw WalletException.EnrollmentUnavailable()
            return EnrollmentRequest(APP_ID, ByteArray(32), byteArrayOf(references.size.toByte()))
        }

        override suspend fun approveOwn(
            identitySecret: ByteArray,
            dispatchOrigin: String,
            signedRequest: ByteArray,
            clientId: String,
            clientKey: ByteArray,
            capabilities: String,
            authSecret: ByteArray,
        ): SelfEnrollmentApproval {
            approvals++
            clientKeys += clientKey.toHex()
            authSecrets += authSecret.toHex()
            signedRequests += signedRequest.toHex()
            if (isStartUnfinished) throw recovery("account_start_unfinished")
            approvalError?.let { throw it }
            if (signerRestores.isNotEmpty()) restoredApprovalError?.let { throw it }
            if (signerRestoreRequired && (restoreIsLost || signerRestores.isEmpty())) {
                throw WalletException.SignerRestoreRequired()
            }
            return SelfEnrollmentApproval(ByteArray(32), byteArrayOf(2), capabilities, signerId)
        }

        override suspend fun restoreOwnSigner(identitySecret: ByteArray, signerId: ByteArray): LocalSigner {
            restoreAttempts++
            if (isStartUnfinished) throw recovery("account_start_unfinished")
            restoreError?.let { throw it }
            onSignerRestore()
            signerRestores += signerId.toHex()
            this.signerId = NEW_SIGNER_ID
            return answer
        }

        override suspend fun startAccountAgain(
            identitySecret: ByteArray,
            signerId: ByteArray?,
            dispatchOrigin: String,
            loss: AccountLoss?,
        ): LocalSigner {
            accountStarts += StartCall(signerId, dispatchOrigin, loss)
            startError?.let { throw it }
            if (isStopped && loss != FOUND_LOSS) throw recovery("stopped")
            foundStartError?.let { throw it }
            isStartUnfinished = false
            this.signerId = NEW_SIGNER_ID
            return answer
        }

        override suspend fun surveyAccountStart(
            identitySecret: ByteArray,
            signerId: ByteArray,
            dispatchOrigin: String,
        ): AccountStart {
            surveys += StartCall(signerId, dispatchOrigin)
            surveyError?.let { throw it }
            return AccountStart(FOUND_LOSS, cutOff = emptyList())
        }

        override suspend fun accept(reference: ByteArray, identity: ByteArray, claim: ByteArray) {
            references += reference.toHex()
            check(!failAccept) { "killed" }
        }

        override suspend fun complete(reference: ByteArray): String {
            references += reference.toHex()
            joined += reference.toHex()
            return "wallet"
        }

        override suspend fun close(wallet: String) {
            yield()
            closed += wallet
        }
    }
}
