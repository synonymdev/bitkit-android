package to.bitkit.data

import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.data.keychain.WalletBackupRestorePendingError
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.ServiceError
import java.util.UUID
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WalletGateTest : BaseUnitTest() {
    private val stored = mutableSetOf(Keychain.Key.BIP39_MNEMONIC.name)
    private val keychain = mock<Keychain>()
    private val profileRemoval = ProfileRemovalStore.inMemoryForTesting()
    private val sut = WalletGate(keychain, profileRemoval)

    @Before
    fun setUp() {
        doAnswer { it.getArgument<String>(0) in stored }.whenever(keychain).exists(any())
    }

    @Test
    fun `a stored wallet that owes nothing may open`() = test {
        assertNull(sut.refusal())
    }

    @Test
    fun `each state of the app refuses, and lets go again`() = test {
        sut.setWiping(true)
        assertIs<WipeInProgressError>(sut.refusal())
        sut.setWiping(false)
        assertNull(sut.refusal())

        sut.setRecoveryMode(true)
        assertIs<RecoveryModeError>(sut.refusal())
        sut.setRecoveryMode(false)
        assertNull(sut.refusal())

        sut.setRestoreAnswered(false)
        assertIs<WalletBackupRestorePendingError>(sut.refusal())
        sut.setRestoreAnswered(true)
        assertNull(sut.refusal())
    }

    @Test
    fun `an exit that runs passes recovery mode and an open restore, and no wipe or missing wallet`() = test {
        stored += Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name
        sut.setRestoreAnswered(false)
        assertIs<WalletBackupRestorePendingError>(sut.refusal())
        assertNull(sut.refusal(WalletOpening.RESTORE))

        sut.setRecoveryMode(true)
        assertIs<RecoveryModeError>(sut.refusal(WalletOpening.RESTORE))
        assertNull(sut.refusal(WalletOpening.EXIT))

        sut.setWiping(true)
        assertIs<WipeInProgressError>(sut.refusal(WalletOpening.EXIT))
        sut.setWiping(false)
        whenever(keychain.loadWipePending()).thenReturn("{}")
        assertIs<WipeInProgressError>(sut.refusal(WalletOpening.EXIT))
        whenever(keychain.loadWipePending()).thenReturn(null)
        stored.clear()
        assertIs<ServiceError.MnemonicNotFound>(sut.refusal(WalletOpening.EXIT))
    }

    @Test
    fun `no wallet stored refuses`() = test {
        stored.clear()
        assertIs<ServiceError.MnemonicNotFound>(sut.refusal())
    }

    @Test
    fun `a wipe that is owed or cannot be read refuses`() = test {
        whenever(keychain.loadWipePending()).thenReturn("{}")
        assertIs<WipeInProgressError>(sut.refusal())

        doAnswer { throw KeychainError.FailedToLoad("WIPE_PENDING") }.whenever(keychain).loadWipePending()
        assertIs<WipeInProgressError>(sut.refusal())
    }

    @Test
    fun `a keychain that cannot be read refuses`() = test {
        doAnswer { throw KeychainError.FailedToLoad("BIP39_MNEMONIC") }.whenever(keychain).exists(any())
        assertNotNull(sut.refusal())
    }

    @Test
    fun `a pending profile removal refuses`() = test {
        val attempt = UUID.randomUUID().toString()
        profileRemoval.withAccess(attempt, ProfileRemovalScope.WALLET_WIPE) { profileRemoval.begin(attempt) }
        assertIs<ProfileRemovalPending>(sut.refusal())
    }
}
