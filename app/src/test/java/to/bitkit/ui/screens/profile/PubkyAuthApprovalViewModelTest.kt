package to.bitkit.ui.screens.profile

import android.content.Context
import android.util.Log
import app.cash.turbine.test
import com.synonym.bitkitcore.PubkyCompanionClaimException
import com.synonym.bitkitcore.UsdtPaymentRequest
import com.synonym.bitkitcore.usdtParsePaymentRequest
import com.synonym.paykit.AppApprovalOutcome
import com.synonym.paykit.WalletException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.same
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.Endpoint
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitUsdt
import to.bitkit.models.PreparedWatchOnlyAccountClaim
import to.bitkit.models.PubkyAuthClaim
import to.bitkit.models.PubkyAuthClaim.Item
import to.bitkit.models.PubkyAuthPermission
import to.bitkit.models.PubkyAuthRequest
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyAuthShop
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.repositories.PubkyAlreadySignedInError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WatchOnlyAccountAuthorizationStartError
import to.bitkit.repositories.WatchOnlyAccountRepo
import to.bitkit.services.PubkyRingAuthTimeoutError
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PubkyAuthApprovalViewModelTest : BaseUnitTest() {
    companion object {
        private const val SHOP_LINK = "pubkyauth://signin_grant?cid=paykit.test&x-pubky-dispatch-request=a"
        private const val SELLER = "pubky8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        private val SHOP = PubkyAuthShop(appId = "07", label = "shop-1")
    }

    private val clientId = "paykit.test"
    private val context: Context = mock()
    private val profileFlow = MutableStateFlow<PubkyProfile?>(null)
    private val publicKeyFlow = MutableStateFlow<String?>(null)
    private val displayNameFlow = MutableStateFlow<String?>(null)
    private val displayImageUriFlow = MutableStateFlow<String?>(null)
    private val pubkyRepo: PubkyRepo = mock {
        on { profile } doReturn profileFlow
        on { publicKey } doReturn publicKeyFlow
        on { displayName } doReturn displayNameFlow
        on { displayImageUri } doReturn displayImageUriFlow
    }
    private val usdtEnabled = MutableStateFlow(true)
    private val usdtRepo: UsdtRepo = mock()
    private val existingAccounts = MutableStateFlow<List<WatchOnlyAccountRecord>>(emptyList())
    private val watchOnlyAccountRepo: WatchOnlyAccountRepo = mock {
        on { currentWalletAccounts } doReturn existingAccounts
    }

    private val shopOutcomes = MutableStateFlow<Map<String, AppApprovalOutcome>>(emptyMap())
    private val signInEnds = MutableSharedFlow<Unit>()
    private val paykitAppsRepo: PaykitAppsRepo = mock {
        on { outcomes } doAnswer { shopOutcomes.value }
        on { signInEnds } doReturn signInEnds
        onBlocking { awaitOutcome(any()) } doSuspendableAnswer { call ->
            shopOutcomes.map { it[call.getArgument<String>(0)] }.first { it != AppApprovalOutcome.PENDING }
        }
    }

    @Before
    fun setUp() {
        whenever(context.getString(R.string.profile__auth_approval_service_unconfirmed_title))
            .thenReturn("Not confirmed")
        whenever(context.getString(R.string.profile__auth_approval_service_unconfirmed)).thenReturn("Check the service")
        whenever(context.getString(R.string.profile__auth_approval_service_sign_in_again)).thenReturn("Sign in again")
        whenever { watchOnlyAccountRepo.hasIncompleteSetup(any()) }.thenReturn(false)
        whenever(context.getString(R.string.profile__auth_approval_service_unknown)).thenReturn("Unknown service")
        whenever(context.getString(R.string.profile__auth_approval_services_separator)).thenReturn(" and ")
        whenever(context.getString(R.string.profile__auth_error_title)).thenReturn("Authorization failed")
        whenever(
            context.getString(R.string.profile__auth_approval_watch_only_account_default_name, "paykit")
        ).thenReturn("paykit server")
    }

    @Test
    fun `initial state is loading`() {
        val sut = createSut()

        assertEquals(ApprovalState.Loading, sut.uiState.value.state)
    }

    @Test
    fun `watch-only authorization prepares and activates a new watch-only account`() = test {
        val authUrl = "pubkyauth://signin?x-bitkit-claim=watch-only-account-v1"
        val request = authRequest(
            authUrl,
            PubkyAuthClaim.REQUIRED_CAPABILITIES,
            PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1),
        )
        val pending = watchOnlyAccount()
        val prepared = PreparedWatchOnlyAccountClaim(pending, ByteArray(84))
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(Result.success(request))
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server")).thenReturn(prepared)
        whenever(watchOnlyAccountRepo.beginAuthorization(pending.id)).thenReturn(false)
        whenever(pubkyRepo.approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload))
            .thenReturn(Result.success(Unit))
        val sut = createSut()

        mockStatic(Log::class.java).use {
            sut.load(authUrl)
            advanceUntilIdle()
            assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
            sut.approveWatchOnlyConsent(authUrl)
            sut.confirmAuthorize(authUrl)
            advanceUntilIdle()
        }

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(watchOnlyAccountRepo) { prepareUnsignedClaim(authUrl, "paykit server") }
        verifyBlocking(watchOnlyAccountRepo, never()) { cancelAuthorization(any(), any()) }
        verifyBlocking(watchOnlyAccountRepo) { markActive(pending.id) }
    }

    @Test
    fun `canceling local auth does not allocate or change a watch-only account`() = test {
        val authUrl = "pubkyauth://signin?x-bitkit-claim=watch-only-account-v1"
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(
                authRequest(
                    authUrl,
                    PubkyAuthClaim.REQUIRED_CAPABILITIES,
                    PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1),
                ),
            ),
        )
        val sut = createSut()
        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.requestAuthorize(authUrl)
        advanceUntilIdle()
        sut.cancelLocalAuth(authUrl)
        sut.dismiss()
        advanceUntilIdle()

        verifyNoAccountChanges()
        verifyBlocking(pubkyRepo, never()) { approveAuthWithCompanionClaim(any(), any(), any()) }
    }

    @Test
    fun `authorization rejects a claim type that differs from the displayed consent`() = test {
        val authUrl = "pubkyauth://signin?x-bitkit-claim=watch-only-account-v1"
        val shown = authRequest(
            authUrl,
            PubkyAuthClaim.REQUIRED_CAPABILITIES,
            PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1),
        )
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(shown),
            Result.success(shown.copy(bitkitClaim = PubkyAuthClaim.BITCOIN_AND_USDT)),
        )
        val sut = createSut()
        mockStatic(Log::class.java).use {
            sut.load(authUrl)
            advanceUntilIdle()
            sut.approveWatchOnlyConsent(authUrl)
            sut.confirmAuthorize(authUrl)
            advanceUntilIdle()
        }
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        verifyBlocking(watchOnlyAccountRepo, never()) { prepareUnsignedClaim(any(), any(), anyOrNull()) }
        verifyBlocking(pubkyRepo, never()) { approveAuthWithCompanionClaim(any(), any(), any()) }
    }

    @Test
    fun `auth display public key omits pubky prefix`() {
        assertEquals("3rsd...w5xg", pubkyAuthDisplayPublicKey("pubky3rsd123456789w5xg"))
        assertEquals("3rsd...w5xg", pubkyAuthDisplayPublicKey("3rsd123456789w5xg"))
    }

    @Test
    fun `confirmAuthorize is ignored when load has not completed`() = test {
        val authUrl = "pubkyauth://signin?caps=/pub/bitkit.to/:rw"
        val capabilities = "/pub/bitkit.to/:rw"
        val sut = createSut()

        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Loading, sut.uiState.value.state)
        verifyBlocking(pubkyRepo, never()) { parseAuthUrl(authUrl) }
        verifyBlocking(pubkyRepo, never()) { approveAuth(authUrl, capabilities, clientId) }
    }

    @Test
    fun `confirmAuthorize ignores a stale auth URL after another request loads`() = test {
        val staleAuthUrl = "pubkyauth://signin?caps=/pub/stale/:rw"
        val currentAuthUrl = "pubkyauth://signin?caps=/pub/current/:rw"
        whenever { pubkyRepo.parseAuthUrl(currentAuthUrl) }.thenReturn(
            Result.success(authRequest(currentAuthUrl, "/pub/current/:rw")),
        )
        val sut = createSut()

        sut.load(currentAuthUrl)
        advanceUntilIdle()
        sut.confirmAuthorize(staleAuthUrl)
        advanceUntilIdle()

        assertEquals(currentAuthUrl, sut.uiState.value.authUrl)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        verifyBlocking(pubkyRepo, never()) { parseAuthUrl(staleAuthUrl) }
        verifyBlocking(pubkyRepo, never()) { approveAuth(staleAuthUrl, "/pub/current/:rw", clientId) }
    }

    @Test
    fun `superseded signup failure is logged without changing the current request`() = test {
        val authUrl = "pubkyauth://direct_signup?hs=homeserver"
        val currentAuthUrl = "pubkyauth://direct_signup?hs=current-homeserver"
        val request = PubkyAuthRequest.parseSignup(authUrl).getOrThrow()
        val currentRequest = PubkyAuthRequest.parseSignup(currentAuthUrl).getOrThrow()
        val approvalResult = CompletableDeferred<Result<Unit>>()
        val error = AppError("Signup approval failed")
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(Result.success(request))
        whenever(pubkyRepo.parseAuthUrl(currentAuthUrl)).thenReturn(Result.success(currentRequest))
        whenever(pubkyRepo.approveSignupAuth(request)).doSuspendableAnswer { approvalResult.await() }
        val sut = createSut()

        mockStatic(Log::class.java).use { log ->
            sut.load(authUrl)
            advanceUntilIdle()
            sut.confirmAuthorize(authUrl)
            runCurrent()
            assertEquals(ApprovalState.Authorizing, sut.uiState.value.state)
            verifyBlocking(pubkyRepo) { approveSignupAuth(request) }

            sut.load(currentAuthUrl)
            advanceUntilIdle()
            sut.requestAuthorize(currentAuthUrl)
            runCurrent()
            val currentState = sut.uiState.value
            assertEquals(currentAuthUrl, currentState.authUrl)
            assertEquals(ApprovalState.Authenticating, currentState.state)

            approvalResult.complete(Result.failure(error))
            advanceUntilIdle()

            log.verify { Log.e(eq("APP"), argThat { contains("PubkyAuthApprovalVM") }, same(error)) }
            assertEquals(currentState, sut.uiState.value)
        }
    }

    @Test
    fun `confirmAuthorize reparses the current URL and fails closed when it changes`() = test {
        val authUrl = "pubkyauth://signin?caps=/pub/current/:rw"
        val capabilities = "/pub/current/:rw"
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(authRequest(authUrl, capabilities)),
            Result.failure(IllegalArgumentException("request changed")),
        )
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        verifyBlocking(pubkyRepo, times(2)) { parseAuthUrl(authUrl) }
        verifyBlocking(pubkyRepo, never()) { approveAuth(authUrl, capabilities, clientId) }
    }

    @Test
    fun `confirmAuthorize fails closed when the relay differs from the one shown`() = test {
        val authUrl = "pubkyauth://signin?caps=/pub/current/:rw"
        val capabilities = "/pub/current/:rw"
        val shown = authRequest(authUrl, capabilities)
        whenever(context.getString(R.string.profile__auth_error_invalid_url)).thenReturn("Invalid link")
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(shown),
            Result.success(shown.copy(relay = "https://evil.example/inbox/")),
        )
        val sut = createSut()
        val toasts = mutableListOf<Toast>()
        val toastJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.load(authUrl)
        advanceUntilIdle()
        assertEquals("https://httprelay.pubky.app/inbox/", sut.uiState.value.relayUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertEquals("Invalid link", toasts.single().description)
        verifyBlocking(pubkyRepo, never()) { approveAuth(any(), any(), any()) }
        toastJob.cancel()
    }

    @Test
    fun `ordinary authorization uses the requested capabilities`() = test {
        val authUrl = "pubkyauth://signin?caps=/pub/example/:rw"
        val capabilities = "/pub/example/:rw"
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(authRequest(authUrl, capabilities)),
        )
        whenever { pubkyRepo.approveAuth(authUrl, capabilities, clientId) }.thenReturn(Result.success(Unit))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        assertEquals(clientId, sut.uiState.value.clientId)
        assertEquals("https://httprelay.pubky.app/inbox/", sut.uiState.value.relayUrl)
        verifyBlocking(pubkyRepo) { approveAuth(authUrl, capabilities, clientId) }
        verifyBlocking(pubkyRepo, never()) { approveAuthWithCompanionClaim(any(), any(), any()) }
        verifyBlocking(watchOnlyAccountRepo, never()) { prepareUnsignedClaim(any(), any(), anyOrNull()) }
    }

    @Test
    fun `request naming another pubky is refused before consent and never signed`() = test {
        val signer = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        val other = "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        val authUrl = "pubkyauth://signin_grant?caps=/pub/example/:rw&spk=$other"
        val capabilities = "/pub/example/:rw"
        publicKeyFlow.value = "pubky$signer"
        whenever(context.getString(R.string.profile__auth_error_other_pubky, "5jsj...tryo"))
            .thenReturn("This request is for 5jsj...tryo, not this wallet's pubky.")
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(authRequest(authUrl, capabilities).copy(expectedSigner = other)),
        )
        val sut = createSut()
        val toasts = mutableListOf<Toast>()
        val toastJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.effects.test {
            sut.load(authUrl)
            advanceUntilIdle()
            assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())

            sut.requestAuthorize(authUrl)
            sut.confirmAuthorize(authUrl)
            advanceUntilIdle()
            expectNoEvents()
        }

        assertEquals(ApprovalState.Loading, sut.uiState.value.state)
        assertEquals("This request is for 5jsj...tryo, not this wallet's pubky.", toasts.single().description)
        verifyBlocking(pubkyRepo, never()) { approveAuth(any(), any(), any()) }
        verifyBlocking(pubkyRepo, never()) { approveAuthWithCompanionClaim(any(), any(), any()) }
        verifyBlocking(pubkyRepo, never()) { approveSignupAuth(any()) }
        toastJob.cancel()
    }

    @Test
    fun `request for another pubky prepares nothing when this pubky was unknown at load`() = test {
        val other = "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        val authUrl = "pubkyauth://signin_grant?x-bitkit-claim=watch-only-account-v1&spk=$other"
        val request = authRequest(
            authUrl,
            PubkyAuthClaim.REQUIRED_CAPABILITIES,
            PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1),
        ).copy(expectedSigner = other)
        whenever(context.getString(R.string.profile__auth_error_other_pubky, "5jsj...tryo"))
            .thenReturn("This request is for 5jsj...tryo, not this wallet's pubky.")
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(Result.success(request))
        whenever { pubkyRepo.checkExpectedSigner(authUrl) }
            .thenReturn(Result.failure(PubkyAuthRequestError.SignerMismatch(other)))
        val sut = createSut()
        val toasts = mutableListOf<Toast>()
        val toastJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.load(authUrl)
        advanceUntilIdle()
        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
        sut.approveWatchOnlyConsent(authUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertEquals("This request is for 5jsj...tryo, not this wallet's pubky.", toasts.single().description)
        verifyNoAccountChanges()
        verifyBlocking(pubkyRepo, never()) { approveAuth(any(), any(), any()) }
        verifyBlocking(pubkyRepo, never()) { approveAuthWithCompanionClaim(any(), any(), any()) }
        toastJob.cancel()
    }

    @Test
    fun `expected signer and relay rules hold together`() = test {
        val signer = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        val other = "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        val relay = "https://httprelay.pubky.app/inbox/o'connor?token={abc}"
        val capabilities = "/pub/example/:rw"
        val matchingUrl = "pubkyauth://signin_grant?caps=/pub/example/:rw&spk=$signer"
        val otherUrl = "pubkyauth://signin_grant?caps=/pub/example/:rw&spk=$other"
        publicKeyFlow.value = "pubky$signer"
        whenever(context.getString(R.string.profile__auth_error_other_pubky, "5jsj...tryo"))
            .thenReturn("This request is for 5jsj...tryo, not this wallet's pubky.")
        listOf(matchingUrl to signer, otherUrl to other).forEach { (url, expectedSigner) ->
            val request = PubkyAuthRequest.parse(
                rawUrl = url,
                clientId = clientId,
                relay = relay,
                capabilities = capabilities,
            ).getOrThrow()
            assertEquals(expectedSigner, request.expectedSigner)
            assertEquals(relay, request.relayDisplayUrl)
            whenever { pubkyRepo.parseAuthUrl(url) }.thenReturn(Result.success(request))
        }
        val sut = createSut()

        sut.load(matchingUrl)
        advanceUntilIdle()
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertEquals(relay, sut.uiState.value.relayUrl)

        sut.effects.test {
            sut.load(otherUrl)
            advanceUntilIdle()
            assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
            sut.confirmAuthorize(otherUrl)
            advanceUntilIdle()
            expectNoEvents()
        }
        assertEquals(ApprovalState.Loading, sut.uiState.value.state)
        verifyBlocking(pubkyRepo, never()) { approveAuth(any(), any(), any()) }
    }

    @Test
    fun `invalid link naming another pubky shows the invalid link message`() = test {
        val authUrl = "pubkyauth://signin_grant?caps=/pub/example/:rw&relay=ftp%3A%2F%2Frelay.example%2Finbox%2F" +
            "&spk=5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        publicKeyFlow.value = "pubky8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        val invalidRelay = PubkyAuthRequest.parse(
            rawUrl = authUrl,
            clientId = clientId,
            relay = "ftp://relay.example/inbox/",
            capabilities = "/pub/example/:rw",
        )
        assertIs<PubkyAuthRequestError.InvalidUrl>(invalidRelay.exceptionOrNull())
        whenever(context.getString(R.string.profile__auth_error_invalid_url)).thenReturn("Invalid link")
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(invalidRelay)
        val sut = createSut()
        val toasts = mutableListOf<Toast>()
        val toastJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.effects.test {
            sut.load(authUrl)
            advanceUntilIdle()
            assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
        }

        assertEquals("Invalid link", toasts.single().description)
        verify(context, never()).getString(eq(R.string.profile__auth_error_other_pubky), any())
        toastJob.cancel()
    }

    @Test
    fun `request naming this pubky reaches consent and is approved`() = test {
        val signer = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        val authUrl = "pubkyauth://signin_grant?caps=/pub/example/:rw&spk=$signer"
        val capabilities = "/pub/example/:rw"
        publicKeyFlow.value = "pubky$signer"
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(authRequest(authUrl, capabilities).copy(expectedSigner = signer)),
        )
        whenever { pubkyRepo.approveAuth(authUrl, capabilities, clientId) }.thenReturn(Result.success(Unit))
        whenever { pubkyRepo.checkExpectedSigner(authUrl) }.thenReturn(Result.success(signer))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(pubkyRepo) { approveAuth(authUrl, capabilities, clientId) }
    }

    @Test
    fun `signup requires consent and local auth before registration`() = test {
        listOf("pubkyauth://direct_signup", "pubkyauth://signup", "pubkyring://signup", "pubkyauth://signup_grant")
            .forEach { prefix ->
                val authUrl = "$prefix?hs=homeserver" +
                    if (prefix.startsWith("pubkyring")) {
                        "&relay=https://relay.example/inbox/&secret=secret&caps=/pub/example/:rw"
                    } else {
                        ""
                    }
                val request = if (prefix.endsWith("signup_grant")) {
                    PubkyAuthRequest.parseGrantSignup(
                        rawUrl = authUrl,
                        clientId = clientId,
                        relay = "https://relay.example",
                        capabilities = "/pub/example/:rw",
                        homeserverPublicKey = "homeserver",
                    )
                } else {
                    PubkyAuthRequest.parseSignup(authUrl)
                }.getOrThrow()
                whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(Result.success(request))
                whenever(pubkyRepo.approveSignupAuth(request)).thenReturn(Result.success(Unit))
                val sut = createSut()

                sut.effects.test {
                    sut.load(authUrl)
                    advanceUntilIdle()
                    assertEquals("homeserver", sut.uiState.value.homeserverPublicKey)
                    verifyBlocking(pubkyRepo, never()) { approveSignupAuth(request) }

                    sut.requestAuthorize(authUrl)
                    advanceUntilIdle()
                    assertEquals(PubkyAuthApprovalEffect.RequestLocalAuth(authUrl), awaitItem())
                    val authenticatingState = sut.uiState.value
                    sut.load(authUrl)
                    sut.requestAuthorize(authUrl)
                    advanceUntilIdle()
                    assertEquals(authenticatingState, sut.uiState.value)
                    expectNoEvents()
                    verifyBlocking(pubkyRepo, never()) { approveSignupAuth(request) }
                    sut.cancelLocalAuth(authUrl)
                    assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
                    sut.load(authUrl)
                    advanceUntilIdle()
                    assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
                    verifyBlocking(pubkyRepo, never()) { approveSignupAuth(request) }

                    sut.requestAuthorize(authUrl)
                    advanceUntilIdle()
                    assertEquals(PubkyAuthApprovalEffect.RequestLocalAuth(authUrl), awaitItem())
                    sut.confirmAuthorize(authUrl)
                    advanceUntilIdle()
                    verifyBlocking(pubkyRepo) { approveSignupAuth(request) }
                    assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
                }
            }
    }

    @Test
    fun `grant signup with an existing identity authorizes without opening profile setup`() = test {
        val authUrl = "pubkyauth://signup_grant?hs=homeserver"
        val request = PubkyAuthRequest.parseGrantSignup(
            rawUrl = authUrl,
            clientId = clientId,
            relay = "https://relay.example",
            capabilities = "/pub/example/:rw",
            homeserverPublicKey = "homeserver",
        ).getOrThrow()
        publicKeyFlow.value = "pubky_existing"
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(Result.success(request))
        whenever(pubkyRepo.approveAuth(authUrl, request.capabilities, clientId)).thenReturn(Result.success(Unit))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(pubkyRepo) { approveAuth(authUrl, request.capabilities, clientId) }
        verifyBlocking(pubkyRepo, never()) { approveSignupAuth(any()) }
    }

    @Test
    fun `grant signup with only a stored key shows that identity and authorizes without identity creation`() = test {
        val authUrl = "pubkyauth://signup_grant?hs=homeserver"
        val request = PubkyAuthRequest.parseGrantSignup(
            rawUrl = authUrl,
            clientId = clientId,
            relay = "https://relay.example",
            capabilities = "/pub/example/:rw",
            homeserverPublicKey = "homeserver",
        ).getOrThrow()
        whenever(pubkyRepo.localIdentityPublicKey()).thenReturn("pubky_stored")
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(Result.success(request))
        whenever(pubkyRepo.approveAuth(authUrl, request.capabilities, clientId)).thenReturn(Result.success(Unit))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.createsIdentity)
        assertEquals("pubky_stored", sut.uiState.value.profile?.publicKey)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(pubkyRepo) { approveAuth(authUrl, request.capabilities, clientId) }
        verifyBlocking(pubkyRepo, never()) { approveSignupAuth(any()) }
    }

    @Test
    fun `terminal signup outcomes allow the same URL to reload for consent`() = test {
        listOf(Result.success(Unit), Result.failure(PubkyAlreadySignedInError)).forEach { outcome ->
            val authUrl = "pubkyauth://direct_signup?hs=homeserver"
            val request = PubkyAuthRequest.parseSignup(authUrl).getOrThrow()
            whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(Result.success(request))
            whenever(pubkyRepo.approveSignupAuth(request)).thenReturn(outcome)
            whenever(context.getString(R.string.pubky_auth__already_signed_in)).thenReturn("Already signed in")
            val sut = createSut()

            sut.effects.test {
                sut.load(authUrl)
                advanceUntilIdle()
                sut.confirmAuthorize(authUrl)
                advanceUntilIdle()
                assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
                clearInvocations(pubkyRepo)

                sut.load(authUrl)
                advanceUntilIdle()

                assertEquals(authUrl, sut.uiState.value.authUrl)
                assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
                verifyBlocking(pubkyRepo) { parseAuthUrl(authUrl) }
                verifyBlocking(pubkyRepo, never()) { approveSignupAuth(request) }
                expectNoEvents()
                sut.requestAuthorize(authUrl)
                advanceUntilIdle()
                assertEquals(PubkyAuthApprovalEffect.RequestLocalAuth(authUrl), awaitItem())
            }
        }
    }

    @Test
    fun `Ring signup delegates registration and authorization to Pubky repository`() = test {
        val authUrl = "pubkyring://signup?hs=homeserver"
        val request = authRequest(
            authUrl = authUrl,
            capabilities = "/pub/example/:rw",
        )
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(Result.success(request))
        whenever(pubkyRepo.approveSignupAuth(request)).thenReturn(Result.success(Unit))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        verifyBlocking(pubkyRepo) { approveSignupAuth(request) }
        verifyBlocking(pubkyRepo, never()) { approveAuth(any(), any(), any()) }
    }

    @Test
    fun `load exposes watch-only account claim for approval`() = test {
        val authUrl = "pubkyauth://signin?caps=${PubkyAuthClaim.REQUIRED_CAPABILITIES}"
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(
                authRequest(
                    authUrl = authUrl,
                    capabilities = PubkyAuthClaim.REQUIRED_CAPABILITIES,
                    bitkitClaim = PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1),
                ),
            ),
        )
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
        assertEquals(PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1), sut.uiState.value.bitkitClaim)

        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()
        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)

        sut.approveWatchOnlyConsent(authUrl)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)

        sut.requestAuthorize(authUrl)
        runCurrent()
        assertEquals(ApprovalState.Authenticating, sut.uiState.value.state)

        sut.cancelLocalAuth(authUrl)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)

        sut.returnToPreviousStep(authUrl)
        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
    }

    @Test
    fun `watch-only authorization delivers the account companion claim`() = test {
        val authUrl = "pubkyauth://signin?secret=request&caps=${PubkyAuthClaim.REQUIRED_CAPABILITIES}"
        val capabilities = PubkyAuthClaim.REQUIRED_CAPABILITIES
        val prepared = PreparedWatchOnlyAccountClaim(
            account = watchOnlyAccount(),
            payload = ByteArray(84),
        )
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(authRequest(authUrl, capabilities, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1))),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server")).thenReturn(prepared)
        whenever(watchOnlyAccountRepo.beginAuthorization(prepared.account.id)).thenReturn(false)
        whenever {
            pubkyRepo.approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload)
        }.thenReturn(Result.success(Unit))
        whenever { watchOnlyAccountRepo.markActive(prepared.account.id) }.thenReturn(Unit)
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(watchOnlyAccountRepo) { prepareUnsignedClaim(authUrl, "paykit server") }
        verifyBlocking(pubkyRepo) {
            approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload)
        }
        verifyBlocking(pubkyRepo, times(2)) { parseAuthUrl(authUrl) }
        verifyBlocking(pubkyRepo, never()) { approveAuth(authUrl, capabilities, clientId) }
        verifyBlocking(watchOnlyAccountRepo) { beginAuthorization(prepared.account.id) }
        verifyBlocking(watchOnlyAccountRepo) { markActive(prepared.account.id) }
    }

    @Test
    fun `duplicate confirmations start one companion authorization`() = test {
        val authUrl = "pubkyauth://signin?secret=request&caps=${PubkyAuthClaim.REQUIRED_CAPABILITIES}"
        val capabilities = PubkyAuthClaim.REQUIRED_CAPABILITIES
        val prepared = PreparedWatchOnlyAccountClaim(
            account = watchOnlyAccount(),
            payload = ByteArray(84),
        )
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(authRequest(authUrl, capabilities, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1))),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server")).thenReturn(prepared)
        whenever(watchOnlyAccountRepo.beginAuthorization(prepared.account.id)).thenReturn(false)
        whenever {
            pubkyRepo.approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload)
        }.thenReturn(Result.success(Unit))
        whenever { watchOnlyAccountRepo.markActive(prepared.account.id) }.thenReturn(Unit)
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.confirmAuthorize(authUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(watchOnlyAccountRepo, times(1)) { prepareUnsignedClaim(authUrl, "paykit server") }
        verifyBlocking(watchOnlyAccountRepo, times(1)) { beginAuthorization(prepared.account.id) }
        verifyBlocking(pubkyRepo, times(1)) {
            approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload)
        }
        verifyBlocking(watchOnlyAccountRepo, times(1)) { markActive(prepared.account.id) }
    }

    @Test
    fun `switching requests and reopening during companion approval does not start another authorization`() = test {
        val authUrl = "pubkyauth://signin?secret=request&caps=${PubkyAuthClaim.REQUIRED_CAPABILITIES}"
        val capabilities = PubkyAuthClaim.REQUIRED_CAPABILITIES
        val secondAuthUrl = "pubkyauth://signin?caps=/pub/second/:rw"
        val secondCapabilities = "/pub/second/:rw"
        val prepared = PreparedWatchOnlyAccountClaim(
            account = watchOnlyAccount(),
            payload = ByteArray(84),
        )
        val approvalResult = CompletableDeferred<Result<Unit>>()
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(authRequest(authUrl, capabilities, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1))),
        )
        whenever { pubkyRepo.parseAuthUrl(secondAuthUrl) }.thenReturn(
            Result.success(authRequest(secondAuthUrl, secondCapabilities)),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server")).thenReturn(prepared)
        whenever(watchOnlyAccountRepo.beginAuthorization(prepared.account.id)).thenReturn(false)
        whenever {
            pubkyRepo.approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload)
        }
            .doSuspendableAnswer { approvalResult.await() }
        whenever { watchOnlyAccountRepo.markActive(prepared.account.id) }.thenReturn(Unit)
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.confirmAuthorize(authUrl)
        runCurrent()
        assertEquals(ApprovalState.Authorizing, sut.uiState.value.state)

        sut.load(secondAuthUrl)
        advanceUntilIdle()
        assertEquals(secondAuthUrl, sut.uiState.value.authUrl)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        sut.confirmAuthorize(secondAuthUrl)
        runCurrent()
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)

        sut.load(authUrl)
        sut.confirmAuthorize(authUrl)
        runCurrent()
        assertEquals(authUrl, sut.uiState.value.authUrl)
        assertEquals(ApprovalState.Authorizing, sut.uiState.value.state)
        approvalResult.complete(Result.success(Unit))
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(pubkyRepo, times(2)) { parseAuthUrl(authUrl) }
        verifyBlocking(pubkyRepo, times(1)) { parseAuthUrl(secondAuthUrl) }
        verifyBlocking(watchOnlyAccountRepo, times(1)) { prepareUnsignedClaim(authUrl, "paykit server") }
        verifyBlocking(watchOnlyAccountRepo, times(1)) { beginAuthorization(prepared.account.id) }
        verifyBlocking(pubkyRepo, times(1)) {
            approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload)
        }
        verifyBlocking(pubkyRepo, never()) { approveAuth(secondAuthUrl, secondCapabilities, clientId) }
        verifyBlocking(watchOnlyAccountRepo, times(1)) { markActive(prepared.account.id) }
    }

    @Test
    fun `companion delivery failure does not approve normal auth or activate account`() = test {
        val authUrl = "pubkyauth://signin?secret=request&caps=${PubkyAuthClaim.REQUIRED_CAPABILITIES}"
        val capabilities = PubkyAuthClaim.REQUIRED_CAPABILITIES
        val prepared = PreparedWatchOnlyAccountClaim(
            account = watchOnlyAccount(),
            payload = ByteArray(84),
        )
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(authRequest(authUrl, capabilities, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1))),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server")).thenReturn(prepared)
        whenever(watchOnlyAccountRepo.beginAuthorization(prepared.account.id)).thenReturn(false)
        whenever {
            pubkyRepo.approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload)
        }
            .thenReturn(Result.failure(IllegalStateException("Relay delivery failed")))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        verifyBlocking(pubkyRepo, never()) { approveAuth(authUrl, capabilities, clientId) }
        verifyBlocking(watchOnlyAccountRepo) { beginAuthorization(prepared.account.id) }
        verifyBlocking(watchOnlyAccountRepo) { cancelAuthorization(prepared.account.id) }
        verifyBlocking(watchOnlyAccountRepo, never()) { markActive(prepared.account.id) }
    }

    @Test
    fun `a first approval that times out keeps the account it may have delivered tracked`() = test {
        val authUrl = "pubkyauth://signin?secret=request&caps=${PubkyAuthClaim.REQUIRED_CAPABILITIES}"
        val capabilities = PubkyAuthClaim.REQUIRED_CAPABILITIES
        val prepared = PreparedWatchOnlyAccountClaim(account = watchOnlyAccount(), payload = ByteArray(84))
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(authRequest(authUrl, capabilities, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1))),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server")).thenReturn(prepared)
        whenever(watchOnlyAccountRepo.beginAuthorization(prepared.account.id)).thenReturn(false)
        whenever { pubkyRepo.approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload) }
            .thenReturn(Result.failure(AppError(PubkyRingAuthTimeoutError())))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        verifyBlocking(watchOnlyAccountRepo) {
            cancelAuthorization(prepared.account.id, preserveAuthorizingState = true)
        }
        verifyBlocking(watchOnlyAccountRepo, never()) { markActive(prepared.account.id) }
    }

    @Test
    fun `retry delivery failure keeps a previously delivered account authorizing`() = test {
        val authUrl = "pubkyauth://signin?secret=request&caps=${PubkyAuthClaim.REQUIRED_CAPABILITIES}"
        val capabilities = PubkyAuthClaim.REQUIRED_CAPABILITIES
        val prepared = PreparedWatchOnlyAccountClaim(
            account = watchOnlyAccount().copy(
                isTrackingEnabled = true,
                setupState = WatchOnlyAccountSetupState.Authorizing,
            ),
            payload = ByteArray(84),
        )
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(authRequest(authUrl, capabilities, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1))),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server")).thenReturn(prepared)
        whenever(watchOnlyAccountRepo.beginAuthorization(prepared.account.id)).thenReturn(true)
        whenever {
            pubkyRepo.approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload)
        }
            .thenReturn(Result.failure(IllegalStateException("Relay delivery failed")))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        verifyBlocking(watchOnlyAccountRepo) { beginAuthorization(prepared.account.id) }
        verifyBlocking(watchOnlyAccountRepo) {
            cancelAuthorization(prepared.account.id, preserveAuthorizingState = true)
        }
        verifyBlocking(watchOnlyAccountRepo, never()) { markActive(prepared.account.id) }
    }

    @Test
    fun `tracking preparation failure unloads account without attempting approval`() = test {
        val authUrl = "pubkyauth://signin?secret=request&caps=${PubkyAuthClaim.REQUIRED_CAPABILITIES}"
        val prepared = PreparedWatchOnlyAccountClaim(
            account = watchOnlyAccount(),
            payload = ByteArray(84),
        )
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(
                authRequest(
                    authUrl,
                    PubkyAuthClaim.REQUIRED_CAPABILITIES,
                    PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1),
                ),
            ),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server")).thenReturn(prepared)
        whenever(watchOnlyAccountRepo.beginAuthorization(prepared.account.id))
            .thenThrow(IllegalStateException("Wallet sync failed"))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        verifyBlocking(watchOnlyAccountRepo) { cancelAuthorization(prepared.account.id) }
        verifyBlocking(pubkyRepo, never()) {
            approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload)
        }
        verifyBlocking(watchOnlyAccountRepo, never()) { markActive(prepared.account.id) }
    }

    @Test
    fun `tracking failure uses the current authorizing disposition`() = test {
        val authUrl = "pubkyauth://signin?secret=request&caps=${PubkyAuthClaim.REQUIRED_CAPABILITIES}"
        val prepared = PreparedWatchOnlyAccountClaim(
            account = watchOnlyAccount(),
            payload = ByteArray(84),
        )
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(
                authRequest(
                    authUrl,
                    PubkyAuthClaim.REQUIRED_CAPABILITIES,
                    PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1),
                ),
            ),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server")).thenReturn(prepared)
        whenever(watchOnlyAccountRepo.beginAuthorization(prepared.account.id)).doSuspendableAnswer {
            throw WatchOnlyAccountAuthorizationStartError(
                preserveAuthorizingState = true,
                cause = IllegalStateException("Wallet sync failed"),
            )
        }
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        verifyBlocking(watchOnlyAccountRepo) {
            cancelAuthorization(prepared.account.id, preserveAuthorizingState = true)
        }
        verifyBlocking(pubkyRepo, never()) {
            approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload)
        }
    }

    @Test
    fun `retry after process restart reuses account and repeats authorization`() = test {
        val authUrl = "pubkyauth://signin?secret=request&caps=${PubkyAuthClaim.REQUIRED_CAPABILITIES}"
        val prepared = PreparedWatchOnlyAccountClaim(
            account = watchOnlyAccount(),
            payload = ByteArray(84),
        )
        val retryPrepared = prepared.copy(
            account = prepared.account.copy(
                isTrackingEnabled = true,
                setupState = WatchOnlyAccountSetupState.Authorizing,
            ),
        )
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(
                authRequest(
                    authUrl,
                    PubkyAuthClaim.REQUIRED_CAPABILITIES,
                    PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1),
                ),
            ),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server"))
            .thenReturn(prepared, retryPrepared)
        whenever(watchOnlyAccountRepo.beginAuthorization(prepared.account.id)).thenReturn(false, true)
        whenever {
            pubkyRepo.approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload)
        }.thenReturn(Result.success(Unit))
        whenever { watchOnlyAccountRepo.markActive(prepared.account.id) }
            .thenThrow(IllegalStateException("Persistence failed"))
            .thenReturn(Unit)
        val initialSut = createSut()

        initialSut.load(authUrl)
        advanceUntilIdle()
        initialSut.approveWatchOnlyConsent(authUrl)
        initialSut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Authorize, initialSut.uiState.value.state)
        verifyBlocking(watchOnlyAccountRepo) { beginAuthorization(prepared.account.id) }
        verifyBlocking(watchOnlyAccountRepo, never()) { cancelAuthorization(prepared.account.id) }

        val restartedSut = createSut()
        restartedSut.load(authUrl)
        advanceUntilIdle()
        restartedSut.approveWatchOnlyConsent(authUrl)
        restartedSut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, restartedSut.uiState.value.state)
        verifyBlocking(watchOnlyAccountRepo, times(2)) { prepareUnsignedClaim(authUrl, "paykit server") }
        verifyBlocking(watchOnlyAccountRepo, times(2)) { beginAuthorization(prepared.account.id) }
        verifyBlocking(pubkyRepo, times(2)) {
            approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload)
        }
        verifyBlocking(watchOnlyAccountRepo, times(2)) { markActive(prepared.account.id) }
    }

    @Test
    fun `receiving details share exactly the requested assets`() = test {
        val address = "0x1111111111111111111111111111111111111111"
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<UsdtPaymentRequest> { usdtParsePaymentRequest(address) }
                .thenReturn(UsdtPaymentRequest(address, null, null))
            val endpoint = PaykitUsdt.endpoint(address)
            whenever(usdtRepo.paymentEndpoint()).thenReturn(Result.success(endpoint))
            for (claim in listOf(PubkyAuthClaim.USDT_ADDRESS_V1, PubkyAuthClaim.BITCOIN_AND_USDT)) {
                clearInvocations(watchOnlyAccountRepo)
                val url = "pubkyauth://signin_grant?x-bitkit-claim=${claim.wireValue}"
                whenever(
                    pubkyRepo.parseAuthUrl(url)
                ).thenReturn(Result.success(authRequest(url, PubkyAuthClaim.REQUIRED_CAPABILITIES, claim)))
                val prepared = PreparedWatchOnlyAccountClaim(watchOnlyAccount(), byteArrayOf(1))
                whenever(watchOnlyAccountRepo.prepareUnsignedClaim(url, "paykit server")).thenReturn(prepared)
                whenever(watchOnlyAccountRepo.beginAuthorization(prepared.account.id)).thenReturn(false)
                var shared: ByteArray? = null
                whenever(pubkyRepo.approveAuthWithCompanionClaim(eq(url), eq(clientId), any()))
                    .thenAnswer {
                        shared = it.getArgument(2)
                        Result.success(Unit)
                    }
                val sut = createSut()
                sut.load(url)
                advanceUntilIdle()
                assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
                sut.approveWatchOnlyConsent(url)
                assertTrue(sut.uiState.value.canAuthorize)
                sut.confirmAuthorize(url)
                advanceUntilIdle()
                assertEquals(ApprovalState.Success, sut.uiState.value.state)
                val details = Json.parseToJsonElement(checkNotNull(shared).decodeToString()).jsonObject
                val usdt = details.getValue("usdt-arbitrum-address").jsonObject
                assertEquals(address, usdt.getValue("value").jsonPrimitive.content)
                assertEquals(PaykitUsdt.CHAIN_ID, usdt.getValue("chain_id").jsonPrimitive.content)
                assertEquals(PaykitUsdt.TOKEN, usdt.getValue("token").jsonPrimitive.content)
                assertEquals(
                    if (claim.sharesBitcoin) {
                        setOf(
                            "bitcoin_account",
                            "usdt-arbitrum-address"
                        )
                    } else {
                        setOf("usdt-arbitrum-address")
                    },
                    details.keys
                )
                if (claim.sharesBitcoin) {
                    assertEquals(
                        prepared.account.xpub,
                        details.getValue("bitcoin_account").jsonObject.getValue("xpub").jsonPrimitive.content
                    )
                    verifyBlocking(watchOnlyAccountRepo) { markActive(prepared.account.id) }
                } else {
                    verifyBlocking(watchOnlyAccountRepo, never()) { prepareUnsignedClaim(any(), any(), anyOrNull()) }
                }
            }
        }
    }

    @Test
    fun `disabled combined authorization shares Bitcoin only`() = test {
        usdtEnabled.value = false
        val url = stubCombinedAuthorization()
        var shared: ByteArray? = null
        whenever(pubkyRepo.approveAuthWithCompanionClaim(eq(url), eq(clientId), any())).thenAnswer {
            shared = it.getArgument(2)
            Result.success(Unit)
        }
        val sut = createSut()
        sut.load(url)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showsReceivingDetails)
        assertFalse(sut.uiState.value.showsUsdtDetails)
        sut.approveWatchOnlyConsent(url)
        sut.setShareUsdt(true)
        assertFalse(sut.uiState.value.shareUsdt)
        assertTrue(sut.uiState.value.canAuthorize)
        sut.confirmAuthorize(url)
        advanceUntilIdle()
        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        assertEquals(
            setOf("bitcoin_account"),
            Json.parseToJsonElement(checkNotNull(shared).decodeToString()).jsonObject.keys
        )
        verifyNoInteractions(usdtRepo)
    }

    @Test
    fun `USDT-only authorization is unavailable when disabled or its address cannot be loaded`() = test {
        val url = "pubkyauth://signin_grant?x-bitkit-claim=usdt-address-v1"
        whenever(pubkyRepo.parseAuthUrl(url)).thenReturn(
            Result.success(authRequest(url, PubkyAuthClaim.REQUIRED_CAPABILITIES, PubkyAuthClaim.USDT_ADDRESS_V1))
        )
        usdtEnabled.value = false
        val sut = createSut()
        sut.load(url)
        advanceUntilIdle()
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertFalse(sut.uiState.value.showsReceivingDetails)
        assertFalse(sut.uiState.value.canAuthorize)
        sut.confirmAuthorize(url)
        advanceUntilIdle()
        verifyNoInteractions(usdtRepo)
        verifyBlocking(pubkyRepo, never()) { approveAuthWithCompanionClaim(any(), any(), any()) }

        usdtEnabled.value = true
        whenever(usdtRepo.paymentEndpoint()).thenReturn(Result.failure(AppError("Unavailable")))
        sut.load(url)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(url)
        assertTrue(sut.uiState.value.usdtUnavailable)
        assertFalse(sut.uiState.value.canAuthorize)
        sut.confirmAuthorize(url)
        advanceUntilIdle()
        verifyBlocking(pubkyRepo, never()) { approveAuthWithCompanionClaim(any(), any(), any()) }
    }

    private suspend fun stubCombinedAuthorization(): String {
        val claim = PubkyAuthClaim.BITCOIN_AND_USDT
        val url = "pubkyauth://signin_grant?x-bitkit-claim=${claim.wireValue}"
        whenever(pubkyRepo.parseAuthUrl(url)).thenReturn(
            Result.success(authRequest(url, PubkyAuthClaim.REQUIRED_CAPABILITIES, claim))
        )
        val prepared = PreparedWatchOnlyAccountClaim(watchOnlyAccount(), byteArrayOf(1))
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(url, "paykit server")).thenReturn(prepared)
        whenever(watchOnlyAccountRepo.beginAuthorization(prepared.account.id)).thenReturn(false)
        return url
    }

    @Test
    fun `re-approval preselects no account and shares a picked one again`() = test {
        val authUrl = "pubkyauth://signin?x-bitkit-claim=watch-only-account-v1"
        val request = authRequest(
            authUrl,
            PubkyAuthClaim.REQUIRED_CAPABILITIES,
            PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1),
        )
        val untracked = activeAccount(id = "old", accountIndex = 1, isTrackingEnabled = false, createdAt = 3)
        val tracked = activeAccount(id = "tracked", accountIndex = 2, createdAt = 1)
        val newer = activeAccount(id = "newer", accountIndex = 3, createdAt = 2)
        val other = activeAccount(id = "other", accountIndex = 4, name = "shop server", createdAt = 4)
        existingAccounts.value = listOf(untracked, tracked, newer, other, watchOnlyAccount())
        val prepared = PreparedWatchOnlyAccountClaim(newer, ByteArray(84))
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(Result.success(request))
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server", newer.id)).thenReturn(prepared)
        whenever(pubkyRepo.approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload))
            .thenReturn(Result.success(Unit))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)

        assertEquals(ApprovalState.ChooseAccount, sut.uiState.value.state)
        assertEquals(listOf(untracked, tracked, newer, other), sut.uiState.value.existingAccounts)
        assertEquals(null, sut.uiState.value.selectedAccountId)

        sut.selectAccount(authUrl, newer.id)
        sut.confirmAccountChoice(authUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(watchOnlyAccountRepo) { trackReusedAccount(newer.id) }
        verifyBlocking(watchOnlyAccountRepo, never()) { beginAuthorization(any()) }
        verifyBlocking(watchOnlyAccountRepo, never()) { markActive(any()) }
    }

    @Test
    fun `a picked account stays selected after going back`() = test {
        val authUrl = "pubkyauth://signin?x-bitkit-claim=watch-only-account-v1"
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(
                authRequest(authUrl, PubkyAuthClaim.REQUIRED_CAPABILITIES, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1)),
            ),
        )
        existingAccounts.value = listOf(activeAccount(id = "other", accountIndex = 1, name = "shop server"))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)

        assertEquals(ApprovalState.ChooseAccount, sut.uiState.value.state)
        assertEquals(null, sut.uiState.value.selectedAccountId)

        sut.selectAccount(authUrl, "other")
        sut.confirmAccountChoice(authUrl)
        sut.returnToPreviousStep(authUrl)
        assertEquals(ApprovalState.ChooseAccount, sut.uiState.value.state)
        assertEquals("other", sut.uiState.value.selectedAccountId)
        sut.returnToPreviousStep(authUrl)
        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
    }

    @Test
    fun `choosing a new account beside existing ones sets up a new account`() = test {
        val authUrl = "pubkyauth://signin?x-bitkit-claim=watch-only-account-v1"
        existingAccounts.value = listOf(activeAccount(id = "old", accountIndex = 1))
        val prepared = PreparedWatchOnlyAccountClaim(watchOnlyAccount(), ByteArray(84))
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(
                authRequest(authUrl, PubkyAuthClaim.REQUIRED_CAPABILITIES, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1)),
            ),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server", null)).thenReturn(prepared)
        whenever(watchOnlyAccountRepo.beginAuthorization(prepared.account.id)).thenReturn(false)
        whenever(pubkyRepo.approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload))
            .thenReturn(Result.success(Unit))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.selectAccount(authUrl, null)
        sut.confirmAccountChoice(authUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(watchOnlyAccountRepo) { beginAuthorization(prepared.account.id) }
        verifyBlocking(watchOnlyAccountRepo) { markActive(prepared.account.id) }
        verifyBlocking(watchOnlyAccountRepo, never()) { trackReusedAccount(any()) }
    }

    @Test
    fun `reused account stays tracked when authorization fails before delivery`() = test {
        val authUrl = "pubkyauth://signin?x-bitkit-claim=watch-only-account-v1"
        val reused = activeAccount(id = "old", accountIndex = 1, isTrackingEnabled = false)
        existingAccounts.value = listOf(reused)
        val prepared = PreparedWatchOnlyAccountClaim(reused, ByteArray(84))
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(
                authRequest(authUrl, PubkyAuthClaim.REQUIRED_CAPABILITIES, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1)),
            ),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server", reused.id)).thenReturn(prepared)
        whenever(pubkyRepo.approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload))
            .thenReturn(Result.failure(IllegalStateException("relay unreachable")))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.selectAccount(authUrl, reused.id)
        sut.confirmAccountChoice(authUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        verifyBlocking(watchOnlyAccountRepo) { trackReusedAccount(reused.id) }
        verifyBlocking(watchOnlyAccountRepo, never()) { setTrackingEnabled(reused.id, false) }
        verifyBlocking(watchOnlyAccountRepo, never()) { cancelAuthorization(any(), any()) }
        assertTrue(sut.uiState.value.showsAccountChoice)
    }

    @Test
    fun `reused account that cannot be tracked is not sent`() = test {
        val authUrl = "pubkyauth://signin?x-bitkit-claim=watch-only-account-v1"
        val reused = activeAccount(id = "old", accountIndex = 1, isTrackingEnabled = false)
        existingAccounts.value = listOf(reused)
        val prepared = PreparedWatchOnlyAccountClaim(reused, ByteArray(84))
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(
                authRequest(authUrl, PubkyAuthClaim.REQUIRED_CAPABILITIES, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1)),
            ),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server", reused.id)).thenReturn(prepared)
        whenever(watchOnlyAccountRepo.trackReusedAccount(reused.id))
            .thenThrow(IllegalStateException("node stopped"))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.selectAccount(authUrl, reused.id)
        sut.confirmAccountChoice(authUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        verifyBlocking(pubkyRepo, never()) { approveAuthWithCompanionClaim(any(), any(), any()) }
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertTrue(sut.uiState.value.showsAccountChoice)
    }

    @Test
    fun `unfinished setup for the request skips the account choice`() = test {
        val authUrl = "pubkyauth://signin?x-bitkit-claim=watch-only-account-v1"
        existingAccounts.value = listOf(activeAccount(id = "old", accountIndex = 1))
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(
                authRequest(authUrl, PubkyAuthClaim.REQUIRED_CAPABILITIES, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1)),
            ),
        )
        whenever(watchOnlyAccountRepo.hasIncompleteSetup(authUrl)).thenReturn(true)
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertTrue(sut.uiState.value.existingAccounts.isEmpty())
    }

    @Test
    fun `unreadable server accounts end the request before consent`() = test {
        val authUrl = "pubkyauth://signin?x-bitkit-claim=watch-only-account-v1"
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(
                authRequest(authUrl, PubkyAuthClaim.REQUIRED_CAPABILITIES, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1)),
            ),
        )
        whenever(watchOnlyAccountRepo.hasIncompleteSetup(authUrl)).thenThrow(IllegalStateException("store"))
        val sut = createSut()
        val toasts = mutableListOf<Toast>()
        val toastJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.effects.test {
            sut.load(authUrl)
            advanceUntilIdle()
            assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
        }

        assertEquals(ApprovalState.Loading, sut.uiState.value.state)
        assertEquals("Authorization failed", toasts.single().title)
        verifyNoAccountChanges()
        toastJob.cancel()
    }

    @Test
    fun `Earn sharing choice survives approval and back navigation`() = test {
        val url = stubCombinedAuthorization()
        whenever(usdtRepo.paymentEndpoint()).thenReturn(
            Result.success(Endpoint(MethodId.UsdtArbitrum, "reviewed-address", rawPayload = "{}"))
        )
        val sut = createSut()
        sut.load(url)
        advanceUntilIdle()
        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
        assertTrue(sut.uiState.value.shareUsdt)
        sut.setShareUsdt(false)
        sut.approveWatchOnlyConsent(url)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertFalse(sut.uiState.value.shareUsdt)
        assertTrue(sut.uiState.value.canAuthorize)
        sut.returnToPreviousStep(url)
        assertFalse(sut.uiState.value.shareUsdt)
        sut.setShareUsdt(true)
        assertTrue(sut.uiState.value.shareUsdt)
        sut.approveWatchOnlyConsent(url)
        assertTrue(sut.uiState.value.shareUsdt)
    }

    @Test
    fun `combined authorization rechecks USDT preference after Bitcoin account preparation`() = test {
        val url = stubCombinedAuthorization()
        val endpoint = Endpoint(MethodId.UsdtArbitrum, "reviewed-address", rawPayload = "{}")
        whenever(usdtRepo.paymentEndpoint()).thenReturn(Result.success(endpoint))
        val prepared = PreparedWatchOnlyAccountClaim(watchOnlyAccount(), byteArrayOf(1))
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(url, "paykit server")).thenAnswer {
            usdtEnabled.value = false
            prepared
        }
        var shared: ByteArray? = null
        whenever(pubkyRepo.approveAuthWithCompanionClaim(eq(url), eq(clientId), any())).thenAnswer {
            shared = it.getArgument(2)
            Result.success(Unit)
        }
        val sut = createSut()
        sut.load(url)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(url)
        assertTrue(sut.uiState.value.canAuthorize)
        sut.confirmAuthorize(url)
        advanceUntilIdle()
        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        assertFalse(sut.uiState.value.shareUsdt)
        assertEquals(
            setOf("bitcoin_account"),
            Json.parseToJsonElement(checkNotNull(shared).decodeToString()).jsonObject.keys
        )
    }

    @Test
    fun `enabling USDT in an open combined authorization loads its address without opting in`() = test {
        usdtEnabled.value = false
        val url = stubCombinedAuthorization()
        whenever(usdtRepo.paymentEndpoint()).thenReturn(
            Result.success(Endpoint(MethodId.UsdtArbitrum, "reviewed-address", rawPayload = "{}"))
        )
        val sut = createSut()
        sut.load(url)
        advanceUntilIdle()
        usdtEnabled.value = true
        advanceUntilIdle()
        assertTrue(sut.uiState.value.showsUsdtDetails)
        assertEquals("reviewed-address", sut.uiState.value.usdtAddress)
        assertFalse(sut.uiState.value.shareUsdt)
        assertTrue(sut.uiState.value.canAuthorize)
        sut.setShareUsdt(true)
        assertTrue(sut.uiState.value.shareUsdt)
        sut.setShareUsdt(false)
        usdtEnabled.value = false
        advanceUntilIdle()
        usdtEnabled.value = true
        advanceUntilIdle()
        assertEquals("reviewed-address", sut.uiState.value.usdtAddress)
        assertFalse(sut.uiState.value.shareUsdt)
    }

    @Test
    fun `enabling USDT in an open required authorization loads its receiving details`() = test {
        usdtEnabled.value = false
        val url = "pubkyauth://signin_grant?x-bitkit-claim=usdt-address-v1"
        whenever(pubkyRepo.parseAuthUrl(url)).thenReturn(
            Result.success(authRequest(url, PubkyAuthClaim.REQUIRED_CAPABILITIES, PubkyAuthClaim.USDT_ADDRESS_V1))
        )
        whenever(usdtRepo.paymentEndpoint()).thenReturn(
            Result.success(Endpoint(MethodId.UsdtArbitrum, "reviewed-address", rawPayload = "{}"))
        )
        val sut = createSut()
        sut.load(url)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.canAuthorize)
        usdtEnabled.value = true
        advanceUntilIdle()
        assertEquals("reviewed-address", sut.uiState.value.usdtAddress)
        assertFalse(sut.uiState.value.usdtUnavailable)
        assertTrue(sut.uiState.value.canAuthorize)
        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
    }

    @Test
    fun `reused account stays tracked and pinned when authorization fails after delivery`() = test {
        val authUrl = "pubkyauth://signin?x-bitkit-claim=watch-only-account-v1"
        val reused = activeAccount(id = "old", accountIndex = 1, isTrackingEnabled = false)
        existingAccounts.value = listOf(reused)
        val prepared = PreparedWatchOnlyAccountClaim(reused, ByteArray(84))
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(
                authRequest(authUrl, PubkyAuthClaim.REQUIRED_CAPABILITIES, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1)),
            ),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server", reused.id)).thenReturn(prepared)
        whenever(pubkyRepo.approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload)).thenReturn(
            Result.failure(PubkyCompanionClaimException.AuthorizationFailure("AuthToken delivery failed")),
        )
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.selectAccount(authUrl, reused.id)
        sut.confirmAccountChoice(authUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        verifyBlocking(watchOnlyAccountRepo) { trackReusedAccount(reused.id) }
        verifyBlocking(watchOnlyAccountRepo, never()) { setTrackingEnabled(reused.id, false) }
        verifyBlocking(watchOnlyAccountRepo, never()) { cancelAuthorization(any(), any()) }
        verifyBlocking(watchOnlyAccountRepo, never()) { markActive(any()) }
        assertFalse(sut.uiState.value.showsAccountChoice)

        sut.selectAccount(authUrl, null)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        verifyBlocking(watchOnlyAccountRepo, times(2)) { prepareUnsignedClaim(authUrl, "paykit server", reused.id) }
        verifyBlocking(watchOnlyAccountRepo, never()) { prepareUnsignedClaim(authUrl, "paykit server", null) }
    }

    @Test
    fun `reused account stays pinned when its approval times out`() = test {
        val authUrl = "pubkyauth://signin?x-bitkit-claim=watch-only-account-v1"
        val reused = activeAccount(id = "old", accountIndex = 1, isTrackingEnabled = false)
        existingAccounts.value = listOf(reused)
        val prepared = PreparedWatchOnlyAccountClaim(reused, ByteArray(84))
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(
                authRequest(authUrl, PubkyAuthClaim.REQUIRED_CAPABILITIES, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1)),
            ),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server", reused.id)).thenReturn(prepared)
        whenever(pubkyRepo.approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload))
            .thenReturn(Result.failure(AppError(PubkyRingAuthTimeoutError())))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.selectAccount(authUrl, reused.id)
        sut.confirmAccountChoice(authUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        verifyBlocking(watchOnlyAccountRepo, never()) { setTrackingEnabled(reused.id, false) }
        verifyBlocking(watchOnlyAccountRepo, never()) { markActive(any()) }
        assertFalse(sut.uiState.value.showsAccountChoice)
    }

    @Test
    fun `unavailable optional address can be skipped or retried`() = test {
        val url = "pubkyauth://signin_grant?x-bitkit-claim=usdt-address-v1"
        whenever(
            pubkyRepo.parseAuthUrl(url)
        ).thenReturn(
            Result.success(
                authRequest(url, PubkyAuthClaim.REQUIRED_CAPABILITIES, PubkyAuthClaim.BITCOIN_AND_USDT)
            )
        )
        whenever(usdtRepo.paymentEndpoint()).thenReturn(Result.failure(AppError("Unavailable")))
        val sut = createSut()
        sut.load(url)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.canAuthorize)
        assertFalse(sut.uiState.value.shareUsdt)
        assertTrue(sut.uiState.value.usdtUnavailable)
        sut.setShareUsdt(true)
        assertFalse(sut.uiState.value.canAuthorize)
        sut.approveWatchOnlyConsent(url)
        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
        val endpoint = Endpoint(
            methodId = MethodId.UsdtArbitrum,
            value = "reviewed-address",
            rawPayload = "{}"
        )
        whenever(usdtRepo.paymentEndpoint()).thenReturn(Result.success(endpoint))
        sut.loadUsdtAddress(url)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.canAuthorize)
        assertFalse(sut.uiState.value.usdtUnavailable)
    }

    @Test
    fun `unfinished new account after a failed authorization drops the account choice`() = test {
        val authUrl = "pubkyauth://signin?x-bitkit-claim=watch-only-account-v1"
        existingAccounts.value = listOf(activeAccount(id = "old", accountIndex = 1))
        val prepared = PreparedWatchOnlyAccountClaim(watchOnlyAccount(), ByteArray(84))
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(
                authRequest(authUrl, PubkyAuthClaim.REQUIRED_CAPABILITIES, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1)),
            ),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server", null)).thenReturn(prepared)
        whenever(watchOnlyAccountRepo.beginAuthorization(prepared.account.id)).thenReturn(false)
        whenever(pubkyRepo.approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload)).thenReturn(
            Result.failure(PubkyCompanionClaimException.AuthorizationFailure("AuthToken delivery failed")),
        )
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.selectAccount(authUrl, null)
        sut.confirmAccountChoice(authUrl)
        whenever(watchOnlyAccountRepo.hasIncompleteSetup(authUrl)).thenReturn(true)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()
        sut.returnToPreviousStep(authUrl)

        assertFalse(sut.uiState.value.showsAccountChoice)
        assertNotEquals(ApprovalState.ChooseAccount, sut.uiState.value.state)
    }

    @Test
    fun `wrapped post-delivery authorization failure keeps account authorizing for retry`() = test {
        val authUrl = "pubkyauth://signin?secret=request&caps=${PubkyAuthClaim.REQUIRED_CAPABILITIES}"
        val capabilities = PubkyAuthClaim.REQUIRED_CAPABILITIES
        val prepared = PreparedWatchOnlyAccountClaim(
            account = watchOnlyAccount(),
            payload = ByteArray(84),
        )
        val authorizationError = PubkyCompanionClaimException.AuthorizationFailure(
            "AuthToken delivery failed"
        )
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(
            Result.success(authRequest(authUrl, capabilities, PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1))),
        )
        whenever(watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, "paykit server")).thenReturn(prepared)
        whenever(watchOnlyAccountRepo.beginAuthorization(prepared.account.id)).thenReturn(false)
        whenever(pubkyRepo.approveAuthWithCompanionClaim(authUrl, clientId, prepared.payload))
            .thenReturn(Result.failure(AppError(authorizationError)))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        sut.approveWatchOnlyConsent(authUrl)
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        verifyBlocking(watchOnlyAccountRepo) { beginAuthorization(prepared.account.id) }
        verifyBlocking(watchOnlyAccountRepo, never()) { cancelAuthorization(prepared.account.id) }
        verifyBlocking(watchOnlyAccountRepo, never()) { markActive(prepared.account.id) }
    }

    @Test
    fun `a shop is approved by Paykit and never as an ordinary sign-in`() = test {
        whenever(paykitAppsRepo.approve(SHOP_LINK, SHOP, SELLER))
            .thenReturn(Result.success(AppApprovalOutcome.COMPLETED))
        val sut = createSut()

        authorizeShop(sut)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isShop)
        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(paykitAppsRepo, times(1)) { approve(SHOP_LINK, SHOP, SELLER) }
        verifyBlocking(pubkyRepo, never()) { approveAuth(any(), any(), any()) }
        verifyNoAccountChanges()
    }

    @Test
    fun `a shop is approved for the pubky its sheet showed, not for one signed in since`() = test {
        whenever(paykitAppsRepo.approve(any(), any(), anyOrNull()))
            .thenReturn(Result.success(AppApprovalOutcome.COMPLETED))
        whenever(pubkyRepo.parseAuthUrl(SHOP_LINK)).thenReturn(Result.success(shopRequest(SHOP_LINK)))
        // One of Ring's, whose session isn't restored yet.
        whenever(pubkyRepo.storedIdentityPublicKey()).thenReturn(SELLER)
        val sut = createSut()

        sut.load(SHOP_LINK)
        advanceUntilIdle()
        assertEquals(SELLER, sut.uiState.value.profile?.publicKey)
        publicKeyFlow.value = "pubky5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()

        verifyBlocking(paykitAppsRepo) { approve(SHOP_LINK, SHOP, SELLER) }
    }

    @Test
    fun `a shop's link for another pubky than a stored one is refused before it is shown`() = test {
        val other = "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        whenever(context.getString(R.string.profile__auth_error_other_pubky, "5jsj...tryo")).thenReturn("Not yours")
        // One of Ring's, whose session isn't restored yet.
        whenever(pubkyRepo.storedIdentityPublicKey()).thenReturn(SELLER)
        whenever(pubkyRepo.parseAuthUrl(SHOP_LINK))
            .thenReturn(Result.success(shopRequest(SHOP_LINK).copy(expectedSigner = other)))
        val sut = createSut()

        ToastEventBus.events.test {
            sut.effects.test {
                sut.load(SHOP_LINK)
                assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
            }
            assertEquals("Not yours", awaitItem().description)
        }
        assertEquals(ApprovalState.Loading, sut.uiState.value.state)
    }

    @Test
    fun `a shop that changed since it was shown is not approved`() = test {
        val shown = shopRequest(SHOP_LINK)
        whenever(pubkyRepo.parseAuthUrl(SHOP_LINK)).thenReturn(
            Result.success(shown),
            Result.success(shown.copy(shop = SHOP.copy(appId = "08"))),
        )
        val sut = createSut()
        sut.load(SHOP_LINK)
        advanceUntilIdle()
        mockStatic(Log::class.java).use {
            sut.confirmAuthorize(SHOP_LINK)
            advanceUntilIdle()
        }

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        verifyBlocking(paykitAppsRepo, never()) { approve(any(), any(), anyOrNull()) }
    }

    @Test
    fun `an approval that takes over five seconds says that Bitkit finishes it`() = test {
        val outcome = CompletableDeferred<Result<AppApprovalOutcome>>()
        whenever(paykitAppsRepo.approve(SHOP_LINK, SHOP, SELLER)).doSuspendableAnswer { outcome.await() }
        val sut = createSut()

        authorizeShop(sut)
        advanceTimeBy(4.seconds)
        assertFalse(sut.uiState.value.isFinishing)
        advanceTimeBy(2.seconds)
        assertTrue(sut.uiState.value.isFinishing)
        assertEquals(ApprovalState.Authorizing, sut.uiState.value.state)

        outcome.complete(Result.success(AppApprovalOutcome.COMPLETED))
        advanceUntilIdle()
        assertEquals(ApprovalState.Success, sut.uiState.value.state)
    }

    @Test
    fun `a pending approval stays on the sheet, blocks no other request and ends with the resumed outcome`() = test {
        val sut = createSut()

        leavePending(sut)
        assertFinishing(sut)
        shopOutcomes.value = mapOf(SHOP.appId to AppApprovalOutcome.COMPLETED)
        advanceUntilIdle()
        assertEquals(ApprovalState.Success, sut.uiState.value.state)

        val otherUrl = "pubkyauth://signin?caps=/pub/other/:rw"
        whenever(pubkyRepo.parseAuthUrl(otherUrl)).thenReturn(Result.success(authRequest(otherUrl, "/pub/other/:rw")))
        whenever(pubkyRepo.approveAuth(otherUrl, "/pub/other/:rw", clientId)).thenReturn(Result.success(Unit))
        sut.load(otherUrl)
        advanceUntilIdle()
        sut.confirmAuthorize(otherUrl)
        advanceUntilIdle()
        verifyBlocking(pubkyRepo) { approveAuth(otherUrl, "/pub/other/:rw", clientId) }
    }

    @Test
    fun `a sheet that is left and opened again shows its running approval and makes no other one`() = test {
        val outcome = CompletableDeferred<Result<AppApprovalOutcome>>()
        whenever(paykitAppsRepo.approve(SHOP_LINK, SHOP, SELLER)).doSuspendableAnswer { outcome.await() }
        val sut = createSut()
        authorizeShop(sut)
        loadOther(sut)
        advanceTimeBy(6.seconds)

        sut.load(SHOP_LINK)
        sut.confirmAuthorize(SHOP_LINK)
        runCurrent()
        assertFinishing(sut)

        loadOther(sut)
        shopOutcomes.value = mapOf(SHOP.appId to AppApprovalOutcome.PENDING)
        outcome.complete(Result.success(AppApprovalOutcome.PENDING))
        advanceUntilIdle()

        sut.load(SHOP_LINK)
        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()
        assertFinishing(sut)

        shopOutcomes.value = mapOf(SHOP.appId to AppApprovalOutcome.COMPLETED)
        advanceUntilIdle()
        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(paykitAppsRepo, times(1)) { approve(any(), any(), anyOrNull()) }
    }

    @Test
    fun `an approval that completes after its sheet was closed is told by a toast`() = test {
        whenever(context.getString(R.string.profile__auth_approval_success)).thenReturn("Authorized")
        val outcomes = List(3) { CompletableDeferred<Result<AppApprovalOutcome>>() }
        val answers = outcomes.iterator()
        whenever(paykitAppsRepo.approve(SHOP_LINK, SHOP, SELLER)).doSuspendableAnswer { answers.next().await() }
        val sut = createSut()

        ToastEventBus.events.test {
            authorizeShop(sut)
            sut.onSheetClosed(SHOP_LINK)
            outcomes[0].complete(Result.success(AppApprovalOutcome.COMPLETED))
            assertEquals("Authorized", awaitItem().title)

            authorizeShop(sut)
            loadOther(sut)
            sut.onSheetClosed(SHOP_LINK)
            outcomes[1].complete(Result.success(AppApprovalOutcome.COMPLETED))
            assertEquals("Authorized", awaitItem().title)

            // Closed and opened again, the sheet shows it itself.
            authorizeShop(sut)
            sut.onSheetClosed(SHOP_LINK)
            sut.load(SHOP_LINK)
            outcomes[2].complete(Result.success(AppApprovalOutcome.COMPLETED))
            advanceUntilIdle()
            assertEquals(ApprovalState.Success, sut.uiState.value.state)
            expectNoEvents()
        }
    }

    @Test
    fun `the end of a pending approval is told once, on its sheet or by a toast when that is closed`() = test {
        whenever(context.getString(R.string.profile__auth_approval_success)).thenReturn("Authorized")

        ToastEventBus.events.test {
            val open = createSut()
            leavePending(open)
            shopOutcomes.value = mapOf(SHOP.appId to AppApprovalOutcome.COMPLETED)
            advanceUntilIdle()
            assertEquals(ApprovalState.Success, open.uiState.value.state)
            expectNoEvents()

            val closed = createSut()
            leavePending(closed)
            closed.onSheetClosed(SHOP_LINK)
            shopOutcomes.value = mapOf(SHOP.appId to AppApprovalOutcome.COMPLETED)
            assertEquals("Authorized", awaitItem().title)
            advanceUntilIdle()
            expectNoEvents()
        }
    }

    @Test
    fun `a pending approval Paykit no longer names closes its open sheet and says to check the service`() = test {
        ToastEventBus.events.test {
            val open = createSut()
            leavePending(open)
            open.effects.test {
                shopOutcomes.value = emptyMap()
                assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
            }
            val toast = awaitItem()
            assertEquals("Not confirmed" to "Check the service", toast.title to toast.description)

            val closed = createSut()
            leavePending(closed)
            closed.onSheetClosed(SHOP_LINK)
            shopOutcomes.value = emptyMap()
            advanceUntilIdle()
            expectNoEvents()
        }
    }

    @Test
    fun `a pending approval is gone with the sign-in it was made in, also when the next one has its own`() = test {
        ToastEventBus.events.test {
            val open = createSut()
            leavePending(open)
            open.effects.test {
                signInEnds.emit(Unit)
                assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
            }
            assertEquals(PubkyAuthApprovalUiState(), open.uiState.value)

            val closed = createSut()
            leavePending(closed)
            closed.onSheetClosed(SHOP_LINK)
            signInEnds.emit(Unit)
            closed.load(SHOP_LINK)
            advanceUntilIdle()
            assertEquals(ApprovalState.Authorize, closed.uiState.value.state)
            assertFalse(closed.uiState.value.isFinishing)

            shopOutcomes.value = mapOf(SHOP.appId to AppApprovalOutcome.COMPLETED)
            advanceUntilIdle()
            assertEquals(ApprovalState.Authorize, closed.uiState.value.state)
            expectNoEvents()
        }
    }

    @Test
    fun `an approval that outlasts its sign-in shows and tells nothing in the next one`() = test {
        val ends = listOf(
            Result.success(AppApprovalOutcome.COMPLETED),
            Result.success(AppApprovalOutcome.UNCONFIRMED),
            Result.success(AppApprovalOutcome.PENDING),
            Result.failure(PaykitWalletClosedError()),
        )
        for (end in ends) {
            val outcome = CompletableDeferred<Result<AppApprovalOutcome>>()
            whenever(paykitAppsRepo.approve(SHOP_LINK, SHOP, SELLER)).doSuspendableAnswer { outcome.await() }
            val sut = createSut()
            ToastEventBus.events.test {
                authorizeShop(sut)
                signInEnds.emit(Unit)
                sut.load(SHOP_LINK)
                advanceUntilIdle()
                assertEquals(ApprovalState.Authorize, sut.uiState.value.state)

                outcome.complete(end)
                advanceUntilIdle()
                assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
                assertFalse(sut.uiState.value.isFinishing)
                expectNoEvents()
            }

            whenever(paykitAppsRepo.approve(SHOP_LINK, SHOP, SELLER))
                .thenReturn(Result.success(AppApprovalOutcome.COMPLETED))
            sut.confirmAuthorize(SHOP_LINK)
            advanceUntilIdle()
            assertEquals(ApprovalState.Success, sut.uiState.value.state)
        }
    }

    @Test
    fun `an ordinary sign-in goes on when a sign-in ends`() = test {
        val sut = createSut()
        loadOther(sut)

        signInEnds.emit(Unit)

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
    }

    @Test
    fun `a pending approval does not stand for a new link of the same shop`() = test {
        val sut = createSut()
        leavePending(sut)

        val newLink = "$SHOP_LINK-2"
        whenever(pubkyRepo.parseAuthUrl(newLink)).thenReturn(Result.success(shopRequest(newLink)))
        sut.load(newLink)
        advanceUntilIdle()

        assertEquals(newLink, sut.uiState.value.authUrl)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertFalse(sut.uiState.value.isFinishing)
    }

    @Test
    fun `a dropped approval is asked again when its link is opened again, and never made by itself`() = test {
        shopOutcomes.value = mapOf(SHOP.appId to AppApprovalOutcome.DROPPED)
        whenever(paykitAppsRepo.approve(SHOP_LINK, SHOP, SELLER)).thenReturn(Result.success(AppApprovalOutcome.DROPPED))
        val sut = createSut()
        authorizeShop(sut)
        advanceUntilIdle()

        sut.load(SHOP_LINK)
        advanceUntilIdle()

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        verifyBlocking(paykitAppsRepo, times(1)) { approve(any(), any(), anyOrNull()) }
    }

    @Test
    fun `an unconfirmed or dropped approval closes the sheet and says what to do`() = test {
        val expected = mapOf(
            AppApprovalOutcome.UNCONFIRMED to ("Not confirmed" to "Check the service"),
            AppApprovalOutcome.DROPPED to ("Authorization failed" to "Sign in again"),
        )
        for ((outcome, texts) in expected) {
            whenever(paykitAppsRepo.approve(SHOP_LINK, SHOP, SELLER)).thenReturn(Result.success(outcome))
            val sut = createSut()
            ToastEventBus.events.test {
                sut.effects.test {
                    authorizeShop(sut)
                    assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
                }
                val toast = awaitItem()
                assertEquals(texts, toast.title to toast.description)
            }
        }
    }

    @Test
    fun `a link Paykit refuses for good closes the sheet and says why`() = test {
        whenever(context.getString(R.string.profile__auth_error_invalid_url)).thenReturn("Invalid link")
        val expected = mapOf(
            WalletException.InvalidInput("sign-in link relay") to "Invalid link",
            WalletException.ApprovalRefused() to "Sign in again",
        )
        for ((error, text) in expected) {
            whenever(paykitAppsRepo.approve(SHOP_LINK, SHOP, SELLER)).thenReturn(Result.failure(error))
            val sut = createSut()
            ToastEventBus.events.test {
                sut.effects.test {
                    authorizeShop(sut)
                    assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
                }
                assertEquals(text, awaitItem().description)
            }
        }
        verifyNoAccountChanges()
    }

    @Test
    fun `an approval another device has to give keeps the sheet open and says so`() = test {
        whenever(context.getString(R.string.pubky_auth__service_other_signer)).thenReturn("Approve it there")
        whenever(paykitAppsRepo.approve(SHOP_LINK, SHOP, SELLER))
            .thenReturn(Result.failure(WalletException.NotSigner()))
        val sut = createSut()

        ToastEventBus.events.test {
            authorizeShop(sut)
            assertEquals("Approve it there", awaitItem().description)
        }
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
    }

    @Test
    fun `an approval that failed before the grant can be tried again`() = test {
        whenever(paykitAppsRepo.approve(SHOP_LINK, SHOP, SELLER)).thenReturn(
            Result.failure(PaykitWalletClosedError()),
            Result.success(AppApprovalOutcome.COMPLETED),
        )
        val sut = createSut()

        mockStatic(Log::class.java).use { authorizeShop(sut) }
        advanceUntilIdle()
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertFalse(sut.uiState.value.isFinishing)
        verifyBlocking(paykitAppsRepo, times(1)) { approve(SHOP_LINK, SHOP, SELLER) }

        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()
        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(paykitAppsRepo, times(2)) { approve(SHOP_LINK, SHOP, SELLER) }
    }

    private suspend fun verifyNoAccountChanges() {
        verify(watchOnlyAccountRepo, never()).prepareUnsignedClaim(any(), any(), anyOrNull())
        verify(watchOnlyAccountRepo, never()).beginAuthorization(any())
        verify(watchOnlyAccountRepo, never()).trackReusedAccount(any())
        verify(watchOnlyAccountRepo, never()).markActive(any())
    }

    private fun activeAccount(
        id: String,
        accountIndex: Int,
        name: String = "paykit server",
        isTrackingEnabled: Boolean = true,
        createdAt: Long = 1,
    ) = watchOnlyAccount().copy(
        id = id,
        accountIndex = accountIndex,
        name = name,
        isTrackingEnabled = isTrackingEnabled,
        createdAt = createdAt,
        setupState = WatchOnlyAccountSetupState.Active,
    )

    private fun createSut() = PubkyAuthApprovalViewModel(
        context = context,
        pubkyRepo = pubkyRepo,
        watchOnlyAccountRepo = watchOnlyAccountRepo,
        usdtRepo = usdtRepo,
        usdtPreferences = mock { on { enabled }.thenReturn(usdtEnabled) },
        paykitAppsRepo = paykitAppsRepo,
    )

    private fun shopRequest(authUrl: String) =
        authRequest(authUrl, "/pub/pubky-dispatch/v1/apps/0707.json:rw").copy(shop = SHOP)

    private suspend fun TestScope.loadOther(sut: PubkyAuthApprovalViewModel) {
        val url = "pubkyauth://signin?caps=/pub/other/:rw"
        whenever(pubkyRepo.parseAuthUrl(url)).thenReturn(Result.success(authRequest(url, "/pub/other/:rw")))
        sut.load(url)
        runCurrent()
        assertEquals(url, sut.uiState.value.authUrl)
    }

    private fun assertFinishing(sut: PubkyAuthApprovalViewModel) {
        assertEquals(SHOP_LINK, sut.uiState.value.authUrl)
        assertEquals(ApprovalState.Authorizing, sut.uiState.value.state)
        assertTrue(sut.uiState.value.isFinishing)
    }

    private suspend fun TestScope.leavePending(sut: PubkyAuthApprovalViewModel) {
        shopOutcomes.value = mapOf(SHOP.appId to AppApprovalOutcome.PENDING)
        whenever(paykitAppsRepo.approve(SHOP_LINK, SHOP, SELLER)).thenReturn(Result.success(AppApprovalOutcome.PENDING))
        authorizeShop(sut)
        advanceUntilIdle()
    }

    private suspend fun TestScope.authorizeShop(sut: PubkyAuthApprovalViewModel) {
        publicKeyFlow.value = SELLER
        whenever(pubkyRepo.parseAuthUrl(SHOP_LINK)).thenReturn(Result.success(shopRequest(SHOP_LINK)))
        sut.load(SHOP_LINK)
        advanceUntilIdle()
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        sut.confirmAuthorize(SHOP_LINK)
        runCurrent()
    }

    private fun authRequest(
        authUrl: String,
        capabilities: String,
        bitkitClaim: PubkyAuthClaim? = null,
        clientId: String = this.clientId,
    ) = PubkyAuthRequest(
        rawUrl = authUrl,
        clientId = clientId,
        relay = "https://httprelay.pubky.app/inbox/",
        capabilities = capabilities,
        permissions = listOf(PubkyAuthPermission(path = "/pub/paykit/", accessLevel = "rw")),
        serviceNames = listOf("paykit"),
        bitkitClaim = bitkitClaim,
        homeserverPublicKey = if (PubkyAuthRequest.isSignupUrl(authUrl)) "homeserver" else null,
    )

    private fun watchOnlyAccount() = WatchOnlyAccountRecord(
        id = "account-id",
        walletIndex = 0,
        accountIndex = 1,
        addressType = "nativeSegwit",
        xpub = "xpub",
        requestFingerprint = "request",
        createdAt = 1,
        name = "paykit server",
        isTrackingEnabled = false,
        setupState = WatchOnlyAccountSetupState.PendingDelivery,
    )
}
