package to.bitkit.data.backup

import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VssBackupClientLdkTest : BaseUnitTest() {

    private lateinit var sut: VssBackupClientLdk

    private val vssStoreIdProvider = mock<VssStoreIdProvider>()
    private val keychain = mock<Keychain>()

    @Before
    fun setUp() = runBlocking {
        sut = VssBackupClientLdk(
            ioDispatcher = testDispatcher,
            vssStoreIdProvider = vssStoreIdProvider,
            keychain = keychain,
        )
    }

    @Test
    fun `setup succeeding after a failure leaves the client usable`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(null)
        assertIs<MnemonicNotAvailableException>(sut.setup().exceptionOrNull())

        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(TEST_MNEMONIC)
        whenever(vssStoreIdProvider.getVssStoreId(any(), any(), anyOrNull())).thenReturn("test-store-id")

        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertTrue(sut.setup().isSuccess)

            val result = sut.getObject("key")

            assertTrue(result.isSuccess)
            assertNull(result.getOrNull())
        }
        // The store id comes from the mnemonic the client is set up with, not from a second keychain read.
        verify(vssStoreIdProvider).getVssStoreId(eq(0), eq(TEST_MNEMONIC), anyOrNull())
        verify(keychain, times(2)).loadString(Keychain.Key.BIP39_MNEMONIC.name)
    }

    @Test
    fun `setup that a reset overtakes fails and the next setup builds the client again`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(TEST_MNEMONIC)
        whenever(vssStoreIdProvider.getVssStoreId(any(), any(), anyOrNull())).thenAnswer {
            sut.reset()
            "wiped-store-id"
        }

        mockStatic(Class.forName(VSS_FFI_CLASS)).use {
            assertIs<VssSetupSuperseded>(sut.setup().exceptionOrNull())

            whenever(vssStoreIdProvider.getVssStoreId(any(), any(), anyOrNull())).thenReturn("test-store-id")
            assertTrue(sut.setup().isSuccess)
            assertTrue(sut.setup().isSuccess)
        }
        verify(vssStoreIdProvider, times(2)).getVssStoreId(eq(0), eq(TEST_MNEMONIC), anyOrNull())
    }

    companion object {
        private const val VSS_FFI_CLASS = "com.synonym.vssclient.Vss_rust_client_ffiKt"
        private const val TEST_MNEMONIC = "abandon abandon abandon abandon abandon abandon " +
            "abandon abandon abandon abandon abandon about"
    }
}
