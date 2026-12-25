package to.bitkit.services.paykit

import dagger.Lazy
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.PaykitWalletService.Companion.describe
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/** What an identity left on this phone, see [PaykitLeftRecords]. */
@Serializable
data class PaykitLeft(
    val requests: List<PaykitSentRequest> = emptyList(),
    val payments: List<Payment> = emptyList(),
    /** The apps that sent [requests], by App ID, and whether each was removed from the identity. */
    val apps: Map<String, Boolean> = emptyMap(),
) {
    /** A payment that may have gone out, with the key of the request or Billing Period it pays, if there is one. */
    @Serializable
    data class Payment(val check: PaykitPaymentCheck, val paysFor: String? = null)

    /** This with what was [put] away later, which is newer where both have it. */
    operator fun plus(put: PaykitLeft) = PaykitLeft(
        requests = (requests + put.requests).associateBy { it.id }.values.toList(),
        payments = (payments + put.payments).associateBy { it.check.attemptId }.values.toList(),
        apps = apps + put.apps,
    )
}

/**
 * The requests an identity sent and its payments that may have gone out, once another identity signs in on this phone.
 * That one goes on with the files beside the Paykit store, or they go with the store. So they are put away by identity,
 * where nothing shows them, until their own identity's wallet opens again or the wallet is wiped. [PaykitWalletService]
 * holds its lock for both, so nothing brought back for one identity is put away under another.
 */
@Singleton
class PaykitLeftRecords internal constructor(
    private val file: PaykitJsonFile<Map<String, PaykitLeft>>,
    private val requests: Lazy<PaykitWalletRequests>,
    private val checks: PaykitPaymentChecks,
    private val effects: Lazy<PaykitAppOutcomeEffects>,
    private val automaticPayments: Lazy<PaykitAutomaticPayments>,
) {
    companion object {
        private const val TAG = "PaykitLeftRecords"
        const val FILE = "left-records.json"
        internal val serializer = MapSerializer(String.serializer(), PaykitLeft.serializer())
    }

    @Inject
    constructor(
        store: PaykitWalletStore,
        requests: Lazy<PaykitWalletRequests>,
        checks: PaykitPaymentChecks,
        effects: Lazy<PaykitAppOutcomeEffects>,
        automaticPayments: Lazy<PaykitAutomaticPayments>,
    ) : this(
        PaykitJsonFile(store.lastingFile(FILE), serializer) { emptyMap() },
        requests,
        checks,
        effects,
        automaticPayments,
    )

    /**
     * Puts away what the files beside the store hold of the identity [marker] names. The requests leave these files
     * last, so one cut short is made again, or [bringBack] finds them there. To be called between payment outcomes.
     */
    fun putAway(marker: PaykitEnrollmentState) {
        val identity = marker.identity?.let(::key) ?: return
        val all = load()
        // The files stay beside a store that does, so they can still name payments of those who left before.
        val others = (all - identity).values.flatMap { it.payments }.mapTo(mutableSetOf()) { it.check.attemptId }
        val payments = payments().filter { it.check.attemptId !in others }
        requests.get().putAwaySent { sent ->
            if (sent.isEmpty() && payments.isEmpty()) return@putAwaySent
            val left = PaykitLeft(sent, payments, apps(marker))
            file.save(all + (identity to (all[identity] ?: PaykitLeft()) + left))
        }
    }

    /**
     * Gives the identity of the app that [marker] names back what it left. That is in the files beside the store before
     * the wallet shows, and only then no longer here. The wallet also opens after a failure, see [paymentChecks].
     */
    fun bringBack(marker: PaykitEnrollmentState) {
        val identity = marker.identity?.let(::key) ?: return
        val all = load()
        val left = all[identity] ?: return
        requests.get().restore(left.requests, wallet = null)
        endRequests(left.apps, marker.appId)
        val isSameApp = left.apps[marker.appId] == false
        val attempts = attempts().associateBy { it.attemptId }
        // The files can have stayed: the same app then hears how it ended, and one that failed needs no warning.
        val payments = left.payments.filter { (check) ->
            val attempt = attempts[check.attemptId]
            attempt == null || !isSameApp && attempt.state != PaykitMethodAttempt.State.FAILED
        }
        payments.forEach { checks.save(it.check) }
        // Without that file no Allowance pays anything, so a damaged one holds nothing up.
        payments.mapNotNull { it.paysFor }
            .forEach { key -> decoded(Unit) { automaticPayments.get().keepForUser(key) { true } } }
        file.save(all - identity)
    }

    /**
     * The payments the user is told may have gone out. Throws while what [identity] left isn't all back, as warnings
     * can be missing then.
     */
    fun paymentChecks(identity: ByteArray?): List<PaykitPaymentCheck> {
        check(identity?.toHex() !in load()) { "What the identity left isn't all back" }
        return checks.all()
    }

    // What waited to be sent went with the store of its app, unless that one is [installed] again. Nobody can pay what
    // a removed app sent.
    private fun endRequests(apps: Map<String, Boolean>, installed: String?) {
        if (installed !in apps) {
            apps.keys.forEach { requests.get().onAppRemoved(it, wallet = null, endsSent = false) }
        }
        apps.filter { (appId, isRemoved) -> isRemoved && appId != installed }.keys
            .forEach { requests.get().onAppRemoved(it, wallet = null) }
    }

    // The identity still lists an app given up with a store that couldn't be opened, so what that one sent can be paid.
    // It may still list one whose sign-in Ring ended.
    private fun apps(marker: PaykitEnrollmentState): Map<String, Boolean> {
        val removed = marker.removedAppId?.takeUnless { marker.isReplacement }
        return listOfNotNull(marker.appId, removed).associateWith { it == removed && !marker.isRemovalUnconfirmed }
    }

    private fun payments(): List<PaykitLeft.Payment> {
        val paysFor = attempts().associate { it.attemptId to it.paysFor }
        val unfinished: List<Pair<PaykitMethodAttempt, Boolean>> =
            decoded(emptyList()) { requests.get().unfinishedPayments() }
        val told: List<PaykitPaymentCheck> = decoded(emptyList()) { checks.all() }
        val open = unfinished.map { (attempt, isToldPaid) ->
            effects.get().check(attempt, attempt.requestHash, attempt.periodStartsAt, isToldPaid)
        }
        // What Paykit told of one says more.
        return (open + told).associateBy { it.attemptId }.values.map { PaykitLeft.Payment(it, paysFor[it.attemptId]) }
    }

    private fun attempts(): List<PaykitMethodAttempt> = decoded(emptyList()) { requests.get().journal.attempts() }

    private fun load(): Map<String, PaykitLeft> = decoded(emptyMap()) { file.load() }

    // A file that can't be decoded never can be, and would keep every identity out. Any other error is thrown, as the
    // next try may read it.
    private fun <T> decoded(empty: T, read: () -> T): T = try {
        read()
    } catch (e: SerializationException) {
        Logger.warn("Failed to decode what an identity left: '${describe(e)}'", context = TAG)
        empty
    }

    private fun key(publicKey: String): String? = PubkyPublicKeyFormat.toBytes(publicKey)?.toHex()
}
