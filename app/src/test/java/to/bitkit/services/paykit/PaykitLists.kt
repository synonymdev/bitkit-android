package to.bitkit.services.paykit

import com.synonym.paykit.AllowanceList
import com.synonym.paykit.AllowanceView
import com.synonym.paykit.OneTimeRequest
import com.synonym.paykit.OneTimeRequestList
import com.synonym.paykit.PayeeActivityList
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.RecurringRequest
import com.synonym.paykit.RecurringRequestList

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
