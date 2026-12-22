package to.bitkit.flags

import org.lightningdevkit.ldknode.Network

object WatchLinkFlags {
    /**
     * Whether the phone may pair with a Wear OS watch. Always on off mainnet. On mainnet it is off unless dev mode
     * is on and the Dev Settings switch [isMainnetOverride] is on, for testers of the watch app's testing track: two
     * live Spark instances on one seed are not cleared for everyone yet (#2152).
     */
    fun isEnabled(network: Network, isDevModeEnabled: Boolean, isMainnetOverride: Boolean?): Boolean =
        network != Network.BITCOIN || (isDevModeEnabled && isMainnetOverride == true)

    /**
     * Whether a wallet may go to a watch whose key attestation was not verified, as on an emulator. Only a debug build
     * off mainnet; no switch changes it.
     */
    fun isUnverifiedTransferAllowed(network: Network, isDebug: Boolean): Boolean =
        isDebug && network != Network.BITCOIN
}
