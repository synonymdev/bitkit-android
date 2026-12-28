package to.bitkit.services.paykit

import com.synonym.bitkitcore.PubkyException
import com.synonym.bitkitcore.PubkyGrantSession
import com.synonym.paykit.DispatchAcknowledgment
import com.synonym.paykit.DispatchApproval
import com.synonym.paykit.DispatchApprovalException
import com.synonym.paykit.DispatchApprovalReceipt
import com.synonym.paykit.WalletException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import to.bitkit.data.keychain.Keychain
import to.bitkit.ext.fromHex
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.utils.Logger
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A sign-in that waits for Pubky Ring, kept in the keychain so it goes on after Android ended Bitkit while Ring was in
 * front. Everything but the identity is a secret, so its text names nothing.
 */
@Serializable
data class PaykitRingSignInState(
    val identity: String,
    val enrollment: PaykitEnrollmentState,
    val appId: String,
    val clientSecretKey: String,
    val capabilities: String,
    val approvalLink: String,
    val nonce: String,
    val expiresAtMs: Long,
    val claim: String? = null,
    val receipt: String? = null,
    val sessionSecret: String? = null,
    /** Whether it was begun for a pubky made in Bitkit, which stays signed in meanwhile. */
    val isOwn: Boolean = false,
) {
    override fun toString() = "PaykitRingSignInState"
}

/** The session Pubky Ring granted with Bitkit's app [appId]. */
class PaykitRingGrant(val sessionSecret: String, val appId: String)

interface PaykitRingSignInStateStore {
    fun load(): PaykitRingSignInState?
    suspend fun save(state: PaykitRingSignInState)
    suspend fun delete()
}

class KeychainPaykitRingSignInStateStore(
    private val keychain: Keychain,
    private val json: Json,
) : PaykitRingSignInStateStore {
    companion object {
        private const val TAG = "KeychainPaykitRingSignInStateStore"
    }

    // The parser's error quotes what it read, so it goes nowhere. An unreadable sign-in counts as none: a new one
    // replaces it.
    override fun load(): PaykitRingSignInState? = keychain.loadString(Keychain.Key.PAYKIT_RING_SIGN_IN.name)?.let {
        runCatching { json.decodeFromString<PaykitRingSignInState>(it) }
            .onFailure { Logger.warn("Failed to parse the saved Ring sign-in", context = TAG) }
            .getOrNull()
    }

    override suspend fun save(state: PaykitRingSignInState) =
        keychain.upsertString(Keychain.Key.PAYKIT_RING_SIGN_IN.name, json.encodeToString(state))

    override suspend fun delete() = keychain.delete(Keychain.Key.PAYKIT_RING_SIGN_IN.name)
}

sealed interface PaykitRingSignInResult {
    /** Ring approved: [sessionSecret] is the identity's homeserver session, and its Paykit app can be installed. */
    class Approved(val sessionSecret: String) : PaykitRingSignInResult

    data object Cancelled : PaykitRingSignInResult
    data object Refused : PaykitRingSignInResult
    data object TimedOut : PaykitRingSignInResult
}

/**
 * Signs in with an identity Pubky Ring manages. One link asks Ring for a homeserver session and for the approval of
 * Bitkit's Paykit app, which Bitkit then installs. Bitkit never signs for such an identity.
 *
 * The relay decides, not the link Ring returns with: Android may end Bitkit meanwhile, and Ring may return nothing. So
 * each step is saved before the next one, and [await] goes on from there.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class PaykitRingSignIn<W>(
    private val scope: CoroutineScope,
    private val steps: (approved: PaykitEnrollmentState?) -> PaykitEnrollmentSteps<W>,
    private val relay: PaykitRingRelay,
    private val signInStore: PaykitRingSignInStateStore,
    private val enrollmentStore: PaykitEnrollmentStateStore,
    private val clientId: String,
    private val hasStore: () -> Boolean,
    private val clock: Clock = Clock.System,
) {
    companion object {
        private const val TAG = "PaykitRingSignIn"
        private const val REFERENCE_BYTES = 16
        private const val ACKNOWLEDGE_ATTEMPTS = 3

        /** How long Ring tries to deliver an approval that a server didn't take. */
        private val LIFETIME = 1.hours

        /** How long the relay keeps a message. */
        private val RELAY_LIFETIME = 5.minutes
        private val RETRY_DELAY = 2.seconds
    }

    private class Wait(val nonce: String, val expiresAtMs: Long, val result: PaykitRingSignInResult? = null)

    // What Bitkit Core listens with for the grant of the sign-in with [nonce].
    private class GrantRequest(val nonce: String, val id: String)

    private class Ended(val state: PaykitRingSignInState, val grantRequest: GrantRequest?)

    // Held for every change of the saved sign-in, of its enrollment in Paykit's store and of [grantRequest], so nothing
    // is written for one that ended, and a [cancel] returns only once nothing is being written.
    private val mutex = Mutex()
    private val wait = MutableStateFlow<Wait?>(null)

    // Counts the calls of [cancel] and the requests begun, so one still being made at the next is not saved after it.
    private var cancels = 0
    private var grantRequest: GrantRequest? = null

    /**
     * The link to open Ring with, or null when Ring has approved [identity] already or the sign-in was cancelled
     * meanwhile. A sign-in still open for it asks with the same link again, so Ring never approves it twice; one of
     * another identity ends. With [isOwn] it only brings the app of a pubky made in Bitkit back, so without that
     * one's own sign-in it is over.
     */
    suspend fun begin(identity: String, dispatchOrigin: String, isOwn: Boolean = false): String? {
        requireNotNull(PubkyPublicKeyFormat.toBytes(identity)) { "Invalid Pubky public key" }
        signInStore.load()?.takeIf { it.isOpenFor(identity) }?.let { return it.ringLink() }
        val cancelled = endSaved()
        val reference = PaykitEnrollmentState.secureRandom(REFERENCE_BYTES)
        val info = unlessCancelled(cancelled) { paykit { steps(null).begin(reference) } } ?: return null
        // The relay hands a grant out once, and Bitkit Core listens from the start. Nobody has the link yet, so it
        // stops here and listens again once Ring has answered and what it receives can be saved. Whole once started, as
        // the user may leave meanwhile, and then nothing is saved.
        val grant = withContext(NonCancellable) {
            relay.startGrant(info.capabilities, clientId, clientSecretKey = null, authSecret = null)
                .also { relay.cancelGrant(it.requestId) }
        }
        currentCoroutineContext().ensureActive()
        val request = unlessCancelled(cancelled) {
            paykit { steps(null).prepare(reference, clientId, grant.clientKey, grant.capabilities, grant.authSecret) }
        } ?: return null
        val state = PaykitRingSignInState(
            identity = identity,
            enrollment = PaykitEnrollmentState(
                reference = reference.toHex(),
                clientKey = grant.clientKey.toHex(),
                authSecret = grant.authSecret.toHex(),
                scopes = PaykitEnrollmentState.SCOPES,
                identity = identity,
            ),
            appId = info.appId.toHex(),
            clientSecretKey = grant.clientSecretKey,
            capabilities = grant.capabilities,
            approvalLink = relay.approvalLink(grant.authUrl, request.signedRequest, dispatchOrigin),
            nonce = UUID.randomUUID().toString(),
            expiresAtMs = clock.nowMs() + LIFETIME.inWholeMilliseconds,
            isOwn = isOwn,
        )
        return unlessCancelled(cancelled) {
            signInStore.save(state)
            state.ringLink()
        }
    }

    // Null when [cancel] was called or another request begun since [cancelled] was read. Whole once started, so a
    // caller that stops never leaves [block] writing after a wipe.
    private suspend fun <T> unlessCancelled(cancelled: Int, block: suspend () -> T): T? = mutex.withLock {
        if (cancels == cancelled) withContext(NonCancellable) { block() } else null
    }

    /** Waits until Ring has approved the open sign-in or it ended. A wait that is cancelled leaves it open. */
    suspend fun await(): PaykitRingSignInResult {
        val state = mutex.withLock {
            signInStore.load()?.also { saved -> wait.update { Wait(saved.nonce, saved.expiresAtMs) } }
        } ?: return PaykitRingSignInResult.Cancelled
        state.sessionSecret?.let {
            if (hasStore()) return PaykitRingSignInResult.Approved(it)
            // The app Ring approved went with the store, so there is nothing to install.
            end(state.nonce, PaykitRingSignInResult.Refused, endsApproved = true)
            return PaykitRingSignInResult.Refused
        }
        val result = merge(ending(state.nonce), flow { emit(receive(state)) }).first()
        if (result !is PaykitRingSignInResult.Approved) {
            end(state.nonce, result)
            // Ring's grant may have been saved just as the time ran out.
            signInStore.load()?.takeIf { it.nonce == state.nonce }?.sessionSecret
                ?.let { return PaykitRingSignInResult.Approved(it) }
        }
        return result
    }

    /** Applies a link Ring returned with to the sign-in it belongs to. One of any other sign-in is ignored. */
    suspend fun onReturn(link: String) {
        val state = signInStore.load()?.takeIf { it.sessionSecret == null } ?: return
        when (PaykitRingReturn.parse(link, state.nonce)) {
            null, PaykitRingReturn.OPEN -> Unit
            PaykitRingReturn.CANCELLED -> end(state.nonce, PaykitRingSignInResult.Cancelled)
            PaykitRingReturn.REFUSED, PaykitRingReturn.LABEL_TAKEN ->
                end(state.nonce, PaykitRingSignInResult.Refused)
            PaykitRingReturn.SENT, PaykitRingReturn.UNCONFIRMED -> {
                val sentUntilMs = clock.nowMs() + RELAY_LIFETIME.inWholeMilliseconds
                change(state) { saved ->
                    saved.copy(expiresAtMs = minOf(saved.expiresAtMs, sentUntilMs))
                        .also { sent -> wait.update { Wait(sent.nonce, sent.expiresAtMs) } }
                }
            }
        }
    }

    /** Ends the open sign-in, as when the user leaves it, and revokes what Ring granted for it. */
    suspend fun cancel() {
        endSaved()
    }

    /** Ends the sign-in that asked Ring for the app [appId], if it is still saved. One for another app goes on. */
    suspend fun cancelApp(appId: String) {
        val ended = mutex.withLock {
            signInStore.load()?.takeIf { it.appId == appId }?.let { forget(it, PaykitRingSignInResult.Cancelled) }
        }
        ended?.let { release(it) }
    }

    // The new count of [cancels] and the end are one step, so nothing is saved between them.
    private suspend fun endSaved(): Int {
        val (cancelled, ended) = mutex.withLock {
            ++cancels to signInStore.load()?.let { forget(it, PaykitRingSignInResult.Cancelled) }
        }
        ended?.let { release(it) }
        return cancelled
    }

    /** The identity of the sign-in that is saved, open or approved. */
    fun identity(): String? = signInStore.load()?.identity

    /** Whether the sign-in that is saved was begun for a pubky made in Bitkit, see [begin]. */
    fun isOwn(): Boolean = signInStore.load()?.isOwn == true

    /** Whether the sign-in of [identity] is still open or approved, so [begin] goes on with it. */
    fun isOpenFor(identity: String): Boolean = signInStore.load()?.isOpenFor(identity) == true

    /** The link of the sign-in of [identity] that still waits for Ring, to open it with again. */
    fun openLink(identity: String): String? = signInStore.load()?.takeIf { it.isOpenFor(identity) }?.ringLink()

    /** What Ring granted [identity] with the approval that is saved, until [finish] forgets it. */
    fun grant(identity: String): PaykitRingGrant? = signInStore.load()?.takeIf { it.isFor(identity) }
        ?.let { state -> state.sessionSecret?.let { PaykitRingGrant(it, state.appId) } }

    /** Whether Ring has approved [identity], so its app can be installed, unless that is [installedAppId] already. */
    fun isApprovedFor(identity: String, installedAppId: String? = null): Boolean =
        grant(identity)?.let { it.appId != installedAppId } == true

    /**
     * Installs the Paykit app Ring approved for [identity] and opens its wallet, or null when Ring approved none. When
     * Paykit's store no longer has that app, or is found unreadable, the sign-in ends, so the next one asks Ring anew.
     */
    suspend fun install(identity: String): W? {
        val state = signInStore.load()?.takeIf { it.isFor(identity) } ?: return null
        val approved = state.enrollment.withRingSession(state.sessionSecret ?: return null)
            .after(enrollmentStore.load())
        // Not through [paykit]: a cancel there would leave the wallet open with nobody holding it.
        return try {
            steps(approved).install(approved, state.appId.fromHex(), installing(state.nonce))
        } catch (error: WalletException) {
            if (error.endsApproval()) {
                end(state.nonce, PaykitRingSignInResult.Refused, endsApproved = true)
            }
            throw error
        }
    }

    private fun WalletException.endsApproval() =
        this is WalletException.EnrollmentUnavailable || PaykitStoreReplacement.isUnreadable(this)

    // Takes the installed app only while its sign-in goes on: the session of one that ended meanwhile is revoked.
    private fun installing(nonce: String) = object : PaykitEnrollmentStateStore by enrollmentStore {
        override suspend fun save(state: PaykitEnrollmentState) = mutex.withLock {
            check(signInStore.load()?.nonce == nonce) { "The Ring sign-in ended" }
            enrollmentStore.save(state)
        }
    }

    /**
     * Forgets an installed sign-in after deleting its approval from the relay. The relay drops it by itself after some
     * minutes, so one it doesn't delete is left to that. An approval newer than the installed app stays: that one is
     * still to be installed.
     */
    suspend fun finish() {
        val installedAppId = enrollmentStore.load()?.appId
        val state = signInStore.load()?.takeIf { it.sessionSecret != null && it.appId == installedAppId } ?: return
        var receipt = state.receipt()
        for (attempt in 1..ACKNOWLEDGE_ATTEMPTS) {
            val result = runSuspendCatching { paykit { relay.acknowledge(state.approvalLink, receipt) } }
                .onFailure { Logger.warn("Failed to delete a Ring approval from the relay", it, context = TAG) }
                .getOrNull()
            if (result is DispatchAcknowledgment.Complete) break
            if (result is DispatchAcknowledgment.Incomplete) receipt = result.receipt
            if (attempt < ACKNOWLEDGE_ATTEMPTS) delay(receipt.retryDelay())
        }
        mutex.withLock { if (signInStore.load()?.nonce == state.nonce) signInStore.delete() }
    }

    /**
     * Ends the session Ring granted the installed app, here and on the server, as when its identity signs out. The app
     * stays approved, so the identity signs in again without asking Ring.
     */
    suspend fun endSession() {
        enrollmentStore.load()?.let { endSession(it) }
    }

    /** Ends it only for the app of [enrollment]. One installed since keeps the session it has. */
    suspend fun endSession(enrollment: PaykitEnrollmentState) {
        val session = enrollment.ringSession ?: return
        mutex.withLock {
            enrollmentStore.update { state ->
                state.takeIf { it.reference == enrollment.reference && it.ringSession == session }?.withoutRingSession()
            }
        } ?: return
        revoke(session)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun ending(nonce: String): Flow<PaykitRingSignInResult> = wait.mapLatest {
        // A later sign-in took over, so this one was cancelled.
        if (it?.nonce != nonce) return@mapLatest PaykitRingSignInResult.Cancelled
        it.result ?: run {
            delay((it.expiresAtMs - clock.nowMs()).milliseconds)
            PaykitRingSignInResult.TimedOut
        }
    }

    private suspend fun receive(state: PaykitRingSignInState): PaykitRingSignInResult =
        runSuspendCatching { receiveBoth(state) }.getOrElse {
            when (it) {
                is PubkyException.Refused -> PaykitRingSignInResult.Cancelled
                is PubkyException.AuthFailed, is PubkyException.Identity, is DispatchApprovalException,
                is WalletException.ApprovalRefused, is WalletException.EnrollmentConflict,
                is WalletException.EnrollmentUnavailable, is WalletException.InvalidInput,
                -> PaykitRingSignInResult.Refused

                // As in [install]: the next sign-in gets the app another store.
                is WalletException.Storage if PaykitStoreReplacement.isUnreadable(it) -> PaykitRingSignInResult.Refused
                else -> throw it
            }
        }

    // Ring sends the approval first, and it can be read again, so only then the grant is taken, which can't.
    private suspend fun receiveBoth(open: PaykitRingSignInState): PaykitRingSignInResult {
        val state = if (open.claim != null) open else saveApproval(open) ?: return PaykitRingSignInResult.Cancelled
        val claim = checkNotNull(state.claim).fromHex()
        val identity = checkNotNull(PubkyPublicKeyFormat.toBytes(state.identity))
        mutex.withLock {
            if (signInStore.load()?.nonce != state.nonce) return PaykitRingSignInResult.Cancelled
            withContext(NonCancellable) {
                paykit { steps(null).accept(state.enrollment.reference.fromHex(), identity, claim) }
            }
        }
        val session = awaitGrant(state) ?: return PaykitRingSignInResult.Cancelled
        // Ring gives the grant once, so it is saved also when the user just left.
        return withContext(NonCancellable) { saveGrant(state, session) }
    }

    // One that isn't saved is revoked and its sign-in ends, so the next one asks Ring anew.
    private suspend fun saveGrant(state: PaykitRingSignInState, session: PubkyGrantSession): PaykitRingSignInResult {
        val result = runSuspendCatching {
            when {
                !PubkyPublicKeyFormat.matches(session.publicKey, state.identity) -> PaykitRingSignInResult.Refused
                change(state) { it.copy(sessionSecret = session.sessionSecret) } == null ->
                    PaykitRingSignInResult.Cancelled

                else -> PaykitRingSignInResult.Approved(session.sessionSecret)
            }
        }.getOrElse {
            Logger.warn("Failed to save Ring's grant", it, context = TAG)
            PaykitRingSignInResult.Refused
        }
        if (result !is PaykitRingSignInResult.Approved) {
            revoke(session.sessionSecret)
            end(state.nonce, result)
        }
        return result
    }

    private suspend fun saveApproval(state: PaykitRingSignInState): PaykitRingSignInState? {
        val approval = awaitApproval(state.approvalLink)
        return change(state) { it.copy(claim = approval.claim.toHex(), receipt = approval.receipt.progress.toHex()) }
    }

    private suspend fun awaitApproval(approvalLink: String): DispatchApproval {
        while (true) {
            val pause = runSuspendCatching { paykit { relay.awaitApproval(approvalLink) } }.fold(
                onSuccess = { if (it != null) return it else RETRY_DELAY },
                onFailure = {
                    when (it) {
                        is DispatchApprovalException.Unavailable -> RETRY_DELAY
                        is DispatchApprovalException.Server -> it.retryAfterMs?.toLong()?.milliseconds ?: RETRY_DELAY
                        else -> throw it
                    }
                },
            )
            delay(pause)
        }
    }

    // A request that is still open or already answered in this process is returned as it is, so nothing is lost when a
    // wait was cancelled between the grant and its save. Any other failure ends the request. Null when the sign-in
    // ended.
    private suspend fun awaitGrant(state: PaykitRingSignInState): PubkyGrantSession? {
        while (true) {
            runSuspendCatching { startGrantRequest(state)?.let { relay.awaitGrant(it) } }
                .onSuccess { return it }
                .onFailure {
                    if (it !is PubkyException.Transport) {
                        mutex.withLock { takeGrantRequest(state.nonce) }?.let { request -> stopListening(request.id) }
                        throw it
                    }
                }
            delay(RETRY_DELAY)
        }
    }

    // Whole once started, so a wait that is cancelled never leaves a request open that nothing here knows. Null when
    // the sign-in ended or was approved meanwhile, and then the request ends here.
    private suspend fun startGrantRequest(state: PaykitRingSignInState): String? = withContext(NonCancellable) {
        val authSecret = state.enrollment.authSecret.fromHex()
        val id = relay.startGrant(state.capabilities, clientId, state.clientSecretKey, authSecret).requestId
        val isWaiting = mutex.withLock {
            (signInStore.load()?.takeIf { it.nonce == state.nonce && it.sessionSecret == null } != null)
                .also { if (it) grantRequest = GrantRequest(state.nonce, id) }
        }
        if (!isWaiting) stopListening(id)
        id.takeIf { isWaiting }
    }

    // Called with [mutex] held.
    private fun takeGrantRequest(nonce: String): GrantRequest? =
        grantRequest?.takeIf { it.nonce == nonce }?.also { grantRequest = null }

    // Asks a server, so nobody waits for it.
    private fun stopListening(requestId: String) {
        scope.launch {
            runSuspendCatching { relay.cancelGrant(requestId) }
                .onFailure { Logger.warn("Failed to stop waiting for Ring's grant", it, context = TAG) }
        }
    }

    private suspend fun change(
        state: PaykitRingSignInState,
        block: (PaykitRingSignInState) -> PaykitRingSignInState,
    ): PaykitRingSignInState? = mutex.withLock {
        signInStore.load()?.takeIf { it.nonce == state.nonce }?.let(block)?.also { signInStore.save(it) }
    }

    // An answer that comes as Ring's approval is saved leaves that alone; only [cancel] ends an approved sign-in.
    private suspend fun end(nonce: String, result: PaykitRingSignInResult, endsApproved: Boolean = false) {
        val ended = mutex.withLock {
            signInStore.load()
                ?.takeIf { it.nonce == nonce && (endsApproved || it.sessionSecret == null) }
                ?.let { forget(it, result) }
        }
        ended?.let { release(it) }
    }

    // Called with [mutex] held. Whole once started, so a caller that stops still releases what the sign-in held.
    private suspend fun forget(state: PaykitRingSignInState, result: PaykitRingSignInResult): Ended {
        wait.update { Wait(state.nonce, state.expiresAtMs, result) }
        withContext(NonCancellable) { signInStore.delete() }
        return Ended(state, takeGrantRequest(state.nonce))
    }

    private fun release(ended: Ended) {
        ended.grantRequest?.let { stopListening(it.id) }
        val state = ended.state
        // An app that is installed goes on writing with its session.
        val unusedSession = state.sessionSecret
            ?.takeIf { enrollmentStore.load()?.ringSessionOf(state.identity) != it }
            ?: return
        revoke(unusedSession)
    }

    /** Ends a session Ring granted on the server. It asks one, so nobody waits for it. */
    fun revoke(sessionSecret: String) {
        scope.launch {
            runSuspendCatching { relay.revoke(sessionSecret, clientId) }
                .onFailure { Logger.warn("Failed to revoke a session Ring granted", it, context = TAG) }
        }
    }

    private suspend fun <T> paykit(block: suspend () -> T): T = runPaykitCall(scope, block)

    private fun PaykitRingSignInState.isFor(publicKey: String) = PubkyPublicKeyFormat.matches(identity, publicKey)

    private fun PaykitRingSignInState.isOpenFor(publicKey: String) =
        isFor(publicKey) && (sessionSecret != null || expiresAtMs > clock.nowMs())

    private fun PaykitRingSignInState.ringLink() =
        if (sessionSecret == null) paykitRingLink(approvalLink, identity, nonce) else null

    private fun PaykitRingSignInState.receipt() =
        DispatchApprovalReceipt(progress = receipt.orEmpty().fromHex(), retryAtMs = null)

    private fun DispatchApprovalReceipt.retryDelay(): Duration =
        ((retryAtMs?.toLong() ?: 0L) - clock.nowMs()).milliseconds.coerceIn(RETRY_DELAY, RELAY_LIFETIME)
}
