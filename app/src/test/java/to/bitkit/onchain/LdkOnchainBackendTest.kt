package to.bitkit.onchain

import com.synonym.bitkitcore.AddressType
import kotlinx.coroutines.CancellationException
import org.junit.Test
import org.lightningdevkit.ldknode.AddressTypeBalance
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.CoinSelectionAlgorithm
import org.lightningdevkit.ldknode.FeeRate
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.OnchainWalletAccount
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.SpendableUtxo
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.services.AddressDerivationInfo
import to.bitkit.services.LightningService
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import to.bitkit.utils.LdkError
import to.bitkit.utils.ServiceError
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import org.lightningdevkit.ldknode.AddressType as LdkAddressType

class LdkOnchainBackendTest : BaseUnitTest() {
    private companion object {
        val TXID_A = "a".repeat(64)
        val TXID_B = "b".repeat(64)
    }

    private val lightningService = mock<LightningService>()
    private val sut = LdkOnchainBackend(lightningService)

    @Test
    fun `balance reads the on-chain sats of the node balances`() = test {
        whenever(lightningService.balances).thenReturn(
            BalanceDetails(
                totalOnchainBalanceSats = 120_000uL,
                spendableOnchainBalanceSats = 95_000uL,
                totalAnchorChannelsReserveSats = 25_000uL,
                totalLightningBalanceSats = 7_000uL,
                lightningBalances = emptyList(),
                pendingBalancesFromChannelClosures = emptyList(),
            )
        )

        assertEquals(OnchainBalance(totalSats = 120_000uL, spendableSats = 95_000uL), sut.balance())
    }

    @Test
    fun `balance fails as before when the node has no balances`() = test {
        whenever(lightningService.balances).thenReturn(null)

        val error = assertFailsWith<AppError> { sut.balance() }

        assertEquals("Balances not available", error.message)
    }

    @Test
    fun `account balance keeps total and spendable apart`() = test {
        whenever(lightningService.getBalanceForAddressType(AddressType.P2TR))
            .thenReturn(AddressTypeBalance(totalSats = 9_000uL, spendableSats = 4_000uL))

        assertEquals(OnchainBalance(9_000uL, 4_000uL), sut.balance(OnchainAccount(AddressType.P2TR)))
    }

    @Test
    fun `a new address of the primary type carries its index`() = test {
        whenever(lightningService.newAddressInfo()).thenReturn(AddressDerivationInfo("bcrt1qprimary", 7))

        assertEquals(OnchainAddress("bcrt1qprimary", 7u, OnchainKeychain.RECEIVE), sut.newAddress())
        verify(lightningService, never()).newAddressInfoForType(any())
    }

    @Test
    fun `a new address of an account uses its address type`() = test {
        whenever(lightningService.newAddressInfoForType(AddressType.P2SH))
            .thenReturn(AddressDerivationInfo("2Nnested", 0))

        val address = sut.newAddress(OnchainAccount(AddressType.P2SH))

        assertEquals(OnchainAddress("2Nnested", 0u, OnchainKeychain.RECEIVE), address)
    }

    @Test
    fun `address lookups keep the index and say which keychain they asked`() = test {
        whenever(lightningService.addressInfoForType(AddressType.P2WPKH, 505))
            .thenReturn(AddressDerivationInfo("bcrt1qat", 505))
        whenever(lightningService.addressInfosForType(AddressType.P2WPKH, true, 200, 2, 5u))
            .thenReturn(listOf(AddressDerivationInfo("change200", 200), AddressDerivationInfo("change201", 201)))

        val at = sut.addressAt(OnchainAccount(AddressType.P2WPKH), OnchainKeychain.RECEIVE, 505u)
        val batch = sut.addresses(OnchainAccount(AddressType.P2WPKH, 5u), OnchainKeychain.CHANGE, 200u, 2u)

        assertEquals(OnchainAddress("bcrt1qat", 505u, OnchainKeychain.RECEIVE), at)
        assertEquals(
            listOf(
                OnchainAddress("change200", 200u, OnchainKeychain.CHANGE),
                OnchainAddress("change201", 201u, OnchainKeychain.CHANGE),
            ),
            batch,
        )
    }

    @Test
    fun `receive batches ask the external keychain`() = test {
        whenever(lightningService.addressInfosForType(any(), any(), any(), any(), any())).thenReturn(emptyList())

        sut.addresses(OnchainAccount(AddressType.P2TR), OnchainKeychain.RECEIVE, 0u, 20u)

        verify(lightningService).addressInfosForType(AddressType.P2TR, false, 0, 20, 0u)
    }

    @Test
    fun `revealing forwards the index and the address type`() = test {
        sut.revealReceiveAddresses(OnchainAccount(AddressType.P2WPKH), 505u)

        verify(lightningService).revealReceiveAddresses(505, AddressType.P2WPKH)
    }

    @Test
    fun `calls served for the first account only refuse another account`() = test {
        val derived = OnchainAccount(AddressType.P2WPKH, 1u)

        assertFailsWith<IllegalArgumentException> { sut.balance(derived) }
        assertFailsWith<IllegalArgumentException> { sut.newAddress(derived) }
        assertFailsWith<IllegalArgumentException> { sut.addressAt(derived, OnchainKeychain.RECEIVE, 0u) }
        assertFailsWith<IllegalArgumentException> { sut.revealReceiveAddresses(derived, 0u) }
        assertFailsWith<IllegalArgumentException> {
            sut.addressAt(OnchainAccount(AddressType.P2WPKH), OnchainKeychain.CHANGE, 0u)
        }
    }

    @Test
    fun `accounts map every ldk-node address type`() = test {
        whenever(lightningService.listOnchainWalletAccounts()).thenReturn(
            listOf(
                OnchainWalletAccount(LdkAddressType.LEGACY, 0u),
                OnchainWalletAccount(LdkAddressType.NESTED_SEGWIT, 0u),
                OnchainWalletAccount(LdkAddressType.NATIVE_SEGWIT, 5u),
                OnchainWalletAccount(LdkAddressType.TAPROOT, 0u),
            )
        )

        assertEquals(
            listOf(
                OnchainAccount(AddressType.P2PKH),
                OnchainAccount(AddressType.P2SH),
                OnchainAccount(AddressType.P2WPKH, 5u),
                OnchainAccount(AddressType.P2TR),
            ),
            sut.accounts(),
        )
    }

    @Test
    fun `spendable outputs keep txid, vout and value`() = test {
        whenever(lightningService.listSpendableOutputs()).thenReturn(
            Result.success(
                listOf(SpendableUtxo(OutPoint(TXID_A, 3u), 60_000uL), SpendableUtxo(OutPoint(TXID_B, 0u), 1uL)),
            )
        )

        assertEquals(
            listOf(OnchainUtxo(OnchainOutpoint(TXID_A, 3u), 60_000uL), OnchainUtxo(OnchainOutpoint(TXID_B, 0u), 1uL)),
            sut.spendableOutputs(),
        )
    }

    @Test
    fun `coin selection hands over the outpoints and every algorithm`() = test {
        val picked = SpendableUtxo(OutPoint(TXID_A, 3u), 60_000uL)
        whenever(lightningService.selectUtxosWithAlgorithm(any(), any(), any(), anyOrNull()))
            .thenReturn(Result.success(listOf(picked)))
        val algorithms = mapOf(
            OnchainCoinSelection.BRANCH_AND_BOUND to CoinSelectionAlgorithm.BRANCH_AND_BOUND,
            OnchainCoinSelection.LARGEST_FIRST to CoinSelectionAlgorithm.LARGEST_FIRST,
            OnchainCoinSelection.OLDEST_FIRST to CoinSelectionAlgorithm.OLDEST_FIRST,
            OnchainCoinSelection.SINGLE_RANDOM_DRAW to CoinSelectionAlgorithm.SINGLE_RANDOM_DRAW,
        )
        assertEquals(OnchainCoinSelection.entries.toSet(), algorithms.keys)

        for ((algorithm, ldkAlgorithm) in algorithms) {
            val selected = sut.selectUtxos(40_000uL, 12uL, algorithm, listOf(OnchainOutpoint(TXID_A, 3u)))

            assertEquals(listOf(OnchainUtxo(OnchainOutpoint(TXID_A, 3u), 60_000uL)), selected)
            verify(lightningService).selectUtxosWithAlgorithm(
                targetAmountSats = 40_000uL,
                satsPerVByte = 12uL,
                algorithm = ldkAlgorithm,
                utxos = listOf(SpendableUtxo(OutPoint(TXID_A, 3u), 0uL)),
            )
        }
    }

    @Test
    fun `coin selection over the whole wallet passes no list`() = test {
        whenever(lightningService.selectUtxosWithAlgorithm(any(), any(), any(), anyOrNull()))
            .thenReturn(Result.success(emptyList()))

        sut.selectUtxos(1uL, 1uL, OnchainCoinSelection.LARGEST_FIRST, null)

        verify(lightningService).selectUtxosWithAlgorithm(1uL, 1uL, CoinSelectionAlgorithm.LARGEST_FIRST, null)
    }

    @Test
    fun `fee quotes forward sats and the fee rate unchanged`() = test {
        whenever(lightningService.calculateTotalFee("bcrt1qto", 50_000uL, 3uL, null)).thenReturn(423uL)
        whenever(
            lightningService.calculateTotalFee(
                "bcrt1qto",
                50_000uL,
                3uL,
                listOf(SpendableUtxo(OutPoint(TXID_B, 1u), 0uL)),
            )
        ).thenReturn(610uL)
        whenever(lightningService.estimateSendAllFee("bcrt1qto", 3uL)).thenReturn(330uL)

        assertEquals(423uL, sut.totalFee("bcrt1qto", 50_000uL, 3uL, null))
        assertEquals(610uL, sut.totalFee("bcrt1qto", 50_000uL, 3uL, listOf(OnchainOutpoint(TXID_B, 1u))))
        assertEquals(330uL, sut.quoteSendAll("bcrt1qto", 3uL, null).feeSats)
        assertFailsWith<IllegalArgumentException> {
            sut.quoteSendAll("bcrt1qto", 3uL, listOf(OnchainOutpoint(TXID_B, 1u)))
        }
    }

    @Test
    fun `the cpfp fee rate is rounded up to whole sats per vbyte`() = test {
        val rate = mock<FeeRate>()
        whenever(rate.toSatPerVbCeil()).thenReturn(3uL)
        whenever(rate.toSatPerVbFloor()).thenReturn(2uL)
        whenever(lightningService.calculateCpfpFeeRate(TXID_A, true)).thenReturn(rate)

        assertEquals(3uL, sut.cpfpFeeRate(TXID_A))
    }

    @Test
    fun `boosts return the txid ldk-node gives as accepted`() = test {
        whenever(lightningService.bumpFeeByRbf(TXID_A, 9uL)).thenReturn(TXID_B)
        whenever(lightningService.accelerateByCpfp(TXID_A, 9uL, "bcrt1qchild")).thenReturn(TXID_B)

        assertEquals(OnchainSendOutcome.Accepted(TXID_B), sut.bumpFeeByRbf(TXID_A, 9uL))
        assertEquals(OnchainSendOutcome.Accepted(TXID_B), sut.accelerateByCpfp(TXID_A, 9uL, "bcrt1qchild"))
    }

    @Test
    fun `address types and the address balance are forwarded`() = test {
        whenever(lightningService.listMonitoredAddressTypes()).thenReturn(listOf(AddressType.P2WPKH, AddressType.P2TR))
        whenever(lightningService.getAddressBalance("bcrt1qwatched")).thenReturn(21uL)

        assertEquals(listOf(AddressType.P2WPKH, AddressType.P2TR), sut.monitoredAddressTypes())
        assertEquals(21uL, sut.addressBalanceSats("bcrt1qwatched"))
        sut.setPrimaryAddressType(AddressType.P2TR)
        sut.addMonitoredAddressType(AddressType.P2SH)
        sut.removeMonitoredAddressType(AddressType.P2PKH)

        verify(lightningService).setPrimaryAddressType(AddressType.P2TR)
        verify(lightningService).addAddressTypeToMonitor(AddressType.P2SH)
        verify(lightningService).removeAddressTypeFromMonitor(AddressType.P2PKH)
    }

    @Test
    fun `every failure reaches the caller as the same instance`() = test {
        val failures = listOf(
            ServiceError.NodeNotSetup(),
            LdkError(NodeException.InsufficientFunds("funds")),
            NodeException.OnchainTxCreationFailed("creation"),
            AppError(NodeException.WalletOperationFailed("wallet")),
            CancellationException("cancelled"),
        )

        var failure: Throwable = failures.first()
        whenever(lightningService.calculateTotalFee(any(), any(), any(), anyOrNull())).thenAnswer { throw failure }
        whenever(lightningService.estimateSendAllFee(any(), any())).thenAnswer { throw failure }
        whenever(lightningService.calculateCpfpFeeRate(any(), any())).thenAnswer { throw failure }
        whenever(lightningService.bumpFeeByRbf(any(), any())).thenAnswer { throw failure }
        whenever(lightningService.accelerateByCpfp(any(), anyOrNull(), anyOrNull())).thenAnswer { throw failure }
        whenever(lightningService.newAddressInfo()).thenAnswer { throw failure }
        whenever(lightningService.revealReceiveAddresses(any(), any())).thenAnswer { throw failure }
        whenever(lightningService.getBalanceForAddressType(any())).thenAnswer { throw failure }
        whenever(lightningService.getAddressBalance(any())).thenAnswer { throw failure }
        whenever(lightningService.listOnchainWalletAccounts()).thenAnswer { throw failure }

        for (next in failures) {
            failure = next
            whenever(lightningService.listSpendableOutputs()).thenReturn(Result.failure(failure))
            whenever(lightningService.selectUtxosWithAlgorithm(any(), any(), any(), anyOrNull()))
                .thenReturn(Result.failure(failure))

            val calls = listOf<suspend () -> Any>(
                { sut.spendableOutputs() },
                // A restore passes over two errors of the core wallet here and over none of the node's
                { sut.revealReceiveAddresses(OnchainAccount(AddressType.P2WPKH), 5u) },
                { sut.selectUtxos(1uL, 1uL, OnchainCoinSelection.LARGEST_FIRST, null) },
                { sut.totalFee("bcrt1qto", 1uL, 1uL, null) },
                { sut.quoteSendAll("bcrt1qto", 1uL, null) },
                { sut.cpfpFeeRate(TXID_A) },
                { sut.bumpFeeByRbf(TXID_A, 1uL) },
                { sut.accelerateByCpfp(TXID_A, 1uL, "bcrt1qchild") },
                { sut.newAddress() },
                { sut.balance(OnchainAccount(AddressType.P2WPKH)) },
                { sut.addressBalanceSats("bcrt1qwatched") },
                { sut.accounts() },
            )
            for (call in calls) {
                assertSame(failure, runCatching { call() }.exceptionOrNull())
            }
        }
    }
}
