package to.bitkit.env

import org.junit.Test
import org.lightningdevkit.ldknode.Network
import kotlin.test.assertEquals

class PaykitServersTest {
    companion object {
        private const val STAGING_DISPATCH = "https://dispatch.staging.pubky.app"
        private const val STAGING_RELAY = "https://push.staging.pubky.app"
        private const val TEST_DISPATCH = "https://dispatch.test"
        private const val TEST_RELAY = "https://push.test"
    }

    private class Build(
        val network: Network,
        val isDebug: Boolean,
        val isE2eTest: Boolean,
        val isTestPushEnabled: Boolean,
    ) {
        val servers = PaykitServers.resolve(network, isDebug, isE2eTest, isTestPushEnabled)

        override fun toString() =
            "$network, debug $isDebug, end-to-end test $isE2eTest, test push $isTestPushEnabled"
    }

    private val bools = listOf(true, false)
    private val builds = Network.entries.flatMap { network ->
        bools.flatMap { isDebug ->
            bools.flatMap { isE2eTest -> bools.map { Build(network, isDebug, isE2eTest, isTestPushEnabled = it) } }
        }
    }
    private val regtestDebugBuilds = builds.filter { it.network == Network.REGTEST && it.isDebug }

    @Test
    fun `no other network and no release build has a relay, and mainnet no Dispatch either`() {
        for (build in builds - regtestDebugBuilds.toSet()) {
            val dispatch = STAGING_DISPATCH.takeIf { build.network != Network.BITCOIN }
            assertEquals(PaykitServers(dispatch), build.servers, "$build")
        }
    }

    @Test
    fun `a regtest debug build that enables the test push has the local pair, also in end-to-end tests`() {
        for (build in regtestDebugBuilds.filter { it.isTestPushEnabled }) {
            assertEquals(PaykitServers(TEST_DISPATCH, TEST_RELAY), build.servers, "$build")
        }
    }

    @Test
    fun `any other end-to-end test build has no relay`() {
        val build = regtestDebugBuilds.single { it.isE2eTest && !it.isTestPushEnabled }

        assertEquals(PaykitServers(STAGING_DISPATCH), build.servers)
    }

    @Test
    fun `every other regtest debug build has staging's pair`() {
        val build = regtestDebugBuilds.single { !it.isE2eTest && !it.isTestPushEnabled }

        assertEquals(PaykitServers(STAGING_DISPATCH, STAGING_RELAY, pushProject = "bitkit-stag"), build.servers)
    }

    @Test
    fun `a relay never comes with the other one's Dispatch`() {
        val dispatches = mapOf(TEST_RELAY to TEST_DISPATCH, STAGING_RELAY to STAGING_DISPATCH)

        for (build in builds) {
            val relay = build.servers.pushRelayOrigin ?: continue
            assertEquals(dispatches.getValue(relay), build.servers.dispatchOrigin, "$build")
        }
    }
}
