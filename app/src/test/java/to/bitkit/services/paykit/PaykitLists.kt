package to.bitkit.services.paykit

import com.synonym.paykit.AllowanceList
import com.synonym.paykit.AllowanceView
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.OneTimeRequest
import com.synonym.paykit.OneTimeRequestList
import com.synonym.paykit.PayeeActivityList
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.RecurringRequest
import com.synonym.paykit.RecurringRequestList
import com.synonym.paykit.RequestLists
import org.mockito.kotlin.KStubbing
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.whenever
import kotlin.time.Clock

// What Paykit lists, how many records it can't open right now, how many of these never, how many moved payments it has
// yet to load, and whether it read all its records.

internal fun requestList(
    vararg entries: OneTimeRequest,
    leftOut: ULong = 0uL,
    notLoaded: ULong = 0uL,
    complete: Boolean = true,
) = OneTimeRequestList(entries.toList(), leftOut, notLoaded, complete)

internal fun recurringRequestList(
    vararg entries: RecurringRequest,
    leftOut: ULong = 0uL,
    complete: Boolean = true,
) = RecurringRequestList(entries.toList(), leftOut, notLoaded = 0uL, complete)

internal fun activityList(
    vararg entries: PayeeRequest,
    leftOut: ULong = 0uL,
    notLoaded: ULong = 0uL,
    complete: Boolean = true,
) = PayeeActivityList(entries.toList(), leftOut, notLoaded, complete)

internal fun allowanceList(
    vararg entries: AllowanceView,
    leftOut: ULong = 0uL,
    neverOpen: ULong = 0uL,
    complete: Boolean = true,
) = AllowanceList(entries.toList(), leftOut, neverOpen, complete)

/** Has the wallet tell both lists of requests at once, and one payment alone, as a test stubs each of the lists. */
internal fun NativeWallet.stubFromLists() {
    whenever { requestLists() }.doSuspendableAnswer { RequestLists(requests(), recurringRequests()) }
    whenever { payment(any()) }.doSuspendableAnswer { call ->
        payments().firstOrNull { it.attemptId == call.getArgument<String>(0) }
    }
}

/** Has [PaykitWalletRequests.recurringForLists] give what [PaykitWalletRequests.recurringRequests] is stubbed with. */
internal fun KStubbing<PaykitWalletRequests>.stubRecurringForLists(
    clock: Clock = Clock.System,
    hidden: () -> Set<String> = { emptySet() },
    hasAll: () -> Boolean = { true },
) {
    onBlocking { recurringForLists() } doSuspendableAnswer {
        val read = PaykitRecurringRead(
            (it.mock as PaykitWalletRequests).recurringRequests(),
            clock.now().toEpochMilliseconds(),
            hasAll(),
        )
        PaykitRecurringRead(read.requests, read.atMs, read.hasAll, read.listed + hidden())
    }
}

/** Has [PaykitWalletRequests.sentForLists] give what a test stubs [PaykitWalletRequests.sentRequests] with. */
internal fun KStubbing<PaykitWalletRequests>.stubSentForLists(clock: Clock = Clock.System) {
    onBlocking { sentForLists() } doSuspendableAnswer {
        PaykitSentRead((it.mock as PaykitWalletRequests).sentRequests(), clock.now().toEpochMilliseconds())
    }
}
