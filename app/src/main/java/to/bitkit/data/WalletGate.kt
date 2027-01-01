package to.bitkit.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.WalletBackupRestorePendingError
import to.bitkit.data.keychain.hasPendingWalletRestore
import to.bitkit.data.keychain.isWipePendingOrUnreadable
import to.bitkit.ext.runSuspendCatching
import to.bitkit.utils.AppError
import to.bitkit.utils.ServiceError
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether Savings and Spark may open the wallet of this phone. It is the one place that knows: [refusal] is asked
 * before each start, and again by Spark right before it creates its storage.
 */
@Singleton
class WalletGate @Inject constructor(
    private val keychain: Keychain,
    private val profileRemovalStore: ProfileRemovalStore,
) {
    data class State(
        val isWiping: Boolean = false,
        val isRecoveryMode: Boolean = false,

        /** No restore was asked for, or it completed, or it failed and the user went on without it. */
        val isRestoreAnswered: Boolean = true,
    ) {
        val isOpen: Boolean get() = !isWiping && !isRecoveryMode && isRestoreAnswered
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Set for the whole wallet wipe. A wipe that ended or gave up leaves its record in the keychain if it is owed. */
    fun setWiping(isWiping: Boolean) = _state.update { it.copy(isWiping = isWiping) }

    fun setRecoveryMode(isRecoveryMode: Boolean) = _state.update { it.copy(isRecoveryMode = isRecoveryMode) }

    /**
     * A start before the answer would work without what the restore brings, such as the record of the allowance
     * payments. A failed restore whose screen is shown is no answer.
     */
    fun setRestoreAnswered(isAnswered: Boolean) = _state.update { it.copy(isRestoreAnswered = isAnswered) }

    /** Why nothing may open the wallet for [opening] now, or null when it may. */
    suspend fun refusal(opening: WalletOpening = WalletOpening.START): Throwable? {
        val unavailable = runSuspendCatching { profileRemovalStore.requireWalletAvailable() }.exceptionOrNull()
        if (unavailable != null) return unavailable
        if (keychain.isWipePendingOrUnreadable()) return WipeInProgressError()
        val stored = runCatching {
            when {
                opening == WalletOpening.START && keychain.hasPendingWalletRestore() ->
                    WalletBackupRestorePendingError()

                !keychain.exists(Keychain.Key.BIP39_MNEMONIC.name) -> ServiceError.MnemonicNotFound()
                else -> null
            }
        }.getOrElse { it }
        // Read last, as these can change while the rest is read
        val state = _state.value
        return when {
            state.isWiping -> WipeInProgressError()
            state.isRecoveryMode && opening != WalletOpening.EXIT -> RecoveryModeError()
            !state.isRestoreAnswered && opening == WalletOpening.START -> WalletBackupRestorePendingError()
            else -> stored
        }
    }
}

/** What the wallet is opened for. A wipe, a profile removal and a missing seed refuse each of them. */
enum class WalletOpening {
    /** For use: also refused in recovery mode and until a restore is answered. */
    START,

    /** By the restore itself, to read what it stored. Refused in recovery mode. */
    RESTORE,

    /** For an emergency exit that runs: it pays the user's own address, and nothing else is sent meanwhile. */
    EXIT,
}

class RecoveryModeError : AppError("The app is in recovery mode, the wallet stays closed")

class WipeInProgressError : AppError("The wallet is being wiped and stays closed")
