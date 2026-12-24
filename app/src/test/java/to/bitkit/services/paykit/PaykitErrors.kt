package to.bitkit.services.paykit

import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

/** What Paykit answers while another phone goes on with the wallet. */
internal fun pausedWalletError() = WalletException.Recovery(mock<WalletFailure> { on { code() } doReturn "paused" })
