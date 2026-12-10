package to.bitkit.ui.sheets.hardware

import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.repositories.HwQrSigner
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class HwQrViewModelTest : BaseUnitTest() {

    private val hwWalletRepo = mock<HwWalletRepo>()
    private val signer = HwQrSigner()
    private val sut = HwQrViewModel(signer = signer, hwWalletRepo = hwWalletRepo)

    @Test
    fun `a Jade unlock request scanned during a step shows the reply, then returns to the step`() = test {
        val reply = persistentListOf("ur:jade-pin/1-2/a", "ur:jade-pin/2-2/b")
        whenever(hwWalletRepo.jadeQrPinReply(any())).thenReturn(Result.success(reply))
        backgroundScope.launch { signer.showAddress("bcrt1qaddress") }
        val request = checkNotNull(signer.request.value)

        sut.onPinRequestScanned(request, byteArrayOf(1))
        runCurrent()
        assertEquals(HwQrUnlockState(request, reply = reply), sut.unlock.value)

        sut.onUnlockDone()
        assertNull(sut.unlock.value)
        assertEquals(request, signer.request.value)
    }

    @Test
    fun `a reply landing after its step ended is dropped`() = test {
        val reply = CompletableDeferred<Result<ImmutableList<String>>>()
        whenever(hwWalletRepo.jadeQrPinReply(any())).doSuspendableAnswer { reply.await() }
        val shown = backgroundScope.launch { runCatching { signer.showAddress("bcrt1qaddress") } }
        val request = checkNotNull(signer.request.value)

        sut.onPinRequestScanned(request, byteArrayOf(1))
        signer.cancel(request)
        shown.join()
        backgroundScope.launch { signer.showAddress("bcrt1qnext") }
        reply.complete(Result.success(persistentListOf("ur:jade-pin/1-1/a")))
        runCurrent()

        // The stale fetch never turned into a reply, and the next step shows as itself.
        assertEquals(HwQrUnlockState(request, isFetching = true), sut.unlock.value)
        assertNull(sut.unlock.value?.takeIf { it.request === signer.request.value })
    }

    @Test
    fun `a failed reply shows the error and a new scan retries`() = test {
        val reply = persistentListOf("ur:jade-pin/1-1/a")
        whenever(hwWalletRepo.jadeQrPinReply(any()))
            .thenReturn(Result.failure(IllegalStateException("offline")), Result.success(reply))
        backgroundScope.launch { signer.showAddress("bcrt1qaddress") }
        val request = checkNotNull(signer.request.value)

        sut.onPinRequestScanned(request, byteArrayOf(1))
        runCurrent()
        assertEquals(HwQrUnlockState(request, showsError = true), sut.unlock.value)

        sut.onPinRequestScanned(request, byteArrayOf(1))
        runCurrent()
        assertEquals(HwQrUnlockState(request, reply = reply), sut.unlock.value)
    }
}
