package to.bitkit.data.backup

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.whenever
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitWalletBackupStoreTest : BaseUnitTest() {
    companion object {
        private val IDENTITY = ByteArray(32) { 1 }
        private val SIGNER_ID = byteArrayOf(5)
    }

    private val values = mutableMapOf<String, String>()
    private val keychain = memoryKeychain(values)
    private val sut = PaykitWalletBackupStore(keychain, Json)

    @Test
    fun `a wipe waits for the update being saved`() = test {
        val isSaved = CompletableDeferred<Unit>()
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer {
            isSaved.await()
            values[it.getArgument(0)] = it.getArgument(1)
        }
        launch(StandardTestDispatcher(testScheduler)) { sut.update { it.withSignerId(IDENTITY, SIGNER_ID) } }
        runCurrent()
        val wipe = launch(StandardTestDispatcher(testScheduler)) {
            sut.beginWipe()
            values.clear()
        }
        runCurrent()
        assertFalse(wipe.isCompleted)

        isSaved.complete(Unit)
        wipe.join()
        assertTrue(values.isEmpty())
    }
}
