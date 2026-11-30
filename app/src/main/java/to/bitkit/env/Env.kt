package to.bitkit.env

import android.os.Build
import com.synonym.bitkitcore.UsdtDestination
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import org.lightningdevkit.ldknode.LogLevel
import org.lightningdevkit.ldknode.Network
import to.bitkit.BuildConfig
import to.bitkit.BuildConfig.VERSION_NAME
import to.bitkit.ext.ensureDir
import to.bitkit.utils.Logger
import java.io.File
import kotlin.io.path.Path
import com.synonym.bitkitcore.Network as BitkitCoreNetwork

internal data class LocalSparkSettings(val configBase64: String, val chainUrl: String) {
    companion object {
        fun fromInputs(configBase64: String, chainUrl: String): LocalSparkSettings? {
            if (configBase64.isBlank() && chainUrl.isBlank()) return null
            return LocalSparkSettings(configBase64, chainUrl.trimEnd('/'))
        }
    }

    val isComplete: Boolean get() = configBase64.isNotBlank() && chainUrl.isNotBlank()
}

@Suppress("ConstPropertyName", "KotlinConstantConditions", "SimplifyBooleanWithConstants")
internal object Env {
    /**
     * Whether the phone offers pairing with a Wear OS watch. Off on mainnet for as long as the watch app is: two live
     * Spark instances on one seed are not safe until the real-time sync server is on (#2152).
     */
    val isWatchLinkEnabled: Boolean get() = network != Network.BITCOIN

    val isUsdtEnabled: Boolean get() = (network == Network.BITCOIN || isDebug) &&
        usdtRpcUrl != null && usdtBundlerUrl.isNotBlank()
    val usdtBundlerUrl: String get() = BuildConfig.USDT_BUNDLER_URL
    val usdtDepositsUrl: String? get() = BuildConfig.USDT_DEPOSITS_URL.takeIf { it.isNotBlank() }
    val usdtBridgesUrl: String? get() = BuildConfig.USDT_BRIDGES_URL.takeIf { it.isNotBlank() }
    val usdtRpcUrl: String? get() = BuildConfig.USDT_RPC_URL.takeIf { it.isNotBlank() }

    val usdtDestinations: List<UsdtDestination> get() {
        val enabled = BuildConfig.USDT_BRIDGE_NETWORKS.split(',').map { it.trim() }.toSet()
        return listOf(UsdtDestination.ARBITRUM) + listOf(
            "ethereum" to UsdtDestination.ETHEREUM,
            "polygon" to UsdtDestination.POLYGON,
            "plasma" to UsdtDestination.PLASMA,
            "stable" to UsdtDestination.STABLE,
        ).filter { it.first in enabled }.map { it.second }
    }

    val breezApiKey: String? get() = BuildConfig.BREEZ_API_KEY.takeIf { it.isNotBlank() }

    /**
     * Esplora endpoint for the node's chain source on regtest builds, set to put the wallet on Spark's regtest chain
     * through `scripts/spark-regtest-esplora.py`; Electrum is used when unset.
     */
    val regtestEsploraUrl: String?
        get() = BuildConfig.ESPLORA_URL.takeIf { it.isNotBlank() && network == Network.REGTEST }

    /** Blocktank's nodes, used when its API, which is going away, can't be reached. */
    val blocktankFallbackPeers
        get() = listOf(
            "039b8b4dd1d88c2c5db374290cda397a8f5d79f312d6ea5d5bfdfc7c6ff363eae3@34.65.111.104:9735",
            "03816141f1dce7782ec32b66a300783b1d436b19777e7c686ed00115bd4b88ff4b@34.65.191.64:9735",
            "02a371038863605300d0b3fc9de0cf5ccb57728b7f8906535709a831b16e311187@34.65.127.202:9735",
        ).takeIf { network == Network.BITCOIN }.orEmpty()

    val isDebug = BuildConfig.DEBUG

    /** Basic auth (`user:password`) for Blocktank's regtest routes, set only in debug builds. */
    val blocktankRegtestAuth: String? get() = BuildConfig.BLOCKTANK_REGTEST_AUTH.takeIf { isDebug && it.isNotBlank() }
    const val isE2eTest = BuildConfig.E2E
    val e2eBackend = BuildConfig.E2E_BACKEND.lowercase()
    val isLocalE2eBackend = isE2eTest && e2eBackend == "local"
    const val e2eLocalHost = BuildConfig.E2E_LOCAL_HOST
    const val e2eHomegateUrl = BuildConfig.E2E_HOMEGATE_URL
    val e2eHomeserverPubky = BuildConfig.E2E_HOMESERVER_PUBKY.takeIf { isLocalE2eBackend && it.isNotBlank() }
    val network = Network.valueOf(BuildConfig.NETWORK)
    val localSparkSettings = if (isDebug && isLocalE2eBackend && network == Network.REGTEST) {
        LocalSparkSettings.fromInputs(BuildConfig.SPARK_LOCAL_CONFIG_B64, BuildConfig.SPARK_LOCAL_CHAIN_URL)
    } else {
        null
    }
    val locales = BuildConfig.LOCALES.split(",")
    const val walletSyncIntervalSecs = 10_uL
    const val walletSyncTimeoutSecs = 10_uL
    val platform = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
    const val version = "$VERSION_NAME (${BuildConfig.VERSION_CODE})"

    val ldkLogLevel = LogLevel.TRACE

    /**
     * Whether LN -> onchain swaps can reach a Boltz backend. Boltz only serves a public API on
     * mainnet: its testnet deployment is deprecated and regtest resolves to a local backend that
     * no build of ours can reach. Elsewhere the transfer to savings closes a channel instead.
     */
    val isSwapSupported get() = network == Network.BITCOIN

    /**
     * Whether a Paykit payment may route through a Pubky Swaps provider when no balance reaches the contact's
     * endpoints. Regtest debug builds with `PUBKY_SWAPS_ROUTES=true` only.
     */
    val isPubkySwapsRouteEnabled: Boolean
        get() = isDebug && network == Network.REGTEST && BuildConfig.PUBKY_SWAPS_ROUTES

    /** Swap providers to ask besides the user's contacts, from `PUBKY_SWAPS_PROVIDERS` (comma-separated pubkys). */
    val pubkySwapsProviders: List<String>
        get() = BuildConfig.PUBKY_SWAPS_PROVIDERS.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    const val fxRateRefreshInterval = 2 * 60 * 1000L // 2 minutes in millis
    const val fxRateStaleThreshold = 10 * 60 * 1000L // 10 minutes in millis
    const val lspOrdersRefreshInterval = 2 * 60 * 1000L // 2 minutes in millis

    const val FILE_PROVIDER_AUTHORITY = "${BuildConfig.APPLICATION_ID}.fileprovider"
    const val SUPPORT_EMAIL = "support@synonym.to"
    const val PIN_LENGTH = 4
    const val PIN_ATTEMPTS = 8

    // region urls

    val electrumServerUrl: String
        get() {
            return when (network) {
                Network.BITCOIN -> ElectrumServers.MAINNET.ESPLORA
                Network.REGTEST -> {
                    if (isLocalE2eBackend) ElectrumServers.REGTEST.LOCAL else ElectrumServers.REGTEST.STAG
                }
                Network.TESTNET -> ElectrumServers.TESTNET
                else -> TODO("${network.name} network not implemented")
            }
        }

    val ldkRgsServerUrl
        get() = when (network) {
            Network.BITCOIN -> "https://rgs.blocktank.to/snapshot"
            Network.TESTNET -> "https://rapidsync.lightningdevkit.org/testnet/snapshot"
            Network.REGTEST -> "https://bitkit.stag0.blocktank.to/rgs/snapshot"
            else -> null
        }

    val ldkScorerUrl
        get() = when (network) {
            Network.BITCOIN -> "https://api.blocktank.to/scorer-prod"
            Network.REGTEST -> "https://api.stag0.blocktank.to/scorer"
            else -> null
        }

    val vssStoreIdPrefix get() = "bitkit_v1_${network.name.lowercase()}"

    private val backupTestEndpoints get() = BackupTestEndpoints.resolve(
        enabled = isDebug && isE2eTest,
        vss = BuildConfig.E2E_VSS_SERVER_URL,
        auth = BuildConfig.E2E_LNURL_AUTH_SERVER_URL,
    )

    val vssServerUrl
        get() = backupTestEndpoints?.vss ?: when (network) {
            Network.BITCOIN -> "https://api.bitkit.to/vss_rs_auth"
            else -> "https://bitkit.stag0.blocktank.to/vss_rs_auth"
        }

    val lnurlAuthServerUrl
        get() = backupTestEndpoints?.auth ?: when (network) {
            Network.BITCOIN -> "https://api.bitkit.to/lnurl_auth/auth"
            else -> "https://bitkit.stag0.blocktank.to/lnurl_auth/auth"
        }

    /**
     * Domain the VSS LNURL-auth linking key is derived for. Mainnet keeps `bitkit.to`, where the auth
     * server used to live, so wallets keep their VSS identity. `null` uses the returned LNURL's domain.
     */
    val lnurlAuthKeyDomain: String?
        get() = if (backupTestEndpoints == null && network == Network.BITCOIN) "bitkit.to" else null

    val blockExplorerUrl
        get() = when (network) {
            Network.BITCOIN -> "https://mempool.space"
            Network.SIGNET -> "https://mutinynet.com"
            Network.TESTNET -> "https://mempool.space/testnet"
            Network.REGTEST -> "https://mempool.bitkit.stag0.blocktank.to/"
        }

    /** The Electrum server the running node syncs from; null while no node runs or it uses Esplora. */
    val activeElectrumServerUrl = MutableStateFlow<String?>(null)

    /**
     * Whether the node's chain is the one Spark watches, so an on-chain funding of Spark from Savings or a hardware
     * wallet reaches it. Hosted regtest supports the node's Spark Esplora proxy. A local fixture shares it only while
     * Spark reads the fixture's REST on [localHost], or on loopback forwarded there by `adb reverse`, and the node runs
     * on the fixture's Electrum. Hardware wallets read the node's Electrum setting, so a server selected by a restore
     * or in settings keeps it false.
     */
    fun sparkSharesNodeChain(
        network: Network,
        regtestEsploraUrl: String?,
        localSpark: LocalSparkSettings?,
        nodeElectrumUrl: String?,
        localHost: String = e2eLocalHost,
    ): Boolean = when {
        network != Network.REGTEST -> true
        localSpark == null -> regtestEsploraUrl != null
        else ->
            regtestEsploraUrl == null &&
                localSpark.isComplete &&
                localSpark.chainUrl in setOf(localHost, "127.0.0.1").map { "http://$it:23090/api" } &&
                nodeElectrumUrl == ElectrumServers.REGTEST.local(localHost)
    }

    val sparkSharesNodeChain: Boolean get() = sparkSharesChainWith(activeElectrumServerUrl.value)

    /** [sparkSharesNodeChain] as the running node changes, for screens that show it. */
    val sparkSharesNodeChainFlow: Flow<Boolean> = activeElectrumServerUrl.map(::sparkSharesChainWith)

    private fun sparkSharesChainWith(nodeElectrumUrl: String?): Boolean =
        sparkSharesNodeChain(network, regtestEsploraUrl, localSparkSettings, nodeElectrumUrl)

    /** REST endpoint for the Spark SDK. An unconfigured regtest uses the SDK's hosted default. */
    fun sparkChainServiceUrl(
        network: Network,
        localSpark: LocalSparkSettings? = localSparkSettings,
    ): String? = when (network) {
        Network.BITCOIN -> bitkitEsploraUrl
        Network.REGTEST -> localSpark?.takeIf { it.isComplete }?.chainUrl
        else -> null
    }

    /** Regtest endpoint for app-side payout reads and emergency-exit reads and broadcasts. */
    fun sparkRegtestEsploraUrl(localSpark: LocalSparkSettings? = localSparkSettings): String? =
        if (localSpark == null) {
            "https://regtest-mempool.us-west-2.sparkinfra.net/api"
        } else {
            sparkChainServiceUrl(Network.REGTEST, localSpark)
        }

    val blocktankBaseUrl
        get() = when (network) {
            Network.BITCOIN -> "https://api1.blocktank.to"
            else -> "https://api.stag0.blocktank.to"
        }
    val blocktankApiUrl: String
        get() {
            val fixture = BlocktankTestEndpoint.resolve(isDebug && isE2eTest, BuildConfig.E2E_BLOCKTANK_API_URL)
            return fixture ?: when (network) {
                Network.BITCOIN -> "$blocktankBaseUrl/api"
                else -> "$blocktankBaseUrl/blocktank/api/v2"
            }
        }

    val btcRatesServer
        get() = when (network) {
            Network.BITCOIN -> "https://api1.blocktank.to/api/fx/rates/btc"
            else -> "https://bitkit.stag0.blocktank.to/fx/rates/btc"
        }

    const val chatwootUrl = "https://synonym.to/api/chatwoot"
    const val newsBaseUrl = "https://feeds.synonym.to/news-feed/api"
    const val mempoolBaseUrl = "https://mempool.space/api"
    const val bitkitEsploraUrl = "https://api.bitkit.to/electrs"
    const val pricesWidgetBaseUrl = "https://feeds.synonym.to/price-feed/api"

    const val APP_STORE_URL = "https://apps.apple.com/app/bitkit-wallet/id6502440655"
    const val PLAY_STORE_URL = "https://play.google.com/store/apps/details?id=to.bitkit"

    const val REPO_URL = "https://github.com/synonymdev/bitkit-android"
    val RELEASE_URL = if (isE2eTest) {
        "https://github.com/synonymdev/bitkit-e2e-tests/releases/download/updater/release.json"
    } else {
        "$REPO_URL/releases/download/updater/release.json"
    }
    const val EXCHANGES_URL = "https://bitcoin.org/en/exchanges#international"
    const val BTC_MAP_URL = "https://btcmap.org/map"
    const val BITKIT_WEBSITE = "https://bitkit.to/"
    const val SYNONYM_CONTACT = "https://synonym.to/contact"
    const val SYNONYM_MEDIUM = "https://medium.com/synonym-to"
    const val SYNONYM_X = "https://twitter.com/bitkitwallet/"
    const val BITKIT_DISCORD = "https://discord.gg/DxTBJXvJxn"
    const val BITKIT_TELEGRAM = "https://t.me/bitkitchat"
    const val BITKIT_GITHUB = "https://github.com/synonymdev"
    const val BITKIT_HELP_CENTER = "https://help.bitkit.to"
    const val BLOCKTANK_SUNSET_URL = "https://blog.bitkit.to/"
    const val TERMS_OF_USE_URL = "https://bitkit.to/terms-of-use"
    const val PRIVACY_POLICY_URL = "https://bitkit.to/privacy-policy"
    const val STORING_BITCOINS_URL = "https://en.bitcoin.it/wiki/Storing_bitcoins"

    const val BITREFILL_URL = "https://embed.bitrefill.com"
    const val BITREFILL_APP = "Bitkit"
    const val BITREFILL_REF = "AL6dyZYt"

    val homegateUrl: String
        get() {
            // An explicit E2E_HOMEGATE_URL wins on every backend, as on iOS: demos run their own homegate.
            if (isE2eTest && BuildConfig.E2E_HOMEGATE_OVERRIDE.isNotBlank()) {
                return BuildConfig.E2E_HOMEGATE_OVERRIDE
            }
            if (isLocalE2eBackend) {
                return e2eHomegateUrl
            }

            return when (network) {
                Network.BITCOIN -> "https://homegate.pubky.app"
                else -> "https://homegate.staging.pubky.app"
            }
        }

    val rnBackupServerHost: String
        get() = when (network) {
            Network.BITCOIN -> "https://blocktank.synonym.to/backups-ldk"
            else -> "https://bitkit.stag0.blocktank.to/backups-ldk"
        }

    /**
     * The wake gateway this build registers with for background pushes, or null to leave wakes off. A debug build with
     * `WAKE_GATEWAY_URL` set uses that one instead, for local testing.
     */
    val wakeGatewayUrl: String?
        get() = BuildConfig.WAKE_GATEWAY_URL.takeIf { isDebug && it.isNotBlank() } ?: wakeGatewayUrl(network)

    /** The deployed gateway for [network], or null where none runs. */
    fun wakeGatewayUrl(network: Network): String? = when (network) {
        Network.BITCOIN -> "https://wake.bitkit.to"
        Network.REGTEST -> "https://wake.staging.bitkit.to"
        Network.TESTNET, Network.SIGNET -> null
    }

    fun electrumUrlForNetwork(network: BitkitCoreNetwork): String {
        val isE2eLocal = isE2eTest && e2eBackend == "local"
        return when (network) {
            BitkitCoreNetwork.BITCOIN -> ElectrumServers.MAINNET.ESPLORA
            BitkitCoreNetwork.TESTNET, BitkitCoreNetwork.TESTNET4, BitkitCoreNetwork.SIGNET ->
                ElectrumServers.TESTNET
            BitkitCoreNetwork.REGTEST ->
                if (isE2eLocal) ElectrumServers.REGTEST.LOCAL else ElectrumServers.REGTEST.STAG
        }
    }

    // endregion

    // region paths

    private lateinit var appStoragePath: String

    fun initAppStoragePath(path: String) {
        require(path.isNotBlank()) { "App storage path cannot be empty." }
        appStoragePath = path
        Logger.info("App storage path: $path")
    }

    val logDir: File
        get() {
            require(::appStoragePath.isInitialized)
            return File(appStoragePath).resolve("logs").ensureDir()
        }

    fun ldkStoragePath(walletIndex: Int) = storagePathOf(walletIndex, network.name.lowercase(), "ldk")

    fun sparkStoragePath(walletIndex: Int) = storagePathOf(walletIndex, network.name.lowercase(), "spark")

    /** A restored Spark exit data backup waiting to be imported once Spark connects; outside Spark's storage. */
    fun sparkExitRestorePath(walletIndex: Int) =
        Path(storagePathOf(walletIndex, network.name.lowercase(), "spark-restore"), "exit-state.json").toString()

    /** The running Spark emergency exit, if any: its signed recovery and how far it got. */
    fun sparkExitRecordPath(walletIndex: Int): String {
        require(::appStoragePath.isInitialized) { "App storage path should be 'context.filesDir.absolutePath'." }
        return Path(appStoragePath, network.name.lowercase(), "wallet$walletIndex", "spark-exit.json").toString()
    }

    /** Leaves an older state of the wallet claimed on-chain, kept past the exit record that found them. */
    fun sparkExitLostLeavesPath(walletIndex: Int): String {
        require(::appStoragePath.isInitialized) { "App storage path should be 'context.filesDir.absolutePath'." }
        val wallet = "wallet$walletIndex"
        return Path(appStoragePath, network.name.lowercase(), wallet, "spark-exit-lost-leaves.json").toString()
    }

    /** Earlier exits' funding addresses that hold, or may still receive, coins, kept past the exit record. */
    fun sparkExitEarlierAddressesPath(walletIndex: Int): String {
        require(::appStoragePath.isInitialized) { "App storage path should be 'context.filesDir.absolutePath'." }
        val wallet = "wallet$walletIndex"
        return Path(appStoragePath, network.name.lowercase(), wallet, "spark-exit-earlier-addresses.json").toString()
    }

    fun bitkitCoreStoragePath(walletIndex: Int): String {
        return storagePathOf(walletIndex, network.name.lowercase(), "core")
    }

    /**
     * Generates the storage path for a specified wallet index, network, and directory.
     *
     * Output format:
     *
     * `appStoragePath/network/walletN/dir`
     */
    private fun storagePathOf(walletIndex: Int, network: String, dir: String): String {
        require(::appStoragePath.isInitialized) { "App storage path should be 'context.filesDir.absolutePath'." }
        val path = Path(appStoragePath, network, "wallet$walletIndex", dir)
            .toFile()
            .ensureDir()
            .path
        Logger.debug("Using ${dir.uppercase()} storage path: $path")
        return path
    }

    // endregion
}

@Suppress("ConstPropertyName")
object Defaults {
    /** Default Bolt11 invoice expiry in seconds. */
    const val bolt11ExpirySec = 86_400u

    /** Recommended transaction base fee in sats */
    const val recommendedBaseFee = 256u

    /** Fallback fee percentage used when fee estimates are temporarily unavailable. */
    const val fallbackFeePercent = 0.1

    /**
     * Minimum value in sats for an output. Outputs below the dust limit may not be processed because the fees
     * required to include them in a block would be greater than the value of the transaction itself.
     * */
    const val dustLimit = 546u

    /** Max characters in a user-entered tag. */
    const val TAG_MAX_LENGTH = 20
}

private object ElectrumServers {
    object MAINNET {
        const val ESPLORA = "ssl://bitkit.to:9999"
    }

    object REGTEST {
        const val STAG = "ssl://electrs.bitkit.stag0.blocktank.to:9999"
        val LOCAL get() = local(Env.e2eLocalHost)

        fun local(host: String) = "tcp://$host:60001"
    }

    const val TESTNET = "ssl://electrum.blockstream.info:60002"
}
