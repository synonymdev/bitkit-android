package to.bitkit.di

import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import org.lightningdevkit.ldknode.Bolt11Invoice
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.AmountInputHandler
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.QuickPayInvoiceParser
import to.bitkit.repositories.QuickPayListing
import to.bitkit.repositories.QuickPayPaymentLookup
import to.bitkit.repositories.QuickPayReconcileRow
import to.bitkit.repositories.SparkRepo
import javax.inject.Named
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

@Module
@InstallIn(SingletonComponent::class)
abstract class RepoModule {

    @Suppress("unused")
    @Binds
    abstract fun bindAmountInputHandler(currencyRepo: CurrencyRepo): AmountInputHandler

    companion object {
        @Suppress("FunctionOnlyReturningConstant")
        @Provides
        @Named("enablePolling")
        fun provideEnablePolling(): Boolean = true

        @Provides
        fun provideQuickPayInvoiceParser(): QuickPayInvoiceParser = QuickPayInvoiceParser { bolt11 ->
            runCatching { Bolt11Invoice.fromStr(bolt11).paymentHash() }.getOrNull()
        }

        /**
         * Payments of both rails, one row per invoice for a payment either rail made, so an older failed channel
         * attempt never settles one a Spark retry still holds or paid.
         */
        @Provides
        fun provideQuickPayPaymentLookup(lightningRepo: LightningRepo, sparkRepo: SparkRepo): QuickPayPaymentLookup =
            object : QuickPayPaymentLookup {
                override suspend fun rows(): List<QuickPayReconcileRow>? {
                    val node = nodeRows() ?: return null
                    return settlingRows(node + (sparkRows() ?: return null))
                }

                override suspend fun listing(paymentHashes: Set<String>): QuickPayListing {
                    val node = runSuspendCatching { nodeRows() }.getOrNull()
                    val spark = runSuspendCatching { sparkRows() }.getOrNull()
                    val unread = paymentHashes.filter {
                        node == null && lightningRepo.mayHaveNodeSend(it) || spark == null && sparkRepo.mayHaveSend(it)
                    }
                    return QuickPayListing(settlingRows(node.orEmpty() + spark.orEmpty()), unread.toSet())
                }

                private suspend fun nodeRows(): List<QuickPayReconcileRow>? {
                    // Asked before and after the list is read, as it can be older than what is known of a send.
                    val before = lightningRepo.uncertainNodeSends()
                    val listed = lightningRepo.listPaymentsOrNull()?.map { QuickPayReconcileRow(it) } ?: return null
                    // The node may have sent these without a row of their own, so a failed one is an earlier attempt's.
                    val uncertain = (before + lightningRepo.uncertainNodeSends()).map {
                        QuickPayReconcileRow(
                            paymentId = it,
                            invoicePaymentHash = it,
                            isOutboundBolt11 = true,
                            status = QuickPayReconcileRow.Status.PENDING,
                        )
                    }
                    return listed + uncertain
                }

                private suspend fun sparkRows() = sparkRepo.lightningSendStatuses()?.map { (hash, send) ->
                    QuickPayReconcileRow(
                        paymentId = hash,
                        invoicePaymentHash = hash,
                        isOutboundBolt11 = true,
                        status = when (send.status) {
                            SparkPaymentStatus.COMPLETED -> QuickPayReconcileRow.Status.SUCCEEDED
                            SparkPaymentStatus.PENDING -> QuickPayReconcileRow.Status.PENDING
                            SparkPaymentStatus.FAILED -> QuickPayReconcileRow.Status.FAILED
                        },
                        feePaidMsat = send.feePaidMsat,
                    )
                }
            }

        private fun settlingRows(all: List<QuickPayReconcileRow>): List<QuickPayReconcileRow> {
            val (sends, others) = all.partition { it.isOutboundBolt11 }
            return others + sends.groupBy { it.invoicePaymentHash }.values.map { rows ->
                rows.maxBy { SETTLING_STATUSES.indexOf(it.status) }
            }
        }

        /** The order in which an outcome settles a payment both rails attempted, the last one winning. */
        private val SETTLING_STATUSES = listOf(
            QuickPayReconcileRow.Status.FAILED,
            QuickPayReconcileRow.Status.PENDING,
            QuickPayReconcileRow.Status.SUCCEEDED,
        )
    }
}
