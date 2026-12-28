package to.bitkit.test

import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import to.bitkit.onchain.OnchainEventDrainResult
import to.bitkit.onchain.OnchainEventPump

/** A pump for a wallet whose store holds no events and whose activities are all listed. */
fun idleOnchainEventPump(): OnchainEventPump = mock {
    onBlocking { drain(any(), any(), any()) } doReturn OnchainEventDrainResult()
    onBlocking { hideUnlisted(any()) } doReturn emptyList()
    onBlocking { forgetFailures(any(), anyOrNull()) } doReturn Unit
    onBlocking { markSparkWithdrawals(any()) } doReturn Unit
    onBlocking { markChannelCloses() } doReturn Unit
    onBlocking { whileNothingIsApplied<Any?>(any()) } doSuspendableAnswer {
        it.getArgument<suspend () -> Any?>(0).invoke()
    }
}
