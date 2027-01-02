package to.bitkit.services.paykit

import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

/** What Paykit answers while the wallet that opened hasn't read its records yet. */
internal fun notListedError() =
    WalletException.RetryLater(mock<WalletFailure> { on { code() } doReturn "records_not_listed" })

/** What Paykit answers while another phone goes on with the wallet. */
internal fun pausedWalletError() = WalletException.Recovery(mock<WalletFailure> { on { code() } doReturn "paused" })
