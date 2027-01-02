package to.bitkit.repositories

import androidx.datastore.core.DataStore
import com.synonym.bitkitcore.UsdtDeposit
import com.synonym.bitkitcore.UsdtDestination
import com.synonym.bitkitcore.UsdtException
import com.synonym.bitkitcore.UsdtQuote
import com.synonym.bitkitcore.UsdtTransfer
import com.synonym.bitkitcore.UsdtTransferStatus
import com.synonym.bitkitcore.UsdtWallet
import com.synonym.bitkitcore.usdtParseAmount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.services.UsdtService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class UsdtRepoTest : BaseUnitTest() {
    private val service: UsdtService = mock()
    private val wallet: UsdtWallet = mock()
    private val transfer: UsdtTransfer = mock()

    private fun quote(expiresAt: ULong = ULong.MAX_VALUE, id: String = "quote"): UsdtQuote = mock {
        on { this.id }.thenReturn(id)
        on { this.expiresAt }.thenReturn(expiresAt)
    }

    @Test
    fun `recovery retries the recorded operation and respects provider cooldown`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = now }
        whenever(service.wallet()).thenReturn(wallet)
        whenever(transfer.id).thenReturn("original")
        whenever(transfer.status).thenReturn(UsdtTransferStatus.PENDING)
        whenever(wallet.history()).thenReturn(listOf(transfer))
        whenever(wallet.refreshTransfers()).thenThrow(UsdtException.RateLimited()).thenReturn(listOf(transfer))
        val cache = CacheStore(InMemoryDataStore(AppCacheData()))
        val repo = UsdtRepo(service, cache, testDispatcher, clock)
        assertTrue(repo.retryTransfer("original").exceptionOrNull() is UsdtException.RateLimited)
        now += 59.seconds
        assertTrue(repo.retryTransfer("original").exceptionOrNull() is UsdtException.RateLimited)
        verify(wallet, times(1)).refreshTransfers()
        now += 1.seconds
        repo.retryTransfer("original").getOrThrow()
        assertEquals(listOf(transfer), repo.state.value.transfers)
        assertEquals(0L, repo.recoveryGeneration)
        assertTrue(repo.retryTransfer("unknown").exceptionOrNull() is UsdtException.InvalidBackup)
        whenever(transfer.status).thenReturn(UsdtTransferStatus.CONFIRMED)
        repo.retryTransfer("original").getOrThrow()
        assertEquals(0L, repo.recoveryGeneration)
        verify(wallet, times(2)).refreshTransfers()
    }

    @Test
    fun `acknowledgement generation reads the current service value before any refresh`() {
        val cache = CacheStore(InMemoryDataStore(AppCacheData()))
        val repo = UsdtRepo(service, cache, testDispatcher)
        whenever(service.recoveryGeneration).thenReturn(4L, 5L)
        assertEquals(4L, repo.recoveryGeneration)
        assertEquals(5L, repo.recoveryGeneration)
    }

    @Test
    fun `display cache survives restart and offline refresh but never becomes a spendable balance`() = test {
        val cache = CacheStore(InMemoryDataStore(AppCacheData()))
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("wallet-a")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.history()).thenReturn(emptyList())
        whenever(wallet.refreshTransfers()).thenReturn(emptyList())
        whenever(wallet.balance()).thenReturn(1_234_567uL)
        assertTrue(UsdtRepo(service, cache, testDispatcher).refresh(history = false, force = true).isSuccess)
        whenever(wallet.balance()).thenThrow(UsdtException.NetworkUnavailable())
        val restarted = UsdtRepo(service, cache, testDispatcher)
        assertTrue(restarted.refresh(history = false, force = true).isFailure)
        assertEquals(1_234_567uL, restarted.state.value.cachedBalance)
        assertNull(restarted.state.value.balance)
        assertTrue(restarted.state.value.balanceIsStale)
        assertFalse(restarted.state.value.refreshing)
        doReturn(0uL).whenever(wallet).balance()
        assertTrue(restarted.refresh(history = false, force = true).isSuccess)
        assertEquals(0uL, restarted.state.value.balance)
        assertFalse(restarted.state.value.balanceIsStale)
        assertEquals(0uL, cache.data.first().usdtDisplayBalance?.balance)
        whenever(wallet.receiveAddress()).thenReturn("wallet-b")
        whenever(wallet.balance()).thenThrow(UsdtException.NetworkUnavailable())
        assertTrue(restarted.refresh(history = false, force = true).isFailure)
        assertNull(restarted.state.value.cachedBalance)
        assertNull(restarted.state.value.balance)
        restarted.wipe().getOrThrow()
        assertNull(cache.data.first().usdtDisplayBalance)
    }

    @Test
    fun `display cache write failure does not prevent credential and wallet cleanup`() = test {
        val repo = UsdtRepo(service, failingCache(), testDispatcher)
        val pending: UsdtDeposit = mock {
            on { id }.thenReturn("pending")
            on { status }.thenReturn("confirming")
        }
        repo.updateDeposits(listOf(pending))
        var credentialsCleared = false

        repo.wipe { credentialsCleared = true }.getOrThrow()

        assertTrue(credentialsCleared)
        verify(service).wipe()
        assertEquals(UsdtWalletState(), repo.state.value)
        val walletError = UsdtException.Storage("wallet cleanup failed")
        whenever(service.wipe()).thenAnswer { throw walletError }
        assertEquals(walletError, repo.wipe().exceptionOrNull())
    }

    @Test
    fun `display cache write failure does not leave old state after wallet restoration`() = test {
        whenever(service.wallet()).thenReturn(wallet)
        whenever(service.wallet(requiresNetwork = false)).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("original")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.history()).thenReturn(emptyList())
        whenever(wallet.refreshTransfers()).thenReturn(emptyList())
        whenever(wallet.balance()).thenReturn(1_000_000uL)
        val repo = UsdtRepo(service, failingCache(), testDispatcher)
        repo.refresh(history = false, force = true).getOrThrow()
        whenever(wallet.receiveAddress()).thenReturn("restored")
        whenever(wallet.history()).thenReturn(listOf(incoming("restored-payment")))

        repo.restoreBackup("snapshot").getOrThrow()

        verify(wallet).restoreBackup("snapshot")
        assertEquals("restored", repo.state.value.address)
        assertEquals(listOf(incoming("restored-payment")), repo.state.value.transfers)
        assertNull(repo.state.value.balance)
        assertNull(repo.state.value.cachedBalance)
        assertTrue(repo.state.value.balanceIsStale)
    }

    private fun failingCache() = CacheStore(object : DataStore<AppCacheData> {
        override val data = flowOf(AppCacheData())
        override suspend fun updateData(transform: suspend (AppCacheData) -> AppCacheData): AppCacheData =
            throw IOException("cache unavailable")
    })

    @Test
    fun `quote rate limits pause manual payment retries and refresh until the cooldown expires`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = now }
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("sender")
        whenever(wallet.quoteMaxTransfer("recipient", UsdtDestination.ARBITRUM))
            .thenThrow(UsdtException.RateLimited()).thenReturn(quote())
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)
        assertTrue(
            repo.quoteMaximum("recipient", UsdtDestination.ARBITRUM).exceptionOrNull() is UsdtException.RateLimited
        )
        now += 59.seconds
        assertTrue(
            repo.quote("recipient", "1", UsdtDestination.ARBITRUM).exceptionOrNull() is UsdtException.RateLimited
        )
        assertTrue(
            repo.quoteMaximum("recipient", UsdtDestination.ARBITRUM).exceptionOrNull() is UsdtException.RateLimited
        )
        assertTrue(
            repo.send(quote()) { error("Submission must not start during cooldown") }
                .exceptionOrNull() is UsdtException.RateLimited
        )
        assertTrue(repo.refresh(true, force = true).exceptionOrNull() is UsdtException.RateLimited)
        verify(wallet, times(1)).quoteMaxTransfer("recipient", UsdtDestination.ARBITRUM)
        now += 1.seconds
        assertTrue(repo.quoteMaximum("recipient", UsdtDestination.ARBITRUM).isSuccess)
        verify(wallet, times(2)).quoteMaxTransfer("recipient", UsdtDestination.ARBITRUM)
    }

    @Test
    fun `unused disabled wallet does not refresh but stored recovery and opt in do`() {
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        assertEquals(false, repo.shouldRefresh(enabled = false))
        assertTrue(repo.shouldRefresh(enabled = true))
        whenever(service.hasStoredWallet).thenReturn(true)
        assertTrue(repo.shouldRefresh(enabled = false))
        verify(service, never()).wallet()
    }

    @Test
    fun `own address has a specific error for exact and maximum sends`() = test {
        val address = "0x18503bD685aF84E6A7bC289898bAa1C3f5d8527E"
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn(address)
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        val recipient = " ${address.lowercase()} "
        assertTrue(repo.quote(recipient, "1", UsdtDestination.ARBITRUM).exceptionOrNull() is UsdtSelfSendError)
        assertTrue(repo.quoteMaximum(recipient, UsdtDestination.ARBITRUM).exceptionOrNull() is UsdtSelfSendError)
        verify(wallet, never()).quoteTransfer(recipient, 1_000_000u, UsdtDestination.ARBITRUM)
        verify(wallet, never()).quoteMaxTransfer(recipient, UsdtDestination.ARBITRUM)

        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { native ->
            native.`when`<ULong> { usdtParseAmount("1") }.thenReturn(1_000_000u)
            val other = "0x1111111111111111111111111111111111111111"
            val quote = quote()
            whenever(wallet.quoteTransfer(other, 1_000_000u, UsdtDestination.ARBITRUM)).thenReturn(quote)
            assertEquals(quote, repo.quote(other, "1", UsdtDestination.ARBITRUM).getOrThrow())
        }
    }

    @Test
    fun `known unsettled deposits protect the wallet until their updated status is settled`() = test {
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        val pending: UsdtDeposit = mock {
            on { id }.thenReturn("deposit-one")
            on { status }.thenReturn("confirming")
        }
        val second: UsdtDeposit = mock {
            on { id }.thenReturn("deposit-two")
            on { status }.thenReturn("refunding")
        }
        repo.updateDeposits(listOf(pending, second))
        assertEquals(setOf("deposit-one", "deposit-two"), repo.state.value.pendingDepositIds)
        assertTrue(repo.state.value.hasFundsOrPendingTransfers)
        whenever(pending.status).thenReturn("completed")
        repo.updateDeposits(listOf(pending))
        assertEquals(setOf("deposit-two"), repo.state.value.pendingDepositIds)
        whenever(second.status).thenReturn("refunded")
        repo.updateDeposits(listOf(second))
        assertTrue(repo.state.value.pendingDepositIds.isEmpty())
    }

    @Test
    fun `deposit operations finish before wipe clears wallet credentials`() = test {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        whenever(service.depositNetworks()).doSuspendableAnswer {
            started.complete(Unit)
            finish.await()
            emptyList()
        }
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        val deposits = UsdtDepositRepo(repo)
        val request = launch { deposits.depositNetworks().getOrThrow() }
        started.await()
        var credentialsCleared = false
        val wipe = launch { repo.wipe { credentialsCleared = true }.getOrThrow() }
        runCurrent()
        assertEquals(false, credentialsCleared)
        verify(service, never()).wipe()

        finish.complete(Unit)
        request.join()
        wipe.join()

        assertTrue(credentialsCleared)
        verify(service).wipe()
    }

    @Test
    fun `saved activity is published before an offline balance refresh fails`() = test {
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.history()).thenReturn(listOf(transfer))
        whenever(wallet.balance()).thenThrow(UsdtException.NetworkUnavailable())
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        assertTrue(repo.refresh(true, force = true).isFailure)
        assertEquals(listOf(transfer), repo.state.value.transfers)
        assertEquals("address", repo.state.value.address)
    }

    @Test
    fun `history still updates after settlement fails`() = test {
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.history()).thenReturn(emptyList(), listOf(incoming("received")))
        whenever(wallet.balance()).thenReturn(1_000_000uL)
        whenever(wallet.refreshTransfers()).thenThrow(UsdtException.NetworkUnavailable())
        whenever(wallet.syncHistory()).thenReturn(true)
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        assertTrue(repo.refresh(true, force = true).isFailure)
        assertEquals(listOf(incoming("received")), repo.state.value.transfers)
        assertTrue(repo.state.value.historyComplete)
        verify(wallet).syncHistory()
    }

    @Test
    fun `throttled settlement does not request history`() = test {
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.history()).thenReturn(emptyList())
        whenever(wallet.balance()).thenReturn(1_000_000uL)
        whenever(wallet.refreshTransfers()).thenThrow(UsdtException.RateLimited())
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        assertTrue(repo.refresh(true, force = true).exceptionOrNull() is UsdtException.RateLimited)
        verify(wallet, never()).syncHistory()
    }

    @Test
    fun `forced refresh reports cooldown instead of accepting cached balance`() = test {
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.history()).thenReturn(emptyList())
        doReturn(0uL).whenever(wallet).balance()
        whenever(wallet.refreshTransfers()).thenThrow(UsdtException.RateLimited())
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        assertTrue(repo.refresh(history = false, force = true).isFailure)
        assertTrue(repo.refresh(history = false, force = true).exceptionOrNull() is UsdtException.RateLimited)
        verify(wallet).balance()
        assertTrue(repo.refresh(history = false).isSuccess)
    }

    @Test
    fun `send presentation defers history without stopping settlement and resumes after dismissal`() = test {
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.history()).thenReturn(emptyList())
        whenever(wallet.refreshTransfers()).thenReturn(emptyList())
        whenever(wallet.syncHistory()).thenReturn(true)
        val balance = CompletableDeferred<ULong>()
        whenever(wallet.balance()).doSuspendableAnswer { balance.await() }
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        val refresh = launch { repo.refresh(true, force = true).getOrThrow() }
        runCurrent()
        repo.setSendPresented("send", true)
        balance.complete(1_000_000uL)
        refresh.join()
        assertEquals(1_000_000uL, repo.state.value.balance)
        verify(wallet).refreshTransfers()
        verify(wallet, never()).syncHistory()
        assertEquals(false, repo.state.value.historyComplete)

        repo.setSendPresented("send", false)
        repo.refresh(true, force = true).getOrThrow()
        verify(wallet).syncHistory()
        assertTrue(repo.state.value.historyComplete)
    }

    @Test
    fun `a send that leaves the screen takes back only its own presentation`() = test {
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)

        // Both are on screen while one takes the other's place.
        repo.setSendPresented("earlier", true)
        repo.setSendPresented("later", true)
        repo.setSendPresented("earlier", false)
        assertTrue(repo.isSendPresented)

        repo.setSendPresented("later", false)
        assertFalse(repo.isSendPresented)
    }

    @Test
    fun `history waits while a payment that began during the refresh is pending for less than a minute`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = now }
        val sent = outgoing(timestamp = 1_800_000_000uL)
        stubHistorySync()
        whenever(wallet.history()).thenReturn(emptyList())
        whenever(wallet.refreshTransfers()).thenReturn(listOf(sent))
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)

        now += 59.seconds
        repo.refresh(true, force = true).getOrThrow()
        verify(wallet, never()).syncHistory()
        assertEquals(listOf(sent), repo.state.value.transfers)

        now += 1.seconds
        repo.refresh(true, force = true).getOrThrow()
        verify(wallet).syncHistory()
    }

    @Test
    fun `history syncs beside a pending payment dated after now, as once the clock was set back`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = now }
        stubHistorySync()
        whenever(wallet.history()).thenReturn(listOf(outgoing(timestamp = 1_800_000_001uL)))
        whenever(wallet.refreshTransfers()).thenReturn(listOf(outgoing(timestamp = 1_800_000_001uL)))
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)

        repo.refresh(true, force = true).getOrThrow()
        verify(wallet).syncHistory()

        now += 1.seconds
        repo.refresh(true, force = true).getOrThrow()
        verify(wallet).syncHistory()
    }

    @Test
    fun `history waits for a minute after a payment also once it is confirmed`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_010)
        val clock = object : Clock { override fun now() = now }
        val sent = outgoing(timestamp = 1_800_000_000uL)
        // The block that confirms it is dated a second after the phone's time.
        val confirmed = sent.copy(status = UsdtTransferStatus.CONFIRMED, timestamp = 1_800_000_011uL)
        stubHistorySync()
        whenever(wallet.history()).thenReturn(listOf(sent))
        whenever(wallet.refreshTransfers()).thenReturn(listOf(confirmed))
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)

        repo.refresh(true, force = true).getOrThrow()
        verify(wallet, never()).syncHistory()
        assertEquals(listOf(confirmed), repo.state.value.transfers)

        whenever(wallet.history()).thenReturn(listOf(confirmed))
        now += 60.seconds
        repo.refresh(true, force = true).getOrThrow()
        verify(wallet, never()).syncHistory()

        now += 1.seconds
        repo.refresh(true, force = true).getOrThrow()
        verify(wallet).syncHistory()
        assertTrue(repo.state.value.historyComplete)
    }

    @Test
    fun `history waits for a minute after a payment also when its block is dated ahead of the phone`() = test {
        val sent = outgoing(timestamp = 1_800_000_000uL)
        val confirmed = sent.copy(status = UsdtTransferStatus.CONFIRMED, timestamp = 1_800_000_015uL)
        val quote = quote()
        val deadline = Instant.fromEpochSeconds(1_800_000_060)
        stubHistorySync()
        whenever(service.send(quote, null)).thenReturn(sent)
        whenever(service.send("quote-id", deadline)).thenReturn(sent)
        whenever(wallet.history()).thenReturn(listOf(confirmed))
        whenever(wallet.refreshTransfers()).thenReturn(listOf(confirmed))
        val sends = listOf<suspend (UsdtRepo) -> Result<UsdtTransfer>>(
            { it.send(quote) },
            { it.sendQuoted("quote-id", deadline) },
        )
        for ((index, send) in sends.withIndex()) {
            var now = Instant.fromEpochSeconds(1_800_000_000)
            val clock = object : Clock { override fun now() = now }
            val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)
            assertEquals(sent, send(repo).getOrThrow())

            now += 10.seconds
            repo.refresh(true, force = true).getOrThrow()
            verify(wallet, times(index)).syncHistory()

            now += 65.seconds
            repo.refresh(true, force = true).getOrThrow()
            verify(wallet, times(index + 1)).syncHistory()
        }
    }

    @Test
    fun `history of a wallet set up after a wipe waits for no payment of the one before`() = test {
        val clock = object : Clock { override fun now() = Instant.fromEpochSeconds(1_800_000_000) }
        val quote = quote()
        stubHistorySync()
        whenever(service.send(quote, null)).thenReturn(outgoing(timestamp = 1_800_000_000uL))
        whenever(wallet.history()).thenReturn(emptyList())
        whenever(wallet.refreshTransfers()).thenReturn(emptyList())
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)
        repo.send(quote).getOrThrow()

        repo.wipe().getOrThrow()
        repo.refresh(true, force = true).getOrThrow()

        verify(wallet).syncHistory()
    }

    @Test
    fun `receipt stored before the history has to wait celebrates once`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = now }
        stubHistorySync()
        whenever(wallet.history()).thenReturn(emptyList())
        whenever(wallet.refreshTransfers()).thenReturn(emptyList())
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)
        repo.refresh(true, force = true).getOrThrow()
        assertTrue(repo.state.value.historyComplete)

        val received = incoming("received")
        val history = listOf(received, outgoing(timestamp = 1_800_000_000uL))
        whenever(wallet.history()).thenReturn(history)
        whenever(wallet.refreshTransfers()).thenReturn(history)
        for (syncs in 1..2) {
            repo.refresh(true, force = true).getOrThrow()
            verify(wallet, times(syncs)).syncHistory()
            assertEquals(listOf(received), repo.state.value.pendingReceipts)
            now += 60.seconds
        }
    }

    @Test
    fun `pending submission stays successful when subsequent history is unreadable`() = test {
        val quote = quote()
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.history()).thenThrow(UsdtException.Storage("unreadable history"))
        val submitted = incoming("submitted").copy(
            isIncoming = false,
            status = UsdtTransferStatus.PENDING,
            txHash = null,
        )
        val deadline = Instant.parse("2026-10-12T12:00:00.123456789Z")
        whenever(service.send(quote, deadline)).thenReturn(submitted)
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        assertEquals(submitted, repo.send(quote, deadline).getOrThrow())
        verify(service).send(quote, deadline)
        assertEquals(listOf(submitted), repo.state.value.transfers)
    }

    @Test
    fun `failed send publishes its durably queued transfer and preserves the error`() = test {
        val quote = quote()
        val error = UsdtException.BackupUnavailable()
        val queued = incoming("queued").copy(
            isIncoming = false,
            status = UsdtTransferStatus.PENDING,
            txHash = null,
        )
        whenever(service.send(quote)).thenAnswer { throw error }
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.history()).thenReturn(listOf(queued))
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)

        assertEquals(error, repo.send(quote).exceptionOrNull())
        assertEquals(listOf(queued), repo.state.value.transfers)
        verify(service).send(quote)
    }

    @Test
    fun `a quote is known by its id until it has expired and another one is given`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = now }
        whenever(service.wallet()).thenReturn(wallet)
        val short = quote(expiresAt = 1_800_000_060uL, id = "short")
        val long = quote(id = "long")
        whenever(wallet.quoteMaxTransfer("recipient", UsdtDestination.ARBITRUM)).thenReturn(short, long)
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)

        assertNull(repo.quoted("short"))
        repo.quoteMaximum("recipient", UsdtDestination.ARBITRUM).getOrThrow()
        assertEquals(short, repo.quoted("short"))

        now += 61.seconds
        repo.quoteMaximum("recipient", UsdtDestination.ARBITRUM).getOrThrow()
        assertNull(repo.quoted("short"))
        assertEquals(long, repo.quoted("long"))
    }

    @Test
    fun `failed quoted send publishes its durably queued transfer and preserves the error`() = test {
        val error = UsdtException.BackupUnavailable()
        val queued = incoming("queued").copy(
            isIncoming = false,
            status = UsdtTransferStatus.PENDING,
            txHash = null,
        )
        val deadline = Instant.fromEpochSeconds(1_800_000_000)
        whenever(service.send("quote-id", deadline)).thenAnswer { throw error }
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.history()).thenReturn(listOf(queued))
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)

        assertEquals(error, repo.sendQuoted("quote-id", deadline).exceptionOrNull())
        assertEquals(listOf(queued), repo.state.value.transfers)
    }

    @Test
    fun `fee quote expiration while waiting for wallet work prevents submission`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = now }
        val release = CompletableDeferred<Unit>()
        whenever(service.depositNetworks()).doSuspendableAnswer {
            release.await()
            emptyList()
        }
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)
        val preceding = launch { UsdtDepositRepo(repo).depositNetworks().getOrThrow() }
        val quote = quote(now.epochSeconds.toULong() + 120u)
        var authorized = false
        val send = launch {
            val result = repo.send(quote) { authorized = true }
            assertTrue(result.exceptionOrNull() is UsdtException.QuoteExpired)
        }
        runCurrent()
        assertEquals(false, authorized)
        now += 116.seconds
        release.complete(Unit)
        preceding.join()
        send.join()
        assertTrue(authorized)
        verify(service, never()).send(quote)
    }

    @Test
    fun `fee quote is rechecked after authorization finishes`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = now }
        val quote = quote(now.epochSeconds.toULong() + 120u)
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)

        val result = repo.send(quote) { now += 120.seconds }

        assertTrue(result.exceptionOrNull() is UsdtException.QuoteExpired)
        verify(service, never()).send(quote)
    }

    @Test
    fun `only new confirmed receipts celebrate after initial sync`() = test {
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.balance()).thenReturn(1_000_000uL)
        whenever(wallet.syncHistory()).thenReturn(true)
        val old = incoming("old")
        var history = listOf(old)
        whenever(wallet.history()).thenAnswer { history }
        whenever(wallet.refreshTransfers()).thenAnswer { history }
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        repo.refresh(true, force = true).getOrThrow()
        assertTrue(repo.state.value.pendingReceipts.isEmpty())
        val received = incoming("new")
        val pending = incoming("pending").copy(status = UsdtTransferStatus.PENDING, txHash = null)
        history = listOf(
            old, received, pending, incoming("sent").copy(isIncoming = false),
            incoming("failed").copy(status = UsdtTransferStatus.FAILED), incoming("zero").copy(amount = 0uL)
        )
        repo.refresh(true, force = true).getOrThrow()
        assertEquals(listOf(received), repo.state.value.pendingReceipts)
        repo.refresh(true, force = true).getOrThrow()
        assertEquals(listOf(received), repo.state.value.pendingReceipts)
        val confirmed = pending.copy(status = UsdtTransferStatus.CONFIRMED, txHash = "pending")
        history = history.map { if (it.id == confirmed.id) confirmed else it }
        repo.refresh(true, force = true).getOrThrow()
        assertEquals(listOf(received, confirmed), repo.state.value.pendingReceipts)
        assertTrue(repo.consumeReceipt(received.id))
        assertFalse(repo.consumeReceipt(received.id))
        repo.refresh(true, force = true).getOrThrow()
        assertEquals(listOf(confirmed), repo.state.value.pendingReceipts)
        whenever(wallet.receiveAddress()).thenReturn("another wallet")
        history = listOf(incoming("restored"))
        repo.refresh(true, force = true).getOrThrow()
        assertTrue(repo.state.value.pendingReceipts.isEmpty())
        assertFalse(repo.consumeReceipt(confirmed.id))
    }

    @Test
    fun `receipt confirmed during the first sync after launch celebrates once`() = test {
        val now = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = now }
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.balance()).thenReturn(1_000_000uL)
        whenever(wallet.syncHistory()).thenReturn(false, false, true)
        val saved = incoming("saved")
        val received = incoming("received").copy(timestamp = 1_800_000_010uL)
        val nearLaunch = incoming("near launch").copy(timestamp = 1_799_999_970uL)
        val discovered = incoming("discovered").copy(timestamp = 1_700_000_000uL)
        var history = listOf(saved)
        whenever(wallet.history()).thenAnswer { history }
        whenever(wallet.refreshTransfers()).thenAnswer { history }
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)

        repo.refresh(true, force = true).getOrThrow()
        assertTrue(repo.state.value.pendingReceipts.isEmpty())

        history = listOf(received, nearLaunch, saved, discovered)
        repo.refresh(true, force = true).getOrThrow()
        assertFalse(repo.state.value.historyComplete)
        assertEquals(listOf(received, nearLaunch), repo.state.value.pendingReceipts)
        assertTrue(repo.consumeReceipt(received.id))
        assertTrue(repo.consumeReceipt(nearLaunch.id))

        repo.refresh(true, force = true).getOrThrow()
        assertTrue(repo.state.value.historyComplete)
        assertTrue(repo.state.value.pendingReceipts.isEmpty())
    }

    @Test
    fun `receipt confirmed during the first sync after restore celebrates but restored history does not`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = now }
        whenever(service.wallet()).thenReturn(wallet)
        whenever(service.wallet(requiresNetwork = false)).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.balance()).thenReturn(1_000_000uL)
        whenever(wallet.syncHistory()).thenReturn(true, false, true)
        val beforeRestore = incoming("before restore").copy(timestamp = 1_800_000_100uL)
        var history = emptyList<UsdtTransfer>()
        whenever(wallet.history()).thenAnswer { history }
        whenever(wallet.refreshTransfers()).thenAnswer { history }
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)
        repo.refresh(true, force = true).getOrThrow()
        assertTrue(repo.state.value.historyComplete)

        now = Instant.fromEpochSeconds(1_800_001_000)
        history = listOf(beforeRestore)
        repo.restoreBackup("snapshot").getOrThrow()
        assertFalse(repo.state.value.historyComplete)

        val received = incoming("received").copy(timestamp = 1_800_001_006uL)
        history = listOf(received, beforeRestore)
        repo.refresh(true, force = true).getOrThrow()
        assertFalse(repo.state.value.historyComplete)
        assertEquals(listOf(received), repo.state.value.pendingReceipts)

        repo.refresh(true, force = true).getOrThrow()
        assertTrue(repo.state.value.historyComplete)
        assertEquals(listOf(received), repo.state.value.pendingReceipts)
    }

    @Test
    fun `restore keeps an unconsumed receipt and does not repeat a consumed one`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = now }
        whenever(service.wallet()).thenReturn(wallet)
        whenever(service.wallet(requiresNetwork = false)).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.balance()).thenReturn(1_000_000uL)
        whenever(wallet.syncHistory()).thenReturn(false)
        val consumed = incoming("consumed").copy(timestamp = 1_800_000_000uL)
        val queued = incoming("queued").copy(timestamp = 1_800_000_000uL)
        var history = emptyList<UsdtTransfer>()
        whenever(wallet.history()).thenAnswer { history }
        whenever(wallet.refreshTransfers()).thenAnswer { history }
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)
        repo.refresh(true, force = true).getOrThrow()
        history = listOf(consumed, queued)
        repo.refresh(true, force = true).getOrThrow()
        assertEquals(listOf(consumed, queued), repo.state.value.pendingReceipts)
        assertTrue(repo.consumeReceipt(consumed.id))

        now = Instant.fromEpochSeconds(1_800_000_061)
        repo.prepareForRecoveryRestore()
        repo.restoreBackup("snapshot").getOrThrow()
        assertEquals(listOf(queued), repo.state.value.pendingReceipts)
        repo.refresh(true, force = true).getOrThrow()
        assertEquals(listOf(queued), repo.state.value.pendingReceipts)
    }

    @Test
    fun `receipt confirmed while restore downloads backups celebrates`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = now }
        whenever(service.wallet()).thenReturn(wallet)
        whenever(service.wallet(requiresNetwork = false)).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.balance()).thenReturn(1_000_000uL)
        whenever(wallet.syncHistory()).thenReturn(true, false)
        var history = emptyList<UsdtTransfer>()
        whenever(wallet.history()).thenAnswer { history }
        whenever(wallet.refreshTransfers()).thenAnswer { history }
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)
        repo.refresh(true, force = true).getOrThrow()

        now = Instant.fromEpochSeconds(1_800_001_000)
        repo.prepareForRecoveryRestore()
        now = Instant.fromEpochSeconds(1_800_001_090)
        val beforeRestore = incoming("before restore").copy(timestamp = 1_800_000_500uL)
        history = listOf(beforeRestore)
        repo.restoreBackup("snapshot").getOrThrow()

        val received = incoming("received").copy(timestamp = 1_800_001_003uL)
        history = listOf(received, beforeRestore)
        repo.refresh(true, force = true).getOrThrow()
        assertEquals(listOf(received), repo.state.value.pendingReceipts)
    }

    @Test
    fun `receipt confirmed during a restore without a usdt snapshot celebrates`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = now }
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.balance()).thenReturn(1_000_000uL)
        val received = incoming("received").copy(timestamp = 1_799_999_943uL)
        var history = emptyList<UsdtTransfer>()
        whenever(wallet.syncHistory()).thenAnswer {
            history = listOf(received)
            false
        }
        whenever(wallet.history()).thenAnswer { history }
        whenever(wallet.refreshTransfers()).thenAnswer { history }
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)

        repo.prepareForRecoveryRestore()
        now = Instant.fromEpochSeconds(1_800_000_090)
        repo.refresh(true, force = true).getOrThrow()
        assertEquals(listOf(received), repo.state.value.pendingReceipts)
    }

    @Test
    fun `receipt consumed before a relaunch does not celebrate again`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = now }
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.balance()).thenReturn(1_000_000uL)
        whenever(wallet.syncHistory()).thenReturn(false)
        var history = emptyList<UsdtTransfer>()
        whenever(wallet.history()).thenAnswer { history }
        whenever(wallet.refreshTransfers()).thenAnswer { history }
        val cache = CacheStore(InMemoryDataStore(AppCacheData()))
        val repo = UsdtRepo(service, cache, testDispatcher, clock)
        repo.refresh(true, force = true).getOrThrow()
        val received = incoming("received").copy(timestamp = 1_800_000_002uL)
        history = listOf(received)
        repo.refresh(true, force = true).getOrThrow()
        assertTrue(repo.consumeReceipt(received.id))

        now = Instant.fromEpochSeconds(1_800_000_010)
        val relaunched = UsdtRepo(service, cache, testDispatcher, clock)
        relaunched.refresh(true, force = true).getOrThrow()
        assertTrue(relaunched.state.value.pendingReceipts.isEmpty())

        val next = incoming("next").copy(timestamp = 1_800_000_012uL)
        history = listOf(next, received)
        relaunched.refresh(true, force = true).getOrThrow()
        assertEquals(listOf(next), relaunched.state.value.pendingReceipts)
    }

    @Test
    fun `partial history remains visible without declaring initial sync complete`() = test {
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.history()).thenReturn(listOf(incoming("old")))
        whenever(wallet.balance()).thenReturn(1_000_000uL)
        whenever(wallet.refreshTransfers()).thenReturn(emptyList())
        whenever(wallet.syncHistory()).thenReturn(false, true)
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        repo.refresh(true, force = true).getOrThrow()
        assertEquals(1_000_000uL, repo.state.value.balance)
        assertEquals(listOf(incoming("old")), repo.state.value.transfers)
        assertEquals(false, repo.state.value.historyComplete)
        repo.refresh(true, force = true).getOrThrow()
        assertTrue(repo.state.value.historyComplete)
    }

    @Test
    fun `execution checks bypass normal cooldown and preserve rate limit backoff`() = test {
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.history()).thenReturn(emptyList())
        whenever(wallet.balance()).thenReturn(1_000_000uL)
        whenever(wallet.refreshTransfers()).thenReturn(emptyList())
        val sent = incoming("sent").copy(isIncoming = false)
        whenever(wallet.checkRecentExecution("sent")).thenReturn(sent)
        whenever(wallet.checkRecentExecution("limited")).thenThrow(UsdtException.RateLimited())
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        repo.refresh(false).getOrThrow()
        repo.waitForTransfer("sent").getOrThrow()
        assertEquals(listOf(sent), repo.state.value.transfers)
        assertTrue(repo.waitForTransfer("limited").exceptionOrNull() is UsdtException.RateLimited)
        repo.waitForTransfer("backoff").getOrThrow()
        verify(wallet, never()).checkRecentExecution("backoff")
        assertTrue(repo.refresh(true, force = true).exceptionOrNull() is UsdtException.RateLimited)
        verify(wallet, never()).syncHistory()
    }

    @Test
    fun `a transfer is read from the wallet alone while the servers limit the requests`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = now }
        val sent = incoming("sent").copy(isIncoming = false, status = UsdtTransferStatus.PENDING)
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.history()).thenReturn(listOf(sent))
        whenever(wallet.checkRecentExecution("sent")).thenThrow(UsdtException.RateLimited())
            .thenReturn(sent.copy(status = UsdtTransferStatus.CONFIRMED))
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clock)
        assertFailsWith<UsdtException.RateLimited> { repo.transfer("sent") }

        now += 59.seconds
        assertEquals(sent, repo.transfer("sent"))
        assertNull(repo.transfer("unsent"))
        assertTrue(repo.retryTransfer("sent").exceptionOrNull() is UsdtException.RateLimited)
        verify(wallet, times(1)).checkRecentExecution(any())

        now += 1.seconds
        assertEquals(UsdtTransferStatus.CONFIRMED, repo.transfer("sent")?.status)
    }

    @Test
    fun `other wallet work gets the lock between two checks of a pending payment`() = test {
        val repo = sentRepo()
        whenever(wallet.checkRecentExecution("sent")).thenReturn(outgoing(1uL))
        val wait = launch { repo.waitForTransfer("sent").getOrThrow() }
        var isProofMade = false

        launch { repo.paymentOperation { isProofMade = true }.getOrThrow() }
        runCurrent()

        assertTrue(isProofMade)
        assertTrue(wait.isActive)
        assertEquals(0, currentTime)
        wait.cancel()
    }

    @Test
    fun `a payment confirmed by another check while the wait stood still stays confirmed`() = test {
        val repo = sentRepo()
        var checks = 0
        whenever(wallet.checkRecentExecution("sent")).doSuspendableAnswer {
            when (++checks) {
                1 -> outgoing(1uL)
                2 -> {
                    delay(3.seconds)
                    confirmed()
                }

                else -> outgoing(1uL)
            }
        }
        val wait = launch { repo.waitForTransfer("sent").getOrThrow() }

        val lookup = launch { repo.transfer("sent") }
        lookup.join()
        wait.join()

        assertEquals(listOf(confirmed()), repo.state.value.transfers)
        assertEquals(2, checks)
        assertEquals(3_000, currentTime)
    }

    @Test
    fun `a payment looked up during a pause is checked again only after another pause`() = test {
        val repo = sentRepo()
        val checkedAt = mutableListOf<Long>()
        whenever(wallet.checkRecentExecution("sent")).doSuspendableAnswer {
            checkedAt += currentTime
            // The wait's pause ends while the second one, of the lookup, still holds the lock.
            if (checkedAt.size == 2) delay(700)
            if (checkedAt.size < 3) outgoing(1uL) else confirmed()
        }
        val wait = launch { repo.waitForTransfer("sent").getOrThrow() }

        delay(500)
        repo.transfer("sent")
        wait.join()

        assertEquals(listOf(0L, 500L, 2_200L), checkedAt)
        assertEquals(2_200, currentTime)
        assertEquals(listOf(confirmed()), repo.state.value.transfers)
    }

    @Test
    fun `the wait for a payment ends after five seconds, also while other work holds the wallet`() = test {
        val repo = sentRepo()
        whenever(wallet.checkRecentExecution("sent")).thenReturn(outgoing(1uL))
        repo.waitForTransfer("sent").getOrThrow()
        assertEquals(5_000, currentTime)
        assertEquals(listOf(outgoing(1uL)), repo.state.value.transfers)
        verify(wallet, times(5)).checkRecentExecution("sent")

        val wait = launch { repo.waitForTransfer("sent").getOrThrow() }
        val isHeld = CompletableDeferred<Unit>()
        val work = launch {
            repo.operation {
                isHeld.complete(Unit)
                awaitCancellation()
            }
        }
        isHeld.await()
        assertEquals(5_000, currentTime)
        wait.join()
        assertEquals(10_000, currentTime)
        verify(wallet, times(6)).checkRecentExecution("sent")
        work.cancel()
    }

    @Test
    fun `a payment confirmed during a long refresh is asked for after the wait has ended`() = test {
        stubHistorySync()
        val balance = CompletableDeferred<ULong>()
        whenever(wallet.history()).thenReturn(listOf(outgoing(1uL)))
        whenever(wallet.refreshTransfers()).thenReturn(listOf(outgoing(1uL)))
        whenever(wallet.balance()).doSuspendableAnswer { balance.await() }.thenReturn(4uL)
        whenever(wallet.checkRecentExecution("sent")).thenReturn(confirmed())
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        val refresh = launch { repo.refresh(false).getOrThrow() }
        runCurrent()
        val wait = launch { repo.waitForTransfer("sent").getOrThrow() }
        wait.join()
        assertEquals(5_000, currentTime)
        assertTrue(refresh.isActive)
        verify(wallet, never()).checkRecentExecution("sent")

        balance.complete(5uL)
        refresh.join()
        runCurrent()

        assertEquals(listOf(confirmed()), repo.state.value.transfers)
    }

    @Test
    fun `a payment whose first check is cut off as the wait ends is asked for again`() = test {
        stubHistorySync()
        whenever(wallet.history()).thenReturn(listOf(outgoing(1uL)))
        whenever(wallet.refreshTransfers()).thenReturn(listOf(outgoing(1uL)))
        whenever(wallet.balance()).doSuspendableAnswer {
            delay(4_900)
            5uL
        }.thenReturn(4uL)
        whenever(wallet.checkRecentExecution("sent")).doSuspendableAnswer {
            delay(200)
            confirmed()
        }
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        val refresh = launch { repo.refresh(false).getOrThrow() }
        runCurrent()
        val wait = launch { repo.waitForTransfer("sent").getOrThrow() }
        wait.join()
        assertEquals(5_000, currentTime)
        assertTrue(refresh.isCompleted)
        assertEquals(listOf(outgoing(1uL)), repo.state.value.transfers)

        delay(201)

        assertEquals(listOf(confirmed()), repo.state.value.transfers)
        verify(wallet, times(2)).checkRecentExecution("sent")
    }

    @Test
    fun `a wipe ends the wait for a payment, which never shows again`() = test {
        val repo = sentRepo()
        whenever(wallet.checkRecentExecution("sent")).thenReturn(outgoing(1uL))
        val wait = launch { repo.waitForTransfer("sent").getOrThrow() }

        repo.wipe().getOrThrow()
        wait.join()

        assertEquals(0, currentTime)
        assertEquals(UsdtWalletState(), repo.state.value)
        verify(wallet, times(1)).checkRecentExecution("sent")
    }

    @Test
    fun `a payment found confirmed reads the balance once`() = test {
        val repo = sentRepo()
        whenever(wallet.checkRecentExecution("sent")).thenReturn(confirmed())
        whenever(wallet.balance()).thenReturn(4uL)

        repo.waitForTransfer("sent").getOrThrow()

        assertEquals(4uL, repo.state.value.balance)
        assertFalse(repo.state.value.balanceIsStale)
        assertEquals(0, currentTime)
        repo.transfer("sent")
        repo.waitForTransfer("sent").getOrThrow()
        verify(wallet, times(1)).balance()
        verify(wallet, never()).syncHistory()
    }

    @Test
    fun `neither a confirmed payment nor its proof waits for the balance`() = test {
        val repo = sentRepo()
        val balance = CompletableDeferred<ULong>()
        whenever(wallet.checkRecentExecution("sent")).thenReturn(confirmed())
        whenever(wallet.balance()).doSuspendableAnswer { balance.await() }

        repo.waitForTransfer("sent").getOrThrow()
        verify(wallet, times(1)).balance()
        var isProofMade = false
        launch { repo.paymentOperation { isProofMade = true }.getOrThrow() }
        runCurrent()
        assertTrue(isProofMade)
        assertNull(repo.state.value.balance)

        balance.complete(4uL)
        runCurrent()
        assertEquals(4uL, repo.state.value.balance)
    }

    @Test
    fun `a refresh that finds a payment confirmed reads the balance once more`() = test {
        stubHistorySync()
        whenever(wallet.balance()).thenReturn(5uL, 4uL)
        whenever(wallet.history()).thenReturn(listOf(outgoing(1uL)), listOf(confirmed()))
        whenever(wallet.refreshTransfers()).thenReturn(listOf(confirmed()))
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)

        repo.refresh(history = false).getOrThrow()
        assertEquals(4uL, repo.state.value.balance)
        verify(wallet, times(2)).balance()

        repo.refresh(history = false, force = true).getOrThrow()
        verify(wallet, times(3)).balance()
    }

    @Test
    fun `payments received during a refresh read the balance once more`() = test {
        val repo = syncedRepo()
        val received = listOf(incoming("first"), incoming("second"))
        whenever(wallet.balance()).thenReturn(1uL, 3uL)
        whenever(wallet.history()).thenReturn(emptyList(), received)

        repo.refresh(history = true, force = true).getOrThrow()

        assertEquals(received, repo.state.value.pendingReceipts)
        assertEquals(3uL, repo.state.value.balance)
        verify(wallet, times(3)).balance()
        repo.readBalanceAfterPayment("first")
        repo.refresh(history = true, force = true).getOrThrow()
        verify(wallet, times(4)).balance()

        // One whose proof was checked before the history shows it.
        repo.readBalanceAfterPayment("third")
        verify(wallet, times(5)).balance()
        whenever(wallet.history()).thenReturn(received, received + incoming("third"))
        repo.refresh(history = true, force = true).getOrThrow()
        assertEquals(received + incoming("third"), repo.state.value.pendingReceipts)
        verify(wallet, times(6)).balance()
    }

    @Test
    fun `the proof of a received payment reads the balance unless a read for it succeeded`() = test {
        val repo = syncedRepo()
        val pending = CompletableDeferred<ULong>()
        val received = listOf(incoming("first"))
        whenever(wallet.history()).thenReturn(emptyList(), received, received, received + incoming("second"))
        whenever(wallet.balance()).thenReturn(0uL).thenThrow(UsdtException.NetworkUnavailable()).thenReturn(3uL, 3uL)
            .doSuspendableAnswer { pending.await() }.thenReturn(5uL)

        repo.refresh(history = true, force = true).getOrThrow()
        assertEquals(0uL, repo.state.value.balance)
        repo.readBalanceAfterPayment("first")
        assertEquals(3uL, repo.state.value.balance)

        // This time the read is still under way.
        repo.refresh(history = true, force = true).getOrThrow()
        repo.readBalanceAfterPayment("second")
        assertEquals(5uL, repo.state.value.balance)
        pending.completeExceptionally(UsdtException.NetworkUnavailable())
        runCurrent()

        assertEquals(5uL, repo.state.value.balance)
        listOf("first", "second").forEach(repo::readBalanceAfterPayment)
        verify(wallet, times(7)).balance()
    }

    @Test
    fun `no balance is read after a payment while the servers limit the requests`() = test {
        val repo = sentRepo()
        whenever(wallet.checkRecentExecution("sent")).thenThrow(UsdtException.RateLimited())
        whenever(wallet.history()).thenReturn(listOf(confirmed()))
        assertTrue(repo.waitForTransfer("sent").exceptionOrNull() is UsdtException.RateLimited)

        assertEquals(confirmed(), repo.transfer("sent"))

        verify(wallet, never()).balance()
    }

    @Test
    fun `a balance limited after a payment holds the next requests back`() = test {
        val repo = sentRepo()
        whenever(wallet.checkRecentExecution("sent")).thenReturn(confirmed())
        whenever(wallet.balance()).thenThrow(UsdtException.RateLimited())

        repo.waitForTransfer("sent").getOrThrow()

        assertTrue(repo.refresh(history = false, force = true).exceptionOrNull() is UsdtException.RateLimited)
        verify(wallet, times(1)).balance()
    }

    @Test
    fun `a balance limited while other work holds the wallet stops a refresh already waiting`() = test {
        val repo = sentRepo()
        val balance = CompletableDeferred<ULong>()
        val work = CompletableDeferred<Unit>()
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.history()).thenReturn(listOf(confirmed()))
        whenever(wallet.balance()).doSuspendableAnswer { balance.await() }
        repo.readBalanceAfterPayment("sent")
        launch { repo.operation { work.await() } }
        val refresh = async { repo.refresh(history = false, force = true) }
        runCurrent()

        balance.completeExceptionally(UsdtException.RateLimited())
        runCurrent()
        work.complete(Unit)

        assertTrue(refresh.await().exceptionOrNull() is UsdtException.RateLimited)
        verify(wallet, times(1)).balance()
    }

    @Test
    fun `a balance read after a payment never replaces a later one or that of a wiped wallet`() = test {
        val repo = sentRepo()
        val reads = List(3) { CompletableDeferred<ULong>() }
        var read = 0
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.history()).thenReturn(listOf(confirmed()))
        whenever(wallet.refreshTransfers()).thenReturn(listOf(confirmed()))
        whenever(wallet.balance()).doSuspendableAnswer { reads[read++].await() }

        repo.readBalanceAfterPayment("sent")
        reads[1].complete(3uL)
        repo.refresh(history = false).getOrThrow()
        reads[0].complete(4uL)
        runCurrent()
        assertEquals(3uL, repo.state.value.balance)
        assertFalse(repo.state.value.balanceIsStale)

        repo.readBalanceAfterPayment("received")
        repo.wipe().getOrThrow()
        reads[2].complete(4uL)
        runCurrent()
        assertEquals(3, read)
        assertEquals(UsdtWalletState(), repo.state.value)
    }

    @Test
    fun `a balance still being read is shown when a later read failed`() = test {
        val repo = syncedRepo()
        val pending = CompletableDeferred<ULong>()
        whenever(wallet.history()).thenReturn(emptyList(), listOf(incoming("first")))
        whenever(wallet.balance()).thenReturn(3uL).doSuspendableAnswer { pending.await() }
            .thenThrow(UsdtException.RateLimited())

        repo.refresh(history = true, force = true).getOrThrow()
        repo.readBalanceAfterPayment("first")
        assertEquals(3uL, repo.state.value.balance)
        pending.complete(5uL)
        runCurrent()

        assertEquals(5uL, repo.state.value.balance)
        assertTrue(repo.state.value.balanceIsStale)
        verify(wallet, times(4)).balance()
    }

    @Test
    fun `a balance limited after a wipe holds nothing of the next wallet back`() = test {
        val repo = sentRepo()
        val balance = CompletableDeferred<ULong>()
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.history()).thenReturn(emptyList())
        whenever(wallet.refreshTransfers()).thenReturn(emptyList())
        whenever(wallet.balance()).doSuspendableAnswer { balance.await() }
        repo.readBalanceAfterPayment("sent")
        repo.wipe().getOrThrow()

        balance.completeExceptionally(UsdtException.RateLimited())
        runCurrent()

        assertEquals(UsdtWalletState(), repo.state.value)
        doReturn(2uL).whenever(wallet).balance()
        repo.refresh(history = false, force = true).getOrThrow()
        assertEquals(2uL, repo.state.value.balance)

        // Another wallet can be part of a payment the wiped one knew.
        doReturn(3uL).whenever(wallet).balance()
        repo.readBalanceAfterPayment("sent")
        assertEquals(3uL, repo.state.value.balance)
    }

    @Test
    fun `the balance is out of date from the moment a payment is confirmed until it was read again`() = test {
        for (name in listOf("refresh", "history", "retry")) {
            val repo = syncedRepo()
            assertFalse(repo.state.value.balanceIsStale, name)
            val after = CompletableDeferred<ULong>()
            whenever(wallet.history()).thenReturn(listOf(outgoing(1uL)), listOf(confirmed()))
            val refreshed = if (name == "history") outgoing(1uL) else confirmed()
            whenever(wallet.refreshTransfers()).thenReturn(listOf(refreshed))
            if (name == "retry") {
                whenever(wallet.balance()).doSuspendableAnswer { after.await() }
            } else {
                whenever(wallet.balance()).thenReturn(5uL).doSuspendableAnswer { after.await() }
            }

            when (name) {
                "retry" -> repo.retryTransfer("sent")
                else -> repo.refresh(history = name == "history", force = true)
            }.getOrThrow()
            assertTrue(repo.state.value.balanceIsStale, name)

            after.complete(4uL)
            runCurrent()
            assertEquals(4uL, repo.state.value.balance, name)
            assertFalse(repo.state.value.balanceIsStale, name)
        }
    }

    @Test
    fun `a send whose block was replaced has the balance read again once it is confirmed anew`() = test {
        val repo = syncedRepo()
        suspend fun refresh(saved: UsdtTransfer, now: UsdtTransfer, balance: ULong) {
            whenever(wallet.history()).thenReturn(listOf(saved))
            whenever(wallet.refreshTransfers()).thenReturn(listOf(now))
            whenever(wallet.balance()).thenReturn(5uL).thenReturn(balance)
            repo.refresh(history = false, force = true).getOrThrow()
            runCurrent()
            assertEquals(balance, repo.state.value.balance)
        }

        refresh(outgoing(1uL), now = confirmed(), balance = 4uL)
        refresh(confirmed(), now = outgoing(1uL), balance = 5uL)
        refresh(outgoing(1uL), now = confirmed(), balance = 4uL)
        // Replaced during a sync that failed.
        refresh(outgoing(1uL), now = confirmed(), balance = 4uL)
    }

    @Test
    fun `a receipt found just before a wipe reads and marks nothing for the next wallet`() = test {
        val repo = syncedRepo()
        val sync = CompletableDeferred<Boolean>()
        whenever(wallet.history()).thenReturn(emptyList(), listOf(incoming("received")))
        whenever(wallet.syncHistory()).doSuspendableAnswer { sync.await() }
        val refresh = async { repo.refresh(history = true, force = true) }
        runCurrent()
        val wipe = async { repo.wipe() }
        runCurrent()
        clearInvocations(wallet)
        sync.complete(true)
        refresh.await().getOrThrow()
        wipe.await().getOrThrow()
        runCurrent()
        assertEquals(UsdtWalletState(), repo.state.value)
        verify(wallet, never()).balance()

        // The next wallet can be part of the same payment.
        doReturn(3uL).whenever(wallet).balance()
        repo.readBalanceAfterPayment("received")
        assertEquals(3uL, repo.state.value.balance)
    }

    @Test
    fun `a stored wallet that is switched off is read again until its balance knows of a payment`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        stubHistorySync()
        whenever(service.hasStoredWallet).thenReturn(true)
        whenever(wallet.history()).thenReturn(emptyList())
        whenever(wallet.refreshTransfers()).thenReturn(emptyList())
        whenever(wallet.balance()).thenReturn(0uL).thenThrow(UsdtException.RateLimited()).thenReturn(5uL)
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clockOf { now })
        repo.refresh(history = false).getOrThrow()
        assertFalse(repo.shouldRefresh(enabled = false))

        // The second one isn't even asked about.
        for (id in listOf("first", "second")) {
            repo.readBalanceAfterPayment(id)
            assertEquals(0uL, repo.state.value.balance)
            assertTrue(repo.state.value.balanceIsStale, id)
            assertTrue(repo.shouldRefresh(enabled = false), id)
        }
        verify(wallet, times(2)).balance()

        now += 60.seconds
        repo.refresh(history = false).getOrThrow()
        assertEquals(5uL, repo.state.value.balance)
        assertFalse(repo.state.value.balanceIsStale)
    }

    @Test
    fun `a limit that ends sooner never shortens a longer one`() = test {
        var now = Instant.fromEpochSeconds(1_800_000_000)
        val reads = List(2) { CompletableDeferred<ULong>() }
        var read = 0
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.balance()).doSuspendableAnswer { reads[read++].await() }
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher, clockOf { now })
        listOf("first", "second").forEach(repo::readBalanceAfterPayment)

        reads[0].completeExceptionally(UsdtException.RateLimited())
        runCurrent()
        now -= 30.seconds
        reads[1].completeExceptionally(UsdtException.RateLimited())
        runCurrent()

        now += 70.seconds
        assertTrue(repo.paymentOperation {}.exceptionOrNull() is UsdtException.RateLimited)
        now += 20.seconds
        repo.paymentOperation {}.getOrThrow()
    }

    private fun clockOf(time: () -> Instant) = object : Clock {
        override fun now() = time()
    }

    private suspend fun syncedRepo(): UsdtRepo {
        stubHistorySync()
        whenever(wallet.history()).thenReturn(emptyList())
        whenever(wallet.refreshTransfers()).thenReturn(emptyList())
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        repo.refresh(history = true, force = true).getOrThrow()
        return repo
    }

    private suspend fun sentRepo(): UsdtRepo {
        whenever(service.wallet()).thenReturn(wallet)
        whenever(service.send(any<String>(), anyOrNull())).thenReturn(outgoing(1uL))
        val repo = UsdtRepo(service, CacheStore(InMemoryDataStore(AppCacheData())), testDispatcher)
        repo.sendQuoted("sent", Instant.fromEpochSeconds(1_800_000_000)).getOrThrow()
        return repo
    }

    private fun confirmed() = outgoing(1uL).copy(status = UsdtTransferStatus.CONFIRMED)

    @Test
    fun `a pending usdt send to the recipient is found in the history`() {
        fun sent(status: UsdtTransferStatus, recipient: String = "0xabc") =
            incoming("t").copy(isIncoming = false, status = status, recipient = recipient)

        assertTrue(listOf(sent(UsdtTransferStatus.PENDING)).hasPendingSend("0xABC"))
        assertTrue(listOf(sent(UsdtTransferStatus.BRIDGING)).hasPendingSend("0xabc"))
        assertTrue(listOf(sent(UsdtTransferStatus.BRIDGE_NEEDS_ATTENTION)).hasPendingSend("0xabc"))
        assertFalse(listOf(sent(UsdtTransferStatus.CONFIRMED), sent(UsdtTransferStatus.FAILED)).hasPendingSend("0xabc"))
        val received = incoming("t").copy(status = UsdtTransferStatus.PENDING, recipient = "0xabc")
        assertFalse(listOf(received).hasPendingSend("0xabc"))
        assertFalse(listOf(sent(UsdtTransferStatus.PENDING, recipient = "0xdef")).hasPendingSend("0xabc"))
    }

    private suspend fun stubHistorySync() {
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn("address")
        whenever(wallet.receiveUri()).thenReturn("uri")
        whenever(wallet.balance()).thenReturn(1_000_000uL)
        whenever(wallet.syncHistory()).thenReturn(true)
    }

    private fun outgoing(timestamp: ULong) =
        incoming("sent").copy(isIncoming = false, status = UsdtTransferStatus.PENDING, timestamp = timestamp)

    private fun incoming(id: String) = UsdtTransfer(
        sender = null,
        id = id, txHash = id, userOperationHash = null, bridgeGuid = null, orchestra = null, recipient = "recipient",
        destination = UsdtDestination.ARBITRUM, amount = 1_000_000uL, receivedAmount = 1_000_000uL,
        fee = null, isIncoming = true, status = UsdtTransferStatus.CONFIRMED,
        timestamp = 1uL,
    )
}
