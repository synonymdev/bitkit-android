package to.bitkit.env

import org.lightningdevkit.ldknode.Network

/**
 * The Pubky Dispatch the Paykit wallet enrolls at, and the push relay that wakes Bitkit for its messages, null where
 * nothing does. [pushProject] is the Firebase project the relay sends through, null for one that asks for none. They
 * are only ever chosen together, as a relay goes with its own Dispatch.
 */
internal data class PaykitServers(
    val dispatchOrigin: String?,
    val pushRelayOrigin: String? = null,
    val pushProject: String? = null,
) {
    companion object {
        private val STAGING = PaykitServers(dispatchOrigin = "https://dispatch.staging.pubky.app")

        fun resolve(
            network: Network,
            isDebug: Boolean,
            isE2eTest: Boolean,
            isTestPushEnabled: Boolean,
        ): PaykitServers = when {
            // None on mainnet until production runs.
            network == Network.BITCOIN -> PaykitServers(dispatchOrigin = null)
            network != Network.REGTEST || !isDebug -> STAGING
            isTestPushEnabled -> PaykitServers("https://dispatch.test", "https://push.test")
            // As for the wake gateway, so that wiped test installs leave no dead registrations.
            isE2eTest -> STAGING
            else -> STAGING.copy(pushRelayOrigin = "https://push.staging.pubky.app", pushProject = "bitkit-stag")
        }
    }
}
