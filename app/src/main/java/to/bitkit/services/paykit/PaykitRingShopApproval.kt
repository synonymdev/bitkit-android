package to.bitkit.services.paykit

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import to.bitkit.data.keychain.Keychain
import to.bitkit.ext.nowMs
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * A shop's request that Pubky Ring has to approve and what the seller chose to share, kept in the keychain so it goes
 * on after Android ended Bitkit while Ring was in front. The link holds a secret, so its text names nothing.
 */
@Serializable
data class PaykitRingShopState(
    val link: String,
    val pubky: String,
    val nonce: String,
    val expiresAtMs: Long,
    val accountName: String,
    val accountId: String? = null,
    val usdtAddress: String? = null,
    val step: Step = Step.SIGNING_IN,
) {
    @Serializable
    enum class Step {
        /** Ring first has to approve Bitkit itself, and gets the shop's link after that. */
        SIGNING_IN,

        /** Ring has the shop's link. */
        WAITING,

        /** Ring approved the shop, which may still wait for what the seller shares. */
        APPROVED,

        /** As [APPROVED], but Ring can't tell whether its approval arrived. */
        UNCONFIRMED,
    }

    val isApproved: Boolean get() = step == Step.APPROVED || step == Step.UNCONFIRMED

    override fun toString() = "PaykitRingShopState"
}

/** How a shop's request in Ring ended, or how it stands. Only the first two let Bitkit share anything. */
enum class PaykitRingShopEnding {
    APPROVED,
    UNCONFIRMED,

    /** Ring approved Bitkit itself, and the shop is next. */
    SIGNED_IN,

    /** The user closed it in Ring. */
    CANCELLED,

    /** Ring won't approve it, so its link is used up. */
    REFUSED,

    /** As [REFUSED], because another app is connected under the shop's label. */
    LABEL_TAKEN,

    /** It went wrong in Ring, which can be asked again. */
    FAILED,

    /** Its time is over, or the pubky it was for is gone. */
    TIMED_OUT,
}

/** What Bitkit learned about the shop's request with this [link]. */
class PaykitRingShopAnswer(val link: String, val ending: PaykitRingShopEnding) {
    /** Whether the request goes on now without asking the seller again. */
    val isReady: Boolean
        get() = ending == PaykitRingShopEnding.APPROVED || ending == PaykitRingShopEnding.UNCONFIRMED ||
            ending == PaykitRingShopEnding.SIGNED_IN
}

/**
 * Has Pubky Ring approve a shop for a pubky Ring manages. Ring gets the shop's own link and answers the shop itself;
 * Bitkit only learns that it did, and shares the account then. One request is kept at a time.
 */
class PaykitRingShopApproval(
    private val keychain: Keychain,
    private val json: Json,
    private val signedInPubky: suspend () -> String?,
    private val isBitkitApproved: (pubky: String) -> Boolean,
    private val isSigningIn: (pubky: String) -> Boolean,
    private val clock: Clock = Clock.System,
) {
    companion object {
        private const val TAG = "PaykitRingShopApproval"
        private val KEY = Keychain.Key.PAYKIT_RING_SHOP.name

        /** How long a shop waits for the answer to its link. */
        private val LIFETIME = 5.minutes
    }

    // Held for every change of the saved request.
    private val mutex = Mutex()

    // How Ring answered Bitkit's own sign-in, for the request of an earlier run that waited for it.
    private val signInAnswer = MutableStateFlow<PaykitRingShopAnswer?>(null)

    private val _readyLinks = MutableSharedFlow<String>(extraBufferCapacity = 1)

    /** The links that go on now, each once Bitkit learned that Ring approved it, or Bitkit itself while it waited. */
    val readyLinks: SharedFlow<String> = _readyLinks.asSharedFlow()

    /**
     * Keeps the request [link] for [pubky] and what the seller shares. Asked again with the same link, Ring gets the
     * same request, and its time goes on. A link Ring can't be given is refused with nothing kept, and so is a pubky
     * that is gone by now.
     */
    suspend fun begin(
        link: String,
        pubky: String,
        accountName: String,
        accountId: String?,
        usdtAddress: String?,
    ) = mutex.withLock {
        if (!PubkyPublicKeyFormat.matches(pubky, signedInPubky())) throw PaykitRingShopTimedOutError()
        val open = load()?.takeIf { it.link == link && it.isFor(pubky) }?.let { requireInTime(it) }
        if (open?.isApproved == true) return@withLock
        val nonce = open?.nonce ?: UUID.randomUUID().toString()
        // Refused here already, because Ring may open for Bitkit's own approval before it gets this link.
        paykitRingLink(link, pubky, nonce)
        save(
            PaykitRingShopState(
                link = link,
                pubky = pubky,
                nonce = nonce,
                expiresAtMs = open?.expiresAtMs ?: (clock.nowMs() + LIFETIME.inWholeMilliseconds),
                accountName = accountName,
                accountId = accountId,
                usdtAddress = usdtAddress,
                step = open?.step ?: PaykitRingShopState.Step.SIGNING_IN,
            )
        )
    }

    /** The link to open Ring with for the request [link]. From now on Ring may return with its answer. */
    suspend fun ringLink(link: String): String = mutex.withLock {
        val state = requireInTime(checkNotNull(load()?.takeIf { it.link == link }) { "No open request" })
        if (state.step == PaykitRingShopState.Step.SIGNING_IN) {
            save(state.copy(step = PaykitRingShopState.Step.WAITING))
        }
        paykitRingLink(state.link, state.pubky, state.nonce)
    }

    /** Applies a link Ring returned with, or answers null when it changes nothing about the request that is kept. */
    suspend fun onReturn(returnLink: String): PaykitRingShopAnswer? {
        val answer = mutex.withLock {
            val state = load() ?: return null
            val returned = PaykitRingReturn.parse(returnLink, state.nonce) ?: return null
            apply(returned, state)?.let { PaykitRingShopAnswer(state.link, it) }
        }
        if (answer?.isReady == true) _readyLinks.tryEmit(answer.link)
        return answer
    }

    private suspend fun apply(returned: PaykitRingReturn, state: PaykitRingShopState): PaykitRingShopEnding? {
        val isOver = state.isOver()
        // What Ring approved stays approved, and what it wasn't sure of can only become certain.
        if (state.isApproved && !isOver && returned != PaykitRingReturn.SENT) return null
        val ending = when (returned) {
            PaykitRingReturn.CANCELLED -> PaykitRingShopEnding.CANCELLED
            PaykitRingReturn.REFUSED -> PaykitRingShopEnding.REFUSED
            PaykitRingReturn.LABEL_TAKEN -> PaykitRingShopEnding.LABEL_TAKEN
            else -> null
        }
        if (ending != null) {
            delete()
            return ending
        }
        if (isOver) {
            delete()
            return PaykitRingShopEnding.TIMED_OUT
        }
        return when (returned) {
            PaykitRingReturn.SENT -> {
                save(state.copy(step = PaykitRingShopState.Step.APPROVED))
                PaykitRingShopEnding.APPROVED
            }

            PaykitRingReturn.UNCONFIRMED -> {
                save(state.copy(step = PaykitRingShopState.Step.UNCONFIRMED))
                PaykitRingShopEnding.UNCONFIRMED
            }

            else -> PaykitRingShopEnding.FAILED
        }
    }

    /**
     * How the request an earlier run of Bitkit left stands, or null while there is nothing to do or to tell. While
     * Ring still has to approve Bitkit itself, this waits for [onSignIn].
     */
    suspend fun resume(): PaykitRingShopAnswer? {
        val link = mutex.withLock {
            // One that ended before this was called still has to be told.
            val state = load()
                ?: return signInAnswer.getAndUpdate { null }?.takeIf { it.ending == PaykitRingShopEnding.TIMED_OUT }
            if (state.isOver()) {
                delete()
                return null
            }
            val ending = when (state.step) {
                PaykitRingShopState.Step.SIGNING_IN -> when {
                    state.isReady() -> PaykitRingShopEnding.SIGNED_IN
                    isSigningIn(state.pubky) -> null
                    else -> PaykitRingShopEnding.TIMED_OUT.also { delete() }
                }

                PaykitRingShopState.Step.WAITING -> return null
                PaykitRingShopState.Step.APPROVED -> PaykitRingShopEnding.APPROVED
                PaykitRingShopState.Step.UNCONFIRMED -> PaykitRingShopEnding.UNCONFIRMED
            }
            if (ending != null) return PaykitRingShopAnswer(state.link, ending)
            state.link
        }
        return signInAnswer.filterNotNull().first { it.link == link }.also { signInAnswer.compareAndSet(it, null) }
    }

    /**
     * Applies how Ring answered the sign-in of [pubky] that an earlier run of Bitkit left open: the request that waited
     * for it goes on, or is forgotten.
     */
    suspend fun onSignIn(pubky: String, result: PaykitRingSignInResult) {
        val answer = mutex.withLock {
            val state = load()?.takeIf { it.step == PaykitRingShopState.Step.SIGNING_IN && it.isFor(pubky) } ?: return
            val ending = when {
                result == PaykitRingSignInResult.Cancelled -> PaykitRingShopEnding.CANCELLED
                result is PaykitRingSignInResult.Approved && !state.isOver() -> PaykitRingShopEnding.SIGNED_IN
                else -> PaykitRingShopEnding.TIMED_OUT
            }
            if (ending != PaykitRingShopEnding.SIGNED_IN) delete()
            PaykitRingShopAnswer(state.link, ending)
        }
        signInAnswer.update { answer }
        if (answer.isReady) _readyLinks.tryEmit(answer.link)
    }

    /**
     * The request [link] of the pubky signed in now while it goes on without asking the seller again: Ring approved
     * it, or Bitkit itself since an earlier run, and then Ring gets the link next. Null before and once it is finished.
     */
    suspend fun ready(link: String): PaykitRingShopState? = mutex.withLock {
        load()?.takeIf { it.link == link && it.isFor(signedInPubky()) && it.isReady() }?.let { requireInTime(it) }
    }

    /** How long the shop still waits for what [state] shares with it. */
    fun timeLeft(state: PaykitRingShopState) = (state.expiresAtMs - clock.nowMs()).milliseconds

    /** Forgets the request [link] unless Ring has it already, as when the user left before. */
    suspend fun leave(link: String) = mutex.withLock {
        if (load()?.let { it.link == link && it.step == PaykitRingShopState.Step.SIGNING_IN } == true) delete()
    }

    /** Forgets the request [link], which is finished or can't be. */
    suspend fun finish(link: String) = mutex.withLock { if (load()?.link == link) delete() }

    /** Forgets any request, as when the pubky signs out. */
    suspend fun cancel() = mutex.withLock { if (keychain.exists(KEY)) delete() }

    private suspend fun requireInTime(state: PaykitRingShopState): PaykitRingShopState {
        if (!state.isExpired()) return state
        delete()
        throw PaykitRingShopTimedOutError()
    }

    // The parser's error quotes what it read, so it goes nowhere. An unreadable request counts as none.
    private fun load(): PaykitRingShopState? = keychain.loadString(KEY)?.let {
        runCatching { json.decodeFromString<PaykitRingShopState>(it) }
            .onFailure { Logger.warn("Failed to parse the saved shop request", context = TAG) }
            .getOrNull()
    }

    private suspend fun save(state: PaykitRingShopState) = keychain.upsertString(KEY, json.encodeToString(state))

    private suspend fun delete() = keychain.delete(KEY)

    private fun PaykitRingShopState.isExpired() = clock.nowMs() >= expiresAtMs

    private fun PaykitRingShopState.isFor(publicKey: String?) = PubkyPublicKeyFormat.matches(pubky, publicKey)

    private fun PaykitRingShopState.isReady() =
        isApproved || step == PaykitRingShopState.Step.SIGNING_IN && isBitkitApproved(pubky)

    // Nobody waits for it any more, or the pubky it was for signed out.
    private suspend fun PaykitRingShopState.isOver() = isExpired() || !isFor(signedInPubky())
}

/** The shop no longer waits, or its request was for another pubky, so the user has to start again there. */
class PaykitRingShopTimedOutError : AppError("The shop no longer waits for its request")
