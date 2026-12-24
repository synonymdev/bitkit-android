package to.bitkit.ext

import com.synonym.bitkitcore.BroadcastException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

fun Throwable.isBroadcastConnectivityFailure(): Boolean =
    generateSequence(this) { it.cause }.any {
        it is TimeoutCancellationException || it is BroadcastException.ElectrumException
    }

fun Throwable.isDefiniteHardwarePreBroadcastFailure(): Boolean = generateSequence(this) { it.cause }.any {
    it is BroadcastException.InvalidHex || it is BroadcastException.InvalidTransaction
}

/** bitkit-core raises this text when it never reached a server, so no transaction bytes went out. */
private const val ELECTRUM_CONNECT_FAILURE_PREFIX = "Failed to connect to Electrum:"

private fun BroadcastException.ElectrumException.isConnectFailure(): Boolean =
    errorDetails.startsWith(ELECTRUM_CONNECT_FAILURE_PREFIX, ignoreCase = true)

fun Throwable.isHardwareBroadcastNotSubmitted(): Boolean = generateSequence(this) { it.cause }.any {
    it is BroadcastException.ElectrumException && it.isConnectFailure()
}

// A recognized node refusal permits leaving the sheet, but never proves non-delivery.
fun Throwable.isHardwareBroadcastRefusalForNavigation(): Boolean =
    isDefiniteHardwarePreBroadcastFailure() || generateSequence(this) { it.cause }.any {
        if (it !is BroadcastException.ElectrumException) return@any false
        val details = it.errorDetails
        val prefix = "broadcast failed: "
        if (!details.startsWith(prefix, ignoreCase = true)) return@any false
        val reason = details.drop(prefix.length)
        val serverPrefix = "electrum server error: "
        val message = if (reason.startsWith(serverPrefix, ignoreCase = true)) {
            refusalMessageFromJson(reason.drop(serverPrefix.length)) ?: return@any false
        } else {
            reason
        }
        message.isKnownHardwareRefusal()
    }

/**
 * Whether a server answered bitkit-core's one broadcast with a reason it never gives for a transaction that is out. It
 * proves nothing about an earlier broadcast of the same transaction.
 */
fun Throwable.isProvenHardwareRefusal(): Boolean = generateSequence(this) { it.cause }.any {
    val prefix = "broadcast failed: electrum server error: "
    it is BroadcastException.ElectrumException && it.errorDetails.startsWith(prefix, ignoreCase = true) &&
        refusalMessageFromJson(it.errorDetails.drop(prefix.length))?.isKnownHardwareRefusal(isProof = true) == true
}

private val provenRefusals = listOf("min relay fee not met", "mempool min fee not met", "non-final")

private fun refusalMessageFromJson(payload: String): String? = runCatching {
    when (val element = Json.parseToJsonElement(payload)) {
        is JsonPrimitive -> element.takeIf { it.isString }?.contentOrNull
        is JsonObject -> (element["message"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        else -> null
    }
}.getOrNull()

private fun String.isKnownHardwareRefusal(isProof: Boolean = false): Boolean {
    val rpcPrefix = "sendrawtransaction RPC error: "
    val message = if (startsWith(rpcPrefix, ignoreCase = true)) {
        refusalMessageFromJson(drop(rpcPrefix.length)) ?: return false
    } else if (startsWith("sendrawtransaction RPC error ", ignoreCase = true)) {
        val coded = drop("sendrawtransaction RPC error ".length)
        val code = coded.substringBefore(": ")
        if (code !in listOf("-25", "-26") || !coded.startsWith("$code: ")) return false
        coded.drop(code.length + 2)
    } else {
        this
    }
    // Match the complete Bitcoin Core replacement refusal; unknown suffixes remain guarded.
    val replacementRefusal = Regex(
        """insufficient fee, rejecting replacement [0-9a-f]{64}; new feerate """ +
            """[0-9]+\.[0-9]{8} btc/kvb <= old feerate [0-9]+\.[0-9]{8} btc/kvb""",
    )
    if (!isProof && replacementRefusal.matches(message.lowercase())) return true
    val otherRefusals = listOf("bad-txns-inputs-missingorspent", "txn-mempool-conflict")
    val reasons = if (isProof) provenRefusals else provenRefusals + otherRefusals
    return message.lineSequence().any { line ->
        val reason = line.trim().lowercase()
        reasons.any { known -> reason == known || reason.startsWith("$known,") || reason.startsWith("$known ") }
    }
}
