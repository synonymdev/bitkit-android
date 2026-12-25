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
}
