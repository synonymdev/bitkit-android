package to.bitkit.services.paykit

import com.synonym.paykit.EnrollmentInfo
import com.synonym.paykit.EnrollmentRequest
import com.synonym.paykit.SelfEnrollmentApproval
import com.synonym.paykit.WalletException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.junit.Test
import to.bitkit.ext.toHex
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PaykitEnrollmentFlowTest : BaseUnitTest() {
    companion object {
        private const val CLIENT_ID = "staging.bitkit.to"
        private const val ORIGIN = "https://dispatch.example"
        private val APP_ID = ByteArray(16) { 7 }
        private const val IDENTITY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val OTHER_IDENTITY = "pubky8pinxras6zsc3sbqsn3qf55pibmzu3hehk7ojynbcg3mzr7xq9oh"
        private val IDENTITY_SECRET = ByteArray(32) { 9 }
    }

    private val stateStore = MemoryStateStore()
    private val steps = FakeSteps()
    private var randomCalls = 0
    private val sut = PaykitEnrollmentFlow(steps, stateStore, CLIENT_ID) { size ->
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
        assertEquals(setOf("/pub/app/record:rw"), steps.capabilities.toSet())
        assertEquals(APP_ID.toHex(), stateStore.state?.appId)
        assertEquals(PaykitEnrollmentState.SCOPES, stateStore.state?.scopes)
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
        steps.signerRestoreRequired = true

        assertEquals("wallet", sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { true })

        assertEquals(1, steps.signerRestores)
        assertEquals(2, steps.approvals)
        assertEquals(APP_ID.toHex(), stateStore.state?.appId)
    }

    @Test
    fun `an enrollment that may not restore the signer fails without restoring it`() = test {
        steps.signerRestoreRequired = true

        assertFailsWith<WalletException.SignerRestoreRequired> {
            sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { false }
        }

        assertEquals(0, steps.signerRestores)
        assertEquals(1, steps.approvals)
    }

    @Test
    fun `an enrollment restores the signer once, even when the approval asks for it again`() = test {
        steps.signerRestoreRequired = true
        steps.restoreIsLost = true

        assertFailsWith<WalletException.SignerRestoreRequired> {
            sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { true }
        }

        assertEquals(1, steps.signerRestores)
        assertEquals(2, steps.approvals)
    }

    @Test
    fun `an approval that fails for another reason neither restores the signer nor uses up the restore`() = test {
        steps.approvalError = WalletException.ApprovalRefused()

        assertFailsWith<WalletException.ApprovalRefused> {
            sut.enroll(IDENTITY, IDENTITY_SECRET, ORIGIN) { error("asked for a restore") }
        }

        assertEquals(0, steps.signerRestores)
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

    private class MemoryStateStore : PaykitEnrollmentStateStore {
        var state: PaykitEnrollmentState? = null

        override fun load() = state

        override suspend fun delete() {
            state = null
        }

        var failInstalled = false
        var holdInstalled: CompletableDeferred<Unit>? = null
        val savingInstalled = CompletableDeferred<Unit>()

        override suspend fun save(state: PaykitEnrollmentState) = run {
            check(!failInstalled || state.appId == null) { "keychain" }
            if (state.appId != null) {
                savingInstalled.complete(Unit)
                holdInstalled?.await()
            }
            this.state = state
        }
    }

    private class FakeSteps : PaykitEnrollmentSteps<String> {
        val closed = mutableListOf<String>()
        var failAccept = false
        var signerRestoreRequired = false
        var restoreIsLost = false
        var approvalError: WalletException? = null
        var signerRestores = 0
        var approvals = 0
        val references = mutableListOf<String>()
        val clientKeys = mutableListOf<String>()
        val authSecrets = mutableListOf<String>()
        val capabilities = mutableListOf<String>()

        override suspend fun begin(reference: ByteArray): EnrollmentInfo {
            references += reference.toHex()
            return EnrollmentInfo(APP_ID, "/pub/app/record")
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
            return EnrollmentRequest(APP_ID, ByteArray(32), byteArrayOf(1))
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
            approvalError?.let { throw it }
            if (signerRestoreRequired && (restoreIsLost || signerRestores == 0)) {
                throw WalletException.SignerRestoreRequired()
            }
            return SelfEnrollmentApproval(ByteArray(32), byteArrayOf(2), capabilities)
        }

        override suspend fun restoreOwnSigner(identitySecret: ByteArray) {
            signerRestores++
        }

        override suspend fun accept(reference: ByteArray, identity: ByteArray, claim: ByteArray) {
            references += reference.toHex()
            check(!failAccept) { "killed" }
        }

        override suspend fun complete(reference: ByteArray): String {
            references += reference.toHex()
            return "wallet"
        }

        override suspend fun close(wallet: String) {
            yield()
            closed += wallet
        }
    }
}
