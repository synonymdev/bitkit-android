package to.bitkit.ui.settings.lightning

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.di.BgDispatcher
import to.bitkit.env.Env
import to.bitkit.models.HealthState
import to.bitkit.models.Network
import to.bitkit.models.Toast
import to.bitkit.models.safe
import to.bitkit.repositories.HealthRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LogsRepo
import to.bitkit.repositories.SparkDeposit
import to.bitkit.repositories.SparkExitEarlierAddress
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.SparkWithdrawal
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.health
import to.bitkit.ui.shared.toast.ToastEventBus
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

@HiltViewModel
class SpendingSettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val lightningRepo: LightningRepo,
    private val logsRepo: LogsRepo,
    private val sparkRepo: SparkRepo,
    private val sparkExitRepo: SparkExitRepo,
    private val healthRepo: HealthRepo,
    private val walletRepo: WalletRepo,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SpendingSettingsUiState())
    val uiState = _uiState.asStateFlow()

    init {
        observeState()
    }

    private fun observeState() {
        viewModelScope.launch(bgDispatcher) {
            combine(
                walletRepo.balanceState.map { it.totalLightningSats }.distinctUntilChanged(),
                sparkRepo.state,
                sparkExitRepo.state,
                healthRepo.healthState.map { it.internet == HealthState.READY }.distinctUntilChanged(),
            ) { spendingSats, sparkState, exitState, isOnline ->
                val spark = sparkState.toUi(
                    lightningRepo,
                    exitState.showsResult,
                    exitState.earlierAddresses,
                    isOnline,
                )
                // The balance Home shows holds more than Spark does, so channels hold the rest.
                val hasFundsOutsideSpark = spendingSats > sparkState.shownSpendingSats
                val health = sparkState.health(isOnline)
                val isSparkUnreachable = !sparkState.isReady && health == HealthState.ERROR
                SpendingSettingsUiState(
                    spark = spark,
                    sparkHealth = health,
                    isSparkUnreachable = isSparkUnreachable,
                    spendingSats = spendingSats.takeIf { hasFundsOutsideSpark },
                    status = when {
                        spark != null -> SpendingStatus.LISTED
                        // Only a Spark wallet that was read, or a build without Spark, can be called empty.
                        !sparkState.isReady && health == HealthState.PENDING -> SpendingStatus.CONNECTING
                        isSparkUnreachable -> SpendingStatus.UNREACHABLE
                        hasFundsOutsideSpark -> SpendingStatus.LISTED
                        else -> SpendingStatus.EMPTY
                    },
                )
            }.collect { newState ->
                _uiState.update { newState.copy(isRefreshing = it.isRefreshing) }
            }
        }
    }

    fun onRetry() = sparkRepo.retryStart()

    fun onPullToRefresh() {
        if (_uiState.value.isSparkUnreachable) sparkRepo.retryStart()
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true) }
            refreshObservedState()
            delay(500.milliseconds)
            _uiState.update { it.copy(isRefreshing = false) }
        }
    }

    suspend fun refreshObservedState() {
        sparkRepo.refreshState()
        lightningRepo.sync()
    }

    fun zipLogsForSharing(onReady: (Uri) -> Unit) {
        viewModelScope.launch {
            logsRepo.zipLogsForSharing()
                .onSuccess { uri -> onReady(uri) }
                .onFailure {
                    ToastEventBus.send(
                        type = Toast.ToastType.WARNING,
                        title = context.getString(R.string.lightning__error_logs),
                        description = context.getString(R.string.lightning__error_logs_description),
                    )
                }
        }
    }
}

@Stable
data class SpendingSettingsUiState(
    val isRefreshing: Boolean = false,
    val status: SpendingStatus = SpendingStatus.CONNECTING,
    val spark: SparkUi? = null,
    /** Spark's connection, null in a build without Spark. */
    val sparkHealth: HealthState? = null,
    /** Spark failed to start or the device is offline, so it can be retried, also while an exit keeps it listed. */
    val isSparkUnreachable: Boolean = false,
    /** The whole spending balance, shown while channels hold part of it. */
    val spendingSats: ULong? = null,
)

enum class SpendingStatus {
    /** Spark's wallet is not known yet, so it may hold funds. */
    CONNECTING,

    /** Spark failed to start or the device is offline, so it may hold funds. */
    UNREACHABLE,

    /** The spending funds are listed. */
    LISTED,

    /** Spark is known to be unused, and no other spending funds exist. */
    EMPTY,
}

/** The Spark wallet behind the spending balance, present once it holds a balance or a deposit. */
data class SparkUi(
    /** The balance shown, which can be a kept figure while Spark reads 0; null until Spark was read. */
    val balanceSats: ULong?,
    val deposits: ImmutableList<SparkDepositUi> = persistentListOf(),
    val withdrawals: ImmutableList<SparkWithdrawal> = persistentListOf(),
    val recoverableFundsSats: ULong = 0uL,
    val isExiting: Boolean = false,
    /** An exit runs, or ended with leftover fee funding not yet swept: Emergency exit opens its progress. */
    val showsExitResult: Boolean = false,
    /** Earlier exits' funding addresses that hold, or may still receive, coins. */
    val earlierAddresses: ImmutableList<SparkExitEarlierAddress> = persistentListOf(),
    /** Spark is connected with no exit running, so it receives with no limit. */
    val isReceiving: Boolean = false,
    /** Online, with Spark connected and no exit running, so it can send, Transfer To Savings included. */
    val isUsable: Boolean = false,
) {
    /**
     * The emergency exit is offered while Spark holds funds, also a kept balance while it reads 0, and leads to its
     * progress while it shows one.
     */
    val showsExit get() = (balanceSats ?: 0uL) > 0uL || recoverableFundsSats > 0uL || showsExitResult
}

data class SparkDepositUi(
    val deposit: SparkDeposit,
    /** On-chain confirmations, known for deposits this wallet sent. */
    val confirmations: UInt? = null,
) {
    /** The amount sent on-chain, which stays the same once Spark claims it for a fee. */
    val grossSats: ULong
        get() = if (deposit.isClaimed) deposit.amountSats.safe() + deposit.feeSats.safe() else deposit.amountSats
}

/** The balance to show, or null while Spark was never read, when an emergency exit can still list it. */
internal val SparkState.knownBalanceSats: ULong? get() = shownBalanceSats.takeIf { isReady || hasReadState }

internal suspend fun SparkState.toUi(
    lightningRepo: LightningRepo,
    showsExitResult: Boolean = false,
    earlierAddresses: List<SparkExitEarlierAddress> = emptyList(),
    isOnline: Boolean = true,
): SparkUi? {
    val showsExit = isExiting || showsExitResult
    // A Spark that read its state stays listed while it cannot connect, with its last known balance and payments, and
    // so does an emergency exit, so its progress stays reachable, and an earlier exit's addresses, once Spark is empty.
    val shownEarlier = earlierAddresses.filter { it.isShown }
    val hasEarlier = shownEarlier.isNotEmpty()
    if (!isReady && !hasReadState && !showsExit && !hasEarlier) return null
    // On regtest Spark always shows, so testers reach its deposit address to fund it from the faucet.
    val hasExit = showsExit || recoverableFundsSats > 0uL
    if (shownBalanceSats == 0uL && deposits.isEmpty() && !hasExit && !hasEarlier && Env.network != Network.REGTEST) {
        return null
    }
    return SparkUi(
        balanceSats = knownBalanceSats,
        deposits = deposits.map {
            SparkDepositUi(it, if (it.isClaimed) null else lightningRepo.onchainConfirmations(it.txid))
        }.toImmutableList(),
        withdrawals = withdrawals,
        recoverableFundsSats = recoverableFundsSats,
        isExiting = isExiting,
        showsExitResult = showsExit,
        earlierAddresses = shownEarlier.toImmutableList(),
        isReceiving = isReceiving(isOnline),
        isUsable = isOnline && isUsable,
    )
}

/** Spark receives with no limit only while the device is online and Spark is usable, as its status shows. */
internal fun SparkState.isReceiving(isOnline: Boolean) = isOnline && isUsable
