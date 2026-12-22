package to.bitkit.services

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.TransactionDetails
import com.synonym.bitkitcore.TxOutput
import com.synonym.bitkitcore.getActivityById
import com.synonym.bitkitcore.getActivityByTxId
import com.synonym.bitkitcore.getTransactionDetails
import com.synonym.bitkitcore.updateActivity
import com.synonym.bitkitcore.upsertActivity
import com.synonym.bitkitcore.upsertOnchainActivityPreservingFeeRate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.OnchainWalletAccount
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.async.ServiceQueue
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.lightningdevkit.ldknode.AddressType as LdkAddressType
import org.lightningdevkit.ldknode.TransactionDetails as LdkTransactionDetails
import org.lightningdevkit.ldknode.TxOutput as LdkTxOutput

/** Which of the wallet's addresses an incoming on-chain payment arrived at. */
class ActivityServiceAddressSearchTest : BaseUnitTest() {
    private val cacheStore = mock<CacheStore>()
    private val cacheData = MutableStateFlow(AppCacheData(onchainAddress = "wallet-address"))
    private val settingsStore = mock<SettingsStore>()
    private val lightningService = mock<LightningService>()
    private val coreService = mock<CoreService>()
    private val sut by lazy {
        val recovery = connectionRecoveryFixture(settingsStore)
        ActivityService(coreService, cacheStore, lightningService, settingsStore, { recovery }, { mock() })
    }
    private var rows = listOf<Activity>()
    private var details: TransactionDetails? = null
    private val updates = mutableListOf<Activity>()

    @Test
    fun `registered companion account resolves a receiving address with scoped search indexes`() = addressSearchTest {
        cacheData.value = cacheData.value.copy(
            addressSearchLastUsedReceiveIndexes = mapOf("nativeSegwit" to 600),
        )
        whenever(lightningService.listOnchainWalletAccounts()).thenReturn(
            listOf(
                OnchainWalletAccount(LdkAddressType.NATIVE_SEGWIT, 5u),
                OnchainWalletAccount(LdkAddressType.NATIVE_SEGWIT, 0u),
            ),
        )
        whenever(lightningService.addressInfosForType(AddressType.P2WPKH, false, 200, 200, 5u))
            .thenReturn(listOf(AddressDerivationInfo("server-address", 203)))

        receive("change-address", "server-address")

        val row = (updates.single() as Activity.Onchain).v1
        assertEquals("server-address", row.address)
        assertEquals(
            mapOf("nativeSegwit" to 600, "nativeSegwit:account:5" to 203),
            cacheData.value.addressSearchLastUsedReceiveIndexes,
        )
        for (type in listOf(AddressType.P2PKH, AddressType.P2SH, AddressType.P2TR)) {
            verify(lightningService, never()).addressInfosForType(eq(type), any(), any(), any(), any())
        }
        inOrder(lightningService) {
            verify(lightningService).listOnchainWalletAccounts()
            verify(lightningService).addressInfosForType(AddressType.P2WPKH, false, 1600, 1, 0u)
            verify(lightningService).addressInfosForType(AddressType.P2WPKH, true, 800, 200, 0u)
            verify(lightningService).addressInfosForType(AddressType.P2WPKH, false, 200, 200, 5u)
        }
    }

    @Test
    fun `loaded primaries retain selected type and change priority over companion receive`() = addressSearchTest {
        whenever(lightningService.listOnchainWalletAccounts()).thenReturn(
            listOf(
                OnchainWalletAccount(LdkAddressType.LEGACY, 0u),
                OnchainWalletAccount(LdkAddressType.NATIVE_SEGWIT, 5u),
                OnchainWalletAccount(LdkAddressType.NATIVE_SEGWIT, 0u),
            ),
        )
        whenever(lightningService.addressInfosForType(AddressType.P2WPKH, true, 0, 200, 0u))
            .thenReturn(listOf(AddressDerivationInfo("primary-change", 3)))
        whenever(lightningService.addressInfosForType(AddressType.P2PKH, true, 0, 200, 0u))
            .thenReturn(listOf(AddressDerivationInfo("legacy-change", 4)))
        whenever(lightningService.addressInfosForType(AddressType.P2WPKH, false, 0, 200, 5u))
            .thenReturn(listOf(AddressDerivationInfo("companion-receive", 5)))

        receive("companion-receive", "legacy-change", "primary-change")

        assertEquals("primary-change", (updates.single() as Activity.Onchain).v1.address)
        assertEquals(mapOf("nativeSegwit" to 3), cacheData.value.addressSearchLastUsedChangeIndexes)
        inOrder(lightningService) {
            verify(lightningService).addressInfosForType(AddressType.P2WPKH, false, 0, 200, 0u)
            verify(lightningService).addressInfosForType(AddressType.P2PKH, false, 0, 200, 0u)
            verify(lightningService).addressInfosForType(AddressType.P2WPKH, true, 0, 200, 0u)
        }
        verify(lightningService, times(11)).addressInfosForType(any(), any(), any(), any(), any())
    }

    @Test
    fun `account listing failure preserves primary address discovery`() = addressSearchTest {
        whenever(lightningService.listOnchainWalletAccounts()).thenAnswer { throw AppError("Unavailable") }
        whenever(lightningService.addressInfosForType(AddressType.P2WPKH, false, 0, 200, 0u))
            .thenReturn(listOf(AddressDerivationInfo("primary-receive", 8)))

        receive("primary-receive")

        assertEquals("primary-receive", (updates.single() as Activity.Onchain).v1.address)
        assertEquals(mapOf("nativeSegwit" to 8), cacheData.value.addressSearchLastUsedReceiveIndexes)
    }

    @Test
    fun `account listing cancellation does not fall back to derivation or write activity`() = addressSearchTest {
        whenever(lightningService.listOnchainWalletAccounts()).thenThrow(CancellationException("Cancelled"))
        whenever(lightningService.listPayments()).thenReturn(listOf(payment()))
        val outputs = listOf(output("primary-receive"))
        details = mock { on { this.outputs }.thenReturn(outputs) }

        assertFailsWith<CancellationException> { sut.handlePaymentEvent("received") }

        verify(lightningService, never()).addressInfosForType(any(), any(), any(), any(), any())
        assertTrue(updates.isEmpty())
        assertTrue(cacheData.value.addressSearchLastUsedReceiveIndexes.isEmpty())
        assertTrue(cacheData.value.addressSearchLastUsedChangeIndexes.isEmpty())
    }

    @Test
    fun `empty loaded accounts skip derivation and the next search reads newly loaded accounts`() = addressSearchTest {
        whenever(lightningService.listOnchainWalletAccounts()).thenReturn(
            emptyList(),
            listOf(OnchainWalletAccount(LdkAddressType.NATIVE_SEGWIT, 0u)),
        )
        whenever(lightningService.addressInfosForType(AddressType.P2WPKH, false, 0, 200, 0u))
            .thenReturn(listOf(AddressDerivationInfo("primary-receive", 8)))

        receive("primary-receive")

        assertEquals("Loading...", (updates.single() as Activity.Onchain).v1.address)
        verify(lightningService, never()).addressInfosForType(any(), any(), any(), any(), any())

        receive("primary-receive")

        assertEquals("primary-receive", (updates.last() as Activity.Onchain).v1.address)
        verify(lightningService, times(2)).listOnchainWalletAccounts()
        verify(lightningService).addressInfosForType(AddressType.P2WPKH, false, 0, 200, 0u)
    }

    @Test
    fun `current receiving address resolves without listing accounts`() = addressSearchTest {
        receive("wallet-address")

        assertEquals("wallet-address", (updates.single() as Activity.Onchain).v1.address)
        verify(lightningService, never()).listOnchainWalletAccounts()
        verify(lightningService, never()).addressInfosForType(any(), any(), any(), any(), any())
    }

    @Test
    fun `companion account search advances from the matched index through the next window`() = addressSearchTest {
        whenever(lightningService.listOnchainWalletAccounts()).thenReturn(
            listOf(OnchainWalletAccount(LdkAddressType.NATIVE_SEGWIT, 5u)),
        )
        for (index in listOf(999, 1999)) {
            val address = "server-address-$index"
            whenever(lightningService.addressInfosForType(AddressType.P2WPKH, false, index - 199, 200, 5u))
                .thenReturn(listOf(AddressDerivationInfo(address, index)))

            receive("change-address", address)

            val row = (updates.last() as Activity.Onchain).v1
            assertEquals(address, row.address)
            assertEquals(index, cacheData.value.addressSearchLastUsedReceiveIndexes["nativeSegwit:account:5"])
        }
    }

    @Test
    fun `companion account search keeps its own bounded receive and change windows`() = addressSearchTest {
        cacheData.value = cacheData.value.copy(
            addressSearchLastUsedReceiveIndexes = mapOf("nativeSegwit" to 600),
            addressSearchLastUsedChangeIndexes = mapOf("nativeSegwit:account:5" to 200),
        )
        whenever(lightningService.listOnchainWalletAccounts()).thenReturn(
            listOf(OnchainWalletAccount(LdkAddressType.NATIVE_SEGWIT, 5u)),
        )

        receive("unowned-address")

        verify(lightningService).addressInfosForType(AddressType.P2WPKH, false, 800, 200, 5u)
        verify(lightningService, never()).addressInfosForType(AddressType.P2WPKH, false, 1000, 200, 5u)
        verify(lightningService).addressInfosForType(AddressType.P2WPKH, true, 1000, 200, 5u)
        verify(lightningService).addressInfosForType(AddressType.P2WPKH, true, 1200, 1, 5u)
        verify(lightningService, never()).addressInfosForType(AddressType.P2WPKH, true, 1400, 200, 5u)
    }

    @Test
    fun `repeated incoming payment sync does not fetch missing node transaction details`() = addressSearchTest {
        val txid = "ab".repeat(32)
        val incoming = payment().copy(kind = PaymentKind.Onchain(txid, ConfirmationStatus.Unconfirmed))
        whenever(lightningService.getTransactionDetails(txid, 0)).thenReturn(
            LdkTransactionDetails(15_000, emptyList(), listOf(LdkTxOutput("", "", "request-address", 15_000, 0u))),
        )

        repeat(2) {
            sut.syncLdkNodePaymentsToActivities({ listOf(incoming) })
            rows = listOf(updates.last())
        }

        assertEquals(txid, (rows.single() as Activity.Onchain).v1.txId)
        verify(lightningService, never()).getTransactionDetails(any(), any())
        verify(lightningService, never()).addressInfosForType(any(), any(), any(), any(), any())
    }

    private suspend fun receive(vararg addresses: String) {
        whenever(lightningService.listPayments()).thenReturn(listOf(payment()))
        sut.handleOnchainTransactionReceived(
            "transaction",
            LdkTransactionDetails(
                amountSats = 15_000,
                inputs = emptyList(),
                outputs = addresses.mapIndexed { index, address ->
                    LdkTxOutput("", "", address, 15_000, index.toUInt())
                },
            ),
        )
    }

    private fun payment() = PaymentDetails(
        id = "received",
        kind = PaymentKind.Onchain("transaction", ConfirmationStatus.Unconfirmed),
        amountMsat = 15_000_000uL,
        feePaidMsat = 0uL,
        direction = PaymentDirection.INBOUND,
        status = PaymentStatus.SUCCEEDED,
        latestUpdateTimestamp = 100uL,
    )

    private fun output(address: String): TxOutput = mock { on { scriptpubkeyAddress }.thenReturn(address) }

    private fun addressSearchTest(block: suspend () -> Unit) = test {
        whenever(cacheStore.data).thenReturn(cacheData)
        whenever(cacheStore.update(any())).thenAnswer {
            cacheData.value = it.getArgument<(AppCacheData) -> AppCacheData>(0)(cacheData.value)
        }
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
        whenever(coreService.activity).thenReturn(mock())
        whenever(lightningService.listOnchainWalletAccounts()).thenReturn(emptyList())
        whenever(lightningService.addressInfosForType(any(), any(), any(), any(), any())).thenReturn(emptyList())
        ServiceQueue.CORE.background {
            mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { native ->
                native.`when`<Activity?> { getActivityById(any(), any()) }.thenAnswer { invocation ->
                    rows.filterIsInstance<Activity.Onchain>().firstOrNull {
                        it.v1.walletId == invocation.arguments[0] && it.v1.id == invocation.arguments[1]
                    }
                }
                native.`when`<OnchainActivity?> { getActivityByTxId(any(), any()) }.thenAnswer { invocation ->
                    rows.filterIsInstance<Activity.Onchain>().firstOrNull {
                        it.v1.walletId == invocation.arguments[0] && it.v1.txId == invocation.arguments[1]
                    }?.v1
                }
                native.`when`<TransactionDetails?> { getTransactionDetails(any(), any()) }.thenAnswer { details }
                native.`when`<Unit> { updateActivity(any(), any()) }.thenAnswer {
                    updates.add(it.arguments[1] as Activity)
                    null
                }
                native.`when`<Unit> { upsertActivity(any()) }.thenAnswer {
                    updates.add(it.arguments[0] as Activity)
                    null
                }
                native.`when`<Unit> { upsertOnchainActivityPreservingFeeRate(any()) }.thenAnswer {
                    updates.add(Activity.Onchain(it.arguments[0] as OnchainActivity))
                    null
                }
                block()
            }
        }
    }
}
