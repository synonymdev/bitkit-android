package to.bitkit.services.paykit

import com.synonym.bitkitcore.PubkyException
import com.synonym.bitkitcore.PubkyGrantAuthRequest
import com.synonym.bitkitcore.PubkyGrantSession
import com.synonym.paykit.AccountLoss
import com.synonym.paykit.AccountStart
import com.synonym.paykit.DispatchAcknowledgment
import com.synonym.paykit.DispatchApproval
import com.synonym.paykit.DispatchApprovalException
import com.synonym.paykit.DispatchApprovalReceipt
import com.synonym.paykit.EnrollmentInfo
import com.synonym.paykit.EnrollmentRequest
import com.synonym.paykit.LocalSigner
import com.synonym.paykit.SelfEnrollmentApproval
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.test.BaseUnitTest
import java.net.URI
import java.net.URLDecoder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitRingSignInTest : BaseUnitTest() {
    companion object {
        private const val CLIENT_ID = "staging.bitkit.to"
        private const val ORIGIN = "https://dispatch.example"
        private const val CAPABILITIES = "/pub/app/record:rw,/priv/app/payer/:rw"
        private const val IDENTITY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val OTHER_IDENTITY = "pubky8pinxras6zsc3sbqsn3qf55pibmzu3hehk7ojynbcg3mzr7xq9oo"
        private val CLAIM = byteArrayOf(4, 2)
    }

    private val scope = CoroutineScope(testDispatcher + SupervisorJob())
    private val relay = FakeRelay()
    private val steps = FakeSteps()
    private val signInStore = MemorySignInStore()
    private val enrollmentStore = MemoryEnrollmentStore()
    private var hasStore = true
    private var sut = signIn()

    @Test
    fun `an approval in ring signs in and installs the app without signing for the identity`() = test {
        val link = parameters(assertNotNull(sut.begin(IDENTITY, ORIGIN)))
        val waiting = async { sut.await() }

        relay.approve()
        advanceTimeBy(5.seconds)

        assertEquals(IDENTITY.removePrefix("pubky"), link["spk"])
        assertEquals("session-1", assertIs<PaykitRingSignInResult.Approved>(waiting.await()).sessionSecret)
        assertEquals("wallet", sut.install(IDENTITY))
        assertEquals("session-1", steps.completedWith)
        assertEquals("session-1", enrollmentStore.state?.ringSession)
        assertEquals(steps.appId.toHex(), enrollmentStore.state?.appId)
        assertEquals(PaykitEnrollmentState.SCOPES, enrollmentStore.state?.scopes)
        assertTrue(PubkyPublicKeyFormat.matches(checkNotNull(enrollmentStore.state?.identity), IDENTITY))

        sut.finish()

        assertEquals(1, relay.acknowledged)
        assertNull(signInStore.state)
        assertTrue(relay.revoked.isEmpty())
    }

    @Test
    fun `an approval is found on the relay when ring returned nothing`() = test {
        sut.begin(IDENTITY, ORIGIN)
        val waiting = async { sut.await() }
        advanceTimeBy(40.minutes)

        relay.approve()
        advanceTimeBy(5.seconds)

        assertIs<PaykitRingSignInResult.Approved>(waiting.await())
    }

    @Test
    fun `leaving while the link is made leaves no request listening for the grant`() = test {
        for (isStarting in listOf(true, false)) {
            relay.afterGrant = { if (isStarting) delay(1.seconds) }
            relay.beforeCancel = { if (!isStarting) delay(1.seconds) }
            val leaving = async { sut.begin(IDENTITY, ORIGIN) }
            assertEquals(1, relay.listening.size)

            leaving.cancel()
            advanceTimeBy(2.seconds)

            assertTrue(relay.listening.isEmpty())
            assertNull(signInStore.state)
        }
    }

    @Test
    fun `the link to open ring with again is the open request's own`() = test {
        assertNull(sut.openLink(IDENTITY))
        val link = assertNotNull(sut.begin(IDENTITY, ORIGIN))

        assertEquals(link, sut.openLink(IDENTITY))
        assertNull(sut.openLink(OTHER_IDENTITY))
        relay.approve()
        sut.await()
        assertNull(sut.openLink(IDENTITY), "Approved")
        assertEquals(1, steps.begun)
    }

    @Test
    fun `a request for a pubky made in bitkit is told from a sign-in until it ends`() = test {
        sut.begin(IDENTITY, ORIGIN)
        assertFalse(sut.isOwn())
        sut.cancel()

        sut.begin(IDENTITY, ORIGIN, isOwn = true)
        // As after a restart.
        sut = signIn()
        assertTrue(sut.isOwn())
        relay.approve()
        sut.await()
        assertTrue(sut.isOwn(), "Approved")

        sut.cancel()
        assertFalse(sut.isOwn())
    }

    @Test
    fun `a cancel in ring ends the sign-in, and the next try is a new request`() = test {
        val first = parameters(assertNotNull(sut.begin(IDENTITY, ORIGIN)))
        val waiting = async { sut.await() }

        sut.onReturn(first.getValue("x-cancel"))

        assertEquals(PaykitRingSignInResult.Cancelled, waiting.await())
        assertNull(signInStore.state)
        val second = parameters(assertNotNull(sut.begin(IDENTITY, ORIGIN)))
        assertNotEquals(first["secret"], second["secret"])
        assertNotEquals(first["x-cancel"], second["x-cancel"])
    }

    @Test
    fun `a refusal in ring ends the sign-in`() = test {
        val link = parameters(assertNotNull(sut.begin(IDENTITY, ORIGIN)))
        val waiting = async { sut.await() }

        sut.onReturn(link.error("dispatch-refused/first-account-present"))

        assertEquals(PaykitRingSignInResult.Refused, waiting.await())
        assertNull(signInStore.state)
    }

    @Test
    fun `an error ring can still recover from keeps the same request open`() = test {
        val codes = listOf("dispatch-pending/retry", "dispatch-refused/first-enrollment-held", "AUTH_FAILED", "NEW")
        val link = assertNotNull(sut.begin(IDENTITY, ORIGIN))
        val waiting = async { sut.await() }

        for (code in codes) {
            sut.onReturn(parameters(link).error(code))
            advanceTimeBy(6.minutes)

            assertTrue(waiting.isActive, code)
            assertEquals(link, sut.begin(IDENTITY, ORIGIN), code)
        }
        relay.approve()
        advanceTimeBy(5.seconds)

        assertIs<PaykitRingSignInResult.Approved>(waiting.await())
    }

    @Test
    fun `a sign-in ring said it sent ends when the relay has nothing after its time`() = test {
        for (way in listOf("x-success", "x-error")) {
            val link = parameters(assertNotNull(sut.begin(IDENTITY, ORIGIN)))
            val waiting = async { sut.await() }
            val back = if (way == "x-error") link.error("dispatch-pending/unconfirmed") else link.getValue(way)

            sut.onReturn(back)
            advanceTimeBy(4.minutes)
            // The same link again doesn't give it more time.
            sut.onReturn(back)
            assertTrue(waiting.isActive)
            advanceTimeBy(61.seconds)

            assertTrue(waiting.isCompleted)
            assertEquals(PaykitRingSignInResult.TimedOut, waiting.await())
            assertNull(signInStore.state)
        }
    }

    @Test
    fun `a sign-in ring never answers ends after an hour`() = test {
        sut.begin(IDENTITY, ORIGIN)
        val waiting = async { sut.await() }

        advanceTimeBy(1.hours - 1.seconds)
        assertTrue(waiting.isActive)
        advanceTimeBy(2.seconds)

        assertTrue(waiting.isCompleted)
        assertEquals(PaykitRingSignInResult.TimedOut, waiting.await())
        assertNull(signInStore.state)
        assertTrue(relay.listening.isEmpty())
    }

    @Test
    fun `a sign-in whose time ran out while bitkit was closed ends at the next start`() = test {
        val first = assertNotNull(sut.begin(IDENTITY, ORIGIN))
        restart()
        advanceTimeBy(2.hours)

        assertNotEquals(parameters(first)["secret"], parameters(assertNotNull(sut.begin(IDENTITY, ORIGIN)))["secret"])
        restart()
        advanceTimeBy(2.hours)

        assertEquals(PaykitRingSignInResult.TimedOut, sut.await())
        assertNull(signInStore.state)
    }

    @Test
    fun `bitkit closed while ring is in front goes on with the same request`() = test {
        val link = assertNotNull(sut.begin(IDENTITY, ORIGIN))
        val waiting = async { sut.await() }
        advanceTimeBy(5.seconds)
        waiting.cancelAndJoin()
        restart()

        assertEquals(link, sut.begin(IDENTITY, ORIGIN))
        relay.approve()
        sut.onReturn(parameters(link).getValue("x-success"))

        assertIs<PaykitRingSignInResult.Approved>(sut.await())
        assertEquals(1, steps.begun)
    }

    @Test
    fun `a sign-in goes on only for its own identity and while it is open`() = test {
        assertFalse(sut.isOpenFor(IDENTITY))
        sut.begin(IDENTITY, ORIGIN)

        assertTrue(sut.isOpenFor(IDENTITY))
        assertFalse(sut.isOpenFor(OTHER_IDENTITY))
        advanceTimeBy(1.hours + 1.seconds)
        assertFalse(sut.isOpenFor(IDENTITY))
    }

    @Test
    fun `bitkit closed between the approval and the grant takes only the grant`() = test {
        sut.begin(IDENTITY, ORIGIN)
        val waiting = async { sut.await() }
        relay.sendApproval()
        advanceTimeBy(5.seconds)
        waiting.cancelAndJoin()
        restart()
        // The relay no longer has the approval, which Bitkit saved.
        relay.approval = null
        relay.sendGrant()

        assertIs<PaykitRingSignInResult.Approved>(sut.await())
        assertEquals(listOf(CLAIM.toHex(), CLAIM.toHex()), steps.accepted)
    }

    @Test
    fun `bitkit closed after the grant asks neither ring nor the relay again`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()
        restart()
        relay.approval = null
        advanceTimeBy(2.hours)

        assertNull(sut.begin(IDENTITY, ORIGIN))
        assertIs<PaykitRingSignInResult.Approved>(sut.await())
        assertEquals("wallet", sut.install(IDENTITY))
    }

    @Test
    fun `bitkit closed before the installation was saved installs the same app again`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()
        enrollmentStore.isFailing = true

        assertFailsWith<IllegalStateException> { sut.install(IDENTITY) }
        assertEquals(listOf("wallet"), steps.closed)
        restart()
        enrollmentStore.isFailing = false

        assertEquals("wallet", sut.install(IDENTITY))
        assertEquals(1, steps.completed.toSet().size)
        assertEquals(steps.appId.toHex(), enrollmentStore.state?.appId)
    }

    @Test
    fun `an app approved after a removal still names the removed one, and is open itself`() = test {
        enrollmentStore.state = PaykitEnrollmentState("00", "00", "00", appId = "0f", identity = IDENTITY).removed()
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()

        sut.install(IDENTITY)

        val installed = checkNotNull(enrollmentStore.state)
        assertEquals("0f", installed.removedAppId)
        assertEquals(steps.appId.toHex(), installed.appId)
        assertFalse(installed.isRemoved)
    }

    @Test
    fun `an app that is removed while the next one is installed is named by that one too`() = test {
        val app = PaykitEnrollmentState("00", "00", "00", appId = "0f", identity = IDENTITY)
        enrollmentStore.state = app
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()
        steps.onComplete = { enrollmentStore.state = app.removed() }

        sut.install(IDENTITY)

        assertEquals("0f", enrollmentStore.state?.removedAppId)
        assertEquals(steps.appId.toHex(), enrollmentStore.state?.appId)
    }

    @Test
    fun `ring's approval brings bitkit back after the user ended its sign-in, which can end again`() = test {
        val app = PaykitEnrollmentState("00", "00", "00", appId = "0f", identity = IDENTITY, ringSession = "session")
        val ended = listOf(app.revoked(), PaykitEnrollmentState.fresh(IDENTITY).signedElsewhere().revoked())
        for (state in ended) {
            assertTrue(state.isRemoved)
            enrollmentStore.state = state
            sut.begin(IDENTITY, ORIGIN)
            relay.approve()
            sut.await()

            sut.install(IDENTITY)
            sut.finish()

            val approved = checkNotNull(enrollmentStore.state)
            assertEquals(steps.appId.toHex(), approved.appId)
            assertFalse(approved.isRemoved)
            assertTrue(approved.isManagedByRing)
            assertTrue(approved.revoked().isRemoved)
        }
    }

    @Test
    fun `an app is installed only for the identity that approved it`() = test {
        assertNull(sut.install(IDENTITY))
        sut.begin(IDENTITY, ORIGIN)
        assertNull(sut.install(IDENTITY))
        relay.approve()
        sut.await()

        assertNull(sut.install(OTHER_IDENTITY))
        assertTrue(steps.completed.isEmpty())
    }

    @Test
    fun `an approval of another identity is refused before its grant is taken`() = test {
        steps.acceptError = WalletException.ApprovalRefused()
        sut.begin(IDENTITY, ORIGIN)
        relay.approve(OTHER_IDENTITY)

        assertEquals(PaykitRingSignInResult.Refused, sut.await())
        assertNull(signInStore.state)
        assertNotNull(relay.grant)
    }

    // Trying again would fail the same way until the sign-in runs out.
    @Test
    fun `an approval that comes to an unreadable store ends the sign-in, and one to a busy store stays`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        steps.acceptError = WalletException.Storage(StorageException.Unavailable())
        assertFailsWith<WalletException.Storage> { sut.await() }
        assertTrue(sut.isOpenFor(IDENTITY))

        steps.acceptError = WalletException.Storage(StorageException.Corrupt())

        assertEquals(PaykitRingSignInResult.Refused, sut.await())
        assertNull(signInStore.state)
        assertNotNull(relay.grant)
    }

    @Test
    fun `a grant of another identity is refused and revoked`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve(OTHER_IDENTITY)

        assertEquals(PaykitRingSignInResult.Refused, sut.await())
        assertNull(signInStore.state)
        assertEquals(listOf("session-1"), relay.revoked)
    }

    @Test
    fun `a link back of a stranger or an earlier sign-in changes nothing`() = test {
        val earlier = parameters(assertNotNull(sut.begin(IDENTITY, ORIGIN)))
        sut.cancel()
        sut.begin(IDENTITY, ORIGIN)
        val saved = signInStore.state
        val waiting = async { sut.await() }

        sut.onReturn("bitkit://paykit-ring/cancel?nonce=guess")
        sut.onReturn(earlier.getValue("x-cancel"))
        sut.onReturn(earlier.error("dispatch-refused/request"))

        assertTrue(waiting.isActive)
        assertEquals(saved, signInStore.state)
        waiting.cancelAndJoin()
    }

    @Test
    fun `a sign-in with another identity ends the one before`() = test {
        sut.begin(IDENTITY, ORIGIN)
        val first = async { sut.await() }

        val link = parameters(assertNotNull(sut.begin(OTHER_IDENTITY, ORIGIN)))
        val second = async { sut.await() }
        relay.approve(OTHER_IDENTITY)
        advanceTimeBy(5.seconds)

        assertEquals(OTHER_IDENTITY.removePrefix("pubky"), link["spk"])
        assertEquals(PaykitRingSignInResult.Cancelled, first.await())
        assertIs<PaykitRingSignInResult.Approved>(second.await())
        assertEquals(OTHER_IDENTITY, signInStore.state?.identity)
    }

    @Test
    fun `leaving the sign-in stops the wait and takes no later answer`() = test {
        sut.begin(IDENTITY, ORIGIN)
        val waiting = async { sut.await() }
        relay.sendApproval()
        advanceTimeBy(5.seconds)
        assertFalse(relay.listening.isEmpty())

        sut.cancel()
        runCurrent()
        relay.sendGrant()
        advanceTimeBy(1.minutes)

        assertEquals(PaykitRingSignInResult.Cancelled, waiting.await())
        assertNull(signInStore.state)
        assertTrue(relay.listening.isEmpty())
        assertNotNull(relay.grant)
    }

    @Test
    fun `leaving an approved sign-in revokes its session`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()

        sut.cancel()
        runCurrent()

        assertEquals(listOf("session-1"), relay.revoked)
        assertNull(signInStore.state)
    }

    @Test
    fun `an end whose caller stops meanwhile still revokes the session`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()
        val leaving = launch(start = CoroutineStart.LAZY) { sut.cancel() }
        signInStore.beforeDelete = {
            leaving.cancel()
            delay(1.seconds)
        }

        leaving.join()
        runCurrent()

        assertEquals(listOf("session-1"), relay.revoked)
        assertNull(signInStore.state)
    }

    @Test
    fun `leaving a sign-in whose app is installed keeps its session`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()
        sut.install(IDENTITY)

        sut.cancel()
        runCurrent()

        assertTrue(relay.revoked.isEmpty())
        assertNull(signInStore.state)
    }

    @Test
    fun `an app whose sign-in ended while it was installed is closed and not kept`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()
        steps.onComplete = { sut.cancel() }

        assertFailsWith<IllegalStateException> { sut.install(IDENTITY) }
        runCurrent()

        // Its session is revoked, so an app kept with it could never open again.
        assertEquals(listOf("session-1"), relay.revoked)
        assertEquals(listOf("wallet"), steps.closed)
        assertNull(enrollmentStore.state)
    }

    @Test
    fun `a cancel in ring that comes as the grant is saved leaves the approved sign-in`() = test {
        val link = parameters(assertNotNull(sut.begin(IDENTITY, ORIGIN)))
        signInStore.afterLoad = { signInStore.state = signInStore.state?.copy(sessionSecret = "session-1") }

        sut.onReturn(link.getValue("x-cancel"))
        runCurrent()

        assertTrue(relay.revoked.isEmpty())
        assertIs<PaykitRingSignInResult.Approved>(sut.await())
    }

    @Test
    fun `a request still being made when the sign-in ends is neither saved nor opened`() = test {
        relay.beforeGrant = { sut.cancel() }

        assertNull(sut.begin(IDENTITY, ORIGIN))

        // Written after a wipe, it would bring the store back.
        assertEquals(0, steps.prepared)
        assertNull(signInStore.state)
        assertEquals(PaykitRingSignInResult.Cancelled, sut.await())
    }

    @Test
    fun `an older sign-in still being made never replaces a newer one`() = test {
        relay.afterGrant = {
            relay.afterGrant = {}
            delay(1.minutes)
        }
        val older = async { sut.begin(IDENTITY, ORIGIN) }

        assertNotNull(sut.begin(OTHER_IDENTITY, ORIGIN))
        relay.approve(OTHER_IDENTITY)
        assertIs<PaykitRingSignInResult.Approved>(sut.await())

        assertNull(older.await())
        assertTrue(sut.isApprovedFor(OTHER_IDENTITY))
        assertEquals(1, steps.prepared)
        assertTrue(relay.revoked.isEmpty())
    }

    @Test
    fun `a sign-out while the sign-in before ends stops the new one`() = test {
        sut.begin(IDENTITY, ORIGIN)
        signInStore.beforeDelete = {
            scope.launch { sut.cancel() }
            delay(1.seconds)
        }

        assertNull(sut.begin(OTHER_IDENTITY, ORIGIN))

        assertEquals(1, steps.begun)
        assertNull(signInStore.state)
    }

    @Test
    fun `a wipe waits for a sign-in that is writing into the store`() = test {
        val writtenAtWipe = mutableListOf<Boolean>()
        steps.duringWrite = { isWritten ->
            steps.duringWrite = {}
            scope.launch {
                sut.cancel()
                writtenAtWipe += isWritten()
            }
            delay(1.seconds)
        }
        assertNull(sut.begin(IDENTITY, ORIGIN))
        runCurrent()
        assertEquals(0, steps.prepared)

        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        steps.duringWrite = { isWritten ->
            scope.launch {
                sut.cancel()
                writtenAtWipe += isWritten()
            }
            delay(1.seconds)
        }
        assertEquals(PaykitRingSignInResult.Cancelled, sut.await())
        runCurrent()

        assertEquals(listOf(true, true), writtenAtWipe)
        assertNull(signInStore.state)
        assertTrue(relay.listening.isEmpty())
    }

    @Test
    fun `an invalid pubky leaves the open sign-in alone`() = test {
        sut.begin(IDENTITY, ORIGIN)
        val open = signInStore.state

        assertFailsWith<IllegalArgumentException> { sut.begin("invalid", ORIGIN) }

        assertEquals(open, signInStore.state)
        assertEquals(1, steps.begun)
    }

    @Test
    fun `an approved sign-in whose store is gone fails, and the next one asks ring anew`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()
        restart()
        hasStore = false

        assertEquals(PaykitRingSignInResult.Refused, sut.await())
        runCurrent()

        assertEquals(listOf("session-1"), relay.revoked)
        assertNull(signInStore.state)
        assertNotNull(sut.begin(IDENTITY, ORIGIN))
    }

    @Test
    fun `an app that is no longer in the store ends its sign-in`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()
        steps.onComplete = { throw WalletException.EnrollmentUnavailable() }

        assertFailsWith<WalletException.EnrollmentUnavailable> { sut.install(IDENTITY) }
        runCurrent()

        assertEquals(listOf("session-1"), relay.revoked)
        assertFalse(sut.isOpenFor(IDENTITY))
        assertNull(enrollmentStore.state)
    }

    // The next one gets the app another store.
    @Test
    fun `an approved app whose store is unreadable ends its sign-in`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()
        steps.onComplete = { throw WalletException.Storage(StorageException.Corrupt()) }

        assertFailsWith<WalletException.Storage> { sut.install(IDENTITY) }
        runCurrent()

        assertEquals(listOf("session-1"), relay.revoked)
        assertFalse(sut.isOpenFor(IDENTITY))
        assertNull(enrollmentStore.state)
    }

    @Test
    fun `an app that can't be installed now keeps its sign-in`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()
        steps.onComplete = { throw WalletException.Storage(StorageException.Unavailable()) }

        assertFailsWith<WalletException.Storage> { sut.install(IDENTITY) }
        runCurrent()

        assertTrue(relay.revoked.isEmpty())
        assertTrue(sut.isApprovedFor(IDENTITY))
    }

    @Test
    fun `a grant that comes as the user leaves is saved`() = test {
        sut.begin(IDENTITY, ORIGIN)
        val waiting = async { sut.await() }
        relay.approve()
        signInStore.beforeSave = {
            if (it.sessionSecret != null) {
                waiting.cancel()
                delay(1.seconds)
            }
        }

        waiting.join()

        assertTrue(waiting.isCancelled)
        assertEquals("session-1", assertIs<PaykitRingSignInResult.Approved>(sut.await()).sessionSecret)
        assertTrue(relay.revoked.isEmpty())
    }

    @Test
    fun `a grant that can't be saved is revoked, and the next sign-in asks ring anew`() = test {
        for (isLeaving in listOf(false, true)) {
            val link = parameters(assertNotNull(sut.begin(IDENTITY, ORIGIN)))
            val waiting = async { sut.await() }
            relay.approve()
            signInStore.beforeSave = {
                if (it.sessionSecret != null) {
                    if (isLeaving) waiting.cancel()
                    error("keychain")
                }
            }

            waiting.join()
            runCurrent()

            if (!isLeaving) assertEquals(PaykitRingSignInResult.Refused, waiting.await())
            assertNull(signInStore.state)
            assertTrue(relay.listening.isEmpty())
            signInStore.beforeSave = {}
            assertNotEquals(link["secret"], parameters(assertNotNull(sut.begin(IDENTITY, ORIGIN)))["secret"])
            sut.cancel()
        }
        assertEquals(listOf("session-1", "session-2"), relay.revoked)
    }

    @Test
    fun `a wait for the grant that fails ends the request, and the sign-in can go on`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        relay.grantErrors += PubkyException.ResolutionFailed("client")

        assertFailsWith<PubkyException.ResolutionFailed> { sut.await() }
        runCurrent()

        assertTrue(relay.listening.isEmpty())
        assertIs<PaykitRingSignInResult.Approved>(sut.await())
    }

    @Test
    fun `leaving while the request for the grant starts leaves none open`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.sendApproval()
        relay.afterGrant = {
            scope.launch { sut.cancel() }
            delay(1.seconds)
        }

        assertEquals(PaykitRingSignInResult.Cancelled, sut.await())
        delay(1.seconds)

        assertTrue(relay.listening.isEmpty())
    }

    @Test
    fun `a sign-in that ends as its wait is left keeps no request for the grant open`() = test {
        sut.begin(IDENTITY, ORIGIN)
        val waiting = async { sut.await() }
        relay.afterGrant = {
            scope.launch { sut.cancel() }
            waiting.cancel()
            delay(1.seconds)
        }
        relay.sendApproval()
        advanceTimeBy(5.seconds)

        assertTrue(waiting.isCancelled)
        assertEquals(2, relay.requests)
        assertTrue(relay.listening.isEmpty())
    }

    @Test
    fun `a request for the grant that starts late leaves the one of a newer sign-in to its own end`() = test {
        sut.begin(IDENTITY, ORIGIN)
        val older = async { sut.await() }
        relay.afterGrant = {
            relay.afterGrant = {}
            delay(1.minutes)
        }
        relay.sendApproval()
        advanceTimeBy(5.seconds)
        older.cancel()
        sut.begin(OTHER_IDENTITY, ORIGIN)
        val newer = async { sut.await() }
        advanceTimeBy(2.minutes)
        assertEquals(1, relay.listening.size)

        sut.cancel()
        runCurrent()

        assertEquals(PaykitRingSignInResult.Cancelled, newer.await())
        assertTrue(relay.listening.isEmpty())
    }

    @Test
    fun `a grant that can't be used is revoked without waiting for the homeserver`() = test {
        relay.beforeRevoke = { delay(1.minutes) }
        sut.begin(IDENTITY, ORIGIN)
        relay.approve(OTHER_IDENTITY)

        assertEquals(PaykitRingSignInResult.Refused, sut.await())
        assertTrue(relay.revoked.isEmpty())

        delay(2.minutes)
        assertEquals(listOf("session-1"), relay.revoked)
    }

    @Test
    fun `a sign-out ends the installed app's session without waiting, and leaves the app approved`() = test {
        relay.beforeRevoke = { delay(1.minutes) }
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()
        sut.install(IDENTITY)
        sut.finish()

        repeat(2) { sut.endSession() }

        val left = checkNotNull(enrollmentStore.state)
        assertNull(left.ringSession)
        assertTrue(left.isRingApproved)
        assertEquals(steps.appId.toHex(), left.appId)
        assertTrue(relay.revoked.isEmpty())

        delay(2.minutes)
        assertEquals(listOf("session-1"), relay.revoked)
    }

    @Test
    fun `the session of one app ends no other one's`() = test {
        val ended = PaykitEnrollmentState.fresh(IDENTITY).withRingSession("session-1")
        val approvedAgain = PaykitEnrollmentState.fresh(IDENTITY).withRingSession("session-2")
        val others = PaykitEnrollmentState.fresh(OTHER_IDENTITY).withRingSession("session-3")
        val next = PaykitEnrollmentState.fresh(IDENTITY).withRingSession("session-1")
        val kepts = listOf(approvedAgain, others, next, ended.withRingSession("session-4"), ended.withoutRingSession())
        for (kept in kepts) {
            enrollmentStore.state = kept

            sut.endSession(ended)
            delay(2.minutes)

            assertSame(kept, enrollmentStore.state)
            assertTrue(relay.revoked.isEmpty())
        }

        // As far as it was read since.
        enrollmentStore.state = ended.read()
        sut.endSession(ended)
        delay(2.minutes)
        assertNull(enrollmentStore.state?.ringSession)
        assertEquals(listOf("session-1"), relay.revoked)
    }

    @Test
    fun `a grant that is being saved as the time runs out signs in`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        signInStore.beforeSave = { if (it.sessionSecret != null) delay(2.hours) }

        assertEquals("session-1", assertIs<PaykitRingSignInResult.Approved>(sut.await()).sessionSecret)

        assertTrue(sut.isApprovedFor(IDENTITY))
        assertTrue(relay.revoked.isEmpty())
    }

    @Test
    fun `an answer that arrives after a wipe is not saved`() = test {
        sut.begin(IDENTITY, ORIGIN)
        val waiting = async { sut.await() }
        signInStore.state = null

        relay.approve()
        advanceTimeBy(5.seconds)

        assertEquals(PaykitRingSignInResult.Cancelled, waiting.await())
        assertNull(signInStore.state)
    }

    @Test
    fun `a relay that can't be reached is asked again, a busy one not before its time`() = test {
        relay.approvalErrors += DispatchApprovalException.Unavailable()
        relay.approvalErrors += DispatchApprovalException.Server(429u, 30_000uL)
        relay.grantErrors += PubkyException.Transport("relay")
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        val waiting = async { sut.await() }

        advanceTimeBy(20.seconds)
        assertTrue(steps.accepted.isEmpty())
        advanceTimeBy(20.seconds)

        assertIs<PaykitRingSignInResult.Approved>(waiting.await())
    }

    @Test
    fun `an answer that can't be used ends the sign-in`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approvalErrors += DispatchApprovalException.InvalidMessage()
        assertEquals(PaykitRingSignInResult.Refused, sut.await())

        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        relay.grantErrors += PubkyException.AuthFailed("grant")
        assertEquals(PaykitRingSignInResult.Refused, sut.await())
        assertNull(signInStore.state)

        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        relay.grantErrors += PubkyException.Identity("client")
        assertEquals(PaykitRingSignInResult.Refused, sut.await())
        assertNull(signInStore.state)
    }

    @Test
    fun `an approval the relay still holds is deleted at the time it asks for`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()
        sut.install(IDENTITY)
        val retryAtMs = currentTime + 90_000
        relay.incomplete += DispatchApprovalReceipt(byteArrayOf(9), retryAtMs.toULong())

        val finishing = async { sut.finish() }
        advanceTimeBy(89.seconds)
        assertEquals(1, relay.receipts.size)
        assertNotNull(signInStore.state)
        advanceTimeBy(2.seconds)

        finishing.await()
        assertEquals(listOf("07", "09"), relay.receipts)
        assertNull(signInStore.state)
    }

    @Test
    fun `an approval the relay never deletes is left to expire there`() = test {
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()
        sut.install(IDENTITY)
        relay.isAcknowledgeFailing = true

        sut.finish()

        assertEquals(3, relay.receipts.size)
        assertNull(signInStore.state)
    }

    @Test
    fun `an approval newer than the installed app is kept until its own app is installed`() = test {
        enrollmentStore.state = PaykitEnrollmentState("00", "00", "00", appId = "0f", identity = IDENTITY)
        sut.begin(IDENTITY, ORIGIN)
        relay.approve()
        sut.await()

        sut.finish()

        assertTrue(sut.isApprovedFor(IDENTITY))
        assertTrue(relay.receipts.isEmpty())

        sut.install(IDENTITY)
        sut.finish()

        assertNull(signInStore.state)
        assertEquals(1, relay.receipts.size)
    }

    @Test
    fun `a sign-in still open is never forgotten as finished`() = test {
        sut.begin(IDENTITY, ORIGIN)

        sut.finish()

        assertNotNull(signInStore.state)
        assertTrue(relay.receipts.isEmpty())
    }

    @Test
    fun `a saved sign-in names none of its secrets in text`() = test {
        sut.begin(IDENTITY, ORIGIN)

        assertEquals("PaykitRingSignInState", signInStore.state.toString())
    }

    private fun signIn() = PaykitRingSignIn(
        scope = scope,
        steps = { approved -> steps.also { it.approved = approved } },
        relay = relay,
        signInStore = signInStore,
        enrollmentStore = enrollmentStore,
        clientId = CLIENT_ID,
        hasStore = { hasStore },
        clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testDispatcher.scheduler.currentTime)
        },
    )

    // What the process held is gone; the keychain, Paykit's store and the relay stay.
    private fun TestScope.restart() {
        runCurrent()
        relay.listening.clear()
        sut = signIn()
    }

    private fun parameters(link: String): Map<String, String> = URI(link).rawQuery.split('&').associate {
        it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
    }

    private fun Map<String, String>.error(code: String) =
        "${getValue("x-error")}&errorCode=${code.replace("/", "%2F")}&errorMessage=No"

    private class MemorySignInStore : PaykitRingSignInStateStore {
        var state: PaykitRingSignInState? = null
        var afterLoad: (() -> Unit)? = null
        var beforeSave: suspend (PaykitRingSignInState) -> Unit = {}
        var beforeDelete: suspend () -> Unit = {}

        // What [afterLoad] changes is seen from the next read on.
        override fun load() = state.also {
            val change = afterLoad
            afterLoad = null
            change?.invoke()
        }

        override suspend fun save(state: PaykitRingSignInState) {
            beforeSave(state)
            this.state = state
        }

        override suspend fun delete() {
            val hook = beforeDelete
            beforeDelete = {}
            hook()
            state = null
        }
    }

    private class MemoryEnrollmentStore : PaykitEnrollmentStateStore {
        var state: PaykitEnrollmentState? = null
        var isFailing = false

        override fun load() = state

        override suspend fun save(
            wipesBefore: Int,
            make: (PaykitEnrollmentState?) -> PaykitEnrollmentState?,
        ): PaykitEnrollmentState? = make(state)?.also {
            check(!isFailing) { "keychain" }
            state = it
        }

        override suspend fun delete() {
            state = null
        }
    }

    /** A relay that keeps the approval but hands the grant out once, to whoever listens. */
    private class FakeRelay : PaykitRingRelay {
        val listening = mutableSetOf<String>()
        val revoked = mutableListOf<String>()
        val receipts = mutableListOf<String>()
        val approvalErrors = ArrayDeque<DispatchApprovalException>()
        val grantErrors = ArrayDeque<PubkyException>()
        val incomplete = ArrayDeque<DispatchApprovalReceipt>()
        var isAcknowledgeFailing = false
        var beforeGrant: suspend () -> Unit = {}
        var afterGrant: suspend () -> Unit = {}
        var beforeCancel: suspend () -> Unit = {}
        var acknowledged = 0
        var approval: DispatchApproval? = null
        var grant: PubkyGrantSession? = null
        var requests = 0
            private set
        var beforeRevoke: suspend () -> Unit = {}
        private var sessions = 0

        fun approve(identity: String = IDENTITY) {
            sendApproval()
            sendGrant(identity)
        }

        fun sendApproval() {
            approval = DispatchApproval(CLAIM, DispatchApprovalReceipt(byteArrayOf(7), null))
        }

        fun sendGrant(identity: String = IDENTITY) {
            sessions++
            grant = PubkyGrantSession(
                sessionSecret = "session-$sessions",
                publicKey = identity,
                clientId = CLIENT_ID,
                capabilities = CAPABILITIES,
            )
        }

        override suspend fun startGrant(
            capabilities: String,
            clientId: String,
            clientSecretKey: String?,
            authSecret: ByteArray?,
        ): PubkyGrantAuthRequest {
            beforeGrant()
            val request = ++requests
            val secret = authSecret ?: ByteArray(32) { request.toByte() }
            listening += "request-$request"
            afterGrant()
            return PubkyGrantAuthRequest(
                requestId = "request-$request",
                authUrl = "pubkyauth://signin_grant?caps=$capabilities&secret=${secret.toHex()}",
                clientId = clientId,
                clientKey = ByteArray(32) { 3 },
                clientSecretKey = clientSecretKey ?: ByteArray(32) { 5 }.toHex(),
                authSecret = secret,
                capabilities = capabilities,
            )
        }

        override suspend fun awaitGrant(requestId: String): PubkyGrantSession {
            grantErrors.removeFirstOrNull()?.let { throw it }
            while (true) {
                if (requestId !in listening) throw PubkyException.Refused("cancelled")
                grant?.let {
                    grant = null
                    return it
                }
                delay(1.seconds)
            }
        }

        override suspend fun cancelGrant(requestId: String) {
            beforeCancel()
            listening -= requestId
        }

        override suspend fun revoke(sessionSecret: String, clientId: String) {
            beforeRevoke()
            revoked += sessionSecret
        }

        override fun approvalLink(grantUrl: String, signedRequest: ByteArray, dispatchOrigin: String) =
            "$grantUrl&request=${signedRequest.toHex()}"

        override suspend fun awaitApproval(approvalLink: String): DispatchApproval? {
            approvalErrors.removeFirstOrNull()?.let { throw it }
            return approval
        }

        override suspend fun acknowledge(
            approvalLink: String,
            receipt: DispatchApprovalReceipt,
        ): DispatchAcknowledgment {
            receipts += receipt.progress.toHex()
            if (isAcknowledgeFailing) throw DispatchApprovalException.Unavailable()
            incomplete.removeFirstOrNull()?.let {
                return DispatchAcknowledgment.Incomplete(it, DispatchApprovalException.Unavailable())
            }
            acknowledged++
            return DispatchAcknowledgment.Complete
        }
    }

    private class FakeSteps : PaykitEnrollmentSteps<String> {
        val appId = ByteArray(16) { 7 }
        val accepted = mutableListOf<String>()
        val completed = mutableListOf<String>()
        val closed = mutableListOf<String>()
        var begun = 0
        var prepared = 0
        var duringWrite: suspend (isWritten: () -> Boolean) -> Unit = {}
        var approved: PaykitEnrollmentState? = null
        var completedWith: String? = null
        var acceptError: WalletException? = null
        var onComplete: suspend () -> Unit = {}

        override suspend fun begin(reference: ByteArray): EnrollmentInfo {
            write()
            begun++
            return EnrollmentInfo(appId, CAPABILITIES)
        }

        override suspend fun prepare(
            reference: ByteArray,
            clientId: String,
            clientKey: ByteArray,
            capabilities: String,
            authSecret: ByteArray,
        ): EnrollmentRequest {
            assertEquals(CAPABILITIES, capabilities)
            write()
            prepared++
            return EnrollmentRequest(appId, ByteArray(32), byteArrayOf(1))
        }

        override suspend fun approveOwn(
            identitySecret: ByteArray,
            dispatchOrigin: String,
            signedRequest: ByteArray,
            clientId: String,
            clientKey: ByteArray,
            capabilities: String,
            authSecret: ByteArray,
        ): SelfEnrollmentApproval = error("Bitkit signed for a Ring identity")

        override suspend fun restoreOwnSigner(identitySecret: ByteArray, signerId: ByteArray): LocalSigner =
            error("Bitkit took over a Ring identity")

        override suspend fun surveyAccountStart(
            identitySecret: ByteArray,
            signerId: ByteArray,
            dispatchOrigin: String,
        ): AccountStart = error("Bitkit surveyed the account of a Ring identity")

        override suspend fun startAccountAgain(
            identitySecret: ByteArray,
            signerId: ByteArray?,
            dispatchOrigin: String,
            loss: AccountLoss?,
        ): LocalSigner = error("Bitkit started the account of a Ring identity again")

        override suspend fun accept(reference: ByteArray, identity: ByteArray, claim: ByteArray) {
            acceptError?.let { throw it }
            write()
            accepted += claim.toHex()
        }

        override suspend fun complete(reference: ByteArray): String {
            completed += reference.toHex()
            completedWith = approved?.ringSessionOf(IDENTITY)
            assertNull(approved?.ringSessionOf(OTHER_IDENTITY))
            onComplete()
            return "wallet"
        }

        override suspend fun close(wallet: String) {
            closed += wallet
        }

        // Paykit writes into its store in each of these.
        private suspend fun write() {
            var isWritten = false
            duringWrite { isWritten }
            isWritten = true
        }
    }
}
