package to.bitkit.services

import breez_sdk_spark.BreezSdk
import breez_sdk_spark.SdkBuilder
import breez_sdk_spark.Seed
import breez_sdk_spark.defaultConfig
import com.synonym.bitkitcore.mnemonicToSeed
import to.bitkit.env.Env
import to.bitkit.utils.Logger
import java.io.File
import javax.inject.Inject
import breez_sdk_spark.Network as SparkNetwork

/** Opens the Breez SDK for a wallet's seed, apart from [SparkService] as it needs the native libraries. */
class SparkSdkOpener @Inject constructor() {
    companion object {
        private const val TAG = "SparkSdkOpener"
    }

    suspend fun open(
        mnemonic: String,
        passphrase: String?,
        network: SparkNetwork,
        walletIndex: Int,
        isExiting: Boolean,
    ): OpenedSparkSdk {
        val secret = SparkSendKey.secret(mnemonicToSeed(mnemonic, passphrase))
        val config = SparkService.configure(defaultConfig(network), Env.breezApiKey, isExiting)
        val storageDir = File(Env.sparkStoragePath(walletIndex)).apply { mkdirs() }.path
        val apiType = SparkService.configureLocalSpark(config, Env.localSparkSettings)
        val chainServiceUrl = Env.sparkChainServiceUrl(Env.network)
        val sdk = SdkBuilder(config, Seed.Mnemonic(mnemonic, passphrase)).use { builder ->
            builder.withDefaultStorage(storageDir)
            chainServiceUrl?.let { builder.withRestChainService(it, apiType, null) }
            builder.build()
        }
        val chain = chainServiceUrl ?: "default"
        Logger.info("Opened Spark wallet on '$network' with chain '$chain' and exit '$isExiting'", context = TAG)
        return OpenedSparkSdk(sdk, secret)
    }
}

/** A wallet's open [sdk] with the [sendKeySecret] its idempotency keys derive from, see [SparkSendKey.secret]. */
class OpenedSparkSdk(val sdk: BreezSdk, val sendKeySecret: ByteArray)
