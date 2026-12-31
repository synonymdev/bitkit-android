package to.bitkit.repositories

import com.synonym.bitkitcore.BtOrderState2
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import to.bitkit.async.appScope
import to.bitkit.data.CacheStore
import to.bitkit.data.backup.VssBackupClientLdk
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.entities.TransferEntity
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.NodeChannels
import to.bitkit.models.NodeRecord
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.redacted
import to.bitkit.services.CoreService
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Writes the orders and the channels of the [NodeRecord]. [WalletRepo] writes its Spending. The backup of the node is
 * only listed, never changed.
 */
@Singleton
class NodeRecordRepo @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val cacheStore: CacheStore,
    private val coreService: CoreService,
    private val vssBackupClientLdk: VssBackupClientLdk,
    private val vssClients: VssClientCoordinator,
) {
    private val scope = appScope(bgDispatcher, TAG)

    /** The backup server is asked once per start of the app: while it does not answer, the next start asks again. */
    private val hasAskedForChannels = AtomicBoolean(false)

    /** Records the paid orders that have no channel, once. [openTransfers] are the ones that did not settle yet. */
    suspend fun recordOrders(openTransfers: List<TransferEntity>) = withContext(bgDispatcher) {
        if (cacheStore.data.first().nodeRecord?.paidOrdersWithoutChannel != null) return@withContext
        val orders = coreService.blocktank.orders()
        val withChannel = orders.filter { it.channel != null }.map { it.id }.toSet()
        val paid = orders.filter { it.state2 == BtOrderState2.PAID }.map { it.id }
        val transferred = openTransfers.filter { it.channelId == null }.mapNotNull { it.lspOrderId }
        val withoutChannel = (paid + transferred).distinct().filterNot { it in withChannel }
        write { if (it.paidOrdersWithoutChannel == null) it.copy(paidOrdersWithoutChannel = withoutChannel) else it }
    }

    /** Records the channels the node still had, once its backup can be listed. It waits for nothing. */
    fun recordChannels() {
        if (!hasAskedForChannels.compareAndSet(false, true)) return
        scope.launch {
            runSuspendCatching {
                if (cacheStore.data.first().nodeRecord?.channels != null) return@launch
                // A wipe ends this, so the channels of one wallet never get into the record of the next
                vssClients.withWallet {
                    val names = vssBackupClientLdk.listMonitorNames().getOrThrow()
                    val closed = coreService.activity.closedChannelFundings().keys
                    val channels = countChannels(names, closed, blocktankFundingTxids())
                    write { if (it.channels == null) it.copy(channels = channels) else it }
                }
            }.onFailure { Logger.warn("Failed to record the node's channels: ${redacted(it)}", context = TAG) }
        }
    }

    private suspend fun blocktankFundingTxids(): Set<String> {
        val orders = coreService.blocktank.orders().mapNotNull { it.channel?.fundingTx?.id }
        val entries = coreService.blocktank.cjitEntries().mapNotNull { it.channel?.fundingTx?.id }
        return (orders + entries).map { it.lowercase() }.toSet()
    }

    private suspend fun write(change: (NodeRecord) -> NodeRecord) =
        cacheStore.update { it.copy(nodeRecord = change(it.nodeRecord ?: NodeRecord())) }

    companion object {
        private const val TAG = "NodeRecordRepo"
    }
}

internal fun countChannels(
    names: List<String>,
    closedFundings: Set<OnchainOutpoint>,
    blocktankFundingTxids: Set<String>,
): NodeChannels {
    val open = names.map(::channelFundingOf).filterNot { it != null && it in closedFundings }
    return NodeChannels(
        entries = names.size,
        open = open.size,
        notBlocktank = open.count { it != null && it.txid !in blocktankFundingTxids },
        unknownOrigin = open.count { it == null },
    )
}

/**
 * The funding output of a channel, read from the name of its entry in the node's backup: `<txid>_<output index>`. Null
 * for any other name, such as that of a channel opened with LDK's second format. Only this knows how names look.
 */
internal fun channelFundingOf(name: String): OnchainOutpoint? {
    val (txid, index) = CHANNEL_ENTRY_NAME.matchEntire(name)?.destructured ?: return null
    return index.toUIntOrNull()?.let { OnchainOutpoint(txid.lowercase(), it) }
}

private val CHANNEL_ENTRY_NAME = Regex("([0-9a-fA-F]{64})_([0-9]+)")
