package to.bitkit.ui.screens.subscriptions

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.AllowanceTerms
import com.synonym.paykit.WalletException
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.data.SettingsStore
import to.bitkit.data.requiresPaymentAuth
import to.bitkit.models.PaykitAllowanceLimits
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.Toast
import to.bitkit.models.USD
import to.bitkit.models.USD_SYMBOL
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.PaykitPaymentRequestTargets
import to.bitkit.repositories.PaykitRequestTargetsRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitActionsUnderWay
import to.bitkit.services.paykit.PaykitActionsUnderWay.Action
import to.bitkit.services.paykit.PaykitActionsUnderWay.Done
import to.bitkit.services.paykit.PaykitActionsUnderWay.Earlier
import to.bitkit.services.paykit.PaykitActionsUnderWay.Subject
import to.bitkit.services.paykit.PaykitAllowance
import to.bitkit.services.paykit.PaykitAllowanceError
import to.bitkit.services.paykit.PaykitAllowancePause
import to.bitkit.services.paykit.PaykitPausedAllowances
import to.bitkit.services.paykit.PaykitRequestSender.Companion.ANSWER_WAIT
import to.bitkit.services.paykit.PaykitWalletAllowances
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.screens.paymentrequests.contactFor
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.sendPaused
import to.bitkit.ui.utils.sendUnconfirmed
import to.bitkit.ui.utils.toastDescription
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import javax.inject.Inject
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

@Suppress("LongParameterList")
@HiltViewModel
class AllowancesViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val walletAllowances: PaykitWalletAllowances,
    private val paykitWalletService: PaykitWalletService,
    private val pubkyRepo: PubkyRepo,
    private val targetsRepo: PaykitRequestTargetsRepo,
    private val currencyRepo: CurrencyRepo,
    private val settingsStore: SettingsStore,
    private val actions: PaykitActionsUnderWay,
    private val clock: Clock,
) : ViewModel() {
    companion object {
        /** How often time-based statuses (not active yet, expired) are re-evaluated while the UI is visible. */
        private val STATUS_REFRESH_INTERVAL = 1.minutes

        /** Keeps the state alive across short configuration changes. */
        private const val STOP_TIMEOUT_MS = 5_000L
    }

    private val failures = MutableStateFlow(0)
    private val authorization = MutableStateFlow<AllowanceAuthorization?>(null)
    private var authorizedAction: (() -> Unit)? = null

    /** Tells of an action that went through: the sheet for the same closes then. */
    val wentThrough: SharedFlow<Done> = actions.wentThrough

    /** Tells of the Allowance a contact had already: the sheet for a new one shows it instead. */
    val foundEarlier: SharedFlow<Earlier> = actions.foundEarlier

    // Also for a resume that a screen closed since began.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val isResumingLong: StateFlow<Boolean> = actions.actions.map { Subject.PausedAllowances in it }
        .distinctUntilChanged()
        .transformLatest { isResuming ->
            emit(false)
            if (!isResuming) return@transformLatest
            delay(ANSWER_WAIT)
            emit(true)
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val now: Flow<Instant> = flow {
        while (true) {
            emit(clock.now())
            delay(STATUS_REFRESH_INTERVAL)
        }
    }

    private val allowances: Flow<ImmutableList<AllowanceUi>?> = combine(
        walletAllowances.entries,
        pubkyRepo.namedContacts,
        currencyRepo.currencyState,
        now,
    ) { entries, contacts, _, now ->
        entries?.map { it.toUi(contacts, now) }?.toImmutableList()
    }

    // Who can be asked is checked over the network, which the Allowances never wait for.
    private val contactChoices: Flow<ContactChoices> = combine(
        pubkyRepo.contacts,
        targetsRepo.targets.onStart {
            emit(PaykitPaymentRequestTargets(emptyList(), PaykitPaymentRequestTargetsStatus.Loading))
        },
    ) { contacts, (targets, status) ->
        val choices = targets.mapNotNull { target ->
            contacts.firstOrNull { PubkyPublicKeyFormat.matches(it.publicKey, target.publicKey) }
        }
        ContactChoices(choices.map { it.withNameFallback() }.toImmutableList(), status)
    }

    // A fresh subscriber starts from the unloaded state, so a sheet never renders a stale entry list.
    val uiState: StateFlow<AllowancesUiState> = combine(
        allowances,
        contactChoices,
        combine(actions.actions, isResumingLong, failures, ::Progress),
        authorization,
        combine(walletAllowances.automaticPaymentPause, walletAllowances.hasLedgerAlarm) { pause, hasAlarm ->
            // Paykit pays nothing while the alarm stands, so there is nothing to resume.
            if (hasAlarm) PaykitPausedAllowances(PaykitAllowancePause.UNAVAILABLE, persistentListOf()) else pause
        },
    ) { allowances, choices, progress, authorization, pause ->
        val listed = allowances ?: persistentListOf()
        AllowancesUiState(
            isLoaded = allowances != null,
            allowances = listed,
            contacts = choices.contacts,
            contactsStatus = choices.status,
            underWay = progress.underWay,
            isResuming = Subject.PausedAllowances in progress.underWay,
            isResumingLong = progress.isResumingLong,
            authorization = authorization,
            automaticPaymentPause = pause?.among(listed),
            failures = progress.failures,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS, replayExpirationMillis = 0),
        initialValue = AllowancesUiState(),
    )

    /** Tells the user once that Paykit hasn't confirmed yet what is under way on [subject]. */
    suspend fun tellUnconfirmed(subject: Subject) {
        if (actions.tellsUnconfirmed(subject)) ToastEventBus.sendUnconfirmed(context)
    }

    fun refresh() {
        viewModelScope.launch { walletAllowances.refresh() }
    }

    /** Reads the contacts again for a new Allowance when they weren't loaded yet. */
    fun loadContactsIfNeeded() {
        viewModelScope.launch { targetsRepo.loadContactsIfNeeded() }
    }

    /** Sets a new Allowance beside those the user has [seen], by ID, or tells of another one in [foundEarlier]. */
    fun propose(
        contact: PubkyProfile,
        perPaymentUsd: Int,
        monthlyUsd: Int,
        seen: List<String> = emptyList(),
    ) {
        val terms = terms(perPaymentUsd, monthlyUsd)
        if (terms == null) {
            viewModelScope.launch { toastError(context.getString(R.string.subscriptions__allowance_error_unavailable)) }
            return
        }
        val limits = PaykitAllowanceLimits(perPaymentUsd, monthlyUsd)
        val subject = Subject.Contact(contact.publicKey)
        authorizeThen(isGated = true, isBusy = { isUnderWay(subject) }) {
            // One sent again before it is listed would let the contact take up to twice the limits.
            val isListed: (String) -> Boolean = { id -> walletAllowances.entries.value?.any { it.id == id } == true }
            runAction(Action.PROPOSE, subject, isListed, newId = { it }) {
                walletAllowances.propose(contact.publicKey, terms, limits, seen)
            }
        }
    }

    /** The user got to see the Allowance with [id] for the contact, a new one or one there was already. */
    fun onShown(publicKey: String, id: String) = walletAllowances.onShown(publicKey, id)

    fun accept(entryId: String) {
        val subject = Subject.Allowance(entryId)
        authorizeThen(isGated = isAllower(entryId), isBusy = { isUnderWay(subject) }) {
            runAction(Action.ACCEPT, subject, isListed = { isGone(entryId) { it.isAnswerable } }) {
                walletAllowances.accept(entryId)
            }
        }
    }

    fun decline(entryId: String) =
        runAction(Action.DECLINE, Subject.Allowance(entryId), isListed = { isGone(entryId) { it.isAnswerable } }) {
            walletAllowances.reject(entryId)
        }

    /** Ends it, and says while the sheet [isShown] when Paykit hasn't confirmed that yet. */
    fun end(entryId: String, isShown: () -> Boolean = { true }) {
        val subject = Subject.Allowance(entryId)
        authorizeThen(isGated = isAllower(entryId), isBusy = { isUnderWay(subject) }) {
            // While another app pays, the Allowance stays until its end is recorded, and can be ended again.
            runAction(Action.END, subject, isListed = { isGone(entryId) { it.canEnd && !it.isPaidByOtherApp } }) {
                walletAllowances.end(entryId).onSuccess { if (isShown()) tellUnconfirmed(subject) }
            }
        }
    }

    /** The user's yes for the Allowances of [pause] as the screen shows it, whatever is read before they confirm it. */
    fun resumeAutomaticPayments(pause: PaykitPausedAllowances) =
        authorizeThen(isGated = true, isBusy = { isUnderWay(Subject.PausedAllowances) }) {
            runAction(Action.RESUME, Subject.PausedAllowances, isListed = { true }) {
                walletAllowances.resumeAutomaticPayments(pause.allowances)
            }
        }

    fun onAuthorized() {
        val action = authorizedAction ?: return
        authorizedAction = null
        authorization.update { null }
        action()
    }

    fun onAuthorizationCancelled() {
        authorizedAction = null
        authorization.update { null }
    }

    fun isUnderWay(subject: Subject): Boolean = subject in actions.actions.value

    /** Whether the Allowances were read and hold none with [entryId] for which [stands]. */
    private fun isGone(entryId: String, stands: (PaykitAllowance) -> Boolean): Boolean =
        walletAllowances.entries.value?.none { it.id == entryId && stands(it) } == true

    private fun isAllower(entryId: String): Boolean =
        walletAllowances.entries.value?.firstOrNull { it.id == entryId }?.isAllower == true

    /**
     * Runs [action] after the same PIN or biometric check as Send when the user requires a PIN for payments. Gated
     * actions are the payer's: they create or change the spending power that later pays without asking. The yes is for
     * the identity it was asked of, so nothing runs once that one signed out. Its session can still come meanwhile, as
     * at launch. Nothing is asked while it [isBusy] with the same already.
     */
    private fun authorizeThen(isGated: Boolean, isBusy: () -> Boolean, action: () -> Unit) {
        if (!isGated) return action()
        if (isBusy() || authorization.value != null) return
        val signIn = paykitWalletService.signInId.value
        val boundAction = { if (paykitWalletService.signInId.value == signIn) action() }
        viewModelScope.launch {
            val settings = settingsStore.data.first()
            if (!settings.requiresPaymentAuth) return@launch boundAction()
            authorizedAction = boundAction
            authorization.update { AllowanceAuthorization(useBiometrics = settings.isBiometricEnabled) }
        }
    }

    private fun <T> runAction(
        action: Action,
        subject: Subject,
        isListed: (T) -> Boolean,
        newId: (T) -> String? = { null },
        call: suspend () -> Result<T>,
    ) {
        viewModelScope.launch {
            // What the user asked for is finished also once its sheet, and this ViewModel with it, is gone.
            val result = actions.run(action, subject, { isListed(it) }, { onFailed(subject, it) }, newId) {
                call().getOrThrow()
            }
            if (result?.isSuccess != true) failures.update { it + 1 }
        }
    }

    private suspend fun onFailed(subject: Subject, error: Throwable) {
        if (error is PaykitAllowanceError.AlreadySet && subject is Subject.Contact) {
            actions.onFoundEarlier(Earlier(subject, error.id))
        } else {
            toastFailure(error)
        }
    }

    private suspend fun toastFailure(error: Throwable) {
        if (!ToastEventBus.sendPaused(error, context)) toastError(errorDescription(error))
    }

    private fun errorDescription(error: Throwable): String = when (error) {
        PaykitAllowanceError.ContactNotLinked -> context.getString(R.string.subscriptions__allowance_error_not_linked)
        is WalletException if PaykitWalletService.isUnreachable(error) ->
            context.getString(R.string.pubky_auth__identity_unavailable_desc)

        is WalletException.RetryLater -> context.getString(R.string.other__try_again)
        PaykitAllowanceError.Unavailable, is PaykitWalletClosedError, is WalletException ->
            context.getString(R.string.subscriptions__allowance_error_unavailable)

        else -> error.toastDescription(context)?.takeIf(String::isNotBlank)
            ?: context.getString(R.string.common__error_body)
    }

    private suspend fun toastError(description: String) = ToastEventBus.send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.common__error),
        description = description,
    )

    private fun terms(perPaymentUsd: Int, monthlyUsd: Int): AllowanceTerms? {
        val perPaymentSats = currencyRepo.convertFiatToSats(BigDecimal(perPaymentUsd), USD).getOrNull() ?: return null
        val monthlySats = currencyRepo.convertFiatToSats(BigDecimal(monthlyUsd), USD).getOrNull() ?: return null
        return PaykitWalletAllowances.terms(perPaymentSats, monthlySats)
    }

    // What is paused can reach the screen before its list does, and Resume says yes only to those the user sees.
    private fun PaykitPausedAllowances.among(listed: List<AllowanceUi>): PaykitPausedAllowances? {
        val ids = listed.map { it.id }.toSet()
        val shown = allowances.filter { it.id in ids }.toImmutableList()
        if (reason != PaykitAllowancePause.UNAVAILABLE && allowances.isNotEmpty() && shown.isEmpty()) return null
        return copy(allowances = shown)
    }

    private fun PaykitAllowance.toUi(contacts: List<PubkyProfile>, now: Instant): AllowanceUi {
        val profile = contacts.contactFor(counterparty)
        val status = status(now)
        val isAllowee = role == PaykitAllowance.Role.ALLOWEE
        return AllowanceUi(
            id = id,
            counterparty = profile,
            status = status,
            subtitle = subtitle(status),
            explanation = explanation(status),
            reviewHeadline = context.getString(
                if (isAllowee) {
                    R.string.subscriptions__allowance_offer_headline
                } else {
                    R.string.subscriptions__allowance_request_headline
                }
            ).replace("{name}", profile.name),
            reviewExplanation = context.getString(
                if (isAllowee) {
                    R.string.subscriptions__allowance_offer_explanation
                } else {
                    R.string.subscriptions__allowance_request_explanation
                }
            ).replace("{name}", profile.name),
            monthlyAmount = limitAmount(limits?.monthlyUsd, monthlyLimitSats),
            perPaymentUpTo = upTo(limits?.perPaymentUsd, perPaymentMaxSats),
            monthlyUpTo = upTo(limits?.monthlyUsd, monthlyLimitSats),
            perPaymentSats = perPaymentMaxSats?.toDisplaySats(),
            monthlySats = monthlyLimitSats?.toDisplaySats(),
            paidSoFar = USD_SYMBOL + (paidSats?.let(::fiatValue) ?: AllowanceAmountText.UNKNOWN),
            isAnswerable = isAnswerable,
            canEnd = canEnd,
            isProposal = lifecycle == AllowanceStatus.PROPOSED,
        )
    }

    private fun PaykitAllowance.subtitle(status: PaykitAllowance.Status): String = when (status) {
        PaykitAllowance.Status.ACTIVE -> listOfNotNull(
            context.getString(R.string.subscriptions__allowance_status_active),
            perPaymentShort(),
        ).joinToString(" · ")
        PaykitAllowance.Status.ENDED -> {
            val ended = context.getString(R.string.subscriptions__allowance_status_ended)
            if (paidSats == null || paidSats == 0uL) {
                ended
            } else {
                val paid = context.getString(R.string.subscriptions__allowance_paid_automatically)
                    .replace("{amount}", USD_SYMBOL + fiatValue(paidSats))
                "$ended · $paid"
            }
        }
        else -> statusText(status)
    }

    private fun PaykitAllowance.explanation(status: PaykitAllowance.Status): String = when (status) {
        PaykitAllowance.Status.ACTIVE -> context.getString(
            if (role == PaykitAllowance.Role.ALLOWER) {
                R.string.subscriptions__allowance_detail_active_allower
            } else {
                R.string.subscriptions__allowance_detail_active_allowee
            }
        )
        PaykitAllowance.Status.ENDED -> context.getString(R.string.subscriptions__allowance_detail_ended)
        PaykitAllowance.Status.CONFLICTED if needsNewOne && canEnd ->
            context.getString(R.string.subscriptions__allowance_needs_new_one)

        else -> statusText(status)
    }

    private fun statusText(status: PaykitAllowance.Status): String = context.getString(
        when (status) {
            PaykitAllowance.Status.ACTIVE -> R.string.subscriptions__allowance_status_active
            PaykitAllowance.Status.AWAITING_ANSWER -> R.string.subscriptions__allowance_status_waiting
            PaykitAllowance.Status.AWAITING_MY_ANSWER -> R.string.subscriptions__allowance_status_needs_answer
            PaykitAllowance.Status.NOT_YET_ACTIVE -> R.string.subscriptions__allowance_status_scheduled
            PaykitAllowance.Status.EXPIRED -> R.string.subscriptions__allowance_status_expired
            PaykitAllowance.Status.DECLINED -> R.string.subscriptions__allowance_status_declined
            PaykitAllowance.Status.ENDED -> R.string.subscriptions__allowance_status_ended
            PaykitAllowance.Status.CONFLICTED -> R.string.subscriptions__allowance_status_conflicted
        }
    )

    private fun PaykitAllowance.perPaymentShort(): String? {
        val amount = limits?.perPaymentUsd?.let(AllowanceAmountText::short)
            ?: perPaymentMaxSats?.let(::shortLimitValue)
            ?: return null
        return context.getString(R.string.subscriptions__allowance_per_payment_short).replace("{amount}", amount)
    }

    private fun upTo(usd: Int?, sats: ULong?): String {
        val amount = usd?.let { USD_SYMBOL + AllowanceAmountText.formatted(BigDecimal(it)) }
            ?: sats?.let { USD_SYMBOL + limitValue(it) }
            ?: AllowanceAmountText.UNKNOWN
        return context.getString(R.string.subscriptions__allowance_up_to).replace("{amount}", amount)
    }

    private fun limitAmount(usd: Int?, sats: ULong?): String =
        usd?.let { AllowanceAmountText.formatted(BigDecimal(it)) }
            ?: sats?.let(::limitValue)
            ?: AllowanceAmountText.UNKNOWN

    private fun fiatValue(sats: ULong): String = usdValue(sats)?.let(AllowanceAmountText::formatted)
        ?: AllowanceAmountText.UNKNOWN

    private fun limitValue(sats: ULong): String = usdValue(sats)?.let(AllowanceAmountText::limit)
        ?: AllowanceAmountText.UNKNOWN

    private fun shortLimitValue(sats: ULong): String = usdValue(sats)?.let(AllowanceAmountText::shortLimit)
        ?: (USD_SYMBOL + AllowanceAmountText.UNKNOWN)

    private fun usdValue(sats: ULong): BigDecimal? =
        currencyRepo.convertSatsToFiat(sats.toDisplaySats(), USD).getOrNull()?.value

    private class ContactChoices(
        val contacts: ImmutableList<PubkyProfile>,
        val status: PaykitPaymentRequestTargetsStatus,
    )

    private class Progress(
        val underWay: ImmutableMap<Subject, Action>,
        val isResumingLong: Boolean,
        val failures: Int,
    )
}

@Stable
data class AllowancesUiState(
    val isLoaded: Boolean = false,
    val allowances: ImmutableList<AllowanceUi> = persistentListOf(),
    val contacts: ImmutableList<PubkyProfile> = persistentListOf(),
    /** Whether [contacts] were read, so that none of them means there is none. */
    val contactsStatus: PaykitPaymentRequestTargetsStatus = PaykitPaymentRequestTargetsStatus.Loading,
    /** The answers and changes that aren't over yet, by what each is about. */
    val underWay: ImmutableMap<Subject, Action> = persistentMapOf(),
    /** Automatic payments are being resumed, which can't be asked for again meanwhile. */
    val isResuming: Boolean = false,
    /** Paykit takes long to answer that, so its button no longer shows it. */
    val isResumingLong: Boolean = false,
    val authorization: AllowanceAuthorization? = null,
    val automaticPaymentPause: PaykitPausedAllowances? = null,
    /** Failed actions so far: a swipe starts over on each. */
    val failures: Int = 0,
)

/** A pending PIN or biometric check before a gated allowance action. */
@Immutable
data class AllowanceAuthorization(val useBiometrics: Boolean)

/** One allowance entry as the UI shows it, with every amount already converted to US dollars. */
@Stable
data class AllowanceUi(
    val id: String,
    val counterparty: PubkyProfile,
    val status: PaykitAllowance.Status,
    val subtitle: String,
    val explanation: String,
    val reviewHeadline: String,
    val reviewExplanation: String,
    val monthlyAmount: String,
    val perPaymentUpTo: String,
    val monthlyUpTo: String,
    val perPaymentSats: Long?,
    val monthlySats: Long?,
    val paidSoFar: String,
    val isAnswerable: Boolean,
    val canEnd: Boolean,
    val isProposal: Boolean,
) {
    val isInactive: Boolean
        get() = when (status) {
            PaykitAllowance.Status.ENDED,
            PaykitAllowance.Status.DECLINED,
            PaykitAllowance.Status.EXPIRED,
            PaykitAllowance.Status.CONFLICTED,
            -> true
            else -> false
        }
}

/** US dollar amounts as iOS shows them: grouped, en_US, with limits set in whole dollars rounded back to the dollar. */
internal object AllowanceAmountText {
    /** Shown when an amount cannot be converted, e.g. before exchange rates load. */
    const val UNKNOWN = "—"

    fun formatted(usd: BigDecimal): String = DecimalFormat("#,##0.00", DecimalFormatSymbols(Locale.US)).format(usd)

    fun short(usd: Int): String = wholeDollars(BigDecimal(usd))

    /**
     * A limit set in whole dollars on the other wallet, shown back from its BTC terms at today's rate:
     * rounded to the dollar so a small rate move does not turn $5 into $4.99.
     */
    fun limit(usd: BigDecimal): String =
        formatted(if (usd >= BigDecimal.ONE) usd.setScale(0, RoundingMode.HALF_UP) else usd)

    /** [limit] in the payer's short form: whole dollars without cents once it rounds to a dollar or more. */
    fun shortLimit(usd: BigDecimal): String =
        if (usd >= BigDecimal.ONE) wholeDollars(usd) else USD_SYMBOL + formatted(usd)

    private fun wholeDollars(usd: BigDecimal): String {
        val rounded = usd.setScale(0, RoundingMode.HALF_UP)
        return USD_SYMBOL + DecimalFormat("#,##0", DecimalFormatSymbols(Locale.US)).format(rounded)
    }
}

private fun ULong.toDisplaySats(): Long = coerceAtMost(Long.MAX_VALUE.toULong()).toLong()
