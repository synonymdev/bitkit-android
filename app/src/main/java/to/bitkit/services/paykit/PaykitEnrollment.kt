package to.bitkit.services.paykit

import com.synonym.paykit.AccountLoss
import com.synonym.paykit.AccountStart
import com.synonym.paykit.EnrollmentInfo
import com.synonym.paykit.EnrollmentRequest
import com.synonym.paykit.LocalSigner
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.SelfEnrollmentApproval
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletEnrollment
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletHost
import com.synonym.paykit.WalletScopes
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.ext.fromHex
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.ext.withWipeLock
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.security.SecureRandom

/**
 * What self-enrollment keeps across a kill: the reference and the auth values every retry must repeat, and, once
 * installed, the App ID. It lives in the keychain, sealed by a Keystore key that never leaves this device, so it is the
 * marker naming this installation's App ID: a store copied to another device, or restored, finds no marker and enrolls
 * anew. It names the identity it enrolls, so it is never used for another one. [ringSession] is the homeserver session
 * Pubky Ring granted the app it approved, null for one approved with the identity's key and once a sign-out ended it. A
 * Ring-approved app without one writes through the identity's own session. [removedAppId] is
 * the App ID whose approval was taken back: that app never opens again, and Ring, or for an identity made in Bitkit its
 * own key, approves a new one. The next app's marker still names it, as the store holds what it left.
 */
@Serializable
class PaykitEnrollmentState(
    val reference: String,
    val clientKey: String,
    val authSecret: String,
    val appId: String? = null,
    val scopes: String? = null,
    val identity: String? = null,
    val ringSession: String? = null,
    /** Restored from a backup, and the feed not read since: only that read tells whether the app was removed. */
    val isRestoredUnread: Boolean = false,
    /**
     * Restored from a backup, which doesn't bring back the signer of an identity created in Bitkit: the ID the wallet
     * backup had of it then. One it has later can be of another device, which signs since.
     */
    val missingSignerId: String? = null,
    val removedAppId: String? = null,
    /** Enrolled, and the feed not read whole since: until then the new store doesn't know whom the user blocked. */
    val isEnrolledUnread: Boolean = false,
    /** Enrolled, and not told yet what the identity's earlier apps paid. */
    val isUnreconciled: Boolean = false,
    /** Whether Pubky Ring approved the app, which stays so when its session ends. */
    val isRingApproved: Boolean = ringSession != null,
    /** The name the app's store goes aside under, as Paykit can't open it, until another one takes its place. */
    val refusedStore: String? = null,
    /** The store took the place of one Paykit couldn't open, and hasn't opened again itself since. */
    val isReplacement: Boolean = false,
    /** Paykit answered that another installation signs for the identity, and this one hasn't since. */
    val isSignedElsewhere: Boolean = false,
    /** Pubky Ring ended Bitkit's sign-in while no app was installed. It counts as a removal until Ring approves one. */
    val isSignInRevoked: Boolean = false,
    /** Pubky Ring ended the sign-in of [removedAppId], which the identity may still list: what it sent can be paid. */
    val isRemovalUnconfirmed: Boolean = false,
    /**
     * The homeserver refused Bitkit's session of an identity made in Bitkit that Pubky Ring manages. Until Bitkit has a
     * new one, only Ring's approval lets the identity's own key sign in, for as long as Ring manages it. The store
     * keeps it whatever else of the enrollment is saved, see [withSessionOf].
     */
    val isSessionRefused: Boolean = false,
) {
    companion object {
        /** The scopes [bitkitWalletScopes] asks for; a marker naming others or none is from an older enrollment. */
        const val SCOPES = "pay,request,allowance,allowanceExecute,contacts,manageContacts,recovery"
        private const val REFERENCE_BYTES = 16
        private const val AUTH_BYTES = 32

        fun fresh(identity: String, random: (Int) -> ByteArray = ::secureRandom) = PaykitEnrollmentState(
            reference = random(REFERENCE_BYTES).toHex(),
            clientKey = random(AUTH_BYTES).toHex(),
            authSecret = random(AUTH_BYTES).toHex(),
            scopes = SCOPES,
            identity = identity,
        )

        fun secureRandom(size: Int): ByteArray = ByteArray(size).also { SecureRandom().nextBytes(it) }
    }

    fun installed(appId: ByteArray) =
        changed(appId = appId.toHex(), isEnrolledUnread = true, isUnreconciled = true, isSignedElsewhere = false)

    fun reconciled() = changed(isUnreconciled = false)

    fun restored(appId: ByteArray, missingSignerId: ByteArray?) =
        changed(appId = appId.toHex(), isRestoredUnread = true, missingSignerId = missingSignerId?.toHex())

    /** As [earlier] was before a restore that failed, which left the app and its store as they were. */
    fun notRestored(earlier: PaykitEnrollmentState) =
        changed(isRestoredUnread = earlier.isRestoredUnread, missingSignerId = earlier.missingSignerId)

    fun read() = changed(isRestoredUnread = false, isEnrolledUnread = false)

    fun withMissingSigner(signerId: ByteArray?) = changed(missingSignerId = signerId?.toHex())

    /** This installation signs for the identity by now, so the app is its own, whoever approved it. */
    fun withSigner() = changed(missingSignerId = null, isRingApproved = false, isSignedElsewhere = false)

    fun withRingSession(sessionSecret: String) = changed(ringSession = sessionSecret, isRingApproved = true)

    fun withoutRingSession() = changed(ringSession = null)

    fun removed() = changed(removedAppId = appId, isReplacement = false, isRemovalUnconfirmed = false)

    /**
     * Ring ended every sign-in of Bitkit, so the app is over with them, if there is one. A store of it that still goes
     * aside does so before the next app is enrolled.
     */
    fun revoked() = when (appId) {
        null -> changed(isSignInRevoked = true)
        else -> removed().changed(isRemovalUnconfirmed = true)
    }.withoutRingSession()

    fun signedElsewhere() = changed(isSignedElsewhere = true)

    /** With who signs, as the refusal counts only while Ring manages the identity. */
    fun sessionRefused() = changed(isSignedElsewhere = true, isSessionRefused = true)

    fun withSession() = changed(isSessionRefused = false)

    /** This enrollment with what [current], the one that is saved by now, says of the session of their identity. */
    fun withSessionOf(current: PaykitEnrollmentState?): PaykitEnrollmentState {
        val refused = current?.takeIf { it.isSessionRefused && identity?.let(it::isFor) == true }
        return changed(
            isSignedElsewhere = isSignedElsewhere || refused?.isSignedElsewhere == true,
            isSessionRefused = refused != null,
        )
    }

    fun refused(storeName: String) = changed(refusedStore = storeName)

    /** When the app turns out removed, it ends as an installed one, so what Bitkit keeps beside the store stays. */
    fun replaced() = changed(refusedStore = null, isReplacement = true, isRestoredUnread = false)

    fun openedAgain() = changed(isReplacement = false)

    /**
     * This enrollment in the store of [earlier], which may hold what a removed app left. One given up with a store
     * Paykit couldn't open left nothing there, and the identity still lists it. That Ring manages the identity stays
     * known.
     */
    fun after(earlier: PaykitEnrollmentState?) = changed(
        removedAppId = earlier?.removedAppId?.takeUnless { earlier.isReplacement },
        isReplacement = earlier?.isReplacement == true,
        isSignedElsewhere = earlier != null &&
            (earlier.isRingApproved || earlier.isSignedElsewhere || earlier.isSignInRevoked),
        isRemovalUnconfirmed = earlier?.isRemovalUnconfirmed == true,
    )

    private fun changed(
        appId: String? = this.appId,
        ringSession: String? = this.ringSession,
        isRestoredUnread: Boolean = this.isRestoredUnread,
        missingSignerId: String? = this.missingSignerId,
        removedAppId: String? = this.removedAppId,
        isEnrolledUnread: Boolean = this.isEnrolledUnread,
        isUnreconciled: Boolean = this.isUnreconciled,
        isRingApproved: Boolean = this.isRingApproved,
        refusedStore: String? = this.refusedStore,
        isReplacement: Boolean = this.isReplacement,
        isSignedElsewhere: Boolean = this.isSignedElsewhere,
        isSignInRevoked: Boolean = this.isSignInRevoked,
        isRemovalUnconfirmed: Boolean = this.isRemovalUnconfirmed,
        isSessionRefused: Boolean = this.isSessionRefused,
    ) = PaykitEnrollmentState(
        reference,
        clientKey,
        authSecret,
        appId,
        scopes,
        identity,
        ringSession,
        isRestoredUnread,
        missingSignerId,
        removedAppId,
        isEnrolledUnread,
        isUnreconciled,
        isRingApproved,
        refusedStore,
        isReplacement,
        isSignedElsewhere,
        isSignInRevoked,
        isRemovalUnconfirmed,
        isSessionRefused,
    )

    val isRemoved: Boolean get() = isSignInRevoked || appId != null && removedAppId == appId

    /** Whether no app came of this enrollment yet, and none went before it whose records the store still has. */
    val isFirst: Boolean get() = appId == null && removedAppId == null && !isReplacement

    /** Whether Pubky Ring, or another installation, signs for the identity rather than this one. */
    val isManagedByRing: Boolean get() = isRemoved || hasOtherSigner

    /** As [isManagedByRing], but not for a removed app alone: Bitkit enrolls another one where it signs itself. */
    val hasOtherSigner: Boolean get() = isRingApproved || isSignedElsewhere

    fun isFor(publicKey: String): Boolean = identity != null && PubkyPublicKeyFormat.matches(identity, publicKey)

    /**
     * Whether Ring approved this one after [earlier] was read: another app, or the same with a new session. An app
     * Bitkit enrolled itself, or a session that ended, is no approval.
     */
    fun isApprovedSince(earlier: PaykitEnrollmentState): Boolean = isRingApproved &&
        (appId != earlier.appId || ringSession != null && ringSession != earlier.ringSession)

    /** The session Ring granted for [publicKey], or null: it is never used for another identity. */
    fun ringSessionOf(publicKey: String): String? = ringSession?.takeIf { isFor(publicKey) }
}

/** Every save goes by what is stored by then, as others can change that while a caller waits for something. */
interface PaykitEnrollmentStateStore {
    fun load(): PaykitEnrollmentState?
    suspend fun delete()

    /** How many wipes of the wallet began until now, see [save]. */
    val wipes: Int get() = 0

    /**
     * Saves what [make] makes of the enrollment as it is by now, null for none, and returns it. Saves nothing and
     * returns null where [make] does, and once a wipe began after the caller read [wipesBefore].
     */
    suspend fun save(
        wipesBefore: Int = wipes,
        make: (PaykitEnrollmentState?) -> PaykitEnrollmentState?,
    ): PaykitEnrollmentState?

    /** As [save], but saves nothing without an enrollment. */
    suspend fun update(
        wipesBefore: Int = wipes,
        change: (PaykitEnrollmentState) -> PaykitEnrollmentState?,
    ): PaykitEnrollmentState? = save(wipesBefore) { it?.let(change) }

    /** Saves what [keep] makes of the enrollment read now, or deletes it for null. */
    suspend fun deleteUnless(keep: (PaykitEnrollmentState) -> PaykitEnrollmentState?) {
        update(change = keep) ?: delete()
    }

    /**
     * Deletes the enrollment, or saves what [keep] makes of it. One of [identity], the signed-in one, first leaves who
     * signs for it and a refused session in the [PaykitRingNote]. It stays where that can't be saved.
     */
    suspend fun drop(identity: String, keep: (PaykitEnrollmentState) -> PaykitEnrollmentState? = { null }) =
        deleteUnless(keep)

    /** This installation signs for [identity] by now, so no [PaykitRingNote] says otherwise any more. */
    suspend fun forgetOtherSigner(identity: String, wipesBefore: Int = wipes) = Unit

    /** Whether another installation is known to sign for [identity], also where nothing is enrolled for it. */
    fun hasOtherSigner(identity: String): Boolean = false
}

/**
 * Saves what [change] makes of [enrollment] as it is by now, and returns it. Fails once its app was removed, or Ring
 * ended its sign-in, which the caller doesn't know of: it would go on with that app. The next one has an enrollment of
 * its own. Whether the homeserver refused the session stays as it is.
 */
suspend fun PaykitEnrollmentStateStore.change(
    enrollment: PaykitEnrollmentState,
    change: (PaykitEnrollmentState) -> PaykitEnrollmentState,
): PaykitEnrollmentState = checkNotNull(
    update { saved ->
        saved.takeIf { it.reference == enrollment.reference && it.isRemoved == enrollment.isRemoved }
            ?.let { change(it).withSessionOf(saved) }
    }
) { "The Paykit app was removed meanwhile" }

/**
 * Saves the new enrollment that [make] makes after the one stored by now, and returns it. Whether the homeserver
 * refused the session stays as it is, as that is the identity's.
 */
suspend fun PaykitEnrollmentStateStore.saveNew(
    make: (earlier: PaykitEnrollmentState?) -> PaykitEnrollmentState,
): PaykitEnrollmentState = checkNotNull(save { make(it).withSessionOf(it) }) { "The wallet was wiped meanwhile" }

/**
 * The enrollment of [identity]. One naming another identity, signed in here before, or none is deleted, so [identity]
 * never opens that App ID or its store.
 */
suspend fun PaykitEnrollmentStateStore.loadFor(identity: String): PaykitEnrollmentState? {
    val state = load() ?: return null
    if (state.isFor(identity)) return state
    delete()
    return null
}

class KeychainPaykitEnrollmentStateStore(
    private val keychain: Keychain,
    private val json: Json,
) : PaykitEnrollmentStateStore {
    companion object {
        private const val TAG = "KeychainPaykitEnrollmentStateStore"

        // One for all, as every caller makes its own store.
        private val saving = Mutex()

        /** The [wipes] of every store. */
        @Volatile
        var wipesBegun = 0
            private set

        /** Waits for a save under way. What began before this one saves nothing by its count of [wipes] any more. */
        suspend fun beginWipe() = saving.withWipeLock { wipesBegun += 1 }
    }

    override val wipes: Int get() = wipesBegun

    override fun load(): PaykitEnrollmentState? = keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)
        ?.let { json.decodeFromString<PaykitEnrollmentState>(it) }

    override suspend fun save(
        wipesBefore: Int,
        make: (PaykitEnrollmentState?) -> PaykitEnrollmentState?,
    ): PaykitEnrollmentState? = saving.withLock {
        if (wipes != wipesBefore) null else make(load())?.also { write(it) }
    }

    override suspend fun deleteUnless(keep: (PaykitEnrollmentState) -> PaykitEnrollmentState?) = saving.withLock {
        load()?.let(keep)?.let { write(it) } ?: delete()
    }

    override suspend fun drop(identity: String, keep: (PaykitEnrollmentState) -> PaykitEnrollmentState?) =
        saving.withLock {
            val state = load()
            val kept = state?.let(keep)
            if (kept != null) return@withLock write(kept)
            if (state != null && state.isFor(identity) && (state.isSignedElsewhere || state.isSessionRefused)) {
                changeNote(identity) {
                    it.copy(
                        isSignedElsewhere = it.isSignedElsewhere || state.isSignedElsewhere,
                        isSessionRefused = it.isSessionRefused || state.isSessionRefused,
                    )
                }
            }
            delete()
        }

    private suspend fun write(state: PaykitEnrollmentState) =
        keychain.upsertString(Keychain.Key.PAYKIT_ENROLLMENT.name, json.encodeToString(state))

    override suspend fun delete() = keychain.delete(Keychain.Key.PAYKIT_ENROLLMENT.name)

    /**
     * What is known of who manages [identity]. Nothing else reads the enrollment or the note alone for that. One that
     * can't be read never hides what the other one says.
     */
    fun knownOf(identity: String): PaykitRingKnowledge {
        val savedEnrollment = runCatching { load() }.onFailure { warnUnread("enrollment", it) }
        val savedNote = runCatching { loadNote() }.onFailure { warnUnread("note", it) }
        val enrollment = savedEnrollment.getOrNull()?.takeIf { it.isFor(identity) }
        val note = savedNote.getOrNull()?.takeIf { it.isFor(identity) }
        return PaykitRingKnowledge(
            isSignedElsewhere = enrollment?.hasOtherSigner == true || note?.isSignedElsewhere == true,
            isSessionRefused = enrollment?.isSessionRefused == true || note?.isSessionRefused == true,
            isUnread = savedEnrollment.isFailure || savedNote.isFailure,
            // Only what the keychain doesn't give out: what can't be decoded reads the same every time.
            mayBeReadLater = listOf(savedEnrollment, savedNote).any {
                it.exceptionOrNull().let { error -> error != null && error !is SerializationException }
            },
        )
    }

    // What the clearing follows has happened, so it never fails for the note. One that stays is cleared next time.
    private suspend fun clearingNote(clear: suspend () -> Unit) {
        runSuspendCatching { clear() }.onFailure {
            Logger.warn("Failed to clear who manages the identity: '${it::class.simpleName}'", context = TAG)
        }
    }

    // Without the message, which can quote what was read.
    private fun warnUnread(name: String, error: Throwable) = Logger.warn(
        "Failed to read who manages the identity from its $name: '${error::class.simpleName}'",
        context = TAG,
    )

    /**
     * Keeps that another installation signs for [identity], also where nothing is enrolled for it. Saves nothing once
     * more wipes began than the [wipesBefore] of when Paykit was asked, as [save], or the sign-in it was asked for is
     * no longer the one that [isCurrent].
     */
    suspend fun saveSignedElsewhere(
        identity: String,
        wipesBefore: Int,
        isCurrent: suspend () -> Boolean,
    ) = saving.withLock {
        if (wipes != wipesBefore || !isCurrent()) return@withLock
        // The enrollment keeps it, too, when the note can't.
        val noted = runSuspendCatching { changeNote(identity) { it.copy(isSignedElsewhere = true) } }
        load()?.takeIf { it.isFor(identity) && !it.hasOtherSigner }?.let { write(it.signedElsewhere()) }
        noted.getOrThrow()
    }

    override fun hasOtherSigner(identity: String): Boolean = knownOf(identity).isSignedElsewhere

    override suspend fun forgetOtherSigner(identity: String, wipesBefore: Int) = saving.withLock {
        if (wipes == wipesBefore) clearingNote { changeNote(identity) { it.copy(isSignedElsewhere = false) } }
    }

    /** Keeps that the homeserver refused the session of [identity], as [saveSignedElsewhere] does. */
    suspend fun saveSessionRefused(identity: String, wipesBefore: Int) = saving.withLock {
        if (wipes != wipesBefore) return@withLock
        // With who signs, as the refusal counts only while Ring manages the identity.
        val noted = runSuspendCatching {
            changeNote(identity) { it.copy(isSignedElsewhere = true, isSessionRefused = true) }
        }
        load()?.takeIf { it.isFor(identity) }?.let { write(it.sessionRefused()) }
        noted.getOrThrow()
    }

    /** The signed-in identity has a session again. */
    suspend fun forgetSessionRefused() = saving.withLock {
        load()?.takeIf { it.isSessionRefused }?.let { write(it.withSession()) }
        clearingNote {
            loadNoteOrDrop()?.let { note -> changeNote(note.identity) { it.copy(isSessionRefused = false) } }
        }
    }

    /** The signed-in identity signed out. Its next sign-in learns anew who manages it, but for its enrollment. */
    suspend fun onSignedOut() = saving.withLock {
        try {
            load()?.takeIf { it.isSessionRefused }?.let { write(it.withSession()) }
        } finally {
            val hasNote = runSuspendCatching { loadNote() != null }.getOrDefault(true)
            if (hasNote) clearingNote { keychain.delete(Keychain.Key.PAYKIT_RING_NOTE.name) }
        }
    }

    private fun loadNote(): PaykitRingNote? = keychain.loadString(Keychain.Key.PAYKIT_RING_NOTE.name)
        ?.let { json.decodeFromString<PaykitRingNote>(it) }

    // Only while [saving]. A damaged one goes, so that it holds nothing back once an answer says more. One that the
    // keychain doesn't give out stays, as that can pass.
    private suspend fun loadNoteOrDrop(): PaykitRingNote? = try {
        loadNote()
    } catch (error: SerializationException) {
        warnUnread("note", error)
        keychain.delete(Keychain.Key.PAYKIT_RING_NOTE.name)
        null
    }

    // Only while [saving], as a wipe waits for that. One that names another identity is replaced.
    private suspend fun changeNote(identity: String, change: (PaykitRingNote) -> PaykitRingNote) {
        val saved = loadNoteOrDrop()
        val changed = change(saved?.takeIf { it.isFor(identity) } ?: PaykitRingNote(identity))
        when {
            changed == saved -> Unit
            changed.isSignedElsewhere || changed.isSessionRefused ->
                keychain.upsertString(Keychain.Key.PAYKIT_RING_NOTE.name, json.encodeToString(changed))

            saved?.isFor(identity) == true -> keychain.delete(Keychain.Key.PAYKIT_RING_NOTE.name)
        }
    }
}

/** The enrollment calls of Paykit's `WalletEnrollment` and `WalletHost`, so the resume logic runs against fakes. */
interface PaykitEnrollmentSteps<W> {
    suspend fun begin(reference: ByteArray): EnrollmentInfo

    @Suppress("LongParameterList")
    suspend fun prepare(
        reference: ByteArray,
        clientId: String,
        clientKey: ByteArray,
        capabilities: String,
        authSecret: ByteArray,
    ): EnrollmentRequest

    @Suppress("LongParameterList")
    suspend fun approveOwn(
        identitySecret: ByteArray,
        dispatchOrigin: String,
        signedRequest: ByteArray,
        clientId: String,
        clientKey: ByteArray,
        capabilities: String,
        authSecret: ByteArray,
    ): SelfEnrollmentApproval

    /** Signs again as [signerId], and returns the signer this device is from now on. */
    suspend fun restoreOwnSigner(identitySecret: ByteArray, signerId: ByteArray): LocalSigner

    /** Finds the loss by which the account starts again where [signerId] can't go on. It changes nothing. */
    suspend fun surveyAccountStart(
        identitySecret: ByteArray,
        signerId: ByteArray,
        dispatchOrigin: String,
    ): AccountStart

    /**
     * Starts the account again at the server that lost it, going on as [signerId], and returns the signer as well.
     * Without a [signerId] it takes signing over from whichever installation has it, also where nothing was lost.
     */
    suspend fun startAccountAgain(
        identitySecret: ByteArray,
        signerId: ByteArray?,
        dispatchOrigin: String,
        loss: AccountLoss?,
    ): LocalSigner

    suspend fun accept(reference: ByteArray, identity: ByteArray, claim: ByteArray)
    suspend fun complete(reference: ByteArray): W

    /** Shuts down a wallet [complete] opened that enrollment can't hand back. */
    suspend fun close(wallet: W)
}

/** Completes the approved enrollment [state], whose app [keep] saves as installed. */
internal suspend fun <W> PaykitEnrollmentSteps<W>.install(
    state: PaykitEnrollmentState,
    keep: suspend () -> Unit,
): W {
    val wallet = complete(state.reference.fromHex())
    closeUnlessDone(wallet, ::close) { keep() }
    return wallet
}

/** Runs [block] for a [wallet] just opened. One that ends early leaves nobody holding it, so it is closed. */
internal suspend fun <W, T> closeUnlessDone(wallet: W, close: suspend (W) -> Unit, block: suspend () -> T): T =
    runCatching { block() }.getOrElse {
        withContext(NonCancellable) { runSuspendCatching { close(wallet) } }
        throw it
    }

/**
 * Everything Bitkit's Paykit flows use, asked for once so no later flow re-enrolls: paying and requesting, Allowances
 * and running them, keeping contacts on the Dispatch allow list, and recovery reports. No labelled selling or extension
 * scopes.
 */
internal val bitkitWalletScopes = WalletScopes(
    pay = true,
    request = true,
    allowance = true,
    allowanceExecute = true,
    contacts = true,
    manageContacts = true,
    recovery = true,
)

class PaykitSdkEnrollmentSteps(
    private val enrollment: WalletEnrollment,
    private val host: WalletHost,
) : PaykitEnrollmentSteps<NativeWallet> {
    override suspend fun begin(reference: ByteArray) =
        enrollment.beginEnrollment(reference, bitkitWalletScopes)

    override suspend fun prepare(
        reference: ByteArray,
        clientId: String,
        clientKey: ByteArray,
        capabilities: String,
        authSecret: ByteArray,
    ) = enrollment.prepareEnrollment(reference, clientId, clientKey, capabilities, authSecret, bitkitWalletScopes)

    override suspend fun approveOwn(
        identitySecret: ByteArray,
        dispatchOrigin: String,
        signedRequest: ByteArray,
        clientId: String,
        clientKey: ByteArray,
        capabilities: String,
        authSecret: ByteArray,
    ) = host.approveOwnEnrollment(
        identitySecret,
        dispatchOrigin,
        signedRequest,
        clientId,
        clientKey,
        capabilities,
        authSecret,
    )

    override suspend fun restoreOwnSigner(identitySecret: ByteArray, signerId: ByteArray) =
        host.restoreOwnSigner(identitySecret, signerId)

    override suspend fun surveyAccountStart(identitySecret: ByteArray, signerId: ByteArray, dispatchOrigin: String) =
        host.surveyAccountStart(identitySecret, signerId, dispatchOrigin)

    override suspend fun startAccountAgain(
        identitySecret: ByteArray,
        signerId: ByteArray?,
        dispatchOrigin: String,
        loss: AccountLoss?,
    ) = host.startAccountAgain(identitySecret, signerId, dispatchOrigin, loss)

    override suspend fun accept(reference: ByteArray, identity: ByteArray, claim: ByteArray) =
        enrollment.acceptApproval(reference, identity, claim)

    override suspend fun complete(reference: ByteArray) = host.completeEnrollment(reference)

    override suspend fun close(wallet: NativeWallet) = wallet.shutdown()
}

/**
 * Self-enrollment with the user's identity key (Paykit FFI README, "Enroll with the user's identity key"). Pay only,
 * with no extensions. Every step is idempotent for the same reference and auth values, so a kill at any step resumes by
 * running the steps again.
 */
class PaykitEnrollmentFlow<W>(
    private val steps: PaykitEnrollmentSteps<W>,
    private val stateStore: PaykitEnrollmentStateStore,
    private val walletBackup: PaykitWalletBackupStore,
    private val clientId: String,
    /** How many wipes began before the wallet of the signer opened. What it answers after another one is not saved. */
    private val wipesBefore: () -> Int,
    private val random: (Int) -> ByteArray = PaykitEnrollmentState::secureRandom,
) {
    companion object {
        private const val TAG = "PaykitEnrollmentFlow"
    }

    /**
     * Enrolls [identity], whose key is [identitySecret]. When this device no longer holds its signer, as after a
     * reinstall, on a restored wallet or once another identity was open here, the signer is restored here once, by the
     * signer ID the wallet backup kept, if [mayRestoreSigner] allows it; if not, this fails with
     * [PaykitSignerRestoreUsed]. Without one nothing tells that this wallet signed before, so it takes nothing over by
     * itself. [giveBackSignerRestore] is called when a restore failed that a later start may repeat. [beforeApproval]
     * runs once the enrollment is saved, so a later start goes on with what that left in the store if this is cut off.
     */
    @Suppress("LongParameterList")
    suspend fun enroll(
        identity: String,
        identitySecret: ByteArray,
        dispatchOrigin: String,
        giveBackSignerRestore: () -> Unit = {},
        beforeApproval: suspend () -> Unit = {},
        mayRestoreSigner: () -> Boolean,
    ): W {
        val saved = stateStore.loadFor(identity)
        // The reference of a removed app would open that one again.
        val state = saved?.takeUnless { it.isRemoved }
            ?: PaykitEnrollmentState.fresh(identity, random).let { fresh -> stateStore.saveNew(fresh::after) }
        val publicKey = requireNotNull(PubkyPublicKeyFormat.toBytes(identity)) { "Invalid Pubky public key" }
        val reference = state.reference.fromHex()
        val clientKey = state.clientKey.fromHex()
        val authSecret = state.authSecret.fromHex()

        val info = steps.begin(reference)
        val request = try {
            steps.prepare(reference, clientId, clientKey, info.capabilities, authSecret)
        } catch (_: WalletException.EnrollmentUnavailable) {
            // The app joined, but its start ended before the marker said so. Completing it again opens the same app.
            return install(state, info.appId)
        }
        val approveOnce = suspend {
            steps.approveOwn(
                identitySecret = identitySecret,
                dispatchOrigin = dispatchOrigin,
                signedRequest = request.signedRequest,
                clientId = clientId,
                clientKey = clientKey,
                capabilities = info.capabilities,
                authSecret = authSecret,
            )
        }
        val approve = suspend {
            runSuspendCatching { approveOnce() }.getOrElse {
                if (!PaykitWalletService.isStartUnfinished(it)) throw it
                // Without a saved ID Paykit would take signing over from another installation that signs by now.
                val signerId = walletBackup.load().signerId(publicKey) ?: throw it
                keep(finishAccountStart(identitySecret, signerId, dispatchOrigin), publicKey)
                approveOnce()
            }
        }
        beforeApproval()
        val approval = runSuspendCatching { approve() }.getOrElse {
            if (it !is WalletException.SignerRestoreRequired) throw it
            val signerId = walletBackup.load().signerId(publicKey) ?: throw it
            restoreSigner(publicKey, identitySecret, signerId, dispatchOrigin, giveBackSignerRestore, mayRestoreSigner)
            runSuspendCatching { approve() }.getOrElse { error ->
                throw if (error is WalletException.SignerRestoreRequired) PaykitSignerRestoreUsed() else error
            }
        }
        saveSignerId(publicKey, approval.signerId)
        steps.accept(reference, approval.identity, approval.claim)
        return install(state, info.appId)
    }

    private suspend fun install(state: PaykitEnrollmentState, appId: ByteArray): W = steps.install(state) {
        stateStore.change(state) { it.installed(appId) }
        state.identity?.let { stateStore.forgetOtherSigner(it, wipesBefore()) }
    }

    /**
     * Restores the signer of an app of [identity] that came from a backup, which doesn't hold it, as [enroll] does.
     * There is none to bring back once another installation signs for the identity, which it returns false for.
     */
    suspend fun restoreMissingSigner(
        identity: String,
        identitySecret: ByteArray,
        dispatchOrigin: String,
        giveBackSignerRestore: () -> Unit = {},
        mayRestoreSigner: () -> Boolean,
    ): Boolean {
        val state = stateStore.load()?.takeIf { it.isFor(identity) } ?: return true
        val signerId = state.missingSignerId?.fromHex() ?: return true
        val publicKey = requireNotNull(PubkyPublicKeyFormat.toBytes(identity)) { "Invalid Pubky public key" }
        val signsHere = runSuspendCatching {
            restoreSigner(publicKey, identitySecret, signerId, dispatchOrigin, giveBackSignerRestore, mayRestoreSigner)
        }.onSuccess {
            Logger.info("Restored the signer of a restored Paykit app", context = TAG)
        }.onFailure {
            if (it !is WalletException.NotSigner) throw it
            Logger.info("Left the signer of a restored Paykit app to another installation", context = TAG)
        }.isSuccess
        endSignerRestore(state, signsHere)
        return signsHere
    }

    // The marker of a wallet closed meanwhile may be gone, or a newer enrollment's. Where another installation signs,
    // an app Ring approved stays one.
    private suspend fun endSignerRestore(state: PaykitEnrollmentState, signsHere: Boolean = true) {
        stateStore.update(wipesBefore()) { current ->
            current.takeIf { it.reference == state.reference }
                ?.let { if (signsHere) it.withSigner() else it.withMissingSigner(null) }
        }
        if (signsHere) state.identity?.let { stateStore.forgetOtherSigner(it, wipesBefore()) }
    }

    /**
     * Restores the signer of [identity] after Paykit found its records here damaged, as [enroll] does. Without a saved
     * signer ID it takes nothing over and fails with [WalletException.SignerRestoreRequired].
     */
    suspend fun repairSigner(
        identity: String,
        identitySecret: ByteArray,
        dispatchOrigin: String,
        giveBackSignerRestore: () -> Unit = {},
        mayRestoreSigner: () -> Boolean,
    ) {
        if (stateStore.load()?.takeIf { it.isFor(identity) }?.missingSignerId != null) {
            restoreMissingSigner(identity, identitySecret, dispatchOrigin, giveBackSignerRestore, mayRestoreSigner)
            return
        }
        val publicKey = requireNotNull(PubkyPublicKeyFormat.toBytes(identity)) { "Invalid Pubky public key" }
        val signerId = walletBackup.load().signerId(publicKey) ?: throw WalletException.SignerRestoreRequired()
        restoreSigner(publicKey, identitySecret, signerId, dispatchOrigin, giveBackSignerRestore, mayRestoreSigner)
    }

    /**
     * Finishes the start of the account that this device's signer was cut off in, see
     * [PaykitWalletService.isStartUnfinished]. The user confirmed that one already, so nobody is asked, and no other
     * start replaces one that can't go on.
     */
    private suspend fun finishAccountStart(
        identitySecret: ByteArray,
        signerId: ByteArray,
        dispatchOrigin: String,
    ): LocalSigner = steps.startAccountAgain(identitySecret, signerId, dispatchOrigin, loss = null).also {
        Logger.info("Finished a start of the Paykit account that was cut off", context = TAG)
    }

    @Suppress("LongParameterList")
    private suspend fun restoreSigner(
        publicKey: ByteArray,
        identitySecret: ByteArray,
        signerId: ByteArray,
        dispatchOrigin: String,
        giveBackSignerRestore: () -> Unit,
        mayRestoreSigner: () -> Boolean,
    ) {
        if (!mayRestoreSigner()) throw PaykitSignerRestoreUsed()
        // None of these errors proves that Paykit sent nothing. Repeating the restore is safe all the same: Paykit
        // finishes one that took effect, and answers NotSigner, changing nothing, while another installation signs.
        val signer = runSuspendCatching {
            runSuspendCatching { steps.restoreOwnSigner(identitySecret, signerId) }.getOrElse {
                if (!PaykitWalletService.isStartUnfinished(it)) throw it
                // Its signer signs here once that start ended, as after the restore.
                finishAccountStart(identitySecret, signerId, dispatchOrigin)
            }
        }.onFailure {
            when (it) {
                is WalletException.NotSent, is WalletException.RetryLater, is WalletException.NotSigner ->
                    giveBackSignerRestore()

                // Another signer call was under way, so this one did nothing.
                is WalletException.Storage -> if (it.failure is StorageException.InUse) giveBackSignerRestore()
            }
        }.getOrThrow()
        keep(signer, publicKey)
    }

    /**
     * Starts the account of [identity] again at the server that lost it, for [loss] as Paykit told it, and saves the ID
     * it signs by from then on. Until then it signed by the ID a restored app still waits for, or else by the saved
     * one. Without any, Paykit would take signing over from another installation, so this starts nothing and fails with
     * [WalletException.SignerRestoreRequired]. Where that signer can't go on, the start by [loss] does nothing, and the
     * account starts by the loss Paykit finds then. That one isn't kept: Paykit finishes a start that had begun without
     * it too. [mayStart] is asked right before each of the two, as finding the loss takes a while.
     */
    suspend fun startAccountAgain(
        identity: String,
        identitySecret: ByteArray,
        dispatchOrigin: String,
        loss: AccountLoss?,
        isFinishing: Boolean = false,
        mayStart: () -> Boolean,
    ) {
        val restored = stateStore.load()?.takeIf { it.isFor(identity) && it.missingSignerId != null }
        val publicKey = requireNotNull(PubkyPublicKeyFormat.toBytes(identity)) { "Invalid Pubky public key" }
        val signerId = restored?.missingSignerId?.fromHex()
            ?: walletBackup.load().signerId(publicKey)
            ?: throw WalletException.SignerRestoreRequired()
        val start: suspend (AccountLoss?) -> LocalSigner = {
            if (!mayStart()) throw PaykitWalletClosedError()
            steps.startAccountAgain(identitySecret, signerId, dispatchOrigin, it)
        }
        val signer = runSuspendCatching { start(loss) }.getOrElse {
            if (isFinishing || !PaykitWalletService.isSignerStopped(it)) throw it
            start(steps.surveyAccountStart(identitySecret, signerId, dispatchOrigin).loss)
        }
        keep(signer, publicKey)
        // It signs here now, so nothing is left to bring back for the restored app.
        if (restored != null) endSignerRestore(restored)
    }

    /**
     * Has this device sign for [identity] in place of the installation that does, and saves the ID it signs by from
     * then on. Where the account is gone for good, it starts again with that. Only the user's tap on the button for it
     * leads here, once for each tap. [mayStart] is asked right before.
     */
    suspend fun takeOverSigning(
        identity: String,
        identitySecret: ByteArray,
        dispatchOrigin: String,
        mayStart: () -> Boolean,
    ) {
        val publicKey = requireNotNull(PubkyPublicKeyFormat.toBytes(identity)) { "Invalid Pubky public key" }
        if (!mayStart()) throw PaykitWalletClosedError()
        keep(steps.startAccountAgain(identitySecret, signerId = null, dispatchOrigin, loss = null), publicKey)
        // It signs here now, so nothing is left to bring back for a restored app, and one Ring approved is its own.
        stateStore.update(wipesBefore()) { state ->
            state.takeIf { it.isFor(identity) && (it.missingSignerId != null || it.hasOtherSigner) }?.withSigner()
        }
        stateStore.forgetOtherSigner(identity, wipesBefore())
    }

    private suspend fun keep(signer: LocalSigner, publicKey: ByteArray) {
        saveSignerId(publicKey, signer.signerId)
        // An app that was cut off learns it from its own feed, Bitkit's too, which is then enrolled again.
        if (signer.cutOff.isNotEmpty() || signer.recordsReplaced) {
            Logger.info(
                "Restored signer cut off '${signer.cutOff.size}' apps, replaced records '${signer.recordsReplaced}'",
                context = TAG,
            )
        }
    }

    // Paykit can answer after the wallet was wiped, whose backup this would bring back.
    private suspend fun saveSignerId(publicKey: ByteArray, signerId: ByteArray) = walletBackup.update {
        if (stateStore.wipes != wipesBefore()) throw PaykitWalletClosedError()
        it.withSignerId(publicKey, signerId)
    }
}

/** Paykit asks for the signer this wallet saved, and the one restore of this launch or sign-in is used up. */
class PaykitSignerRestoreUsed : AppError("The Paykit signer restore is used up")
