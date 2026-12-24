package to.bitkit.services.paykit

import com.synonym.paykit.AllowanceList
import com.synonym.paykit.AllowanceView
import com.synonym.paykit.OneTimeRequest
import com.synonym.paykit.OneTimeRequestList
import com.synonym.paykit.PayeeActivityList
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.RecurringRequest
import com.synonym.paykit.RecurringRequestList

// What Paykit lists, and how many records it can't open right now.

internal fun requestList(vararg entries: OneTimeRequest, leftOut: ULong = 0uL) =
    OneTimeRequestList(entries.toList(), leftOut)

internal fun recurringRequestList(vararg entries: RecurringRequest, leftOut: ULong = 0uL) =
    RecurringRequestList(entries.toList(), leftOut)

internal fun activityList(vararg entries: PayeeRequest, leftOut: ULong = 0uL) =
    PayeeActivityList(entries.toList(), leftOut)

internal fun allowanceList(vararg entries: AllowanceView, leftOut: ULong = 0uL) =
    AllowanceList(entries.toList(), leftOut)
