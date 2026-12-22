@file:Suppress("UnusedParameter", "RedundantSuspendModifier", "unused")

package com.synonym.paykit

/*
 * Stand-ins with the names and types of the approval calls in the next Paykit release. The release replaces this file:
 * delete it with the version bump. Until then every call answers that the relay can't be reached.
 */

data class DispatchApproval(var claim: ByteArray, var receipt: DispatchApprovalReceipt)

data class DispatchApprovalReceipt(var progress: ByteArray, var retryAtMs: ULong?)

sealed class DispatchAcknowledgment {
    data object Complete : DispatchAcknowledgment()

    data class Incomplete(
        val receipt: DispatchApprovalReceipt,
        val error: DispatchApprovalException,
    ) : DispatchAcknowledgment()
}

sealed class DispatchApprovalException : kotlin.Exception() {
    class InvalidLink : DispatchApprovalException()
    class InvalidRequest : DispatchApprovalException()
    class InvalidOrigin : DispatchApprovalException()
    class InvalidInbox : DispatchApprovalException()
    class InvalidReceipt : DispatchApprovalException()
    class InvalidMessage : DispatchApprovalException()
    class Unavailable : DispatchApprovalException()
    class Server(val status: UShort, val retryAfterMs: ULong?) : DispatchApprovalException()
}

fun dispatchAuthUrl(grantUrl: String, signedRequest: ByteArray, dispatchOrigin: String?): String =
    throw DispatchApprovalException.Unavailable()

suspend fun dispatchAwaitApproval(authUrl: String, timeoutSecs: UInt): DispatchApproval? =
    throw DispatchApprovalException.Unavailable()

suspend fun dispatchAckApproval(authUrl: String, receipt: DispatchApprovalReceipt): DispatchAcknowledgment =
    throw DispatchApprovalException.Unavailable()
