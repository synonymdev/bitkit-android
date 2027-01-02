package to.bitkit.services.paykit

import com.synonym.paykit.AccountLoss
import com.synonym.paykit.NativeWallet
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.serializer
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether the server of the Paykit wallet lost its account for good. Paykit then reads and pays nothing until the
 * account starts again, which only the user's tap does, see [PaykitWalletService.startAccountAgain].
 */
@Singleton
class PaykitAccountLoss @Inject constructor(
    private val store: PaykitWalletStore,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "PaykitAccountLoss"
        private const val ASKED_FILE = "account-loss-asked.json"
        private const val RECONCILED_FILE = "account-loss-reconciled.json"

        /** The generation of an account that never started again. */
        const val FIRST_GENERATION = 1uL
    }

    /** With the [loss] as Paykit told it, or null where the server doesn't even know the account any more. */
    sealed interface State {
        val loss: AccountLoss?

        data object None : State {
            override val loss: AccountLoss? = null
        }

        data class Lost(override val loss: AccountLoss?) : State

        /** Pubky Ring manages the pubky, so the account starts again there. [isRefused] once Paykit said so here. */
        data class InRing(override val loss: AccountLoss?, val isRefused: Boolean = false) : State

        /** The account is being started again. A start that fails leads back to what was [before]. */
        data class Running(override val loss: AccountLoss?, val before: State = Lost(loss)) : State
    }

    private val lock = Any()
    private val _state = MutableStateFlow<State>(State.None)

    /** Stays as it is while the wallet is shut down, until the sign-in ends or the user turns Paykit off. */
    val state: StateFlow<State> = _state.asStateFlow()

    // What there is to start again for this device's signer alone.
    private var signerState: State = State.None
    private val _offered = MutableStateFlow<State>(State.None)

    /**
     * What the user can start again: the lost account as [state] has it, or else one whose signer stopped on this
     * device. That signs nothing any more, while the wallet itself reads and pays as before.
     */
    val offered: StateFlow<State> = _offered.asStateFlow()

    /** Rises as a start or the sign-in ends, so what a read that began before that found doesn't count any more. */
    @Volatile
    var version = 0
        private set

    // The loss the user was asked about last since the app started, as [askedMark] names it.
    @Volatile
    private var lastAsked: String? = null

    /** What a read of the feed that began at [version] found. It never ends a start that runs. True for news. */
    fun found(state: State, version: Int): Boolean = synchronized(lock) {
        val current = _state.value
        if (version == this.version && current !is State.Running && !isRefused(current, state)) set(state)
        _state.value != current
    }

    /** What a call of this device's signer that began at [version] found: [State.None] once it signs again. */
    fun signerFound(state: State, version: Int) = synchronized(lock) {
        if (version == this.version && !isRefused(signerState, state)) set(signerState = state)
    }

    /**
     * A call that began at [version] found that another app signs, so there is nothing to start here. With
     * [keepsRefused] a start that Paykit refused here stays with Ring until this device's signer signs again.
     */
    fun signedElsewhere(version: Int, keepsRefused: Boolean) = synchronized(lock) {
        val isRefused = keepsRefused && (signerState as? State.InRing)?.isRefused == true
        if (version == this.version && !isRefused) set(signerState = State.None)
    }

    // Whether Paykit already refused to start again here what was [found]. That stays, while what only goes by Ring on
    // this phone changes as Ring comes and goes.
    private fun isRefused(current: State, found: State): Boolean =
        current is State.InRing && current.isRefused && found != State.None && found.loss == current.loss

    /**
     * Begins the one start that runs at a time. Null without one to begin, as while nothing is lost or Pubky Ring
     * manages the pubky.
     */
    fun begin(): State.Running? = synchronized(lock) {
        val before = _state.value
        val loss = _offered.value as? State.Lost ?: return@synchronized null
        State.Running(loss.loss, before).also { set(it) }
    }

    /**
     * The start [begun] ended, and leaves [state], for the signer alone where the account itself wasn't lost. A signer
     * that stopped signs again then, unless the start [hasFailed]. False where the sign-in ended first, as it counts no
     * more then.
     */
    fun ended(begun: State.Running, state: State, hasFailed: Boolean = false): Boolean = synchronized(lock) {
        val isCurrent = _state.value === begun
        if (isCurrent) {
            version++
            when {
                hasFailed -> set(state)
                begun.before == State.None -> set(State.None, signerState = state)
                else -> set(state, signerState = State.None)
            }
        }
        isCurrent
    }

    /** The sign-in ended, the user turned Paykit off, or another phone goes on with the wallet. */
    fun reset() = synchronized(lock) {
        version++
        lastAsked = null
        set(State.None, signerState = State.None)
    }

    private fun set(state: State = _state.value, signerState: State = this.signerState) {
        this.signerState = signerState
        _state.update { state }
        _offered.update { if (state == State.None) signerState else state }
    }

    /**
     * Whether to ask the user without being asked, once for each loss. A server that was set up from nothing can answer
     * as one that lost the account, so without a loss from Paykit only the settings offer the start.
     */
    suspend fun asksUser(): Boolean {
        val mark = askedMark()?.takeIf { it != lastAsked } ?: return false
        return withContext(ioDispatcher) {
            runSuspendCatching { asked.load() != mark }
                .onFailure { Logger.warn("Failed to read which loss the user was asked about", it, context = TAG) }
                // Asked once more rather than never: the file is then written anew.
                .getOrDefault(true)
        }
    }

    suspend fun onUserAsked() {
        val mark = askedMark() ?: return
        // Where it can't be kept, as while a wipe deletes the store, the user is asked again only by the next launch.
        lastAsked = mark
        withContext(ioDispatcher) { runSuspendCatching { asked.save(mark) } }
            .onFailure { Logger.warn("Failed to keep that the user was asked about a loss", it, context = TAG) }
    }

    private fun askedMark(): String? = _state.value.takeUnless { it is State.Running }?.loss
        ?.let { "${it.dispatchOrigin} ${it.generation}" }

    /** Whether the account started again before, and [onReconciled] was called for [wallet] at its [generation]. */
    suspend fun isReconciled(wallet: NativeWallet, generation: ULong): Boolean {
        if (generation == FIRST_GENERATION) return false
        return withContext(ioDispatcher) {
            runSuspendCatching { reconciled.load() == reconciledMark(wallet, generation) }.getOrDefault(false)
        }
    }

    /** All records of the account at this [generation] were listed for [wallet] and reconciled after that. */
    suspend fun onReconciled(wallet: NativeWallet, generation: ULong) {
        if (generation == FIRST_GENERATION) return
        withContext(ioDispatcher) { runSuspendCatching { reconciled.save(reconciledMark(wallet, generation)) } }
            .onFailure { Logger.warn("Failed to keep that a started account was reconciled", it, context = TAG) }
    }

    // An app set up after this one was removed takes over its store, and has reconciled nothing yet.
    private suspend fun reconciledMark(wallet: NativeWallet, generation: ULong) =
        "$generation ${wallet.appId().toHex()}"

    // Next to the store, so they go with the identity.
    private val reconciled by lazy {
        PaykitJsonFile(store.file(RECONCILED_FILE), String.serializer(), store = store) { "" }
    }
    private val asked by lazy { PaykitJsonFile(store.file(ASKED_FILE), String.serializer(), store = store) { "" } }
}
