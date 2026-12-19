package to.bitkit.services.paykit

import com.synonym.paykit.HeldList
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.WalletReconciliation
import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.di.IoDispatcher
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a restored wallet asks the user after its first read (host guide, "Restoring a backup"): the receive key
 * registrations the backup can't explain, then the reconciliation report, which ends the reconciliation once seen.
 * Private Payment Lists held over missing history wait for the user's yes too.
 */
@Singleton
class PaykitWalletRestore internal constructor(
    private val requests: Lazy<PaykitWalletRequests>,
    private val wallet: () -> NativeWallet?,
    private val ioDispatcher: CoroutineDispatcher,
    /** An answer changed the wallet: its backup is due. */
    private val onChanged: () -> Unit = {},
) {
    companion object {
        private const val TAG = "PaykitWalletRestore"
    }

    @Inject
    constructor(
        requests: Lazy<PaykitWalletRequests>,
        walletService: Lazy<PaykitWalletService>,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        requests,
        { walletService.get().nativeWallet },
        ioDispatcher,
        { walletService.get().markBackupChanged() },
    )

    private val _registrations = MutableStateFlow<List<ULong>>(emptyList())

    /** Registrations made since the backup, under a key this restore doesn't hold, that the user must account for. */
    val registrations: StateFlow<List<ULong>> = _registrations.asStateFlow()

    private val _reconciliation = MutableStateFlow<WalletReconciliation?>(null)

    /** The reconciliation report to show; ending it ends the restore's reconciliation. */
    val reconciliation: StateFlow<WalletReconciliation?> = _reconciliation.asStateFlow()

    private val _heldLists = MutableStateFlow<List<HeldList>>(emptyList())

    /** Lists a payee published that may have been used up or withdrawn across history this wallet lacks. */
    val heldLists: StateFlow<List<HeldList>> = _heldLists.asStateFlow()

    // One read or answer at a time, so two never reconcile at once or undo an answer just given.
    private val mutex = Mutex()

    /** After each read: asks the open registrations question first, then reports the reconciliation once. */
    suspend fun afterReceive(wallet: NativeWallet) = mutex.withLock { readLocked(wallet) }

    /** The user recognizes every registration shown as the old device's own; the reconciliation follows. */
    suspend fun confirmRegistrations(shown: List<ULong>) = answer(commit = { it.confirmRestoredRegistrations(shown) })

    /** The user can't account for the registrations shown: the Dispatch stops this app and asks for revocation. */
    suspend fun refuseRegistrations(shown: List<ULong>) = answer(commit = { it.refuseRestoredRegistrations(shown) })

    /** The user has seen the report: the restore's reconciliation ends. */
    suspend fun endReconciliation() = act {
        it.endConfirmedReconciliation()
        if (isCurrent(it)) _reconciliation.update { null }
    }

    /** Called only after the user saw that an earlier list from this payee may be used up or withdrawn. */
    suspend fun confirmHeldList(held: HeldList) = answer({ it.confirmHeldList(held) }) {
        val lists = it.heldLists()
        if (isCurrent(it)) _heldLists.update { lists }
    }

    /** A stop or an identity change: nothing is left to ask. */
    suspend fun reset() = mutex.withLock {
        _registrations.update { emptyList() }
        _reconciliation.update { null }
        _heldLists.update { emptyList() }
    }

    // What a stopped or replaced wallet answers after a stop's reset never shows.
    private suspend fun readLocked(wallet: NativeWallet) {
        val held = wallet.heldLists()
        val state = wallet.restoreState()
        if (!isCurrent(wallet)) return
        _heldLists.update { held }
        _registrations.update { state.registrations }
        // A reconciliation the wallet ended, even by an answer whose caller went, leaves no report up.
        if (!state.reconciling) _reconciliation.update { null }
        if (!state.reconciling || state.registrations.isNotEmpty() || _reconciliation.value != null) return
        val report = wallet.reconcile()
        if (!isCurrent(wallet)) return
        Logger.info(
            "Reconciled restored Paykit wallet with '${report.resolved.size}' outcomes " +
                "and '${report.doubtful.size}' in doubt",
            context = TAG,
        )
        requests.get().handleOutcomes(report.resolved, wallet)
        if (!isCurrent(wallet)) return
        _reconciliation.update { report }
    }

    private suspend fun act(block: suspend (NativeWallet) -> Unit) = withContext(ioDispatcher) {
        mutex.withLock { block(openWallet()) }
        onChanged()
    }

    // A committed answer changes the backup even when the read after it fails or is cancelled.
    private suspend fun answer(
        commit: suspend (NativeWallet) -> Unit,
        read: suspend (NativeWallet) -> Unit = { readLocked(it) },
    ) = withContext(ioDispatcher) {
        var isCommitted = false
        try {
            mutex.withLock {
                val wallet = openWallet()
                commit(wallet)
                isCommitted = true
                read(wallet)
            }
        } finally {
            if (isCommitted) onChanged()
        }
    }

    private fun isCurrent(wallet: NativeWallet) = wallet() === wallet

    private fun openWallet(): NativeWallet = wallet() ?: throw PaykitWalletClosedError()
}
