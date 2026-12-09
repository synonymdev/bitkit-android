package to.bitkit.utils

import to.bitkit.ext.runSuspendCatching
import to.bitkit.nfc.isRefusedScan

object ClipboardPromptValidator {
    private val lightningAddressPattern = Regex("^[a-z0-9._-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}$")
    private val lnurlPattern = Regex(
        "^(?:(http[^\\n]*|bitcoin:[^\\n]*)[&?]lightning=|lightning:)?lnurl1[02-9ac-hj-np-z]+",
        RegexOption.IGNORE_CASE,
    )

    suspend fun isSupported(input: String, decode: suspend (String) -> Unit): Boolean {
        if (isRefusedScan(input)) return false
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

    private fun String.coreTrim() = trim { it.isWhitespace() || it == '\u0085' }
}
