package to.bitkit.di

import com.synonym.bitkitcore.PaymentState
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.Bolt11
import to.bitkit.repositories.AmountInputHandler
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.QuickPayInvoiceParser
import to.bitkit.repositories.QuickPayPaymentLookup
import to.bitkit.repositories.QuickPayReconcileRow
import javax.inject.Named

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
            runSuspendCatching { Bolt11.parse(bolt11).paymentHash }.getOrNull()
        }

        /** The Lightning sends of the wallet, one row per invoice. Null while they can't be listed. */
        @Provides
        fun provideQuickPayPaymentLookup(lightningRepo: LightningRepo): QuickPayPaymentLookup = QuickPayPaymentLookup {
            lightningRepo.lightningSends()?.mapNotNull { send ->
                val status = when (send.state) {
                    PaymentState.SUCCEEDED -> QuickPayReconcileRow.Status.SUCCEEDED
                    PaymentState.PENDING -> QuickPayReconcileRow.Status.PENDING
                    PaymentState.FAILED -> QuickPayReconcileRow.Status.FAILED
                    null -> return@mapNotNull null
                }
                QuickPayReconcileRow(
                    paymentId = send.paymentHash,
                    invoicePaymentHash = send.paymentHash,
                    isOutboundBolt11 = true,
                    status = status,
                )
            }
        }
    }
}
