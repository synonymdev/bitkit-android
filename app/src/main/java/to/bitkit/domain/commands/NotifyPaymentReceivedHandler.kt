package to.bitkit.domain.commands

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.NewTransactionSheetDirection
import to.bitkit.models.NewTransactionSheetType
import to.bitkit.models.msatCeilOf
import to.bitkit.repositories.ActivityRepo
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

@Singleton
class NotifyPaymentReceivedHandler @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val activityRepo: ActivityRepo,
    private val receivedNotificationContent: ReceivedNotificationContent,
) {
    // For what goes on when nobody waits for it any more
    private val scope = appScope(ioDispatcher, TAG)
    private val presentationClaimsLock = Any()
    private val presentationClaims = mutableSetOf<String>()

    suspend operator fun invoke(
        command: NotifyPaymentReceived.Command,
    ): Result<NotifyPaymentReceived.Result> = withContext(ioDispatcher) {
        runSuspendCatching {
            if (isPresentationClaimed(command)) return@runSuspendCatching NotifyPaymentReceived.Result.Skip

            val shouldShow = when (command) {
                is NotifyPaymentReceived.Command.Lightning -> shouldShowLightning(command)
                is NotifyPaymentReceived.Command.OnchainReceived -> {
                    // The sheet names the contact, but a slow look must not hold it back
                    val attaching = scope.launch { activityRepo.attachPaykitContact(command.txid) }
                    withTimeoutOrNull(CONTACT_WAIT) { attaching.join() }
                    true
                }
            }

            if (!shouldShow) return@runSuspendCatching NotifyPaymentReceived.Result.Skip

            val details = buildSheetDetails(command)

            if (command.includeNotification) {
                val notification = receivedNotificationContent.build(details.sats)
                NotifyPaymentReceived.Result.ShowNotification(details, notification)
            } else {
                NotifyPaymentReceived.Result.ShowSheet(details)
            }
        }.onFailure { e ->
            Logger.error("Failed to process payment notification", e, context = TAG)
        }
    }

    fun claimPresentation(command: NotifyPaymentReceived.Command): Boolean = claimPresentation(command) { true }

    fun claimPresentation(
        command: NotifyPaymentReceived.Command,
        canPresent: () -> Boolean,
    ): Boolean {
        val key = presentationKey(command) ?: return false
        return synchronized(presentationClaimsLock) {
            canPresent() && presentationClaims.add(key)
        }
    }

    suspend fun present(
        command: NotifyPaymentReceived.Command,
        canPresent: () -> Boolean = { true },
        block: () -> Unit,
    ): Boolean {
        if (!claimPresentation(command, canPresent)) return false
        block()
        recordPresentation(command)
        return true
    }

    suspend fun recordPresentation(command: NotifyPaymentReceived.Command) {
        withContext(ioDispatcher) {
            runSuspendCatching { markAsSeen(command) }
                .onFailure { Logger.error("Failed to mark payment notification as presented", it, context = TAG) }
        }
    }

    private fun isPresentationClaimed(command: NotifyPaymentReceived.Command): Boolean {
        val key = presentationKey(command) ?: return false
        return synchronized(presentationClaimsLock) { key in presentationClaims }
    }

    private fun presentationKey(command: NotifyPaymentReceived.Command): String? = when (command) {
        is NotifyPaymentReceived.Command.Lightning -> command.event.paymentId?.let { "lightning:$it" }
        is NotifyPaymentReceived.Command.OnchainReceived -> "onchain:${command.txid}"
    }

    private suspend fun shouldShowLightning(command: NotifyPaymentReceived.Command.Lightning): Boolean {
        val paymentId = command.event.paymentId ?: return false
        delay(DELAY_FOR_ACTIVITY_SYNC_MS)
        return !activityRepo.isActivitySeen(paymentId)
    }

    private suspend fun markAsSeen(command: NotifyPaymentReceived.Command) {
        when (command) {
            is NotifyPaymentReceived.Command.Lightning -> {
                val paymentId = command.event.paymentId ?: return
                activityRepo.markActivityAsSeen(paymentId)
            }

            // Marked before it was announced
            is NotifyPaymentReceived.Command.OnchainReceived -> Unit
        }
    }

    private fun buildSheetDetails(command: NotifyPaymentReceived.Command) = NewTransactionSheetDetails(
        type = when (command) {
            is NotifyPaymentReceived.Command.Lightning -> NewTransactionSheetType.LIGHTNING
            is NotifyPaymentReceived.Command.OnchainReceived -> NewTransactionSheetType.ONCHAIN
        },
        direction = NewTransactionSheetDirection.RECEIVED,
        paymentHashOrTxId = when (command) {
            is NotifyPaymentReceived.Command.Lightning -> command.event.paymentHash
            is NotifyPaymentReceived.Command.OnchainReceived -> command.txid
        },
        sats = when (command) {
            is NotifyPaymentReceived.Command.Lightning -> msatCeilOf(command.event.amountMsat).toLong()
            is NotifyPaymentReceived.Command.OnchainReceived -> command.sats.toLong()
        },
    )

    companion object {
        const val TAG = "NotifyPaymentReceivedHandler"

        /** Time for a received payment's activity to be written before it is looked at. */
        private const val DELAY_FOR_ACTIVITY_SYNC_MS = 500L

        /** How long the sheet of an on-chain payment waits for the name of its contact. */
        private val CONTACT_WAIT = 2.seconds
    }
}
