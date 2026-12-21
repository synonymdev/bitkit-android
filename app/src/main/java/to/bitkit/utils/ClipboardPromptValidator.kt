package to.bitkit.utils

import to.bitkit.ext.runSuspendCatching
import to.bitkit.nfc.decoderInput
import to.bitkit.nfc.isRefusedScan

object ClipboardPromptValidator {
    private val lightningAddressPattern = Regex("^[a-z0-9._-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}$")
    private val lnurlPattern = Regex(
        "^(?:(http[^\\n]*|bitcoin:[^\\n]*)[&?]lightning=|lightning:)?lnurl1[02-9ac-hj-np-z]+",
        RegexOption.IGNORE_CASE,
    )

    suspend fun isSupported(input: String, decode: suspend (String) -> Unit): Boolean {
        if (isRefusedScan(input)) return false
        // The text the decoder reads, after every wrapper it strips in any case. Fetching remote metadata must wait
        // for the user's OK tap.
        val payload = decoderInput(input)
        if (resolvesAddresslessLnurl(payload)) return hasAcceptedFields(payload, decode)
        if (!payload.startsWith("bitcoin:", ignoreCase = true) &&
            (lnurlPattern.containsMatchIn(payload) || lightningAddressPattern.matches(payload))
        ) {
            return true
        }

        return runSuspendCatching { decode(input) }.isSuccess
    }

    /**
     * Whether bitkit-core resolves [uri] over the network: a `bitcoin:` URI without an address and without a segwit
     * fallback (`bc`, `tb`, `bcrt`), whose `lightning` value is an LNURL.
     */
    private fun resolvesAddresslessLnurl(uri: String): Boolean {
        if (!uri.startsWith("bitcoin:?", ignoreCase = true)) return false
        val instructions = uri.substringAfter('?').split('&').mapNotNull {
            val key = it.substringBefore('=', missingDelimiterValue = "")
            val value = it.substringAfter('=', missingDelimiterValue = "")
            if (value.isEmpty()) null else key.lowercase() to value
        }
        if (instructions.any { it.first in SEGWIT_KEYS }) return false
        val lightning = instructions.firstOrNull { it.first == "lightning" }?.second
        return lightning?.startsWith("lnurl", ignoreCase = true) == true
    }

    /**
     * Whether bitkit-core accepts the other fields of [uri], a `bitcoin:` URI without an address that has an LNURL.
     * [decode] gets it with [PLACEHOLDER_ADDRESS], which bitkit-core reads locally with the same field checks. It
     * skips the `amount` there, so that is checked here.
     */
    private suspend fun hasAcceptedFields(uri: String, decode: suspend (String) -> Unit): Boolean {
        val query = uri.substringAfter('?')
        val amount = query.split('&').firstOrNull { it.substringBefore('=').equals("amount", ignoreCase = true) }
            ?.substringAfter('=', missingDelimiterValue = "").orEmpty()
        if (amount.isNotEmpty() && !POSITIVE_AMOUNT.matches(amount)) return false
        return runSuspendCatching { decode("bitcoin:$PLACEHOLDER_ADDRESS?$query") }.isSuccess
    }

    private val SEGWIT_KEYS = setOf("bc", "tb", "bcrt")

    /** The example address of BIP 173. Nothing is paid to it: the decoded result is dropped. */
    private const val PLACEHOLDER_ADDRESS = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"

    /** A decimal BTC amount above zero, in whole millisatoshis. Possessive, so a long run of zeros stays cheap. */
    private val POSITIVE_AMOUNT = Regex("(?=.*[1-9])0*+[0-9]{0,8}+(\\.[0-9]{0,11}+0*+)?")
}
