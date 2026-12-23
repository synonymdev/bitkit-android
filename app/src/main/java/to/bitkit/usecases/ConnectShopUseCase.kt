package to.bitkit.usecases

import com.synonym.bitkitcore.PubkyCompanionClaimException
import com.synonym.paykit.AppApprovalOutcome
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.fromHex
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PreparedWatchOnlyAccountClaim
import to.bitkit.models.PubkyAuthClaim
import to.bitkit.models.PubkyAuthRequest
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyAuthShop
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.models.WatchOnlyAccountShop
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WatchOnlyAccountAuthorizationStartError
import to.bitkit.repositories.WatchOnlyAccountRepo
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.PaykitShopAnswer
import to.bitkit.services.paykit.PaykitShopMessage
import to.bitkit.services.paykit.PaykitSigningWallet
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/** What the seller chose to share with the shop they connect. */
data class ShopChoice(
    val accountName: String,
    /** An active account to share again; null for a new one. */
    val accountId: String? = null,
    /** The address the seller saw as available when they agreed to share it; null shares none. */
    val usdtAddress: String? = null,
    /** The pubky the seller saw, the only one the shop joins; null when they saw none. */
    val seller: String? = null,
    /** False when the seller wasn't asked because the shop may have an answer already, so only that is sent again. */
    val isAsked: Boolean = true,
)

/** The answer a shop's link had is gone, and the seller wasn't asked what to share instead. */
class ShopAnswerGoneError : AppError()

/**
 * Connects the shop whose sign-in link the seller accepted: shares the account the shop watches and, if the seller
 * agreed, their USDT address, and only then approves the shop, once.
 */
@Singleton
class ConnectShopUseCase @Inject constructor(
    private val paykitAppsRepo: PaykitAppsRepo,
    private val pubkyService: PubkyService,
    private val walletService: PaykitWalletService,
    private val watchOnlyAccountRepo: WatchOnlyAccountRepo,
    private val usdtRepo: UsdtRepo,
    private val usdtPreferences: UsdtPreferencesRepo,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "ConnectShopUseCase"
    }

    /**
     * What the shop of [request] may already have for its link from the open wallet, or null. A retry sends the same
     * bytes again, so nothing in it can be chosen anew.
     */
    suspend fun answerTo(request: PubkyAuthRequest): PaykitShopAnswer? {
        val key = PaykitShopAnswer.Key(
            requestHash = request.shop?.requestHash ?: return null,
            claim = request.bitkitClaim ?: return null,
        )
        return runSuspendCatching { walletService.signingWallet().answerTo(key) }
            .onFailure { if (it !is PaykitWalletClosedError) Logger.error("Failed to read an answer", it, context = TAG) }
            .getOrNull()
    }

    // An answer whose account is gone was another Bitcoin wallet's.
    private suspend fun PaykitSigningWallet.answerTo(key: PaykitShopAnswer.Key) = shopAnswers[key]?.takeIf { answer ->
        watchOnlyAccountRepo.currentWalletAccounts.first().any { it.id == answer.accountId }
    }

    suspend operator fun invoke(request: PubkyAuthRequest, choice: ShopChoice): Result<AppApprovalOutcome> =
        runSuspendCatching {
            val shop = checkNotNull(request.shop) { "Not a shop's link" }
            val wallet = paykitAppsRepo.open(request.rawUrl, choice.seller).getOrThrow()
            request.bitkitClaim?.let { share(request, it, shop, wallet, choice) }
            paykitAppsRepo.approve(request.rawUrl, shop, wallet).getOrThrow()
        }

    // Everything here happens in [wallet], in which the seller approves the shop. Once it closed, as at a sign-out or a
    // wipe, nothing is set up, signed or sent any more, not even an answer made before.
    private suspend fun share(
        request: PubkyAuthRequest,
        claim: PubkyAuthClaim,
        shop: PubkyAuthShop,
        wallet: PaykitSigningWallet,
        choice: ShopChoice,
    ) = withContext(ioDispatcher) {
        val key = PaykitShopAnswer.Key(shop.requestHash, claim)
        val made = wallet.answerTo(key)
        if (made == null) {
            wallet.shopAnswers.remove(key)
            if (!choice.isAsked) throw ShopAnswerGoneError()
        }
        val usdtAddress = if (made == null && claim.sharesUsdt) approvedUsdtAddress(choice) else null
        val owner = checkNotNull(WatchOnlyAccountShop.of(shop.appId, wallet.publicKey)) { "Unreadable pubky" }
        val prepared = wallet.run {
            made?.let { watchOnlyAccountRepo.prepareClaimAgain(it.accountId) }
                ?: watchOnlyAccountRepo.prepareUnsignedClaim(
                    authUrl = request.rawUrl,
                    name = choice.accountName,
                    shop = owner,
                    reuseAccountId = choice.accountId,
                )
        }
        val account = prepared.account
        val isNew = account.setupState != WatchOnlyAccountSetupState.Active
        var isAuthorizing = account.setupState == WatchOnlyAccountSetupState.Authorizing
        // The shop can use the account as soon as it has it, so the account is tracked before it is sent. When this is
        // canceled, it leaves the same as when it fails.
        runCatching {
            wallet.run {
                if (isNew) {
                    isAuthorizing = watchOnlyAccountRepo.beginAuthorization(account.id)
                } else {
                    watchOnlyAccountRepo.trackReusedAccount(account.id)
                }
                // With USDT off now, an answer that names the address is made again without it.
                val answer = made?.takeIf { it.isDelivered || !it.sharesUsdt || usdtPreferences.enabled.first() }
                    ?: answer(shop, wallet, prepared, usdtAddress)
                watchOnlyAccountRepo.shareWith(owner, account.id) {
                    if (!answer.isDelivered) {
                        wallet.run { send(request.rawUrl, wallet, key, answer, earlier = made) }
                    }
                }
            }
        }.onFailure {
            if (it is WatchOnlyAccountAuthorizationStartError) isAuthorizing = it.preserveAuthorizingState
            // While an answer is kept the shop may have the account, so that stays tracked.
            if (isNew) cancelSetup(account.id, isAuthorizing || wallet.shopAnswers.containsKey(key))
        }.getOrThrow()
    }

    private suspend fun approvedUsdtAddress(choice: ShopChoice): String? {
        val approved = choice.usdtAddress?.takeIf { usdtPreferences.enabled.first() } ?: return null
        if (usdtRepo.paymentEndpoint().getOrThrow().value != approved) throw PubkyAuthRequestError.InvalidPaymentDetails
        return approved
    }

    private suspend fun answer(
        shop: PubkyAuthShop,
        wallet: PaykitSigningWallet,
        prepared: PreparedWatchOnlyAccountClaim,
        usdtAddress: String?,
    ): PaykitShopAnswer {
        val sharedAddress = usdtAddress?.takeIf { usdtPreferences.enabled.first() }?.removePrefix("0x")?.fromHex()
        if (sharedAddress != null && sharedAddress.size != PaykitShopMessage.USDT_ADDRESS_LENGTH) {
            throw PubkyAuthRequestError.InvalidPaymentDetails
        }
        return PaykitShopAnswer(
            accountId = prepared.account.id,
            sharesUsdt = sharedAddress != null,
            message = PaykitShopMessage.create(
                requestHash = shop.requestHash.fromHex(),
                seller = checkNotNull(PubkyPublicKeyFormat.toBytes(wallet.publicKey)) { "Unreadable pubky" },
                account = prepared.payload,
                usdtAddress = sharedAddress,
                sign = wallet::signStatement,
            ),
        )
    }

    private suspend fun send(
        authUrl: String,
        wallet: PaykitSigningWallet,
        key: PaykitShopAnswer.Key,
        answer: PaykitShopAnswer,
        earlier: PaykitShopAnswer?,
    ) {
        wallet.shopAnswers[key] = answer
        runSuspendCatching { pubkyService.deliverCompanionMessage(authUrl, key.claim.wireValue, answer.message) }
            .onFailure {
                // The shop may have an earlier answer all the same, so that one stays.
                if (it.isBeforeSending()) wallet.shopAnswers.compute(key) { _, _ -> earlier }
            }
            .getOrThrow()
        wallet.shopAnswers[key] = answer.delivered()
    }

    private suspend fun cancelSetup(accountId: String, preserveAuthorizingState: Boolean) =
        runSuspendCatching { watchOnlyAccountRepo.cancelAuthorization(accountId, preserveAuthorizingState) }
            .onFailure { Logger.error("Failed to unload incomplete watch-only account", it, context = TAG) }
}

/** Whether bitkit-core gave up before it sent anything. Every other failure may have come after the shop got it. */
fun Throwable.isBeforeSending() = this is PubkyCompanionClaimException.InvalidAuthUrl ||
    this is PubkyCompanionClaimException.InvalidClaim ||
    this is PubkyCompanionClaimException.EncryptionFailure
