package to.bitkit.repositories

import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.OnchainWalletException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import to.bitkit.data.WatchOnlyAccountAllocationState
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.WatchOnlyAccountXpubSerializer
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PreparedWatchOnlyAccountClaim
import to.bitkit.models.PubkyAuthClaim
import to.bitkit.models.PubkyAuthClaimCodec
import to.bitkit.models.WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX
import to.bitkit.models.WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE
import to.bitkit.models.WATCH_ONLY_ACCOUNT_SERIALIZED_XPUB_LENGTH
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.onchain.OnchainAccount
import to.bitkit.onchain.OnchainWalletNotOpen
import to.bitkit.onchain.OnchainWalletService
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.onchain.redacted
import to.bitkit.onchain.trackedWatchOnlyAccounts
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
import javax.inject.Provider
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
    private val keychain: Keychain,
    private val lifecycleCoordinator: WatchOnlyAccountLifecycleCoordinator,
    private val xpubSerializer: WatchOnlyAccountXpubSerializer,
    private val xpubDeriver: WatchOnlyAccountXpubDeriver,
    private val onchainWallet: OnchainWalletService,
    private val onchainStarter: Provider<OnchainWalletStarter>,
) {
    val accounts: Flow<List<WatchOnlyAccountRecord>> = store.data.map { it.accounts }
    val currentWalletAccounts: Flow<List<WatchOnlyAccountRecord>> = accounts.map { accounts ->
        accounts.filter { it.walletIndex == keychain.currentWalletIndex() }
    }.flowOn(bgDispatcher)
    val currentWalletAccountCount: Flow<Int> = currentWalletAccounts.map { it.size }

    /**
     * Prepares the claim for a Paykit server approval. With [reuseAccountId] the claim shares that active account
     * of the current wallet again instead of reserving a new one; the user picks it when re-approving a server.
     */
    suspend fun prepareUnsignedClaim(
        authUrl: String,
        name: String,
        reuseAccountId: String? = null,
    ): PreparedWatchOnlyAccountClaim =
        withContext(bgDispatcher) {
            lifecycleCoordinator.withLock {
                val walletIndex = keychain.currentWalletIndex()
                val fingerprint = requestFingerprint(authUrl)
                val current = store.load()
                val incomplete = current.incompleteSetup(walletIndex, fingerprint)
                if (reuseAccountId != null && incomplete == null) {
                    val reused = current.firstOrNull {
                        it.id == reuseAccountId &&
                            it.walletIndex == walletIndex &&
                            it.setupState == WatchOnlyAccountSetupState.Active
                    } ?: throw WatchOnlyAccountError.AuthorizationAccountMissing()
                    return@withLock PreparedWatchOnlyAccountClaim(
                        account = reused,
                        payload = WatchOnlyAccountClaimCodec.encode(reused, xpubSerializer::serialize),
                    )
                }
                val normalizedName = normalizeName(name)
                incomplete?.let { existing ->
                    val refreshed = existing.copy(name = normalizedName)
                    if (refreshed != existing) {
                        store.save(current.map { if (it.id == existing.id) refreshed else it })
                    }
                    return@withLock PreparedWatchOnlyAccountClaim(
                        account = refreshed,
                        payload = WatchOnlyAccountClaimCodec.encode(refreshed, xpubSerializer::serialize),
                    )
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
                store.save(current + account)
                PreparedWatchOnlyAccountClaim(
                    account = account,
                    payload = WatchOnlyAccountClaimCodec.encode(account, xpubSerializer::serialize),
                )
            }
        }

    suspend fun markActive(id: String) = withContext(NonCancellable) {
        lifecycleCoordinator.withLock {
            if (store.load().none { it.id == id }) {
                throw WatchOnlyAccountError.AuthorizationAccountMissing()
            }
            store.markActive(id)
        }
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
            preserveAuthorizingState
        }
    }

    suspend fun cancelAuthorization(
        id: String,
        preserveAuthorizingState: Boolean = false,
    ) = withContext(NonCancellable) {
        lifecycleCoordinator.withLock {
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
    suspend fun trackReusedAccount(id: String) = withContext(bgDispatcher + NonCancellable) {
        lifecycleCoordinator.withLock {
            val current = store.load()
            val account = current.firstOrNull {
                it.id == id &&
                    it.walletIndex == keychain.currentWalletIndex() &&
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
     * Applies [enabled] to the open on-chain wallet. While it is closed only the store changes: the next open loads the
     * tracked accounts.
     */
    private suspend fun setAccountTracking(account: WatchOnlyAccountRecord, enabled: Boolean) {
        if (onchainWallet.openWalletIndex == null) {
            Logger.info(
                "Paykit Server account '${account.accountIndex}' tracking stored without the on-chain wallet; " +
                    "it loads when the wallet opens",
                context = TAG,
            )
            return
        }
        val onchainAccount = account.toOnchainAccount()
        val isLoaded = onchainAccount in onchainWallet.accounts()
        when {
            enabled && !isLoaded -> load(onchainAccount, account)
            !enabled && isLoaded -> onchainWallet.removeAccount(onchainAccount)
        }
    }

    // The server hands these addresses out, so they count as given from the start
    private suspend fun load(account: OnchainAccount, record: WatchOnlyAccountRecord) {
        val preRevealed = WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt()
        runSuspendCatching { onchainWallet.addAccount(account, record.xpub, revealToIndex = preRevealed) }.onFailure {
            // It can be loaded although its addresses were not revealed
            runSuspendCatching { if (account in onchainWallet.accounts()) onchainWallet.removeAccount(account) }
                .onFailure { e -> Logger.warn("Failed to unload an account: ${redacted(e)}", context = TAG) }
            throw it
        }
        onchainStarter.get().scanSoon()
    }

    private fun WatchOnlyAccountRecord.toOnchainAccount(): OnchainAccount {
        if (addressType != WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE) {
            throw WatchOnlyAccountError.InvalidExtendedPublicKey()
        }
        return OnchainAccount(AddressType.P2WPKH, accountIndex.toUInt())
    }

    /**
     * Loads the accounts the open on-chain wallet lacks and unloads the ones the store no longer wants, such as those a
     * restore replaced. One that fails does not keep the others from loading. Throws when one can be tried again.
     */
    suspend fun reconcileWithWallet() = withContext(bgDispatcher) {
        lifecycleCoordinator.withLock {
            val walletIndex = onchainWallet.openWalletIndex ?: throw OnchainWalletNotOpen()
            val state = store.loadReconciliationState()
            val desired = trackedWatchOnlyAccounts(state.accounts, walletIndex)
            val pendingRemoval = state.accountsPendingRemoval.filter { it.walletIndex == walletIndex }
            val managed = (state.accounts.filter { it.walletIndex == walletIndex } + pendingRemoval)
                .filter { it.addressType == WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE }
                .map { it.toOnchainAccount() }
            val loaded = onchainWallet.accounts()
            loaded.filter { it in managed && it !in desired }.forEach { onchainWallet.removeAccount(it) }
            if (pendingRemoval.isNotEmpty()) store.completeReconciliation(walletIndex)
            desired.filterKeys { it !in loaded }.mapNotNull { (account, record) ->
                runSuspendCatching { load(account, record) }.onFailure {
                    Logger.error(
                        "Failed to load Paykit Server account '${record.accountIndex}': ${redacted(it)}",
                        context = TAG,
                    )
                }.exceptionOrNull()
            }.firstOrNull { it !is OnchainWalletException.AccountXpubMismatch }?.let { throw it }
        }
    }

    /** Whether [reconcileWithWallet] has something to do for the open wallet. */
    suspend fun needsReconciliation(): Boolean = withContext(bgDispatcher) {
        val walletIndex = onchainWallet.openWalletIndex ?: return@withContext false
        val state = store.loadReconciliationState()
        val loaded = onchainWallet.accounts()
        state.accountsPendingRemoval.any { it.walletIndex == walletIndex } ||
            trackedWatchOnlyAccounts(state.accounts, walletIndex).keys.any { it !in loaded }
    }

    private suspend fun updateAccount(id: String, transform: (WatchOnlyAccountRecord) -> WatchOnlyAccountRecord) {
        lifecycleCoordinator.withLock {
            store.update { accounts -> accounts.map { if (it.id == id) transform(it) else it } }
        }
    }

    /** Whether this request already has an account whose setup has not finished; approving it resumes that account. */
    suspend fun hasIncompleteSetup(authUrl: String): Boolean = withContext(bgDispatcher) {
        store.load().incompleteSetup(keychain.currentWalletIndex(), requestFingerprint(authUrl)) != null
    }

    private fun List<WatchOnlyAccountRecord>.incompleteSetup(walletIndex: Int, fingerprint: String) = firstOrNull {
        it.walletIndex == walletIndex &&
            it.requestFingerprint == fingerprint &&
            it.setupState != WatchOnlyAccountSetupState.Active
    }

    private fun normalizeName(name: String): String {
        val normalized = name.trim()
        if (normalized.isEmpty() || normalized.length > MAX_NAME_LENGTH) {
            throw WatchOnlyAccountError.InvalidAccountName()
        }
        return normalized
    }

    private fun requestFingerprint(authUrl: String): String {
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
    const val PAYLOAD_LENGTH = PubkyAuthClaimCodec.WATCH_ONLY_PAYLOAD_LENGTH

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
