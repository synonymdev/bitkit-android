package to.bitkit.services.paykit

import com.synonym.paykit.DeliveryEvent
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PushPlatform
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletPushRegistration
import com.synonym.paykit.WalletPushRelay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitPushTest : BaseUnitTest() {
    companion object {
        private const val ORIGIN = "https://relay.example"
        private const val HOOK = "https://relay.example/v1/hook"
        private const val TOKEN = "token"
        private val KEY = Keychain.Key.PAYKIT_PUSH_TOKEN.name
        private val RELAY = WalletPushRelay(origin = ORIGIN, platform = PushPlatform.Fcm)
        private val REGISTRATION = WalletPushRegistration(relayUrl = HOOK, handles = 1u)
    }

    private val keychain = mock<Keychain>()
    private val wallet = mock<NativeWallet>()
    private val isAllowed = MutableStateFlow(true)
    private var kept: String? = null
    private var token: suspend () -> String? = { TOKEN }

    private val sut = PaykitPush(
        keychain = keychain,
        relayOrigin = ORIGIN,
        isAllowed = isAllowed,
        readToken = { token() },
    )

    private suspend fun stubKeychain() {
        whenever(keychain.loadString(KEY)).thenAnswer { kept }
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer { kept = it.getArgument(1) }
        whenever(keychain.delete(KEY)).doSuspendableAnswer { kept = null }
        whenever(wallet.registerPush(any(), any(), any())).thenReturn(REGISTRATION)
    }

    private fun TestScope.follow() = backgroundScope.launch { sut.follow(wallet) }.also { runCurrent() }

    @Test
    fun `the wallet opening registers the token and keeps it`() = test {
        stubKeychain()

        follow()

        verify(wallet).registerPush(RELAY, HOOK, TOKEN)
        assertEquals(TOKEN, kept)
    }

    @Test
    fun `a kept token registers again with the saved setting`() = test {
        stubKeychain()
        kept = TOKEN
        whenever(wallet.reregisterPush(RELAY)).thenReturn(REGISTRATION)

        follow()

        verify(wallet, never()).registerPush(any(), any(), any())
    }

    @Test
    fun `no saved setting, as after a restore, registers afresh`() = test {
        stubKeychain()
        kept = TOKEN
        whenever(wallet.reregisterPush(RELAY)).thenReturn(null)

        follow()

        verify(wallet).registerPush(RELAY, HOOK, TOKEN)
    }

    @Test
    fun `turning notifications off unregisters`() = test {
        stubKeychain()
        follow()

        isAllowed.value = false
        runCurrent()

        verify(wallet).unregisterPush()
        assertNull(kept)
    }

    @Test
    fun `a registration whose token was never saved is still unregistered`() = test {
        stubKeychain()
        whenever(keychain.upsertString(any(), any())).thenAnswer { throw AppError("keychain") }
        follow()
        assertNull(kept)

        sut.unregister(wallet)

        verify(wallet).unregisterPush()
    }

    @Test
    fun `a relay refusal drops the kept token so the next try registers afresh`() = test {
        stubKeychain()
        kept = "older"
        whenever(wallet.registerPush(any(), any(), any())).thenAnswer {
            throw WalletException.NeedsUser(failure("push_relay_refused"))
        }

        follow()

        assertNull(kept)
    }

    @Test
    fun `a full quota rotates the push key`() = test {
        stubKeychain()
        whenever(wallet.registerPush(any(), any(), any())).thenAnswer {
            throw WalletException.NeedsUser(failure("push_relay_quota_exceeded"))
        }

        follow()

        verify(wallet).rotatePushKey(RELAY)
    }

    @Test
    fun `client_not_now is called once more after the next receive, and no more`() = test {
        stubKeychain()
        whenever(wallet.registerPush(any(), any(), any())).thenAnswer {
            throw WalletException.NeedsUser(failure("client_not_now"))
        }
        follow()

        sut.afterReceive(emptyList())
        runCurrent()
        sut.afterReceive(emptyList())
        runCurrent()

        verify(wallet, times(2)).registerPush(RELAY, HOOK, TOKEN)
    }

    @Test
    fun `a repeat owed for client_not_now still retries an unknown outcome once`() = test {
        stubKeychain()
        var calls = 0
        whenever(wallet.registerPush(any(), any(), any())).thenAnswer {
            when (calls++) {
                0 -> throw WalletException.NeedsUser(failure("client_not_now"))
                1 -> throw WalletException.OutcomeUnknown(failure("timeout"))
                else -> REGISTRATION
            }
        }
        follow()

        sut.afterReceive(emptyList())
        runCurrent()

        verify(wallet, times(3)).registerPush(RELAY, HOOK, TOKEN)
        assertEquals(TOKEN, kept)
    }

    @Test
    fun `a retried unknown outcome that answers client_not_now still owes its repeat`() = test {
        stubKeychain()
        var calls = 0
        whenever(wallet.registerPush(any(), any(), any())).thenAnswer {
            when (calls++) {
                0 -> throw WalletException.OutcomeUnknown(failure("timeout"))
                1 -> throw WalletException.NeedsUser(failure("client_not_now"))
                else -> REGISTRATION
            }
        }
        follow()

        sut.afterReceive(emptyList())
        runCurrent()

        verify(wallet, times(3)).registerPush(RELAY, HOOK, TOKEN)
        assertEquals(TOKEN, kept)
    }

    @Test
    fun `an unavailable relay is tried again after the wait it names`() = test {
        stubKeychain()
        var calls = 0
        whenever(wallet.registerPush(any(), any(), any())).thenAnswer {
            if (calls++ == 0) {
                throw WalletException.RetryLater(failure("push_relay_unavailable", retryAfterMs = 5_000u))
            }
            REGISTRATION
        }
        follow()

        advanceTimeBy(4.seconds)
        verify(wallet, times(1)).registerPush(RELAY, HOOK, TOKEN)
        advanceTimeBy(2.seconds)
        runCurrent()

        verify(wallet, times(2)).registerPush(RELAY, HOOK, TOKEN)
        assertEquals(TOKEN, kept)
    }

    @Test
    fun `a removal the app didn't ask for registers again`() = test {
        stubKeychain()
        follow()
        val removed = WalletEvent(
            id = null,
            owners = emptyList(),
            data = WalletEventData.Delivery(DeliveryEvent.PushRemoved),
        )
        whenever(wallet.reregisterPush(RELAY)).thenReturn(null)

        sut.afterReceive(listOf(removed))
        runCurrent()

        verify(wallet, times(2)).registerPush(RELAY, HOOK, TOKEN)
    }

    @Test
    fun `forgetting the identity drops the kept token`() = test {
        stubKeychain()
        kept = TOKEN

        sut.forget()

        assertNull(kept)
    }

    @Test
    fun `a full quota rotates the key and keeps the token it registered`() = test {
        stubKeychain()
        whenever(wallet.registerPush(any(), any(), any())).thenAnswer {
            throw WalletException.NeedsUser(failure("push_relay_quota_exceeded"))
        }
        whenever(wallet.rotatePushKey(RELAY)).thenReturn(REGISTRATION)

        follow()

        assertEquals(TOKEN, kept)
    }

    @Test
    fun `a registration the identity left while it ran saves no token`() = test {
        stubKeychain()
        whenever(wallet.registerPush(any(), any(), any())).doSuspendableAnswer {
            sut.forget()
            REGISTRATION
        }

        follow()

        assertNull(kept)
    }

    @Test
    fun `a new token registers again`() = test {
        stubKeychain()
        follow()

        sut.onNewToken("new")
        runCurrent()

        verify(wallet).registerPush(RELAY, HOOK, "new")
        assertEquals("new", kept)
    }

    @Test
    fun `an unknown outcome is tried once more at once`() = test {
        stubKeychain()
        var calls = 0
        whenever(wallet.registerPush(any(), any(), any())).thenAnswer {
            if (calls++ < 2) throw WalletException.OutcomeUnknown(failure("timeout"))
            REGISTRATION
        }

        follow()

        verify(wallet, times(2)).registerPush(RELAY, HOOK, TOKEN)
        assertNull(kept)
    }

    @Test
    fun `a token from before a wipe is never registered for the next wallet`() = test {
        stubKeychain()
        sut.onNewToken("deleted")
        sut.forget()

        follow()

        verify(wallet).registerPush(RELAY, HOOK, TOKEN)
        verify(wallet, never()).registerPush(RELAY, HOOK, "deleted")
    }

    @Test
    fun `a relay that names no wait is tried again after the shortest one`() = test {
        stubKeychain()
        var calls = 0
        whenever(wallet.registerPush(any(), any(), any())).thenAnswer {
            if (calls++ == 0) throw WalletException.RetryLater(failure("push_relay_unavailable", retryAfterMs = 0u))
            REGISTRATION
        }
        follow()

        verify(wallet, times(1)).registerPush(RELAY, HOOK, TOKEN)
        advanceTimeBy(PaykitPush.MIN_RETRY_DELAY + 1.seconds)
        runCurrent()

        verify(wallet, times(2)).registerPush(RELAY, HOOK, TOKEN)
    }

    @Test
    fun `a token that could not be read is read again later`() = test {
        stubKeychain()
        var reads = 0
        token = { if (reads++ == 0) throw AppError("offline") else TOKEN }
        follow()

        verify(wallet, never()).registerPush(any(), any(), any())
        advanceTimeBy(PaykitPush.DEFAULT_RETRY_DELAY + 1.seconds)
        runCurrent()

        verify(wallet).registerPush(RELAY, HOOK, TOKEN)
        assertEquals(TOKEN, kept)
    }

    @Test
    fun `a registration not sent is tried again, waiting twice as long each time`() = test {
        stubKeychain()
        var calls = 0
        whenever(wallet.registerPush(any(), any(), any())).thenAnswer {
            when (calls++) {
                0 -> throw WalletException.NotSent(failure("offline"))
                1 -> throw WalletException.RetryLater(failure("record_read_owed"))
                else -> REGISTRATION
            }
        }
        follow()

        advanceTimeBy(PaykitPush.DEFAULT_RETRY_DELAY + 1.seconds)
        verify(wallet, times(2)).registerPush(RELAY, HOOK, TOKEN)
        advanceTimeBy(PaykitPush.DEFAULT_RETRY_DELAY * 2 - 2.seconds)
        verify(wallet, times(2)).registerPush(RELAY, HOOK, TOKEN)
        advanceTimeBy(2.seconds)
        runCurrent()

        verify(wallet, times(3)).registerPush(RELAY, HOOK, TOKEN)
        assertEquals(TOKEN, kept)
    }

    private fun failure(code: String, retryAfterMs: ULong? = null) = mock<WalletFailure> {
        on { code() } doReturn code
        on { retryAfterMs() } doReturn retryAfterMs
    }
}
