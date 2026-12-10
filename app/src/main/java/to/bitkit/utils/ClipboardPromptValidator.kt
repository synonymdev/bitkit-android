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
        // Fetching remote metadata must wait for the user's OK tap.
        if (resolvesAddresslessLnurl(decoderInput(input))) return true
        var payload = input.coreTrim().removePrefix("lightning:")
        while (payload.startsWith("bitkit://")) {
            payload = payload.replace("bitkit://", "").coreTrim().removePrefix("lightning:")
        }
        payload = payload.coreTrim()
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

    private val SEGWIT_KEYS = setOf("bc", "tb", "bcrt")

    private fun String.coreTrim() = trim { it.isWhitespace() || it == '\u0085' }
}
