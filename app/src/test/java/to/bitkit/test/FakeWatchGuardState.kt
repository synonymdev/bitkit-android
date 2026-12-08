package to.bitkit.test

import to.bitkit.data.WatchGuardState
import to.bitkit.wearlink.OpenSend
import to.bitkit.wearlink.QuickPayDoc

/** What a paired watch said for the shared guards, set by the test. [failure] makes every read fail. */
class FakeWatchGuardState : WatchGuardState {
    var invoices: Set<String> = emptySet()
    var quickPay: QuickPayDoc? = null
    var sends: List<OpenSend> = emptyList()
    var isPaired = false
    var failure: Throwable? = null

    override suspend fun hasWatchInvoice(paymentHash: String, now: Long): Boolean {
        failure?.let { throw it }
        return paymentHash.lowercase() in invoices
    }

    override suspend fun watchQuickPay(): QuickPayDoc? {
        failure?.let { throw it }
        return quickPay
    }

    override suspend fun watchSends(): List<OpenSend> {
        failure?.let { throw it }
        return sends
    }

    override suspend fun isWatchPaired(): Boolean {
        failure?.let { throw it }
        return isPaired
    }
}
