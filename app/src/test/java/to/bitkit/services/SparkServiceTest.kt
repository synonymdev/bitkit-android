package to.bitkit.services

import breez_sdk_spark.BitcoinNetwork
import breez_sdk_spark.Bolt11Invoice
import breez_sdk_spark.Bolt11InvoiceDetails
import breez_sdk_spark.Bolt11RouteHint
import breez_sdk_spark.Bolt11RouteHintHop
import breez_sdk_spark.BreezSdk
import breez_sdk_spark.ChainApiType
import breez_sdk_spark.Config
import breez_sdk_spark.EventListener
import breez_sdk_spark.LeafOptimizationConfig
import breez_sdk_spark.Network
import breez_sdk_spark.PaymentRequestSource
import breez_sdk_spark.SdkBuilder
import breez_sdk_spark.SdkEvent
import breez_sdk_spark.SendPaymentOptions
import breez_sdk_spark.SparkConfig
import breez_sdk_spark.TokenOptimizationConfig
import breez_sdk_spark.defaultConfig
import breez_sdk_spark.parseSparkConfig
import com.synonym.bitkitcore.mnemonicToSeed
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.data.ProfileRemovalPending
import to.bitkit.data.ProfileRemovalScope
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.env.Env
import to.bitkit.env.LocalSparkSettings
import java.io.File
import java.util.Base64
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SparkServiceTest {
    private companion object {
        const val SPARK_IDENTITY = "02698b27ac308b275671b3ca25436346469d04a5bba578ae39feba1d65897a6abc"
        const val SPARK_PROVIDER_NODE = "0313ee54b3e35eed377248c83e77004972a3807af648a22ea1e8a9d22ef8b9a11c"
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `connect is refused during a wallet wipe`() = runTest {
        val keychain = mock<Keychain>()
        val sut = SparkService(keychain, ProfileRemovalStore.inMemoryForTesting(), mock()).apply { isWiping = true }

        assertIs<SparkError.WipeInProgress>(runCatching { sut.connect(0) }.exceptionOrNull())

        assertFalse(sut.isConnected)
        verifyNoInteractions(keychain)
    }

    @Test
    fun `connect refuses to read wallet secrets while a wipe is pending or unreadable`() = runTest {
        val keychain = mock<Keychain>()
        val sut = SparkService(keychain, ProfileRemovalStore.inMemoryForTesting(), mock())
        whenever(keychain.loadWipePending())
            .thenReturn("{}")
            .thenAnswer { throw KeychainError.FailedToLoad("WIPE_PENDING") }

        assertFailsWith<SparkError.WipeInProgress> { sut.connect(0) }
        assertFailsWith<SparkError.WipeInProgress> { sut.connect(0) }

        verify(keychain, never()).loadString(any())
        assertFalse(sut.isConnected)
    }

    @Test
    fun `connect is refused while a wallet reset is pending`() = runTest {
        val keychain = mock<Keychain>()
        val store = ProfileRemovalStore.inMemoryForTesting()
        val attempt = UUID.randomUUID().toString()
        store.withAccess(attempt, ProfileRemovalScope.WALLET_WIPE) { store.begin(attempt) }
        val sut = SparkService(keychain, store, mock())

        assertIs<ProfileRemovalPending>(runCatching { sut.connect(0, isExiting = true) }.exceptionOrNull())

        assertFalse(sut.isConnected)
        verifyNoInteractions(keychain)
    }

    @Test
    fun `spark connects only after what runs while it is disconnected`() = runTest {
        val sut = SparkService(mock(), ProfileRemovalStore.inMemoryForTesting(), mock()).apply { isWiping = true }
        val release = CompletableDeferred<Unit>()
        val running = launch { sut.runWhileDisconnected { release.await() } }
        runCurrent()

        val connecting = async { runCatching { sut.connect(0) } }
        runCurrent()
        assertFalse(connecting.isCompleted)

        release.complete(Unit)
        assertIs<SparkError.WipeInProgress>(connecting.await().exceptionOrNull())
        assertTrue(running.isCompleted)
    }

    @Test
    fun `what runs while spark is disconnected doesn't run once it is connected`() = runTest {
        val sut = SparkService(mock(), ProfileRemovalStore.inMemoryForTesting(), mock())
        SparkService::class.java.getDeclaredField("sdk").apply { isAccessible = true }.set(sut, mock<BreezSdk>())
        assertTrue(sut.isConnected)
        var hasRun = false

        sut.runWhileDisconnected { hasRun = true }

        assertFalse(hasRun)
    }

    @Test
    fun `what spark tells after it was disconnected isn't the next wallet's`() = runTest {
        Env.initAppStoragePath(tempFolder.root.absolutePath)
        val keychain = mock<Keychain>()
        whenever(keychain.loadString(any())).thenReturn("words")
        val recovery = mock<WalletConnectionRecovery>()
        whenever(recovery.currentGeneration()).thenReturn(0L)
        val sdk = mock<BreezSdk>()
        whenever(sdk.addEventListener(any())).thenReturn("listener")
        whenever(sdk.removeEventListener(any())).thenReturn(true)
        val sut = SparkService(keychain, ProfileRemovalStore.inMemoryForTesting(), recovery)
        assumeTrue(sut.isSupported)
        val wallets = mutableListOf<Long?>()
        backgroundScope.launch { sut.events.collect { wallets += it.walletGeneration } }
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<ByteArray> { mnemonicToSeed("words", "words") }.thenReturn(ByteArray(64))
            mockStatic(Class.forName("breez_sdk_spark.Breez_sdk_spark_jvmKt")).use { native ->
                native.`when`<Config> { defaultConfig(any()) }.thenAnswer { defaults(it.getArgument(0)) }
                mockConstruction(SdkBuilder::class.java) { builder, _ ->
                    whenever { builder.build() }.thenReturn(sdk)
                }.use { assertTrue(sut.connect(0)) }
            }
        }
        val listener = argumentCaptor<EventListener> { verify(sdk).addEventListener(capture()) }.firstValue
        runCurrent()
        listener.onEvent(SdkEvent.Synced)

        // A wipe that ended before it disconnected Spark leaves it to the same wallet.
        whenever(recovery.currentGeneration()).thenReturn(1L)
        listener.onEvent(SdkEvent.Synced)

        sut.disconnect()
        whenever(recovery.currentGeneration()).thenReturn(2L)
        listener.onEvent(SdkEvent.Synced)
        runCurrent()

        assertEquals(listOf<Long?>(0L, 1L, 0L), wallets)
    }

    @Test
    fun `wipe deletes spark storage and a staged exit data restore`() = runTest {
        Env.initAppStoragePath(tempFolder.root.absolutePath)
        val storage = File(Env.sparkStoragePath(0)).apply { mkdirs() }
        File(storage, "db").writeText("old wallet")
        val staged = File(Env.sparkExitRestorePath(0)).apply { parentFile?.mkdirs() }
        staged.writeText("state")

        SparkService(mock(), ProfileRemovalStore.inMemoryForTesting(), mock()).wipeStorage(0)

        assertFalse(storage.exists())
        assertFalse(staged.exists())
    }

    @Test
    fun `lightning sends return before completion so callers see the completion event`() {
        val options = assertIs<SendPaymentOptions.Bolt11Invoice>(SparkService.bolt11SendOptions(prefersSpark = true))

        assertNull(options.completionTimeoutSecs)
        assertEquals(true, options.preferSpark)
    }

    @Test
    fun `only spark's own route hint marks an invoice as carrying a spark address`() {
        assertTrue(SparkService.hasSparkAddressHint(listOf(1uL, 17_592_187_092_992_000_001uL)))
        assertFalse(SparkService.hasSparkAddressHint(listOf(1uL, 17_592_187_092_992_000_000uL)))
        assertFalse(SparkService.hasSparkAddressHint(emptyList()))
    }

    // What SDK 0.28.3 printed on the local regtest Spark stack (2026-11-27) for a wallet whose identity is
    // SPARK_IDENTITY: an invoice made with Bitkit's settings carries only the provider's channel hint, and one made
    // with `preferSparkOverLightning` on also carries the Spark address hint, whose node is the identity.
    @Test
    fun `an invoice names a spark identity only by its spark address hint`() {
        val providerHint = hint("026ccad2762df4865753f7adc464acdbb9ae4509d0f2109789b91941cfe0e67261", "1x1026x2")
        val sparkHint = hint(SPARK_IDENTITY, "16000000x16000000x1")

        assertEquals("16000000x16000000x1", SparkService.sparkAddressHintScid)
        assertTrue(SparkService.namesSparkIdentity(invoice(providerHint, sparkHint), SPARK_IDENTITY))
        assertTrue(SparkService.namesSparkIdentity(invoice(providerHint, sparkHint), SPARK_IDENTITY.uppercase()))
        assertFalse(SparkService.namesSparkIdentity(invoice(providerHint), SPARK_IDENTITY))
        assertFalse(SparkService.namesSparkIdentity(invoice(providerHint, sparkHint), SPARK_PROVIDER_NODE))
        assertFalse(SparkService.namesSparkIdentity(invoice(hint(SPARK_IDENTITY, "1x1026x2")), SPARK_IDENTITY))
    }

    @Test
    fun `an invoice expiry past the largest time stays at the largest time`() {
        val farOff = SparkService.invoiceExpiresAt(timestamp = ULong.MAX_VALUE - 1uL, expiry = 3_600uL)
        assertEquals(ULong.MAX_VALUE, farOff)
        assertEquals(1_800_003_600uL, SparkService.invoiceExpiresAt(timestamp = 1_800_000_000uL, expiry = 3_600uL))
    }

    @Test
    fun `claim fee estimate covers the claims seen on mainnet`() {
        // Mainnet claims so far took 198 and 297 sats; the cap at 1 sat/vB stays above both.
        assertEquals(302uL, SparkService.maxDepositClaimFeeSats(fastestFeeRate = 1uL, amountSats = 2_500uL))
        assertEquals(327uL, SparkService.maxDepositClaimFeeSats(fastestFeeRate = 1uL, amountSats = 15_000uL))
    }

    @Test
    fun `later claim fee prices the mature claim at the half-hour rate`() {
        // Run 2 quoted the mature claim at 198 sats at 2 sat/vB.
        assertEquals(198uL, SparkService.matureDepositClaimFeeSats(halfHourFeeRate = 2uL))
    }

    /** A config as `defaultConfig` returns it, with Breez's data sync and Lightning address servers set. */
    private fun defaults(network: Network) = Config(
        apiKey = null,
        network = network,
        syncIntervalSecs = 60u,
        maxDepositClaimFee = null,
        lnurlDomain = "breez.tips",
        preferSparkOverLightning = false,
        exitChainAutoFetchEnabled = true,
        watchtowerFeeLadderEnabled = null,
        externalInputParsers = null,
        useDefaultExternalInputParsers = true,
        realTimeSyncServerUrl = "https://datasync.breez.technology",
        privateEnabledDefault = true,
        leafOptimizationConfig = LeafOptimizationConfig(autoEnabled = true, multiplicity = 1u),
        tokenOptimizationConfig = TokenOptimizationConfig(
            autoEnabled = true,
            targetOutputCount = 1u,
            minOutputsThreshold = 1u,
        ),
        stableBalanceConfig = null,
        maxConcurrentClaims = 4u,
        sparkConfig = null,
        backgroundTasksEnabled = true,
        proxy = null,
        crossChainConfig = null,
    )

    @Test
    fun `config turns off breez data sync, the lightning address server and default parsers on every network`() {
        Network.entries.forEach { network ->
            val config = SparkService.configure(defaults(network), apiKey = "key", isExiting = false)

            assertNull(config.realTimeSyncServerUrl, "$network")
            assertNull(config.lnurlDomain, "$network")
            assertFalse(config.useDefaultExternalInputParsers, "$network")
            assertEquals("key", config.apiKey)
        }
    }

    @Test
    fun `config registers the cross-chain provider on mainnet only`() {
        Network.entries.forEach { network ->
            val config = SparkService.configure(defaults(network), apiKey = "key", isExiting = false)

            if (network == Network.MAINNET) {
                assertNotNull(config.crossChainConfig, "$network")
            } else {
                assertNull(config.crossChainConfig, "$network")
            }
        }
    }

    @Test
    fun `local spark selects the fixture operators and mempool API together`() {
        val config = defaults(Network.REGTEST)
        val json = """{"threshold":2}"""
        val settings = LocalSparkSettings(Base64.getEncoder().encodeToString(json.toByteArray()), "http://fixture/api")
        val operators = mock<SparkConfig>()

        mockStatic(Class.forName("breez_sdk_spark.Breez_sdk_spark_jvmKt")).use { native ->
            native.`when`<SparkConfig> { parseSparkConfig(json) }.thenReturn(operators)
            assertEquals(ChainApiType.MEMPOOL_SPACE, SparkService.configureLocalSpark(config, settings))
            assertEquals(operators, config.sparkConfig)
            assertEquals(false, config.watchtowerFeeLadderEnabled)
        }
    }

    @Test
    fun `local spark requires both fixture values and leaves defaults untouched without a fixture`() {
        val config = defaults(Network.REGTEST)
        assertEquals(ChainApiType.ESPLORA, SparkService.configureLocalSpark(config, null))
        for (settings in listOf(LocalSparkSettings("encoded", ""), LocalSparkSettings("", "http://fixture/api"))) {
            assertFailsWith<IllegalArgumentException> { SparkService.configureLocalSpark(config, settings) }
        }
        assertFailsWith<IllegalArgumentException> {
            SparkService.configureLocalSpark(config, LocalSparkSettings("invalid base64", "http://fixture/api"))
        }
        assertNull(config.sparkConfig)
        assertNull(config.watchtowerFeeLadderEnabled)
    }

    private fun hint(srcNodeId: String, shortChannelId: String) = Bolt11RouteHint(
        listOf(Bolt11RouteHintHop(srcNodeId, shortChannelId, 0u, 0u, 0u, null, null)),
    )

    private fun invoice(vararg hints: Bolt11RouteHint) = Bolt11InvoiceDetails(
        amountMsat = null,
        description = "",
        descriptionHash = null,
        expiry = 3_600uL,
        invoice = Bolt11Invoice("lnbcrt1invoice", PaymentRequestSource(null, null)),
        minFinalCltvExpiryDelta = 60uL,
        network = BitcoinNetwork.REGTEST,
        payeePubkey = SPARK_PROVIDER_NODE,
        paymentHash = "0a00a78ffbde5c36ad8220a26bb2609347bbf7e7c195622c42b81f088ccf1f6e",
        paymentSecret = "secret",
        routingHints = hints.toList(),
        timestamp = 1_795_827_219uL,
    )

    @Test
    fun `invoices carry no spark address on any network, so every payment is a lightning payment bitkit records`() {
        Network.entries.forEach { network ->
            val config = SparkService.configure(defaults(network), apiKey = null, isExiting = false)
            assertFalse(config.preferSparkOverLightning, "$network")
        }
    }
}
