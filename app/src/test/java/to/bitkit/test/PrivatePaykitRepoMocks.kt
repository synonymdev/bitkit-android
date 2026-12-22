package to.bitkit.test

import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.repositories.PrivatePaykitRepo

/** A [PrivatePaykitRepo] with no private payment list queued for any contact. */
internal fun noQueuedListRepo(): PrivatePaykitRepo = mock<PrivatePaykitRepo>().also {
    whenever { it.withQueuedPrivatePaymentList<Any?>(any(), any()) }.doSuspendableAnswer { call ->
        call.getArgument<suspend (Boolean) -> Any?>(1).invoke(false)
    }
}
