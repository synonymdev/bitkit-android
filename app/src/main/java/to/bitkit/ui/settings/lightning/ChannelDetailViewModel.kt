package to.bitkit.ui.settings.lightning

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityFilter
import com.synonym.bitkitcore.IBtOrder
import com.synonym.bitkitcore.IcJitEntry
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.SortDirection
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.OutPoint
import to.bitkit.R
import to.bitkit.ext.createChannelDetails
import to.bitkit.models.Toast
import to.bitkit.models.safe
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

@HiltViewModel
class ChannelDetailViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val lightningRepo: LightningRepo,
    private val blocktankRepo: BlocktankRepo,
    private val activityRepo: ActivityRepo,
) : ViewModel() {

    companion object {
        private const val TAG = "ChannelDetailViewModel"
    }

    private val _uiState = MutableStateFlow(ChannelDetailUiState())
    val uiState = _uiState.asStateFlow()

    private var observerJob: Job? = null
    private var loadJob: Job? = null
    private var timestampJob: Job? = null
    private var loadedOrder: IBtOrder? = null
    private var timestampChannelId: String? = null
    private val connectionText by lazy { context.getString(R.string.lightning__connection) }

    fun loadChannel(channelId: String) {
        loadJob?.cancel()
        observerJob?.cancel()
        timestampJob?.cancel()
        loadJob = viewModelScope.launch { load(channelId) }
    }

    private suspend fun load(channelId: String) {
        _uiState.update { it.copy(channelLoadState = ChannelLoadState.Loading, txTime = null) }
        loadedOrder = null
        timestampChannelId = null

        val closedChannels = loadClosedChannels()
        val channelUi = findChannelUi(channelId, closedChannels)

        if (channelUi == null) {
            ToastEventBus.send(
                type = Toast.ToastType.WARNING,
                title = context.getString(R.string.lightning__channel_not_found),
            )
            _uiState.update { it.copy(channelLoadState = ChannelLoadState.NotFound) }
            return
        }

        val resolvedChannelId = channelUi.details.channelId
        val isClosedChannel = closedChannels.any { it.details.channelId == resolvedChannelId }

        _uiState.update {
            it.copy(
                channelLoadState = ChannelLoadState.Success(channelUi),
                orders = withLoadedOrder(blocktankRepo.blocktankState.value.orders),
                cjitEntries = blocktankRepo.blocktankState.value.cjitEntries,
                isClosedChannel = isClosedChannel,
                nodeId = lightningRepo.getLastKnownNodeId().orEmpty(),
            )
        }

        loadTimestamp(resolvedChannelId)
        observeChannelUpdates(resolvedChannelId)
    }

    fun onPullToRefresh() = viewModelScope.launch {
        _uiState.update { it.copy(isRefreshing = true) }
        lightningRepo.sync()
        delay(500.milliseconds)
        _uiState.update { it.copy(isRefreshing = false) }
    }

    private suspend fun findChannelUi(channelId: String, closedChannels: List<ChannelUi>): ChannelUi? {
        val channels = lightningRepo.lastKnownChannels.value

        return resolveActiveChannel(channelId, channels)
            ?: closedChannels.find { it.details.channelId == channelId }
            ?: blocktankRepo.getOrder(channelId).getOrNull()?.let {
                loadedOrder = it
                findOrderChannelUi(it, channels, closedChannels)
            }
    }

    private fun findOrderChannelUi(
        order: IBtOrder,
        channels: List<ChannelDetails>,
        closedChannels: List<ChannelUi>,
    ): ChannelUi {
        val openChannel = channels.find { order.isFundingOutput(it.fundingTxo) }
        if (openChannel != null) return openChannel.mapToUiModel(channels, connectionText)
        closedChannels.find { order.isFundingOutput(it.details.fundingTxo) }?.let { return it }
        return createChannelDetails().copy(
            channelId = order.id,
            counterpartyNodeId = order.lspNode?.pubkey.orEmpty(),
            fundingTxo = order.channel?.fundingTx?.let { OutPoint(txid = it.id, vout = it.vout.toUInt()) },
            channelValueSats = order.clientBalanceSat.safe() + order.lspBalanceSat.safe(),
            outboundCapacityMsat = order.clientBalanceSat * 1000u,
            inboundCapacityMsat = order.lspBalanceSat * 1000u,
        ).mapToUiModel(channels, connectionText)
    }

    private fun withLoadedOrder(orders: ImmutableList<IBtOrder>): ImmutableList<IBtOrder> {
        val order = loadedOrder ?: return orders
        return if (orders.any { it.id == order.id }) orders else (orders + order).toImmutableList()
    }

    private fun resolveActiveChannel(channelId: String, channels: List<ChannelDetails>): ChannelUi? =
        channels.find { it.channelId == channelId }?.mapToUiModel(channels, connectionText)

    private fun isWatchedChannel(channelId: String, details: ChannelDetails): Boolean =
        details.channelId == channelId || loadedOrder?.isFundingOutput(details.fundingTxo) == true

    private suspend fun loadClosedChannels(): List<ChannelUi> {
        val channels = lightningRepo.lastKnownChannels.value

        return activityRepo.getClosedChannels(SortDirection.DESC)
            .onFailure { Logger.error("Failed to load closed channels", it, context = TAG) }
            .getOrNull()
            ?.mapIndexed { index, closedChannel ->
                closedChannel.toChannelUi(
                    baseIndex = channels.size + index,
                    connectionText = connectionText,
                )
            }
            ?.reversed()
            .orEmpty()
    }

    private fun loadTimestamp(channelId: String, restart: Boolean = false) {
        val isLoading = !restart && timestampJob?.isActive == true
        if (channelId == timestampChannelId && (_uiState.value.txTime != null || isLoading)) return
        timestampChannelId = channelId
        timestampJob?.cancel()
        timestampJob = fetchActivityTimestamp(channelId)
    }

    private fun fetchActivityTimestamp(channelId: String) = viewModelScope.launch {
        val activities = activityRepo.getActivities(
            walletId = null,
            filter = ActivityFilter.ONCHAIN,
            txType = PaymentType.SENT,
        ).getOrNull().orEmpty()

        val transferActivity = activities.firstOrNull { activity ->
            activity is Activity.Onchain &&
                activity.v1.isTransfer &&
                activity.v1.channelId == channelId
        } as? Activity.Onchain

        _uiState.update {
            it.copy(txTime = transferActivity?.v1?.confirmTimestamp ?: transferActivity?.v1?.timestamp)
        }
    }

    private fun observeChannelUpdates(channelId: String) {
        observerJob?.cancel()
        observerJob = viewModelScope.launch {
            launch {
                activityRepo.activitiesChanged.drop(1).collect {
                    timestampChannelId?.let { loadTimestamp(it, restart = true) }
                }
            }
            combine(
                lightningRepo.lastKnownChannels,
                blocktankRepo.blocktankState,
                lightningRepo.closedChannelsChanged,
            ) { channels, blocktankState, _ ->
                val updatedChannel = channels.find { isWatchedChannel(channelId, it) }
                    ?.mapToUiModel(channels, connectionText)
                Pair(updatedChannel, blocktankState)
            }.collect { (updatedChannel, blocktankState) ->
                if (updatedChannel != null) {
                    loadTimestamp(updatedChannel.details.channelId)
                    _uiState.update {
                        it.copy(
                            channelLoadState = ChannelLoadState.Success(updatedChannel),
                            orders = withLoadedOrder(blocktankState.orders),
                            cjitEntries = blocktankState.cjitEntries,
                            nodeId = lightningRepo.getLastKnownNodeId().orEmpty(),
                        )
                    }
                } else {
                    val freshClosed = loadClosedChannels()
                    val closedChannel = freshClosed.find { isWatchedChannel(channelId, it.details) }
                    if (closedChannel != null) {
                        loadTimestamp(closedChannel.details.channelId)
                        _uiState.update {
                            it.copy(
                                channelLoadState = ChannelLoadState.Success(closedChannel),
                                isClosedChannel = true,
                                orders = withLoadedOrder(blocktankState.orders),
                                cjitEntries = blocktankState.cjitEntries,
                                nodeId = lightningRepo.getLastKnownNodeId().orEmpty(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Stable
data class ChannelDetailUiState(
    val channelLoadState: ChannelLoadState = ChannelLoadState.Loading,
    val orders: ImmutableList<IBtOrder> = persistentListOf(),
    val cjitEntries: ImmutableList<IcJitEntry> = persistentListOf(),
    val txTime: ULong? = null,
    val isRefreshing: Boolean = false,
    val isClosedChannel: Boolean = false,
    val nodeId: String = "",
)

private fun IBtOrder.isFundingOutput(outPoint: OutPoint?): Boolean {
    val fundingTx = channel?.fundingTx ?: return false
    return outPoint != null && outPoint.txid == fundingTx.id && outPoint.vout.toULong() == fundingTx.vout
}

sealed interface ChannelLoadState {
    data object Loading : ChannelLoadState
    data class Success(val channel: ChannelUi) : ChannelLoadState
    data object NotFound : ChannelLoadState
}
