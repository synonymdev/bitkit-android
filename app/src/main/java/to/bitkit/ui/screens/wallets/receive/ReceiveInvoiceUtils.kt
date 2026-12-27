package to.bitkit.ui.screens.wallets.receive

import to.bitkit.R
import to.bitkit.onchain.OnchainAddressWait
import to.bitkit.utils.Bip21Utils

/**
 * The request Receive offers over NFC and Bluetooth for [tab]: the one its QR shows, or null while that QR is replaced
 * by a spinner or an error. A failed update keeps the previous invoice, which must not stay payable nearby.
 * USDT draws its own screen and offers its request itself.
 */
internal fun nearbyReceiveRequest(
    tab: ReceiveTab,
    request: String?,
    hasInvoiceError: Boolean,
    isUpdating: Boolean,
    addressWait: OnchainAddressWait = OnchainAddressWait.NONE,
): String? {
    if (tab == ReceiveTab.USDT) return null
    val mode = getReceiveInvoiceDisplayMode(tab, hasInvoiceError, isUpdating, showDetails = false, addressWait)
    return request.takeIf { mode == ReceiveInvoiceDisplayMode.QR }
}

/** Whether [tab] shows the wallet's on-chain address, in its QR or its details. */
internal fun isOnchainAddressShown(
    tab: ReceiveTab,
    hasInvoiceError: Boolean,
    isUpdating: Boolean,
): Boolean = when (tab) {
    ReceiveTab.SAVINGS -> true
    ReceiveTab.AUTO -> !hasInvoiceError && !isUpdating
    else -> false
}

/** A cached node invoice waits for the node, while one Spark made can be paid without it. */
internal fun canShowBolt11(isNodeRunning: Boolean, canReceiveWithSpark: Boolean, isBolt11OnSpark: Boolean): Boolean =
    isNodeRunning || canReceiveWithSpark && isBolt11OnSpark

internal fun getReceiveInvoiceDisplayMode(
    tab: ReceiveTab,
    hasInvoiceError: Boolean,
    isUpdating: Boolean,
    showDetails: Boolean,
    addressWait: OnchainAddressWait = OnchainAddressWait.NONE,
): ReceiveInvoiceDisplayMode {
    if (tab.usesLightningInvoice()) {
        if (isUpdating) return ReceiveInvoiceDisplayMode.LOADING
        if (hasInvoiceError) return ReceiveInvoiceDisplayMode.ERROR
    }
    if (tab == ReceiveTab.SAVINGS) {
        if (addressWait == OnchainAddressWait.LOADING) return ReceiveInvoiceDisplayMode.ONCHAIN_LOADING
        if (addressWait == OnchainAddressWait.FAILED) return ReceiveInvoiceDisplayMode.ONCHAIN_ERROR
    }
    return if (showDetails) ReceiveInvoiceDisplayMode.DETAILS else ReceiveInvoiceDisplayMode.QR
}

/**
 * Returns the appropriate invoice/address for the selected tab.
 *
 * @param tab The selected receive tab
 * @param bip21 Full BIP21 invoice (onchain + lightning)
 * @param bolt11 Lightning invoice
 * @param canShowBolt11 Whether [bolt11] can be paid now: the node runs, or Spark made it
 * @param onchainAddress Pure Bitcoin address (fallback)
 * @param isWaitingForAddress Whether there is no on-chain address yet
 * @return The invoice string to display/encode in QR
 */
fun getInvoiceForTab(
    tab: ReceiveTab,
    bip21: String,
    bolt11: String,
    canShowBolt11: Boolean,
    canCreateLightningInvoice: Boolean = true,
    onchainAddress: String,
    hardwareAddress: String = "",
    hardwareAmountSats: ULong? = null,
    hardwareMessage: String = "",
    isReceiveInvoiceUpdating: Boolean = false,
    isWaitingForAddress: Boolean = false,
): String {
    if (isReceiveInvoiceUpdating && tab.usesLightningInvoice()) {
        return ""
    }

    return when (tab) {
        ReceiveTab.SAVINGS -> {
            // Return BIP21 without lightning parameter to preserve amount and other parameters
            removeLightningFromBip21(bip21, onchainAddress)
        }

        ReceiveTab.AUTO -> {
            if (isWaitingForAddress) {
                // Many wallets cannot read a BIP21 without an address, so the invoice stands alone
                bolt11.takeIf { canShowBolt11 && canCreateLightningInvoice }.orEmpty()
            } else if (canShowBolt11 && canCreateLightningInvoice) {
                bip21.takeIf { containsLightningParameter(it) }.orEmpty()
            } else {
                removeLightningFromBip21(bip21, onchainAddress)
            }
        }

        ReceiveTab.SPENDING -> {
            // Lightning only: empty while it can't be paid
            bolt11.takeIf { canShowBolt11 && canCreateLightningInvoice }.orEmpty()
        }

        ReceiveTab.USDT -> ""
        ReceiveTab.HARDWARE -> hardwareAddress.takeIf(String::isNotBlank)?.let { address ->
            Bip21Utils.buildBip21Url(
                bitcoinAddress = address,
                amountSats = hardwareAmountSats?.takeUnless { it == 0uL },
                message = hardwareMessage,
            )
        }.orEmpty()
    }
}

/**
 * Returns the appropriate text to copy to clipboard for the savings tab.
 * Copies the plain address when there are no extra invoice details (no amount, no message),
 * or the BIP21 URI (without lightning) when extra details are present.
 *
 * @param bip21 Full BIP21 URI (onchain + optional lightning)
 * @param onchainAddress Plain Bitcoin address (fallback)
 * @return Plain address if no extra params, BIP21 URI without lightning if there are extra params
 */
fun getSavingsCopyText(bip21: String, onchainAddress: String): String {
    val bip21WithoutLightning = removeLightningFromBip21(bip21, onchainAddress)
    return if ('?' in bip21WithoutLightning) bip21WithoutLightning else onchainAddress
}

/**
 * Removes the lightning parameter from a BIP21 URI while preserving all other parameters.
 *
 * @param bip21 Full BIP21 URI (e.g., bitcoin:address?amount=0.001&lightning=lnbc...)
 * @param fallbackAddress Fallback address if BIP21 is empty or invalid
 * @return BIP21 URI without the lightning parameter (e.g., bitcoin:address?amount=0.001)
 */
fun removeLightningFromBip21(bip21: String, fallbackAddress: String): String {
    if (bip21.isBlank()) return fallbackAddress

    // Remove lightning parameter using regex
    // Handles both "?lightning=..." and "&lightning=..." cases
    val withoutLightning = bip21
        .replace(Regex("[?&]lightning=[^&]*"), "")
        .replace(Regex("\\?$"), "") // Remove trailing ? if it's the last char

    return withoutLightning.ifBlank { fallbackAddress }
}

/**
 * Checks if a BIP21 URI contains a lightning parameter.
 *
 * @param bip21 The BIP21 URI to check
 * @return true if the URI contains a lightning parameter, false otherwise
 */
private fun containsLightningParameter(bip21: String): Boolean {
    return Regex("[?&]lightning=[^&]*").containsMatchIn(bip21)
}

/**
 * Returns the appropriate QR code logo resource for the selected tab.
 *
 * @param tab The selected receive tab
 * @return Drawable resource ID for QR logo
 */
fun getQrLogoResource(tab: ReceiveTab): Int {
    return when (tab) {
        ReceiveTab.SAVINGS -> R.drawable.ic_btc_circle
        ReceiveTab.AUTO -> R.drawable.ic_unified_circle
        ReceiveTab.SPENDING -> R.drawable.ic_ln_circle
        ReceiveTab.USDT -> R.drawable.tether_circle
        ReceiveTab.HARDWARE -> R.drawable.ic_btc_circle_blue
    }
}

internal fun ReceiveTab.usesLightningInvoice(): Boolean = this == ReceiveTab.AUTO || this == ReceiveTab.SPENDING
