package to.bitkit.services.paykit

import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PushPlatform
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletPushRegistration
import com.synonym.paykit.WalletPushRelay
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class PaykitPushRecoveryTest : BaseUnitTest() {
    private val wallet = mock<NativeWallet>()
    private val relay = WalletPushRelay("https://relay.example", PushPlatform.Fcm)
    private val registration = WalletPushRegistration("https://relay.example/v1/hook", 1u)

    private fun failure(code: String, retryAfterMs: ULong? = null) = mock<WalletFailure> {
        on { code() } doReturn code
        on { retryAfterMs() } doReturn retryAfterMs
    }

    @Test
    fun `a full relay quota rotates the push key`() = test {
        whenever(wallet.rotatePushKey(relay)).thenReturn(registration)
        val error = WalletException.NeedsUser(failure(PaykitPushRegistration.CODE_RELAY_QUOTA_EXCEEDED))

        val result = recoverPushRegistration(
            error,
            wallet,
            relay,
            register = { error("not registered") },
            awaitFeedRead = {},
        )

        assertSame(registration, result)
    }

    @Test
    fun `client not now waits for the feed read and registers once more`() = test {
        val steps = mutableListOf<String>()
        val error = WalletException.NeedsUser(failure(PaykitPushRegistration.CODE_CLIENT_NOT_NOW))

        val result = recoverPushRegistration(
            error,
            wallet,
            relay,
            register = {
                steps += "register"
                registration
            },
            awaitFeedRead = { steps += "feed read" },
        )

        assertSame(registration, result)
        assertEquals(listOf("feed read", "register"), steps)
    }

    @Test
    fun `client not now refused again fails without a loop`() = test {
        val error = WalletException.NeedsUser(failure(PaykitPushRegistration.CODE_CLIENT_NOT_NOW))
        var registers = 0

        assertFailsWith<WalletException.NeedsUser> {
            recoverPushRegistration(
                error,
                wallet,
                relay,
                register = {
                    registers++
                    throw error
                },
                awaitFeedRead = {},
            )
        }
        assertEquals(1, registers)
    }

    @Test
    fun `an unavailable relay is asked again up to three times`() = test {
        val unavailable = WalletException.RetryLater(failure(PaykitPushRegistration.CODE_RELAY_UNAVAILABLE, 1_000u))
        var registers = 0

        assertFailsWith<WalletException.RetryLater> {
            recoverPushRegistration(
                unavailable,
                wallet,
                relay,
                register = {
                    registers++
                    throw unavailable
                },
                awaitFeedRead = {},
            )
        }
        assertEquals(PaykitPushRegistration.RELAY_RETRIES, registers)
    }

    @Test
    fun `an unavailable relay that answers later registers`() = test {
        val unavailable = WalletException.RetryLater(failure(PaykitPushRegistration.CODE_RELAY_UNAVAILABLE))
        var registers = 0

        val result = recoverPushRegistration(
            unavailable,
            wallet,
            relay,
            register = { if (++registers < 2) throw unavailable else registration },
            awaitFeedRead = {},
        )

        assertSame(registration, result)
        assertEquals(2, registers)
    }

    @Test
    fun `an unknown outcome registers again`() = test {
        val error = WalletException.OutcomeUnknown(failure("push_relay_timeout"))

        val result = recoverPushRegistration(error, wallet, relay, register = { registration }, awaitFeedRead = {})

        assertSame(registration, result)
    }

    @Test
    fun `invalid input is a setup error and never retried`() = test {
        val error = WalletException.InvalidInput("relay_url")
        var registers = 0

        assertFailsWith<WalletException.InvalidInput> {
            recoverPushRegistration(
                error,
                wallet,
                relay,
                register = {
                    registers++
                    registration
                },
                awaitFeedRead = {},
            )
        }
        assertEquals(0, registers)
        verify(wallet, never()).rotatePushKey(any())
        verify(wallet, never()).unregisterPush()
    }
}
