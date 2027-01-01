package to.bitkit.test

import kotlinx.coroutines.flow.MutableSharedFlow
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import to.bitkit.onchain.OnchainReadiness
import to.bitkit.onchain.OnchainReadinessState
import to.bitkit.onchain.OnchainWalletStarter

/** The state of a wallet that is open, synced once and owes nothing. */
fun readyOnchainReadiness() = OnchainReadiness().apply { update { OnchainReadinessState() } }

/** A starter whose wallet is open and whose syncs succeed. */
fun idleOnchainStarter(): OnchainWalletStarter = mock {
    on { rounds } doReturn MutableSharedFlow()
    onBlocking { sync(any()) } doReturn Result.success(Unit)
    onBlocking { isHistoryComplete() } doReturn true
    onBlocking { changeServer(any(), any()) } doSuspendableAnswer {
        it.getArgument<suspend () -> Result<Unit>>(1)()
    }
}
