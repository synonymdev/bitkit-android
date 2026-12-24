package to.bitkit.ui.utils

import android.content.Context
import com.synonym.bitkitcore.PubkyException
import com.synonym.paykit.DispatchApprovalException
import com.synonym.paykit.HomeserverException
import com.synonym.paykit.InternalException
import com.synonym.paykit.MethodException
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals

class PaykitErrorMessageTest : BaseUnitTest() {
    private val context: Context = mock()

    @Test
    fun `every error of paykit and pubky shows a retry hint, never its own text`() {
        whenever(context.getString(R.string.other__try_again)).thenReturn("Please try again.")
        val errors = listOf(
            WalletException.NeedsUser(mock<WalletFailure>()),
            WalletException.Storage(StorageException.Unknown()),
            WalletException.Closed(),
            DispatchApprovalException.Unavailable(),
            MethodException.NotSubmitted("no route"),
            StorageException.InUse(),
            HomeserverException.Timeout(),
            InternalException("panicked"),
            PubkyException.Transport("lost"),
            PaykitWalletClosedError(),
        )

        for (error in errors) {
            assertEquals("Please try again.", error.toastDescription(context), "$error")
            assertEquals("Please try again.", AppError("Failed", error).toastDescription(context), "$error")
        }
    }

    @Test
    fun `a request that can't be paid any more says so`() {
        whenever(context.getString(R.string.wallet__payment_request_unavailable)).thenReturn("Not available any more.")

        assertEquals("Not available any more.", PaykitRequestsError.Unavailable().toastDescription(context))
    }

    @Test
    fun `other errors keep their own text`() {
        assertEquals("Node not ready", AppError("Node not ready").toastDescription(context))
    }
}
