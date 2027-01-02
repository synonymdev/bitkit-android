package to.bitkit.ext

import com.synonym.bitkitcore.PubkyException
import org.junit.Test
import to.bitkit.utils.AppError
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PubkyExceptionExtTest {

    // What bitkit-core answers when it restores a session, whose refusals are all of one type.
    @Test
    fun `a restored session counts as unauthorized only once the homeserver answered 401`() {
        val refusal = PubkyException.Identity("restore Pubky grant session (HTTP 401)")
        assertTrue(refusal.isPubkySessionUnauthorized())
        assertTrue(AppError(refusal).isPubkySessionUnauthorized())

        val others = listOf(
            PubkyException.Identity("restore Pubky grant session (HTTP 403)"),
            PubkyException.Identity("restore Pubky grant session (HTTP 404)"),
            PubkyException.Identity("restore Pubky grant session (authentication failure)"),
            PubkyException.Transport("restore Pubky grant session (HTTP 503)"),
            PubkyException.AuthFailed("the approval was refused"),
            AppError("restore Pubky grant session (HTTP 401)"),
        )
        for (error in others) assertFalse(error.isPubkySessionUnauthorized(), "$error")
    }

    @Test
    fun `a failed write counts as stored nothing once the homeserver refused it`() {
        val refused = listOf("400 Bad Request", "423 Locked", "429 Too Many Requests", "499 Unknown", "507 Full")
        for (status in refused) assertTrue(AppError(writeFailed(status)).isPubkyWriteNotSent(), status)
        assertTrue(PubkyException.Transport("check Pubky session (request timeout)").isPubkyWriteNotSent())

        val unclear = listOf("408 Request Timeout", "500 Server Error", "502 Bad Gateway", "503 Down", "504 Timeout")
        for (status in unclear) assertFalse(AppError(writeFailed(status)).isPubkyWriteNotSent(), status)
        assertFalse(PubkyException.WriteFailed("Request failed: connection reset").isPubkyWriteNotSent())
        assertFalse(AppError("timeout").isPubkyWriteNotSent())
    }

    private fun writeFailed(status: String) =
        PubkyException.WriteFailed("Request failed: Server responded with an error: $status - reason")
}
