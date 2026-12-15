package to.bitkit.data.backup

import com.synonym.bitkitcore.UsdtException
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith

class UsdtRecoveryBackupStoreTest {
    @Test
    fun `unknown future versions cannot be silently skipped`() = runTest {
        val remote = mutableMapOf("USDT_RECOVERY_V2_future" to "future".encodeToByteArray())
        assertFailsWith<UsdtException.InvalidBackup> { store(remote).snapshots() }
    }

    private fun store(remote: MutableMap<String, ByteArray>) = UsdtRecoveryBackupStore(
        put = { key, data -> remote[key] = data },
        keys = { remote.keys.toList() },
        get = { remote[it] },
    )
}
