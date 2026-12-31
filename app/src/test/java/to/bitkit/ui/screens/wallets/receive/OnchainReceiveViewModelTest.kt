package to.bitkit.ui.screens.wallets.receive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.onchain.OnchainAddressWait
import to.bitkit.onchain.OnchainEventPump
import to.bitkit.onchain.OnchainScanHold
import to.bitkit.onchain.OnchainShownAddresses
import to.bitkit.onchain.OnchainWalletScanOwed
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WalletState
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.readyOnchainReadiness
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class OnchainReceiveViewModelTest : BaseUnitTest() {
    private val readiness = readyOnchainReadiness()
    private val walletState = MutableStateFlow(WalletState())
    private val atAddress = MutableSharedFlow<ULong>(replay = 1)
    private val hold = mock<AutoCloseable>()
    private val starter = mock<OnchainWalletStarter> {
        on { holdScan(any()) } doReturn hold
        on { watchAddress(any()) } doReturn atAddress
    }
    private val pump = mock<OnchainEventPump>()
    private val shownAddresses = mock<OnchainShownAddresses>()
    private val walletRepo = mock<WalletRepo> { on { walletState } doReturn walletState }
    private val received = mutableListOf<ULong>()

    private lateinit var sut: OnchainReceiveViewModel

    @Before
    fun setUp() {
        sut = OnchainReceiveViewModel(readiness, { starter }, { pump }, shownAddresses, walletRepo)
    }

    private fun oweScan() = readiness.update { it.copy(scanOwed = true) }

    private fun givenAddress(result: Result<Unit> = Result.success(Unit)) = whenever {
        walletRepo.replaceReusableReceiveAddress()
    }.doSuspendableAnswer {
        if (result.isSuccess) walletState.update { it.copy(onchainAddress = ADDRESS) }
        result
    }

    @Test
    fun `an address on the screen waits for nothing`() = test {
        sut.addressWait.launchIn(backgroundScope)
        oweScan()
        assertEquals(OnchainAddressWait.LOADING, sut.addressWait.value)

        walletState.update { it.copy(onchainAddress = ADDRESS) }

        assertEquals(OnchainAddressWait.NONE, sut.addressWait.value)
    }

    @Test
    fun `a missing address asks for the scan once and is taken when the scan ended`() = test {
        givenAddress()
        oweScan()
        backgroundScope.launch { sut.awaitAddress() }
        readiness.update { it.copy(isLastScanFailed = true) }
        readiness.update { it.copy(isScanRunning = true) }
        verify(starter).scanSoon()
        verify(walletRepo, never()).replaceReusableReceiveAddress()

        readiness.update { it.copy(scanOwed = false, isScanRunning = false, isLastScanFailed = false) }

        verify(walletRepo).replaceReusableReceiveAddress()
        assertEquals(ADDRESS, walletState.value.onchainAddress)
    }

    @Test
    fun `a missing address is taken before the scan as soon as the wallet hands one out`() = test {
        givenAddress()
        oweScan()
        backgroundScope.launch { sut.awaitAddress() }
        verify(walletRepo, never()).replaceReusableReceiveAddress()

        readiness.update { it.copy(handsOutBeforeScan = true) }

        verify(walletRepo).replaceReusableReceiveAddress()
        readiness.update { it.copy(isScanRunning = true) }
        verify(walletRepo).replaceReusableReceiveAddress()
    }

    @Test
    fun `a wallet that is ready is asked for nothing`() = test {
        backgroundScope.launch { sut.awaitAddress() }
        readiness.update { it.copy(isLastSyncFailed = true) }

        verify(starter, never()).scanSoon()
        verify(walletRepo, never()).replaceReusableReceiveAddress()
    }

    @Test
    fun `an address that cannot be taken is an error, and one that has to wait again is not`() = test {
        sut.addressWait.launchIn(backgroundScope)
        backgroundScope.launch { sut.awaitAddress() }
        givenAddress(Result.failure(OnchainWalletScanOwed()))
        oweScan()
        readiness.update { it.copy(scanOwed = false) }
        assertEquals(OnchainAddressWait.NONE, sut.addressWait.value)

        givenAddress(Result.failure(IllegalStateException("disk")))
        oweScan()
        readiness.update { it.copy(scanOwed = false) }
        assertEquals(OnchainAddressWait.FAILED, sut.addressWait.value)
    }

    @Test
    fun `an address the invoice could not get is an error with a retry although the wallet waits for nothing`() = test {
        sut.addressWait.launchIn(backgroundScope)
        walletState.update { it.copy(hasOnchainAddressError = true) }
        assertEquals(OnchainAddressWait.FAILED, sut.addressWait.value)

        walletState.update { it.copy(onchainAddress = ADDRESS) }
        assertEquals(OnchainAddressWait.NONE, sut.addressWait.value)
    }

    @Test
    fun `a retry loads until it ended and takes the address`() = test {
        sut.addressWait.launchIn(backgroundScope)
        givenAddress()
        readiness.update { it.copy(syncedOnce = false, isLastSyncFailed = true) }
        assertEquals(OnchainAddressWait.FAILED, sut.addressWait.value)
        val answer = CompletableDeferred<Result<Unit>>()
        whenever { starter.retry() }.doSuspendableAnswer { answer.await() }

        sut.retry()
        sut.retry()
        assertEquals(OnchainAddressWait.LOADING, sut.addressWait.value)
        answer.complete(Result.failure(IllegalStateException("offline")))
        assertEquals(OnchainAddressWait.FAILED, sut.addressWait.value)
        verify(walletRepo, never()).replaceReusableReceiveAddress()

        whenever { starter.retry() }.doSuspendableAnswer {
            readiness.update { it.copy(syncedOnce = true, isLastSyncFailed = false) }
            Result.success(Unit)
        }
        sut.retry()

        verify(starter, times(2)).retry()
        assertEquals(ADDRESS, walletState.value.onchainAddress)
        assertEquals(OnchainAddressWait.NONE, sut.addressWait.value)
    }

    @Test
    fun `a shown address is stored and holds the scan back until it leaves the screen`() = test {
        val screen = launch { sut.showAddress(ADDRESS, received::add) }

        inOrder(shownAddresses, starter) {
            verify(shownAddresses).setLastShown(ADDRESS)
            verify(starter).holdScan(OnchainScanHold.RECEIVE_ADDRESS)
        }
        verify(hold, never()).close()
        screen.cancel()
        runCurrent()
        verify(hold).close()
    }

    @Test
    fun `money at the address is told at once while a scan runs, and else left to the wallet`() = test {
        whenever { pump.tellShown(ADDRESS, 700uL) }.thenReturn(700uL)
        backgroundScope.launch { sut.showAddress(ADDRESS, received::add) }
        atAddress.emit(700uL)
        verify(pump, never()).tellShown(any(), any())

        readiness.update { it.copy(isScanRunning = true) }

        assertEquals(listOf(700uL), received)
    }

    @Test
    fun `an address is replaced after its payment was told, also when it leaves the screen meanwhile`() = test {
        whenever { pump.tellShown(ADDRESS, 700uL) }.thenReturn(700uL)
        readiness.update { it.copy(isScanRunning = true) }
        var isReplaced = false
        lateinit var screen: Job
        whenever { walletRepo.refreshReusableReceiveAddress() }.doSuspendableAnswer {
            screen.cancelAndJoin()
            isReplaced = true
            Result.success(Unit)
        }
        screen = backgroundScope.launch { sut.showAddress(ADDRESS, received::add) }

        atAddress.emit(700uL)
        runCurrent()

        assertEquals(listOf(700uL), received)
        assertTrue(isReplaced)
    }

    @Test
    fun `an address with nothing new to tell is not replaced`() = test {
        whenever { pump.tellShown(ADDRESS, 700uL) }.thenReturn(0uL)
        readiness.update { it.copy(isScanRunning = true) }
        backgroundScope.launch { sut.showAddress(ADDRESS, received::add) }

        atAddress.emit(700uL)
        runCurrent()

        verify(pump).tellShown(ADDRESS, 700uL)
        verify(walletRepo, never()).refreshReusableReceiveAddress()
    }

    @Test
    fun `money at the address is told at once while a sync takes long`() = test {
        whenever { pump.tellShown(ADDRESS, 700uL) }.thenReturn(700uL)
        backgroundScope.launch { sut.showAddress(ADDRESS, received::add) }
        atAddress.emit(700uL)
        assertEquals(emptyList(), received)

        readiness.update { it.copy(isSyncSlow = true) }

        assertEquals(listOf(700uL), received)
    }

    @Test
    fun `money at the address is told before the first sync ended`() = test {
        whenever { pump.tellShown(ADDRESS, 700uL) }.thenReturn(700uL)
        readiness.update { it.copy(syncedOnce = false) }
        backgroundScope.launch { sut.showAddress(ADDRESS, received::add) }

        atAddress.emit(0uL)
        verify(pump, never()).tellShown(any(), any())
        atAddress.emit(700uL)

        assertEquals(listOf(700uL), received)
    }

    @Test
    fun `what the user knows already opens no sheet`() = test {
        whenever { pump.tellShown(ADDRESS, 700uL) }.thenReturn(0uL)
        readiness.update { it.copy(isScanRunning = true) }
        backgroundScope.launch { sut.showAddress(ADDRESS, received::add) }

        atAddress.emit(700uL)

        verify(pump).tellShown(ADDRESS, 700uL)
        assertEquals(emptyList(), received)
    }

    @Test
    fun `a payment stored as told opens its sheet although the screen closed meanwhile`() = test {
        val stored = CompletableDeferred<ULong>()
        whenever { pump.tellShown(ADDRESS, 700uL) }.doSuspendableAnswer { stored.await() }
        readiness.update { it.copy(isScanRunning = true) }
        val screen = launch { sut.showAddress(ADDRESS, received::add) }
        atAddress.emit(700uL)

        screen.cancel()
        stored.complete(700uL)
        runCurrent()

        assertEquals(listOf(700uL), received)
    }

    private companion object {
        const val ADDRESS = "bc1qshown"
    }
}
