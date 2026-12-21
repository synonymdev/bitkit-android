package to.bitkit.utils

import to.bitkit.ext.runSuspendCatching
import to.bitkit.nfc.decoderInput
import to.bitkit.nfc.hasRequiredParam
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
        if (resolvesAddresslessLnurl(payload)) return !hasRefusedField(payload)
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
     * Whether bitkit-core refuses [uri], a `bitcoin:` URI with an LNURL, for its other fields: a required (`req-`)
     * parameter, a repeated [SINGLETON_KEYS] key, or an `amount` that is malformed or zero. It does so before it
     * resolves the LNURL, so the request would only fail after the user's OK tap.
     */
    private fun hasRefusedField(uri: String): Boolean {
        val fields = uri.substringAfter('?').split('&')
            .map { it.substringBefore('=').lowercase() to it.substringAfter('=', missingDelimiterValue = "") }
        val singletons = fields.map { it.first }.filter { it in SINGLETON_KEYS }
        val amount = fields.firstOrNull { it.first == "amount" }?.second.orEmpty()
        return hasRequiredParam(uri) ||
            singletons.size != singletons.toSet().size ||
            amount.isNotEmpty() && !POSITIVE_AMOUNT.matches(amount)
    }

    private val SEGWIT_KEYS = setOf("bc", "tb", "bcrt")
    private val SINGLETON_KEYS = setOf("amount", "label", "message", "pop")

    /** A decimal BTC amount above zero, in whole millisatoshis. Possessive, so a long run of zeros stays cheap. */
    private val POSITIVE_AMOUNT = Regex("(?=.*[1-9])0*+[0-9]{0,8}+(\\.[0-9]{0,11}+0*+)?")
}
