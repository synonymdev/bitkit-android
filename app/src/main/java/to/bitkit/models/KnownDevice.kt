package to.bitkit.models

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

@Serializable
@Immutable
data class KnownDevice(
    val id: String,
    val name: String?,
    val path: String,
    val transportType: TransportType,
    val label: String?,
    val model: String?,
    val lastConnectedAt: Long,
    /** Account-level extended public keys per address type. */
    val xpubs: Map<String, String> = emptyMap(),
    /** Bitkit-side funds label set by the user while pairing; null until renamed within Bitkit. */
    val customLabel: String? = null,
    val walletId: String = "",
    /**
     * Whether this entry is a passphrase (hidden) wallet. Nothing else in the record can tell one
     * apart from the standard wallet: the xpubs are opaque and the selected mode only lives in
     * memory, so reconnects would silently fall back to the standard wallet without this. The
     * passphrase itself is never persisted.
     */
    val passphraseProtected: Boolean = false,
    /**
     * The Trezor's own device id, which it regenerates when wiped. Entries of the same transport
     * that report a different one belong to a seed the device can no longer sign for.
     */
    val trezorDeviceId: String? = null,
    /** Entries stored before other vendors existed carry no vendor and are Trezor ones. */
    val vendor: HwWalletVendor = HwWalletVendor.TREZOR,
    /** The Jade's efuse MAC: the one identifier that survives a USB replug, which renumbers [path]. */
    val jadeDeviceId: String? = null,
    /**
     * Root fingerprint read from the device's QR export. A QR wallet never connects, so composing its
     * PSBTs takes the key origins from here instead of asking the device.
     */
    val masterFingerprint: String? = null,
) {
    /** The vendor's own stable device identifier, when the device reported one. */
    val hardwareId: String?
        get() = when (vendor) {
            HwWalletVendor.TREZOR -> trezorDeviceId
            HwWalletVendor.BLOCKSTREAM -> jadeDeviceId
        }
}

internal fun KnownDevice.matches(deviceId: String) = id == deviceId || path == deviceId

/**
 * Cross-transport identity of the wallet a device entry tracks: entries created by pairing the same
 * physical device over different transports share the same xpubs. Entries without captured xpubs fall
 * back to their own transport-level id.
 */
internal val KnownDevice.walletKey: String
    get() = walletKey(xpubs, id)

/** Wallet identity scoped to its signing protocol, so equal seeds on two vendors stay independent. */
internal val KnownDevice.vendorWalletKey: String
    get() = "${vendor.deviceType}:$walletKey"

internal fun walletKey(xpubs: Map<String, String>, fallback: String): String =
    xpubs.values.sorted().joinToString().ifEmpty { fallback }

/**
 * Whether a stored entry gives way to the one just read. That covers the identity it holds and the
 * entry this connect refreshed, since reading a previously rejected address type changes the
 * walletKey and matching on the new key alone would leave the old entry behind as a duplicate.
 * Wallets of a seed the device no longer carries go too when its device id changes on a wipe, as a
 * Trezor's does: nothing would ever supersede them by key material. An unknown device id proves
 * nothing, so those entries are left alone.
 */
internal fun KnownDevice.isReplacedBy(known: KnownDevice, refreshed: KnownDevice?): Boolean {
    if (vendor != known.vendor) return false
    if (id != known.id) return false
    if (walletKey == known.walletKey) return true
    if (refreshed != null && walletKey == refreshed.walletKey) return true
    return known.hardwareId != null && hardwareId != null && hardwareId != known.hardwareId
}

internal fun deriveHardwareWalletId(xpubs: Map<String, String>, vendor: HwWalletVendor): String? =
    if (xpubs.isEmpty()) {
        null
    } else {
        runCatching { HwWalletId.derive(xpubs, deviceType = vendor.deviceType) }.getOrNull()
    }

/**
 * The wallet id for [xpubs]: a stored entry's id when one holds the same wallet, otherwise a derived one.
 * [keptWalletIds] are ids that still carry a removed or restored wallet's name or tags; a derived id
 * among them wins, so that data comes back.
 */
internal fun List<KnownDevice>.findHardwareWalletId(
    xpubs: Map<String, String>,
    fallback: String,
    vendor: HwWalletVendor,
    keptWalletIds: Set<String> = emptySet(),
    derive: (Map<String, String>) -> String? = { deriveHardwareWalletId(it, vendor) },
): String {
    val walletKey = walletKey(xpubs, fallback)
    val stored = firstOrNull { it.vendor == vendor && it.walletKey == walletKey }
        ?: firstOrNull { it.vendor == vendor && it.walletId.isNotBlank() && it.isSameWalletAs(xpubs) }
    stored?.walletId?.takeIf { it.isNotBlank() }?.let { return it }
    val candidates = hardwareWalletIdCandidates(xpubs, vendor, derive)
    return (candidates.firstOrNull { it in keptWalletIds } ?: candidates.firstOrNull()).orEmpty()
}

/**
 * The all-accounts ids of a Jade with [xpubs] that still have data kept under them ([keptWalletIds], or all when
 * null) while the wallet now has another [walletId]. A Jade first added by QR code gets its native segwit id, so
 * a name or tags an older version kept under the all-accounts id can be moved over only once a wired connect
 * reads every account. A Jade paired on firmware without taproot kept its data under the id of its other
 * accounts, so that id is tried too.
 */
internal fun legacyJadeWalletIds(
    xpubs: Map<String, String>,
    walletId: String,
    keptWalletIds: Set<String>?,
    derive: (Map<String, String>) -> String? = { deriveHardwareWalletId(it, HwWalletVendor.BLOCKSTREAM) },
): List<String> = listOf(xpubs, xpubs - HwFundingAddressType.TAPROOT.settingsKey)
    .filter { it.isNotEmpty() }
    .distinct()
    .mapNotNull { accounts ->
        derive(accounts)?.takeIf { it.isNotBlank() && it != walletId && keptWalletIds?.contains(it) != false }
    }
    .distinct()

/**
 * Derived ids for [xpubs], preferred first. A Jade's identity is its native segwit account: a QR export
 * holds only that account while a wired connect reads them all, so both must reach the same id. Before
 * that, a wired Jade's id came from all its accounts; that id stays a candidate so data kept under it
 * is found again.
 */
private fun hardwareWalletIdCandidates(
    xpubs: Map<String, String>,
    vendor: HwWalletVendor,
    derive: (Map<String, String>) -> String?,
): List<String> {
    val fromAll = xpubs.takeIf { it.isNotEmpty() }?.let(derive)
    val fromFunding = jadeFundingWalletId(xpubs, vendor, derive)
    return listOfNotNull(fromFunding, fromAll).filter { it.isNotBlank() }.distinct()
}

/**
 * The id a Jade of [xpubs] is added under today, from its native segwit account alone; null for other
 * vendors or without that account. Kept data is stored under it so either way of adding finds it.
 */
internal fun jadeFundingWalletId(
    xpubs: Map<String, String>,
    vendor: HwWalletVendor,
    derive: (Map<String, String>) -> String? = { deriveHardwareWalletId(it, vendor) },
): String? = xpubs[FUNDING_KEY]
    ?.takeIf { vendor == HwWalletVendor.BLOCKSTREAM }
    ?.let { derive(mapOf(FUNDING_KEY to it)) }
    ?.takeIf { it.isNotBlank() }

private val FUNDING_KEY = HwFundingAddressType.DEFAULT.settingsKey

/**
 * Whether this entry holds the wallet of [xpubs]. A Jade is matched on its native segwit account alone:
 * a QR export can list other accounts, and one key shared there must not join two wallets.
 */
internal fun KnownDevice.isSameWalletAs(xpubs: Map<String, String>): Boolean = when (vendor) {
    HwWalletVendor.BLOCKSTREAM -> xpubs[FUNDING_KEY]?.let { it == this.xpubs[FUNDING_KEY] } == true
    HwWalletVendor.TREZOR -> sharesAccountWith(xpubs)
}

/**
 * A stored Jade wallet that a QR export's [xpubs] disagree with. An entry is checked when it shares a key with
 * the export or holds its native segwit account; it must then hold each key under the same address type and no
 * other key for a type both carry, and come from the same seed when both name its [masterFingerprint], which
 * signing takes from the newest entry. A genuine export of a paired Jade always agrees, and one from firmware
 * without taproot only leaves that type out.
 */
internal fun List<KnownDevice>.conflictingJade(xpubs: Map<String, String>, masterFingerprint: String): KnownDevice? {
    val keys = xpubs.values.toSet()
    return firstOrNull { device ->
        device.vendor == HwWalletVendor.BLOCKSTREAM &&
            (device.xpubs.values.any { it in keys } || device.isSameWalletAs(xpubs)) &&
            (
                device.masterFingerprint?.let { !it.equals(masterFingerprint, ignoreCase = true) } == true ||
                    xpubs.any { (type, xpub) ->
                        device.xpubs[type]?.let { it != xpub } ?: (xpub in device.xpubs.values)
                    }
                )
    }
}

internal fun List<KnownDevice>.withHardwareWalletIds(): List<KnownDevice> {
    val existingByWallet = filter { it.walletId.isNotBlank() }
        .associate { it.vendorWalletKey to it.walletId }
    val generatedByWallet = mutableMapOf<String, String>()

    return map {
        val walletId = existingByWallet[it.vendorWalletKey]
            ?: generatedByWallet.getOrPut(it.vendorWalletKey) {
                deriveHardwareWalletId(it.xpubs, it.vendor).orEmpty()
            }
        if (it.walletId == walletId) it else it.copy(walletId = walletId)
    }
}

/** Whether an entry holds the same key as [xpubs] for an address type both of them carry. */
internal fun KnownDevice.sharesAccountWith(xpubs: Map<String, String>): Boolean =
    xpubs.any { (addressType, xpub) -> this.xpubs[addressType] == xpub }
