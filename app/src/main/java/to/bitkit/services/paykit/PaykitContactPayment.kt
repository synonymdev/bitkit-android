package to.bitkit.services.paykit

import androidx.annotation.StringRes
import com.synonym.paykit.WalletException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.utils.Logger
import kotlin.time.Duration.Companion.seconds

private const val WAITING_FOR_LIST = "waiting_for_list"
private const val NO_PRIVATE_LISTS = "no_private_lists"

/** The contact keeps no details for this wallet that can be used. */
private val WITHOUT_DETAILS = setOf(WAITING_FOR_LIST, "no_destination", NO_PRIVATE_LISTS)

private val FAILED_READS =
    setOf("identity_unconfirmed", "identity_unavailable", "dispatch_unavailable", "transport_no_answer")

/** How a contact can be paid without a request, asked before the user enters an amount. */
sealed interface PaykitContactPayment {
    data class Open(val destinations: List<PaykitDestination>) : PaykitContactPayment

    /** The contact can't be paid now, for the reason [message] tells the user. */
    data class Failure(@StringRes val message: Int) : PaykitContactPayment

    companion object {
        private const val TAG = "PaykitContactPayment"

        /** How long 3.2 waited for the details a contact keeps for this wallet. */
        private val LIST_WAIT = 12.seconds

        suspend fun resolve(requests: PaykitWalletRequests, publicKey: String): PaykitContactPayment =
            runSuspendCatching {
                afterList(requests, publicKey) {
                    stoppingWaits(requests) {
                        privateFirst(requests, publicKey) { destinations(requests, publicKey, isPublic = it) }
                    }
                }
            }.fold(
                onSuccess = { Open(it) },
                onFailure = { failure(requests, publicKey, it) },
            )

        /**
         * Has the user wait for [ask] while [isShown], but not for what the wallet does before it, see
         * [PaykitWalletRequests.stopWaitsBeforePreview].
         */
        suspend fun <T> stoppingWaits(
            requests: PaykitWalletRequests,
            isShown: () -> Boolean = { true },
            ask: suspend () -> T,
        ): T = coroutineScope {
            val stops = launch { requests.stopWaitsBeforePreview(isShown) }
            runSuspendCatching { ask() }.also { stops.cancel() }
        }.getOrThrow()

        /** Paykit asks the contact for a list itself, so [ask] runs again only once one arrives. */
        private suspend fun afterList(
            requests: PaykitWalletRequests,
            publicKey: String,
            ask: suspend () -> List<PaykitDestination>,
        ): List<PaykitDestination> {
            fun Result<*>.isWaiting() = exceptionOrNull()?.let(requests::refusalCode) == WAITING_FOR_LIST
            val contact = PubkyPublicKeyFormat.canonicalizedStored(publicKey)
            // From before the first ask, so none arrives unseen.
            val known = requests.receivedLists.value[contact]
            val first = runSuspendCatching { ask() }
            if (!first.isWaiting()) return first.getOrThrow()
            // No list can arrive then, and that none is there says nothing.
            if (!requests.isFeedReadable()) throw PaykitRequestsError.NoAnswer()
            // One who never sent a list may not have added this wallet back. A later tap finds the one asked for now.
            if (!requests.hasSentList(publicKey)) return first.getOrThrow()
            val arrivals = requests.receivedLists.map { it[contact] }.distinctUntilChanged().filter { it != known }
            val end = flow {
                delay(LIST_WAIT)
                emit(null)
            }
            // The end stops only the wait: an ask for a list that arrived in time still finishes.
            val later = merge(arrivals, end)
                .takeWhile { it != null }
                .map { runSuspendCatching { ask() } }
                .firstOrNull { !it.isWaiting() }
            return (later ?: first).getOrThrow()
        }

        /**
         * Asks for the details [publicKey] keeps for this wallet, and for its public ones only if [isPaidPublicly].
         * [ask] is told whether it reads the public ones.
         */
        private suspend fun privateFirst(
            requests: PaykitWalletRequests,
            publicKey: String,
            ask: suspend (Boolean) -> List<PaykitDestination>,
        ): List<PaykitDestination> = runSuspendCatching { ask(false) }.getOrElse {
            if (!isPaidPublicly(requests, publicKey, refusal = it)) throw it
            ask(true)
        }

        /**
         * As [privateFirst] once the details were shown: the public ones only take the place of the contact's own when
         * its apps send none any more.
         */
        suspend fun privateWhileSent(
            requests: PaykitWalletRequests,
            ask: suspend (Boolean) -> List<PaykitDestination>,
        ): List<PaykitDestination> = runSuspendCatching { ask(false) }.getOrElse {
            if (requests.refusalCode(it) != NO_PRIVATE_LISTS) throw it
            ask(true)
        }

        /**
         * Whether [publicKey] is paid at its public details, as Paykit refused its own ones with [refusal]. A saved
         * contact is only when its apps send no private lists: any other may have none that can be used yet, or any
         * more.
         */
        suspend fun isPaidPublicly(requests: PaykitWalletRequests, publicKey: String, refusal: Throwable): Boolean =
            when (requests.refusalCode(refusal)) {
                NO_PRIVATE_LISTS -> true
                in WITHOUT_DETAILS -> !requests.isContact(publicKey)
                else -> false
            }

        private suspend fun failure(
            requests: PaykitWalletRequests,
            publicKey: String,
            error: Throwable,
        ): Failure {
            Logger.warn("A contact can't be paid now: '${PaykitWalletService.describe(error)}'", context = TAG)
            return Failure(requests.failureMessage(publicKey, error))
        }

        /** Whether [publicKey] lists public details this wallet may pay. */
        suspend fun hasPublicDestinations(requests: PaykitWalletRequests, publicKey: String): Boolean =
            runSuspendCatching {
                stoppingWaits(requests) { destinations(requests, publicKey, isPublic = true) }
            }.isSuccess

        /**
         * The ways [publicKey] can be paid now, either all private or all public. Paykit is asked for the smallest
         * amount in each currency, since the user enters the real one later. Throws why there is none.
         */
        private suspend fun destinations(
            requests: PaykitWalletRequests,
            publicKey: String,
            isPublic: Boolean,
        ): List<PaykitDestination> {
            val amounts = buildList {
                add(PaykitBitcoin.amount(1uL))
                if (requests.isUsdtEnabled()) add(PaykitUsdtProfile.amount(1uL))
            }
            val reads = buildList {
                for (amount in amounts) {
                    val read = runSuspendCatching {
                        requests.contactDestinations(publicKey, amount, isPublic, isEntered = false)
                    }
                    add(read)
                    // The next one would wait as long again.
                    if (read.exceptionOrNull() is PaykitRequestsError.NoAnswer) break
                }
            }
            val found = reads.flatMap { it.getOrDefault(emptyList()) }
            if (found.isNotEmpty()) return found
            val errors = reads.mapNotNull { it.exceptionOrNull() }
            // One failed read is enough to not know: the other's "no details" is no answer for both.
            throw errors.firstOrNull { requests.refusalCode(it) !in WITHOUT_DETAILS } ?: errors.firstOrNull()
                ?: PaykitRequestsError.NoDestination()
        }
    }
}

/** Why [publicKey] can't be paid now, as the user is told. */
suspend fun PaykitWalletRequests.failureMessage(publicKey: String, error: Throwable): Int {
    val code = refusalCode(error)
    return when {
        // It says nothing about the contact then.
        code == WAITING_FOR_LIST && !isFeedReadable() -> R.string.wallet__payment_request_identity_unconfirmed
        // The list it sent is used up or expired, or it never sent one.
        code == WAITING_FOR_LIST && hasSentList(publicKey) -> R.string.slashtags__error_pay_waiting_msg
        code == WAITING_FOR_LIST -> R.string.contacts__pay_private_link_pending
        code in WITHOUT_DETAILS -> R.string.slashtags__error_pay_empty_msg
        code == "waiting_for_list_clock_behind" -> R.string.wallet__contact_pay_clock_behind
        code == "unsupported_endpoint" -> R.string.slashtags__error_pay_not_opened_msg
        code == "paused" -> R.string.subscriptions__phone_paused_description
        code == null || code in FAILED_READS || error is WalletException.RetryLater ->
            R.string.wallet__payment_request_identity_unconfirmed

        else -> R.string.wallet__contact_pay_refused
    }
}
