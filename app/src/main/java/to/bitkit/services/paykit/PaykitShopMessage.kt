package to.bitkit.services.paykit

import com.synonym.paykit.SignedStatement

/**
 * What Bitkit sends a shop's server with the approval of its sign-in link: the account the server watches and, if the
 * seller shares it, their USDT address. Each is signed by this app under a label of the server's own protocol, for that
 * link and that seller only. The layout is in `docs/pubky-auth-companion-claims.md`.
 */
object PaykitShopMessage {
    const val ACCOUNT_LABEL = "paykit-server/v1/watch-only-account"
    const val USDT_LABEL = "paykit-server/v1/usdt-address"

    /** Length of an EVM address. */
    const val USDT_ADDRESS_LENGTH = 20

    private const val VERSION: Byte = 2

    suspend fun create(
        requestHash: ByteArray,
        seller: ByteArray,
        account: ByteArray,
        usdtAddress: ByteArray?,
        sign: suspend (label: String, fields: List<ByteArray>) -> SignedStatement,
    ): ByteArray {
        val signedAccount = sign(ACCOUNT_LABEL, listOf(requestHash, seller, account))
        val message = byteArrayOf(VERSION) + account + signedAccount.signature + signedAccount.certificate
        if (usdtAddress == null) return message
        val signedAddress = sign(USDT_LABEL, listOf(requestHash, seller, usdtAddress))
        // The message holds one certificate for both. Paykit reads it anew for each.
        check(signedAddress.certificate.contentEquals(signedAccount.certificate)) { "The app's certificate changed" }
        return message + usdtAddress + signedAddress.signature
    }
}
