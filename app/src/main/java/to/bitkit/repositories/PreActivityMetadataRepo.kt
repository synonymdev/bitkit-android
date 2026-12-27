package to.bitkit.repositories

import com.synonym.bitkitcore.PreActivityMetadata
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import to.bitkit.async.ServiceQueue
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.nowMillis
import to.bitkit.ext.nowTimestamp
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.WalletScope
import to.bitkit.services.CoreService
import to.bitkit.services.PreActivityMetadataMerge
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
@Singleton
class PreActivityMetadataRepo @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val coreService: CoreService,
    private val clock: Clock,
) {
    private val _preActivityMetadataChanged = MutableStateFlow(0L)
    val preActivityMetadataChanged: StateFlow<Long> = _preActivityMetadataChanged.asStateFlow()

    private fun notifyChanged() = _preActivityMetadataChanged.update { nowMillis(clock) }

    suspend fun getAllPreActivityMetadata(): Result<List<PreActivityMetadata>> = withContext(ioDispatcher) {
        return@withContext runCatching {
            coreService.activity.getAllPreActivityMetadata()
        }.onFailure { e ->
            Logger.error("getAllPreActivityMetadata error", e, context = TAG)
        }
    }

    suspend fun upsertPreActivityMetadata(list: List<PreActivityMetadata>): Result<Unit> = withContext(ioDispatcher) {
        return@withContext runCatching {
            coreService.activity.upsertPreActivityMetadata(list)
            notifyChanged()
        }.onFailure { e ->
            Logger.error("upsertPreActivityMetadata error", e, context = TAG)
        }
    }

    /**
     * Merges [stored], the tag metadata another device on the same wallet backed up, without replacing anything here:
     * entries missing here are added, an entry both hold gets the stored tags added to its own, and an entry whose
     * payment already arrived here puts its tags onto that activity. Returns what changed.
     */
    suspend fun mergeStored(stored: List<PreActivityMetadata>): Result<PreActivityMetadataMerge> =
        withContext(ioDispatcher) {
            runSuspendCatching {
                val rows = stored.withoutBlankTags()
                val folded = mutableMapOf<String, String>()
                coreService.activity.mergePreActivityMetadata { local, apply -> mergedRows(local, rows, apply, folded) }
                    .copy(folded = folded)
                    .also { if (it.rowsChanged) notifyChanged() }
            }
        }

    private fun mergedRows(
        local: List<PreActivityMetadata>,
        stored: List<PreActivityMetadata>,
        applyToActivity: (PreActivityMetadata) -> Boolean,
        folded: MutableMap<String, String>,
    ): List<PreActivityMetadata> {
        val byPaymentId = local.associateBy { it.walletId to it.paymentId }
        // Core keeps one receive row per address and replaces it on upsert, and both devices hand out the same
        // next address, so a stored row for an address this device also holds adds its tags to the local row.
        val byAddress = local.filter { it.sharesAddressKey }
            .associateBy { it.walletId to it.address }
        val rows = stored.mapNotNull { remote ->
            val byId = byPaymentId[remote.walletId to remote.paymentId]
            // Core deletes a row once its tags move onto the activity, so a row whose activity is here goes onto it
            // instead of coming back as a row, even when this device holds a row for the same address.
            if (byId == null && applyToActivity(remote)) return@mapNotNull null
            val own = byId
                ?: byAddress[remote.walletId to remote.address].takeIf { remote.sharesAddressKey }
                ?: return@mapNotNull remote
            if (own.paymentId != remote.paymentId) folded[remote.rowId] = own.rowId
            val tags = (own.tags + remote.tags).distinct()
            if (tags.size == own.tags.size) null else own.copy(tags = tags)
        }
        // Rows for one receive address would replace each other in Core, so they go in as one row with every tag.
        return rows.groupBy {
            if (it.sharesAddressKey) "${it.walletId}:address:${it.address}" else "${it.walletId}:${it.paymentId}"
        }
            .map { (_, group) ->
                val into = group.first()
                group.filter { it.paymentId != into.paymentId }.forEach { folded[it.rowId] = into.rowId }
                into.copy(tags = group.flatMap { it.tags }.distinct())
            }
    }

    /**
     * Fill in wallet ids missing from a backup envelope's `tagMetadata` slice, letting Core migrate its own
     * model JSON before the app decodes it.
     */
    suspend fun migrateBackupPreActivityMetadataJson(json: String): Result<String> = withContext(ioDispatcher) {
        return@withContext runSuspendCatching {
            coreService.activity.migrateBackupPreActivityMetadataJson(json)
        }
    }

    suspend fun addPreActivityMetadata(metadata: PreActivityMetadata): Result<Unit> = withContext(ioDispatcher) {
        return@withContext runCatching {
            coreService.activity.addPreActivityMetadata(metadata)
            notifyChanged()
        }.onFailure { e ->
            Logger.error("addPreActivityMetadata error", e, context = TAG)
        }
    }

    /** Fails and writes nothing when [isCurrent] says no, see [writeIfCurrent]. */
    suspend fun addPreActivityMetadata(metadata: PreActivityMetadata, isCurrent: () -> Boolean): Result<Unit> =
        writeIfCurrent(isCurrent) { coreService.activity.addPreActivityMetadata(metadata) }

    /** Fails and writes nothing when [isCurrent] says no, see [writeIfCurrent]. */
    suspend fun addPreActivityMetadataTags(
        paymentId: String,
        tags: List<String>,
        isCurrent: () -> Boolean,
    ): Result<Unit> = writeIfCurrent(isCurrent) { coreService.activity.addPreActivityMetadataTags(paymentId, tags) }

    /** Asks on the queue of the write, where the wipe of the core data runs too, so none comes in between. */
    private suspend fun writeIfCurrent(isCurrent: () -> Boolean, write: suspend () -> Unit): Result<Unit> =
        withContext(ioDispatcher) {
            runSuspendCatching {
                ServiceQueue.CORE.background {
                    if (!isCurrent()) throw AppError("The wallet of this receive request is gone")
                    write()
                }
                notifyChanged()
            }.onFailure { Logger.error("Failed to save the tags of a receive request", it, context = TAG) }
        }

    suspend fun addPreActivityMetadataTags(
        paymentId: String,
        tags: List<String>,
    ): Result<Unit> = withContext(ioDispatcher) {
        return@withContext runCatching {
            coreService.activity.addPreActivityMetadataTags(paymentId, tags)
            notifyChanged()
            Logger.debug("Added tags to pre-activity metadata: paymentId=$paymentId, tags=$tags", context = TAG)
        }.onFailure { e ->
            Logger.error("addPreActivityMetadataTags error", e, context = TAG)
        }
    }

    suspend fun removePreActivityMetadataTags(
        paymentId: String,
        tags: List<String>,
    ): Result<Unit> = withContext(ioDispatcher) {
        return@withContext runCatching {
            coreService.activity.removePreActivityMetadataTags(paymentId, tags)
            notifyChanged()
            Logger.debug("Removed tags from pre-activity metadata: paymentId=$paymentId, tags=$tags", context = TAG)
        }.onFailure { e ->
            Logger.error("removePreActivityMetadataTags error", e, context = TAG)
        }
    }

    suspend fun resetPreActivityMetadataTags(paymentId: String): Result<Unit> = withContext(ioDispatcher) {
        return@withContext runCatching {
            coreService.activity.resetPreActivityMetadataTags(paymentId)
            notifyChanged()
            Logger.debug("Reset tags for pre-activity metadata: paymentId=$paymentId", context = TAG)
        }.onFailure { e ->
            Logger.error("resetPreActivityMetadataTags error", e, context = TAG)
        }
    }

    suspend fun getPreActivityMetadata(
        searchKey: String,
        searchByAddress: Boolean = false,
    ): Result<PreActivityMetadata?> = withContext(ioDispatcher) {
        return@withContext runCatching {
            coreService.activity.getPreActivityMetadata(searchKey, searchByAddress)
        }.onFailure { e ->
            Logger.error(
                "getPreActivityMetadata error, searchByAddress: $searchByAddress",
                e,
                context = TAG
            )
        }
    }

    /**
     * Moves a wallet's tag metadata to another wallet id, such as data kept under a wallet's older id. Returns whether
     * tags went onto activities, which the activity list then has to show.
     */
    suspend fun moveWalletMetadata(fromWalletId: String, toWalletId: String): Result<Boolean> =
        withContext(ioDispatcher) {
            runSuspendCatching {
                val moved = coreService.activity.movePreActivityMetadata(fromWalletId, toWalletId)
                if (moved.rowsChanged) notifyChanged()
                moved.tagsApplied
            }.onFailure { e ->
                Logger.error("moveWalletMetadata error", e, context = TAG)
            }
        }

    suspend fun deletePreActivityMetadata(paymentId: String): Result<Unit> = withContext(ioDispatcher) {
        return@withContext runCatching {
            coreService.activity.deletePreActivityMetadata(paymentId)
            notifyChanged()
            Logger.debug("Deleted pre-activity metadata: paymentId=$paymentId", context = TAG)
        }.onFailure { e ->
            Logger.error("deletePreActivityMetadata error", e, context = TAG)
        }
    }

    suspend fun savePreActivityMetadata(
        id: String,
        paymentHash: String? = null,
        txId: String? = null,
        address: String,
        isReceive: Boolean,
        tags: List<String>,
        feeRate: ULong? = null,
        isTransfer: Boolean = false,
        channelId: String? = null,
        walletId: String = WalletScope.default,
    ): Result<Unit> = withContext(ioDispatcher) {
        return@withContext runCatching {
            require(tags.isNotEmpty() || isTransfer)

            val preActivityMetadata = PreActivityMetadata(
                walletId = walletId,
                paymentId = id,
                createdAt = nowTimestamp().toEpochMilli().toULong(),
                tags = tags,
                paymentHash = paymentHash,
                txId = txId,
                address = address,
                isReceive = isReceive,
                feeRate = feeRate ?: 0u,
                isTransfer = isTransfer,
                channelId = channelId ?: "",
            )
            coreService.activity.upsertPreActivityMetadata(listOf(preActivityMetadata))
            notifyChanged()
            Logger.debug("Pre-activity metadata saved: $preActivityMetadata", context = TAG)
        }.onFailure { e ->
            Logger.error("savePreActivityMetadata error", e, context = TAG)
        }
    }

    private companion object {
        const val TAG = "PreActivityMetadataRepo"
    }
}

/**
 * Only main-wallet receive rows share a key by address: the device holding a hardware wallet's activities sends a row
 * for each of them, so joining two hardware rows would only put one payment's tags on another.
 */
private val PreActivityMetadata.sharesAddressKey: Boolean
    get() = walletId == WalletScope.default && isReceive && !address.isNullOrEmpty()

/**
 * Core puts a pending row's tags onto its payment as they are, so blank tags go before a stored row is kept or applied.
 */
fun List<PreActivityMetadata>.withoutBlankTags(): List<PreActivityMetadata> =
    map { row -> row.copy(tags = row.tags.filter { it.isNotBlank() }) }

private val PreActivityMetadata.rowId: String
    get() = "$walletId/$paymentId"
