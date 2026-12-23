package to.bitkit.usecases

import com.synonym.bitkitcore.PubkyCompanionClaimException
import com.synonym.paykit.AppApprovalOutcome
import kotlinx.coroutines.flow.first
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
import to.bitkit.services.paykit.PaykitShopMessage
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.utils.Logger
import java.util.concurrent.ConcurrentHashMap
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
)

/** What a shop's link was answered with. The shop may have it even when sending it failed. */
class ShopAnswer(
    val accountId: String,
    val sharesUsdt: Boolean,
    internal val message: ByteArray,
    internal val isDelivered: Boolean = false,
)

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
) {
    companion object {
        private const val TAG = "ConnectShopUseCase"
    }

    /** The answers since the app started, by the hash of their request and the pubky that gave them. */
    private val answers = ConcurrentHashMap<Pair<String, String?>, ShopAnswer>()

    private fun answerKey(shop: PubkyAuthShop, seller: String?) =
        shop.requestHash to seller?.let(PubkyPublicKeyFormat::normalized)

    /**
     * What [shop] may already have from [seller] for its link, or null. A retry sends the same bytes again, so nothing
     * in it can be chosen anew. An answer whose account is gone was another wallet's.
     */
    suspend fun answerTo(shop: PubkyAuthShop, seller: String?): ShopAnswer? =
        answers[answerKey(shop, seller)]?.takeIf { answer ->
            watchOnlyAccountRepo.currentWalletAccounts.first().any { it.id == answer.accountId }
        }

    suspend operator fun invoke(request: PubkyAuthRequest, choice: ShopChoice): Result<AppApprovalOutcome> =
        runSuspendCatching {
            val shop = checkNotNull(request.shop) { "Not a shop's link" }
            val seller = paykitAppsRepo.open(request.rawUrl, shop, request.clientId, choice.seller).getOrThrow()
            request.bitkitClaim?.let { share(request, it, shop, seller, choice) }
            paykitAppsRepo.approve(request.rawUrl, shop, seller).getOrThrow()
        }

    private suspend fun share(
        request: PubkyAuthRequest,
        claim: PubkyAuthClaim,
        shop: PubkyAuthShop,
        seller: String,
        choice: ShopChoice,
    ) {
        val made = answerTo(shop, seller)
        val key = answerKey(shop, seller)
        val usdtAddress = if (made == null && claim.sharesUsdt) approvedUsdtAddress(choice) else null
        val prepared = watchOnlyAccountRepo.prepareUnsignedClaim(
            authUrl = request.rawUrl,
            name = choice.accountName,
            shop = checkNotNull(WatchOnlyAccountShop.of(shop.appId, seller)) { "Unreadable pubky" },
            reuseAccountId = made?.accountId ?: choice.accountId,
        )
        val account = prepared.account
        val isNew = account.setupState != WatchOnlyAccountSetupState.Active
        var isAuthorizing = account.setupState == WatchOnlyAccountSetupState.Authorizing
        // The shop can use the account as soon as it has it, so the account is tracked before it is sent.
        runSuspendCatching {
            if (isNew) {
                isAuthorizing = watchOnlyAccountRepo.beginAuthorization(account.id)
            } else {
                watchOnlyAccountRepo.trackReusedAccount(account.id)
            }
            if (made?.isDelivered != true) {
                send(request.rawUrl, claim, key, made ?: answer(shop, seller, prepared, usdtAddress))
            }
        }.onFailure {
            if (it is WatchOnlyAccountAuthorizationStartError) isAuthorizing = it.preserveAuthorizingState
            // An account the shop may have stays tracked.
            if (isNew) cancelSetup(account.id, isAuthorizing || answers.containsKey(key))
        }.getOrThrow()
    }

    private suspend fun approvedUsdtAddress(choice: ShopChoice): String? {
        val approved = choice.usdtAddress?.takeIf { usdtPreferences.enabled.first() } ?: return null
        if (usdtRepo.paymentEndpoint().getOrThrow().value != approved) throw PubkyAuthRequestError.InvalidPaymentDetails
        return approved
    }

    private suspend fun answer(
        shop: PubkyAuthShop,
        seller: String,
        prepared: PreparedWatchOnlyAccountClaim,
        usdtAddress: String?,
    ): ShopAnswer {
        val sharedAddress = usdtAddress?.takeIf { usdtPreferences.enabled.first() }?.removePrefix("0x")?.fromHex()
        if (sharedAddress != null && sharedAddress.size != PaykitShopMessage.USDT_ADDRESS_LENGTH) {
            throw PubkyAuthRequestError.InvalidPaymentDetails
        }
        return ShopAnswer(
            accountId = prepared.account.id,
            sharesUsdt = sharedAddress != null,
            message = PaykitShopMessage.create(
                requestHash = shop.requestHash.fromHex(),
                seller = checkNotNull(PubkyPublicKeyFormat.toBytes(seller)) { "Unreadable pubky" },
                account = prepared.payload,
                usdtAddress = sharedAddress,
                sign = { label, fields -> walletService.signStatement(seller, label, fields) },
            ),
        )
    }

    private suspend fun send(authUrl: String, claim: PubkyAuthClaim, key: Pair<String, String?>, answer: ShopAnswer) {
        answers[key] = answer
        runSuspendCatching { pubkyService.deliverCompanionMessage(authUrl, claim.wireValue, answer.message) }
            .onFailure { if (it.isBeforeSending()) answers -= key }
            .getOrThrow()
        answers[key] = ShopAnswer(answer.accountId, answer.sharesUsdt, answer.message, isDelivered = true)
    }

    private suspend fun cancelSetup(accountId: String, preserveAuthorizingState: Boolean) =
        runSuspendCatching { watchOnlyAccountRepo.cancelAuthorization(accountId, preserveAuthorizingState) }
            .onFailure { Logger.error("Failed to unload incomplete watch-only account", it, context = TAG) }
}

/** Whether bitkit-core gave up before it sent anything. Every other failure may have come after the shop got it. */
fun Throwable.isBeforeSending() = this is PubkyCompanionClaimException.InvalidAuthUrl ||
    this is PubkyCompanionClaimException.InvalidClaim ||
    this is PubkyCompanionClaimException.EncryptionFailure
