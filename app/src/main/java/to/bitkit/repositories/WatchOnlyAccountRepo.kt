package to.bitkit.repositories

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.lightningdevkit.ldknode.AddressType
import to.bitkit.async.ServiceQueue
import to.bitkit.data.WatchOnlyAccountAllocationState
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.WatchOnlyAccountXpubSerializer
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PreparedWatchOnlyAccountClaim
import to.bitkit.models.PubkyAuthClaim
import to.bitkit.models.WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX
import to.bitkit.models.WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE
import to.bitkit.models.WATCH_ONLY_ACCOUNT_SERIALIZED_XPUB_LENGTH
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.models.WatchOnlyAccountShop
import to.bitkit.services.LightningService
import to.bitkit.services.WatchOnlyAccountLifecycleCoordinator
import to.bitkit.services.WatchOnlyAccountXpubDeriver
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.ExperimentalTime

sealed class WatchOnlyAccountError : AppError() {
    class AuthorizationAccountMissing : WatchOnlyAccountError()
    class InvalidAccountName : WatchOnlyAccountError()
    class InvalidExtendedPublicKey : WatchOnlyAccountError()
}

class WatchOnlyAccountAuthorizationStartError(
    val preserveAuthorizingState: Boolean,
    cause: Throwable,
) : AppError(cause.message, cause.cause ?: cause)

@Singleton
@OptIn(ExperimentalTime::class)
class WatchOnlyAccountRepo @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val store: WatchOnlyAccountStore,
    private val lightningService: LightningService,
    private val lifecycleCoordinator: WatchOnlyAccountLifecycleCoordinator,
    private val xpubSerializer: WatchOnlyAccountXpubSerializer,
    private val xpubDeriver: WatchOnlyAccountXpubDeriver,
) {
    val accounts: Flow<List<WatchOnlyAccountRecord>> = store.data.map { it.accounts }
    val currentWalletAccounts: Flow<List<WatchOnlyAccountRecord>> = accounts.map { accounts ->
        accounts.filter { it.walletIndex == lightningService.currentWalletIndex }
    }
    val currentWalletAccountCount: Flow<Int> = currentWalletAccounts.map { it.size }

    // The account being shared with a shop for the first time, while the approval that goes with it hasn't ended yet.
    @Volatile
    private var runningSetupId: String? = null

    /**
     * Prepares the claim for the approval of [shop], which [shareWith] saves with the account. An unfinished setup for
     * the link goes on first, or one whose account the shop may have. With [reuseAccountId] the claim shares that
     * active account of the current wallet again instead of reserving a new one; the user picks it when re-approving a
     * server.
     */
    suspend fun prepareUnsignedClaim(
        authUrl: String,
        name: String,
        shop: WatchOnlyAccountShop,
        reuseAccountId: String? = null,
    ): PreparedWatchOnlyAccountClaim =
        withContext(bgDispatcher) {
            lifecycleCoordinator.withLock {
                val walletIndex = lightningService.currentWalletIndex
                val fingerprint = requestFingerprint(authUrl)
                val current = store.load()
                val incomplete = current.incompleteSetup(walletIndex, fingerprint, shop)
                if (reuseAccountId != null && incomplete == null) {
                    val reused = current.firstOrNull {
                        it.id == reuseAccountId &&
                            it.walletIndex == walletIndex &&
                            it.setupState == WatchOnlyAccountSetupState.Active
                    } ?: throw WatchOnlyAccountError.AuthorizationAccountMissing()
                    return@withLock prepareClaim(current, reused)
                }
                val normalizedName = normalizeName(name)
                incomplete?.let {
                    return@withLock prepareClaim(current, it.copy(name = normalizedName))
                }

                val accountIndex = store.reserveAccountIndex(walletIndex, fingerprint)
                val xpub = exportAccountXpub(accountIndex)
                val account = WatchOnlyAccountRecord(
                    id = UUID.randomUUID().toString(),
                    walletIndex = walletIndex,
                    accountIndex = accountIndex,
                    addressType = WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE,
                    xpub = xpub,
                    requestFingerprint = fingerprint,
                    createdAt = nowMillis(),
                    name = normalizedName,
                    isTrackingEnabled = false,
                    setupState = WatchOnlyAccountSetupState.PendingDelivery,
                )
                prepareClaim(current, account)
            }
        }

    /**
     * Prepares the claim of an account that a shop may already have, whatever became of its setup. Fails when the
     * account is no longer in this wallet, as no other can take its place.
     */
    suspend fun prepareClaimAgain(id: String): PreparedWatchOnlyAccountClaim = withContext(bgDispatcher) {
        lifecycleCoordinator.withLock {
            val walletIndex = lightningService.currentWalletIndex
            val current = store.load()
            val account = current.firstOrNull { it.id == id && it.walletIndex == walletIndex }
                ?: throw WatchOnlyAccountError.AuthorizationAccountMissing()
            prepareClaim(current, account)
        }
    }

    private suspend fun prepareClaim(
        current: List<WatchOnlyAccountRecord>,
        account: WatchOnlyAccountRecord,
    ): PreparedWatchOnlyAccountClaim {
        val updated = if (current.none { it.id == account.id }) {
            current + account
        } else {
            current.map { if (it.id == account.id) account else it }
        }
        if (updated != current) store.save(updated)
        return PreparedWatchOnlyAccountClaim(
            account = account,
            payload = WatchOnlyAccountClaimCodec.encode(account, xpubSerializer::serialize),
        )
    }

    /**
     * Saves [shop] with the account [id], so that the shop's next link finds it, and then sends the account with
     * [share]. No other account of the wallet keeps the shop. If [share] fails, the accounts get their earlier shops
     * back. Only an account whose setup hasn't finished keeps the new one: its shop may have it, and goes on with it.
     */
    suspend fun shareWith(shop: WatchOnlyAccountShop, id: String, share: suspend () -> Unit) {
        val earlier = lifecycleCoordinator.withLock {
            val walletIndex = lightningService.currentWalletIndex
            val changed = store.load()
                .filter { it.walletIndex == walletIndex && (it.id == id || it.shop == shop) }
            if (changed.none { it.id == id }) throw WatchOnlyAccountError.AuthorizationAccountMissing()
            saveShops(changed.associate { account -> account.id to shop.takeIf { account.id == id } })
            changed
        }
        var isShared = false
        try {
            share()
            isShared = true
            store.markDelivered(id)
        } finally {
            if (!isShared) {
                restoreShops(earlier.filter { it.id != id || it.setupState == WatchOnlyAccountSetupState.Active })
            }
        }
    }

    // Also when the sharing was canceled. The failure of the sharing is the one to tell.
    private suspend fun restoreShops(accounts: List<WatchOnlyAccountRecord>) = withContext(NonCancellable) {
        runSuspendCatching {
            lifecycleCoordinator.withLock { saveShops(accounts.associate { it.id to it.shop }) }
        }.onFailure { Logger.error("Failed to restore the shops of the accounts", it, context = TAG) }
    }

    private suspend fun saveShops(shops: Map<String, WatchOnlyAccountShop?>) = store.update { accounts ->
        accounts.map { account ->
            if (account.id !in shops) return@map account
            val shop = shops[account.id]
            account.copy(appId = shop?.appId, sellerPubky = shop?.sellerPubky)
        }
    }

    /**
     * Finishes the setup of the account that [shop] got from this wallet, once the shop has joined. An account whose
     * message may not have arrived isn't the one it joined with. An earlier approval of the shop can end during a newer
     * setup, so an account that is shared for the first time is left alone until [endSetup].
     */
    suspend fun finishSetup(shop: WatchOnlyAccountShop) = finishSetups(shop) { true }

    /**
     * As [finishSetup], once [shop] has joined by an earlier link than [waitingLinks], each a [requestFingerprint]. An
     * account that was set up for one of them waits for its own approval.
     */
    suspend fun finishEarlierSetup(shop: WatchOnlyAccountShop, waitingLinks: Set<String>) =
        finishSetups(shop) { it.requestFingerprint !in waitingLinks }

    private suspend fun finishSetups(
        shop: WatchOnlyAccountShop,
        isShared: (WatchOnlyAccountRecord) -> Boolean,
    ) = withContext(NonCancellable) {
        lifecycleCoordinator.withLock {
            val walletIndex = lightningService.currentWalletIndex
            val current = store.data.first()
            current.accounts
                .filter { it.walletIndex == walletIndex && it.shop == shop && it.id != runningSetupId }
                .filter { it.setupState == WatchOnlyAccountSetupState.Authorizing && isShared(it) }
                .filter { it.id in current.deliveredAccountIds }
                .forEach { store.markActive(it.id) }
        }
    }

    /** The approval which the setup begun by [beginAuthorization] belongs to has ended, one way or another. */
    fun endSetup() {
        runningSetupId = null
    }

    suspend fun beginAuthorization(id: String) = withContext(NonCancellable) {
        lifecycleCoordinator.withLock {
            val account = store.load().firstOrNull {
                it.id == id && it.setupState != WatchOnlyAccountSetupState.Active
            } ?: throw WatchOnlyAccountError.AuthorizationAccountMissing()
            val preserveAuthorizingState = account.setupState == WatchOnlyAccountSetupState.Authorizing
            runSuspendCatching {
                setAccountTracking(account, enabled = true)
                val updateResult = runSuspendCatching {
                    store.update { accounts ->
                        accounts.map {
                            if (it.id == id) {
                                it.copy(
                                    isTrackingEnabled = true,
                                    setupState = WatchOnlyAccountSetupState.Authorizing,
                                )
                            } else {
                                it
                            }
                        }
                    }
                }
                updateResult.onFailure {
                    runSuspendCatching { setAccountTracking(account, enabled = account.isTrackingEnabled) }
                }
                updateResult.getOrThrow()
            }.getOrElse {
                throw WatchOnlyAccountAuthorizationStartError(preserveAuthorizingState, it)
            }
            // An account that was shared before belongs to that approval as well, and nothing would finish it later.
            runningSetupId = id.takeUnless { preserveAuthorizingState }
            preserveAuthorizingState
        }
    }

    suspend fun cancelAuthorization(
        id: String,
        preserveAuthorizingState: Boolean = false,
    ) = withContext(NonCancellable) {
        lifecycleCoordinator.withLock {
            if (runningSetupId == id) endSetup()
            val current = store.load()
            val account = current.firstOrNull {
                it.id == id && it.setupState != WatchOnlyAccountSetupState.Active
            } ?: return@withLock
            val shouldPreserveAuthorizingState = preserveAuthorizingState &&
                account.setupState == WatchOnlyAccountSetupState.Authorizing
            setAccountTracking(account, enabled = shouldPreserveAuthorizingState)
            val saveResult = runSuspendCatching {
                store.save(
                    current.map {
                        if (it.id == id) {
                            it.copy(
                                isTrackingEnabled = shouldPreserveAuthorizingState,
                                setupState = if (shouldPreserveAuthorizingState) {
                                    WatchOnlyAccountSetupState.Authorizing
                                } else {
                                    WatchOnlyAccountSetupState.PendingDelivery
                                },
                            )
                        } else {
                            it
                        }
                    },
                )
            }
            saveResult.onFailure {
                runSuspendCatching {
                    setAccountTracking(account, enabled = account.isTrackingEnabled)
                }
            }
            saveResult.getOrThrow()
        }
    }

    suspend fun rename(id: String, name: String) {
        val normalizedName = normalizeName(name)
        updateAccount(id) { it.copy(name = normalizedName) }
    }

    suspend fun setTrackingEnabled(id: String, enabled: Boolean) = withContext(NonCancellable) {
        lifecycleCoordinator.withLock {
            val current = store.load()
            val account = current.firstOrNull { it.id == id } ?: return@withLock
            if (account.setupState != WatchOnlyAccountSetupState.Active) return@withLock
            if (account.isTrackingEnabled == enabled) return@withLock
            saveTracking(current, account, enabled)
        }
    }

    /** Tracks a reused account before its claim is sent, failing when it is no longer active on this wallet. */
    suspend fun trackReusedAccount(id: String) = withContext(NonCancellable) {
        lifecycleCoordinator.withLock {
            val current = store.load()
            val account = current.firstOrNull {
                it.id == id &&
                    it.walletIndex == lightningService.currentWalletIndex &&
                    it.setupState == WatchOnlyAccountSetupState.Active
            } ?: throw WatchOnlyAccountError.AuthorizationAccountMissing()
            // The store can say tracked while the node lost the account, so the node is always asked to track it.
            if (account.isTrackingEnabled) {
                setAccountTracking(account, enabled = true)
            } else {
                saveTracking(current, account, enabled = true)
            }
        }
    }

    private suspend fun saveTracking(
        current: List<WatchOnlyAccountRecord>,
        account: WatchOnlyAccountRecord,
        enabled: Boolean,
    ) {
        setAccountTracking(account, enabled)
        val saveResult = runSuspendCatching {
            store.save(current.map { if (it.id == account.id) it.copy(isTrackingEnabled = enabled) else it })
        }
        saveResult.onFailure {
            runSuspendCatching { setAccountTracking(account, enabled = !enabled) }
        }
        saveResult.getOrThrow()
    }

    suspend fun restore(
        accounts: List<WatchOnlyAccountRecord>?,
        allocationState: WatchOnlyAccountAllocationState? = null,
    ) {
        lifecycleCoordinator.withLock {
            store.restore(accounts.orEmpty(), allocationState)
        }
    }

    suspend fun clear() {
        lifecycleCoordinator.withLock {
            store.clear()
        }
    }

    private suspend fun exportAccountXpub(accountIndex: Int): String = xpubDeriver.derive(accountIndex)

    /**
     * Applies [enabled] to the running node. Without a node (stopped, or being rebuilt after the app returned to the
     * foreground) only the store changes: [WatchOnlyAccountsWorker] loads the tracked accounts after the next start.
     *
     * The node is checked before queueing because a rebuild holds the LDK queue for the whole build while the node is
     * still null; checking only inside the queue would make the approval wait for the build.
     */
    private suspend fun setAccountTracking(
        account: WatchOnlyAccountRecord,
        enabled: Boolean,
    ) {
        if (lightningService.node == null) return logTrackingWithoutNode(account)
        applyAccountTracking(account, enabled)
    }

    // Journeys read this line to prove an approval finished before the node was built.
    private fun logTrackingWithoutNode(account: WatchOnlyAccountRecord) = Logger.info(
        "Paykit Server account ${account.accountIndex} tracking stored without a node; it loads when the node starts",
        context = TAG,
    )

    private suspend fun applyAccountTracking(
        account: WatchOnlyAccountRecord,
        enabled: Boolean,
    ) = ServiceQueue.LDK.background {
        val node = lightningService.node ?: return@background logTrackingWithoutNode(account)
        val addressType = when (account.addressType) {
            WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE -> AddressType.NATIVE_SEGWIT
            else -> throw WatchOnlyAccountError.InvalidExtendedPublicKey()
        }
        val accountIndex = account.accountIndex.toUInt()
        val isTracked = node.listOnchainWalletAccounts().any {
            it.addressType == addressType && it.accountIndex == accountIndex
        }

        when {
            enabled -> {
                val wasAdded = !isTracked
                if (wasAdded) {
                    node.addOnchainWalletAccount(addressType, accountIndex, account.xpub)
                }
                val trackingResult = runSuspendCatching {
                    node.onchainPayment().revealReceiveAddressesToAccount(
                        addressType,
                        accountIndex,
                        WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt(),
                    )
                }
                trackingResult.onFailure {
                    if (wasAdded) {
                        runSuspendCatching {
                            node.removeOnchainWalletAccount(addressType, accountIndex)
                        }
                    }
                }
                trackingResult.getOrThrow()
            }
            !enabled && isTracked -> node.removeOnchainWalletAccount(addressType, accountIndex)
        }
    }

    private suspend fun updateAccount(id: String, transform: (WatchOnlyAccountRecord) -> WatchOnlyAccountRecord) {
        lifecycleCoordinator.withLock {
            store.update { accounts -> accounts.map { if (it.id == id) transform(it) else it } }
        }
    }

    /**
     * Whether this request already has an account whose setup has not finished, or its [shop] may have such an account;
     * approving it resumes that account.
     */
    suspend fun hasIncompleteSetup(authUrl: String, shop: WatchOnlyAccountShop?): Boolean = withContext(bgDispatcher) {
        store.load().incompleteSetup(lightningService.currentWalletIndex, requestFingerprint(authUrl), shop) != null
    }

    private fun List<WatchOnlyAccountRecord>.incompleteSetup(
        walletIndex: Int,
        fingerprint: String,
        shop: WatchOnlyAccountShop?,
    ): WatchOnlyAccountRecord? {
        val incomplete = filter { it.walletIndex == walletIndex && it.setupState != WatchOnlyAccountSetupState.Active }
        // Two sellers can open the same link, and the account of one never goes to the other.
        return incomplete.firstOrNull { it.requestFingerprint == fingerprint && (it.shop == null || it.shop == shop) }
            ?: shop?.let {
                incomplete.firstOrNull { account ->
                    account.setupState == WatchOnlyAccountSetupState.Authorizing && account.shop == it
                }
            }
    }

    private fun normalizeName(name: String): String {
        val normalized = name.trim()
        if (normalized.isEmpty() || normalized.length > MAX_NAME_LENGTH) {
            throw WatchOnlyAccountError.InvalidAccountName()
        }
        return normalized
    }

    /** Tells the link [authUrl] from others without its secret. An account keeps that of the link it was set up for. */
    fun requestFingerprint(authUrl: String): String {
        val fingerprintSource = runCatching {
            val uri = URI(authUrl)
            val queryValues = uri.rawQuery.orEmpty()
                .split("&")
                .filter(String::isNotEmpty)
                .map { it.split("=", limit = 2) }
                .groupBy(
                    keySelector = { decodeQueryComponent(it.first()) },
                    valueTransform = { decodeQueryComponent(it.getOrElse(1) { "" }) },
                )
            val relay = queryValues.singleValue("relay")
            val secret = queryValues.singleValue("secret")
            val capabilities = queryValues.singleValue("caps")
            val claim = queryValues.singleValue(PubkyAuthClaim.QUERY_PARAMETER)
            listOf(
                requireNotNull(uri.scheme).lowercase(),
                requireNotNull(uri.host).lowercase(),
                uri.path.orEmpty(),
                relay,
                secret,
                capabilities,
                claim,
            ).joinToString("\u0000")
        }.getOrDefault(authUrl)
        return sha256(fingerprintSource.encodeToByteArray()).toBase64()
    }

    companion object {
        private const val TAG = "WatchOnlyAccountRepo"
        private const val MAX_NAME_LENGTH = 64
    }
}

private fun Map<String, List<String>>.singleValue(name: String): String {
    val values = getValue(name)
    return values.single().also { require(it.isNotEmpty()) }
}

private fun decodeQueryComponent(value: String): String =
    URLDecoder.decode(value, StandardCharsets.UTF_8.name())

object WatchOnlyAccountClaimCodec {
    const val VERSION: Byte = 1
    const val NATIVE_SEGWIT_ADDRESS_TYPE: Byte = 0
    const val SERIALIZED_XPUB_LENGTH = WATCH_ONLY_ACCOUNT_SERIALIZED_XPUB_LENGTH

    /** Size of the versioned account metadata and serialized extended public key. */
    const val PAYLOAD_LENGTH = 84

    fun encode(
        account: WatchOnlyAccountRecord,
        serializeXpub: (String) -> ByteArray,
    ): ByteArray {
        val rawXpub = if (account.addressType == WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE) {
            runCatching { serializeXpub(account.xpub) }.getOrNull()
        } else {
            null
        }
        if (rawXpub?.size != SERIALIZED_XPUB_LENGTH) throw WatchOnlyAccountError.InvalidExtendedPublicKey()

        return ByteBuffer.allocate(PAYLOAD_LENGTH)
            .put(VERSION)
            .putInt(account.accountIndex)
            .put(NATIVE_SEGWIT_ADDRESS_TYPE)
            .put(rawXpub)
            .array()
    }
}

private fun sha256(value: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(value)
private fun ByteArray.toBase64(): String = Base64.getEncoder().encodeToString(this)
