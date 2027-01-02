package to.bitkit.ui.screens.profile

import android.content.Context
import android.util.Log
import app.cash.turbine.test
import com.synonym.bitkitcore.PubkyCompanionClaimException
import com.synonym.paykit.AppApprovalOutcome
import com.synonym.paykit.WalletException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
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
import to.bitkit.data.PubkyCachedProfile
import to.bitkit.models.Endpoint
import to.bitkit.models.MethodId
import to.bitkit.models.PubkyAuthClaim
import to.bitkit.models.PubkyAuthPermission
import to.bitkit.models.PubkyAuthRequest
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyAuthShop
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.repositories.PaykitApprovalAskedAgain
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.repositories.PubkyAlreadySignedInError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WatchOnlyAccountRepo
import to.bitkit.services.paykit.PaykitRingShopState
import to.bitkit.services.paykit.PaykitRingShopTimedOutError
import to.bitkit.services.paykit.PaykitShopAnswer
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.usecases.ConnectShopUseCase
import to.bitkit.usecases.ShopAnswerGoneError
import to.bitkit.usecases.ShopChoice
import to.bitkit.usecases.ShopSheet
import to.bitkit.usecases.ShopSheetClosedError
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PubkyAuthApprovalViewModelTest : BaseUnitTest() {
    companion object {
        private const val SHOP_LINK = "pubkyauth://signin_grant?cid=paykit.test&x-pubky-dispatch-request=a"
        private const val SELLER = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        private val SHOP = PubkyAuthShop(appId = "07", label = "shop-1", requestHash = "0a")
    }

    private val clientId = "paykit.test"
    private val context: Context = mock()
    private val profileFlow = MutableStateFlow<PubkyProfile?>(null)
    private val publicKeyFlow = MutableStateFlow<String?>(null)
    private val cachedProfileFlow = MutableStateFlow<PubkyCachedProfile?>(null)
    private val displayNameFlow = MutableStateFlow<String?>(null)
    private val displayImageUriFlow = MutableStateFlow<String?>(null)
    private val pubkyRepo: PubkyRepo = mock {
        on { profile } doReturn profileFlow
        on { publicKey } doReturn publicKeyFlow
        on { cachedProfile } doReturn cachedProfileFlow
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
        onBlocking { following<Any?>(any(), any()) } doSuspendableAnswer {
            it.getArgument<suspend () -> Any?>(1).invoke()
        }
        onBlocking { awaitOutcome(any()) } doSuspendableAnswer { call ->
            shopOutcomes.mapNotNull { it[call.getArgument<String>(0)] }.first { it != AppApprovalOutcome.PENDING }
        }
    }
    private val isUnlocked = MutableStateFlow(true)
    private val isAskingRing = MutableStateFlow(false)
    private val linksReadyAfterRing = MutableSharedFlow<String>()
    private val connectShop: ConnectShopUseCase = mock {
        on { isAskingRing } doReturn isAskingRing
        on { linksReadyAfterRing } doReturn linksReadyAfterRing
    }

    @Before
    fun setUp() {
        whenever { connectShop.readyAfterRing(any()) }.thenReturn(Result.success(null))
        whenever { connectShop(any(), any(), any()) }.thenReturn(Result.success(AppApprovalOutcome.COMPLETED))
        whenever(context.getString(R.string.profile__auth_approval_service_unconfirmed_title))
            .thenReturn("Not confirmed")
        whenever(context.getString(R.string.profile__auth_approval_service_unconfirmed)).thenReturn("Check the service")
        whenever(context.getString(R.string.profile__auth_approval_service_sign_in_again)).thenReturn("Sign in again")
        whenever { watchOnlyAccountRepo.hasIncompleteSetup(any(), anyOrNull()) }.thenReturn(false)
        whenever(context.getString(R.string.profile__auth_approval_service_unknown)).thenReturn("Unknown service")
        whenever(context.getString(R.string.profile__auth_approval_services_separator)).thenReturn(" and ")
        whenever(context.getString(R.string.profile__auth_error_title)).thenReturn("Authorization failed")
        whenever(context.getString(R.string.profile__auth_approval_authorizing)).thenReturn("Authorizing")
        whenever(context.getString(R.string.profile__auth_approval_service_finishing)).thenReturn("Bitkit finishes")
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
            val currentState = sut.uiState.value
            assertEquals(currentAuthUrl, currentState.authUrl)
            assertEquals(ApprovalState.Authorize, currentState.state)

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
        verifyBlocking(connectShop, never()) { invoke(any(), any(), any()) }
    }

    @Test
    fun `open approval card clears stale cached and live profiles on deletion without changing authorization`() = test {
        val signer = "pubky$SELLER"
        val authUrl = "pubkyauth://signin?caps=/pub/example/:rw"
        val capabilities = "/pub/example/:rw"
        publicKeyFlow.value = signer
        cachedProfileFlow.value = PubkyCachedProfile(signer, "Old Name", "pubky://old-avatar")
        whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(Result.success(authRequest(authUrl, capabilities)))
        whenever { pubkyRepo.approveAuth(authUrl, capabilities, clientId) }.thenReturn(Result.success(Unit))
        val sut = createSut()

        sut.load(authUrl)
        advanceUntilIdle()
        assertEquals("Old Name", sut.uiState.value.profile?.name)
        assertEquals("pubky://old-avatar", sut.uiState.value.profile?.imageUrl)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)

        // Confirmed deletion clears cached profile metadata while the card stays open.
        cachedProfileFlow.value = null
        runCurrent()

        val afterCachedDelete = sut.uiState.value.profile
        assertEquals(signer, afterCachedDelete?.publicKey)
        assertEquals(PubkyProfile.forDisplay(signer, null, null).name, afterCachedDelete?.name)
        assertEquals(null, afterCachedDelete?.imageUrl)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertEquals(clientId, sut.uiState.value.clientId)

        // Live profile arrives, then confirmed deletion clears the live profile too.
        profileFlow.value = PubkyProfile.forDisplay(SELLER, "Live Alice", "pubky://live-alice")
        runCurrent()
        assertEquals(signer, sut.uiState.value.profile?.publicKey)
        assertEquals("Live Alice", sut.uiState.value.profile?.name)
        assertEquals("pubky://live-alice", sut.uiState.value.profile?.imageUrl)

        profileFlow.value = null
        cachedProfileFlow.value = null
        runCurrent()
        assertEquals(signer, sut.uiState.value.profile?.publicKey)
        assertEquals(PubkyProfile.forDisplay(signer, null, null).name, sut.uiState.value.profile?.name)
        assertEquals(null, sut.uiState.value.profile?.imageUrl)

        // Authorization still completes normally for the same request.
        sut.confirmAuthorize(authUrl)
        advanceUntilIdle()
        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(pubkyRepo) { approveAuth(authUrl, capabilities, clientId) }
    }

    @Test
    fun `open approval card preserves transient cache and blocks cross-owner leaks across sign-out and switches`() =
        test {
            val signer = "pubky$SELLER"
            val other = "pubky5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
            val authUrl = "pubkyauth://signin?caps=/pub/example/:rw"
            val capabilities = "/pub/example/:rw"
            publicKeyFlow.value = signer
            cachedProfileFlow.value = PubkyCachedProfile(signer, "Cached Alice", "pubky://cached-alice")
            whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(Result.success(authRequest(authUrl, capabilities)))
            val sut = createSut()

            sut.load(authUrl)
            advanceUntilIdle()
            assertEquals("Cached Alice", sut.uiState.value.profile?.name)
            assertEquals("pubky://cached-alice", sut.uiState.value.profile?.imageUrl)

            // Transient failure leaves cachedProfile intact while live profile remains null.
            profileFlow.value = null
            cachedProfileFlow.value = PubkyCachedProfile(signer, "Cached Alice", "pubky://cached-alice")
            runCurrent()
            assertEquals("Cached Alice", sut.uiState.value.profile?.name)
            assertEquals("pubky://cached-alice", sut.uiState.value.profile?.imageUrl)

            // Matching owner's live profile updates the open card.
            profileFlow.value = PubkyProfile.forDisplay(signer, "Live Alice", "pubky://live-alice")
            runCurrent()
            assertEquals("Live Alice", sut.uiState.value.profile?.name)
            assertEquals("pubky://live-alice", sut.uiState.value.profile?.imageUrl)

            // Sign-out -> other owner signs in -> other owner's session ends or signs out never leaks or wipes A.
            publicKeyFlow.value = null
            profileFlow.value = null
            cachedProfileFlow.value = null
            runCurrent()
            assertEquals("Live Alice", sut.uiState.value.profile?.name)
            assertEquals("pubky://live-alice", sut.uiState.value.profile?.imageUrl)

            publicKeyFlow.value = other
            profileFlow.value = PubkyProfile.forDisplay(other, "Other Bob", "pubky://other-bob")
            cachedProfileFlow.value = PubkyCachedProfile(other, "Other Bob", "pubky://other-bob")
            runCurrent()
            assertEquals(signer, sut.uiState.value.profile?.publicKey)
            assertEquals("Live Alice", sut.uiState.value.profile?.name)
            assertEquals("pubky://live-alice", sut.uiState.value.profile?.imageUrl)

            // Other owner's session ends with B's cache still present, then clears: A stays untouched.
            publicKeyFlow.value = null
            profileFlow.value = null
            runCurrent()
            assertEquals("Live Alice", sut.uiState.value.profile?.name)
            assertEquals("pubky://live-alice", sut.uiState.value.profile?.imageUrl)

            cachedProfileFlow.value = null
            runCurrent()
            assertEquals("Live Alice", sut.uiState.value.profile?.name)
            assertEquals("pubky://live-alice", sut.uiState.value.profile?.imageUrl)

            // Torn switch back to A before B's cache clears must never show B's details on A's card.
            cachedProfileFlow.value = PubkyCachedProfile(other, "Other Bob", "pubky://other-bob")
            publicKeyFlow.value = signer
            runCurrent()
            assertEquals(signer, sut.uiState.value.profile?.publicKey)
            assertEquals(PubkyProfile.forDisplay(signer, null, null).name, sut.uiState.value.profile?.name)
            assertEquals(null, sut.uiState.value.profile?.imageUrl)
        }

    @Test
    fun `initial load with null publicKey ignores another owner's cache and refreshes in-flight and pending sheets`() =
        test {
            val signer = "pubky$SELLER"
            val other = "pubky5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
            val authUrl = "pubkyauth://signin?caps=/pub/example/:rw"
            val capabilities = "/pub/example/:rw"
            publicKeyFlow.value = null
            cachedProfileFlow.value = PubkyCachedProfile(other, "Other Bob", "pubky://other-bob")
            whenever(pubkyRepo.storedIdentityPublicKey()).thenReturn(signer)
            whenever(pubkyRepo.parseAuthUrl(SHOP_LINK)).thenReturn(Result.success(shopRequest(claim = null)))
            val sut = createSut()

            // Initial pre-restore shop load with B's stale cache falls back to A's key without leaking B.
            sut.load(SHOP_LINK)
            advanceUntilIdle()
            assertEquals(signer, sut.uiState.value.profile?.publicKey)
            assertEquals(PubkyProfile.forDisplay(signer, null, null).name, sut.uiState.value.profile?.name)
            assertEquals(null, sut.uiState.value.profile?.imageUrl)

            // In-flight authorization and pendingSheet both reflect confirmed deletion when reopened.
            publicKeyFlow.value = signer
            cachedProfileFlow.value = PubkyCachedProfile(signer, "Stale Alice", "pubky://stale-alice")
            runCurrent()
            assertEquals("Stale Alice", sut.uiState.value.profile?.name)

            val approveEntered = CompletableDeferred<Unit>()
            val releaseApprove = CompletableDeferred<Unit>()
            whenever(pubkyRepo.parseAuthUrl(authUrl)).thenReturn(Result.success(authRequest(authUrl, capabilities)))
            whenever { pubkyRepo.approveAuth(authUrl, capabilities, clientId) }.doSuspendableAnswer {
                approveEntered.complete(Unit)
                releaseApprove.await()
                Result.success(Unit)
            }
            sut.load(authUrl)
            advanceUntilIdle()
            assertEquals("Stale Alice", sut.uiState.value.profile?.name)

            sut.confirmAuthorize(authUrl)
            approveEntered.await()
            // Switch to another sheet so reopening authUrl restores from inFlightAuthorization.uiState.
            stubOtherLink()
            sut.load("pubkyauth://other")
            advanceUntilIdle()

            // Delete profile while authUrl is in-flight; reopening authUrl shows the refreshed fallback.
            cachedProfileFlow.value = null
            runCurrent()
            sut.load(authUrl)
            assertEquals(PubkyProfile.forDisplay(signer, null, null).name, sut.uiState.value.profile?.name)
            assertEquals(null, sut.uiState.value.profile?.imageUrl)

            releaseApprove.complete(Unit)
            advanceUntilIdle()

            // Also verify pendingSheet refresh on a backgrounded shop approval.
            cachedProfileFlow.value = PubkyCachedProfile(signer, "Pending Alice", "pubky://pending-alice")
            leavePending(sut)
            assertEquals("Pending Alice", sut.uiState.value.profile?.name)
            stubOtherLink()
            sut.load("pubkyauth://other")
            advanceUntilIdle()

            cachedProfileFlow.value = null
            runCurrent()
            sut.load(SHOP_LINK)
            assertEquals(PubkyProfile.forDisplay(signer, null, null).name, sut.uiState.value.profile?.name)
            assertEquals(null, sut.uiState.value.profile?.imageUrl)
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
        verifyBlocking(connectShop, never()) { invoke(any(), any(), any()) }
        verifyBlocking(pubkyRepo, never()) { approveSignupAuth(any()) }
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
    fun `Earn sharing choice survives approval and back navigation`() = test {
        stubUsdtAddress()
        val sut = createSut()
        loadShop(sut, PubkyAuthClaim.WatchOnlyAccountAndUsdt)
        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
        assertTrue(sut.uiState.value.shareUsdt)
        sut.setShareUsdt(false)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertFalse(sut.uiState.value.shareUsdt)
        assertTrue(sut.uiState.value.canAuthorize)
        sut.returnToPreviousStep(SHOP_LINK)
        assertFalse(sut.uiState.value.shareUsdt)
        sut.setShareUsdt(true)
        assertTrue(sut.uiState.value.shareUsdt)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        assertTrue(sut.uiState.value.shareUsdt)
    }

    @Test
    fun `enabling USDT in an open combined authorization loads its address without opting in`() = test {
        usdtEnabled.value = false
        stubUsdtAddress()
        val sut = createSut()
        loadShop(sut, PubkyAuthClaim.WatchOnlyAccountAndUsdt)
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
    fun `watch-only authorization connects the shop with a new account and never signs in ordinarily`() = test {
        val sut = createSut()

        loadShop(sut)
        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
        assertTrue(sut.uiState.value.isShop)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(connectShop) { invoke(eq(shopRequest()), eq(ShopChoice("paykit server")), any()) }
        verifyBlocking(pubkyRepo, never()) { approveAuth(any(), any(), any()) }
    }

    @Test
    fun `canceling local auth does not allocate or change a watch-only account`() = test {
        val sut = createSut()
        loadShop(sut)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        sut.requestAuthorize(SHOP_LINK)
        advanceUntilIdle()
        sut.cancelLocalAuth(SHOP_LINK)
        sut.dismiss()
        advanceUntilIdle()

        verifyNothingShared()
    }

    @Test
    fun `authorization rejects a claim type or shop that differs from the displayed consent`() = test {
        val changes = listOf(
            shopRequest(PubkyAuthClaim.WatchOnlyAccountAndUsdt),
            shopRequest(claim = null),
            shopRequest().copy(shop = SHOP.copy(appId = "08")),
        )
        for (changed in changes) {
            val sut = createSut()
            loadShop(sut)
            whenever(pubkyRepo.parseAuthUrl(SHOP_LINK)).thenReturn(Result.success(changed))
            sut.approveWatchOnlyConsent(SHOP_LINK)
            mockStatic(Log::class.java).use {
                sut.confirmAuthorize(SHOP_LINK)
                advanceUntilIdle()
            }
            assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        }
        verifyNothingShared()
    }

    @Test
    fun `a request for another pubky names it when this pubky was unknown at load`() = test {
        whenever(context.getString(R.string.profile__auth_error_other_pubky, "5jsj...tryo"))
            .thenReturn("This request is for 5jsj...tryo, not this wallet's pubky.")
        whenever(connectShop(any(), any(), any())).thenReturn(
            Result.failure(
                PubkyAuthRequestError.SignerMismatch("5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"),
            ),
        )
        val sut = createSut()
        loadShop(sut)
        sut.approveWatchOnlyConsent(SHOP_LINK)

        ToastEventBus.events.test {
            sut.confirmAuthorize(SHOP_LINK)
            assertEquals("This request is for 5jsj...tryo, not this wallet's pubky.", awaitItem().description)
        }
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
    }

    @Test
    fun `load exposes watch-only account claim for approval`() = test {
        val sut = createSut()
        loadShop(sut)

        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
        assertEquals(PubkyAuthClaim.WatchOnlyAccount, sut.uiState.value.bitkitClaim)

        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()
        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)

        sut.approveWatchOnlyConsent(SHOP_LINK)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)

        sut.requestAuthorize(SHOP_LINK)
        runCurrent()
        assertEquals(ApprovalState.Authenticating, sut.uiState.value.state)

        sut.cancelLocalAuth(SHOP_LINK)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)

        sut.returnToPreviousStep(SHOP_LINK)
        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
    }

    @Test
    fun `duplicate confirmations start one companion authorization`() = test {
        val sut = createSut()
        loadShop(sut)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        sut.confirmAuthorize(SHOP_LINK)
        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(connectShop, times(1)) { invoke(any(), any(), any()) }
    }

    @Test
    fun `switching requests and reopening during companion approval does not start another authorization`() = test {
        val secondAuthUrl = "pubkyauth://signin?caps=/pub/second/:rw"
        val outcome = CompletableDeferred<Result<AppApprovalOutcome>>()
        whenever { pubkyRepo.parseAuthUrl(secondAuthUrl) }
            .thenReturn(Result.success(authRequest(secondAuthUrl, "/pub/second/:rw")))
        whenever(connectShop(any(), any(), any())).doSuspendableAnswer { outcome.await() }
        val sut = createSut()
        loadShop(sut)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        sut.confirmAuthorize(SHOP_LINK)
        runCurrent()
        assertEquals(ApprovalState.Authorizing, sut.uiState.value.state)

        sut.load(secondAuthUrl)
        runCurrent()
        assertEquals(secondAuthUrl, sut.uiState.value.authUrl)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        sut.confirmAuthorize(secondAuthUrl)
        runCurrent()
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)

        sut.load(SHOP_LINK)
        sut.confirmAuthorize(SHOP_LINK)
        runCurrent()
        assertEquals(SHOP_LINK, sut.uiState.value.authUrl)
        assertEquals(ApprovalState.Authorizing, sut.uiState.value.state)
        outcome.complete(Result.success(AppApprovalOutcome.COMPLETED))
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(connectShop, times(1)) { invoke(any(), any(), any()) }
        verifyBlocking(pubkyRepo, never()) { approveAuth(any(), any(), any()) }
    }

    @Test
    fun `combined authorization passes on the reviewed address only while it is shared`() = test {
        stubUsdtAddress()
        for (shares in listOf(true, false)) {
            val sut = createSut()
            loadShop(sut, PubkyAuthClaim.WatchOnlyAccountAndUsdt)
            sut.setShareUsdt(shares)
            sut.approveWatchOnlyConsent(SHOP_LINK)
            sut.confirmAuthorize(SHOP_LINK)
            advanceUntilIdle()

            assertEquals(ApprovalState.Success, sut.uiState.value.state)
            val address = "reviewed-address".takeIf { shares }
            verifyBlocking(connectShop) { invoke(any(), eq(ShopChoice("paykit server", usdtAddress = address)), any()) }
        }
    }

    @Test
    fun `disabled combined authorization shares Bitcoin only`() = test {
        usdtEnabled.value = false
        val sut = createSut()
        loadShop(sut, PubkyAuthClaim.WatchOnlyAccountAndUsdt)
        assertTrue(sut.uiState.value.showsReceivingDetails)
        assertFalse(sut.uiState.value.showsUsdtDetails)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        sut.setShareUsdt(true)
        assertFalse(sut.uiState.value.shareUsdt)
        assertTrue(sut.uiState.value.canAuthorize)
        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(connectShop) { invoke(any(), eq(ShopChoice("paykit server")), any()) }
        verifyNoInteractions(usdtRepo)
    }

    @Test
    fun `accounts no shop is saved with are picked by hand and shared again`() = test {
        val untracked = activeAccount(id = "old", accountIndex = 1, isTrackingEnabled = false, createdAt = 3)
        val tracked = activeAccount(id = "tracked", accountIndex = 2, createdAt = 1)
        val newer = activeAccount(id = "newer", accountIndex = 3, createdAt = 2)
        val other = activeAccount(id = "other", accountIndex = 4, name = "shop server", createdAt = 4)
        existingAccounts.value = listOf(untracked, tracked, newer, other, watchOnlyAccount())
        val sut = createSut()

        loadShop(sut)
        sut.approveWatchOnlyConsent(SHOP_LINK)

        assertEquals(ApprovalState.ChooseAccount, sut.uiState.value.state)
        assertEquals(listOf(untracked, tracked, newer, other), sut.uiState.value.existingAccounts)
        assertEquals(null, sut.uiState.value.selectedAccountId)

        sut.selectAccount(SHOP_LINK, newer.id)
        sut.confirmAccountChoice(SHOP_LINK)
        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(connectShop) { invoke(any(), eq(ShopChoice("paykit server", accountId = newer.id)), any()) }
    }

    @Test
    fun `only the account of the same shop and the same seller is preselected`() = test {
        val otherSeller = "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        existingAccounts.value = listOf(
            activeAccount(id = "other shop", accountIndex = 1).copy(appId = "08", sellerPubky = SELLER),
            activeAccount(id = "other seller", accountIndex = 2).copy(appId = SHOP.appId, sellerPubky = otherSeller),
            activeAccount(id = "from 3.2", accountIndex = 3),
        )
        publicKeyFlow.value = "pubky$SELLER"
        val sut = createSut()
        loadShop(sut)
        assertEquals(3, sut.uiState.value.existingAccounts.size)
        assertEquals(null, sut.uiState.value.selectedAccountId)

        existingAccounts.value += activeAccount(id = "same", accountIndex = 4)
            .copy(appId = SHOP.appId, sellerPubky = SELLER)
        stubOtherLink()
        sut.load("pubkyauth://other")
        loadShop(sut)
        assertEquals("same", sut.uiState.value.selectedAccountId)
    }

    @Test
    fun `a picked account stays selected after going back`() = test {
        existingAccounts.value = listOf(activeAccount(id = "other", accountIndex = 1, name = "shop server"))
        val sut = createSut()
        loadShop(sut)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        assertEquals(ApprovalState.ChooseAccount, sut.uiState.value.state)
        assertEquals(null, sut.uiState.value.selectedAccountId)

        sut.selectAccount(SHOP_LINK, "other")
        sut.confirmAccountChoice(SHOP_LINK)
        sut.returnToPreviousStep(SHOP_LINK)
        assertEquals(ApprovalState.ChooseAccount, sut.uiState.value.state)
        assertEquals("other", sut.uiState.value.selectedAccountId)
        sut.returnToPreviousStep(SHOP_LINK)
        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
    }

    @Test
    fun `choosing a new account beside existing ones sets up a new account`() = test {
        existingAccounts.value = listOf(activeAccount(id = "old", accountIndex = 1))
        val sut = createSut()
        loadShop(sut)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        sut.selectAccount(SHOP_LINK, "old")
        sut.selectAccount(SHOP_LINK, null)
        sut.confirmAccountChoice(SHOP_LINK)
        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(connectShop) { invoke(any(), eq(ShopChoice("paykit server", accountId = null)), any()) }
    }

    @Test
    fun `unfinished setup for the request skips the account choice`() = test {
        existingAccounts.value = listOf(activeAccount(id = "old", accountIndex = 1))
        whenever(watchOnlyAccountRepo.hasIncompleteSetup(eq(SHOP_LINK), anyOrNull())).thenReturn(true)
        val sut = createSut()
        loadShop(sut)
        sut.approveWatchOnlyConsent(SHOP_LINK)

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertTrue(sut.uiState.value.existingAccounts.isEmpty())
    }

    @Test
    fun `unreadable server accounts end the request before consent`() = test {
        whenever(watchOnlyAccountRepo.hasIncompleteSetup(eq(SHOP_LINK), anyOrNull()))
            .thenThrow(IllegalStateException("store"))
        val sut = createSut()
        val toasts = mutableListOf<Toast>()
        val toastJob = launch { ToastEventBus.events.collect { toasts.add(it) } }

        sut.effects.test {
            loadShop(sut)
            assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
        }

        assertEquals(ApprovalState.Loading, sut.uiState.value.state)
        assertEquals("Authorization failed", toasts.single().title)
        verifyNothingShared()
        toastJob.cancel()
    }

    @Test
    fun `what the shop may already have can't be changed before a retry or when its link opens again`() = test {
        stubUsdtAddress()
        existingAccounts.value = listOf(activeAccount(id = "old", accountIndex = 1))
        whenever(connectShop(any(), any(), any())).thenReturn(Result.failure(PaykitWalletClosedError()))
        publicKeyFlow.value = SELLER
        val sut = createSut()
        loadShop(sut, PubkyAuthClaim.WatchOnlyAccountAndUsdt)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        sut.confirmAccountChoice(SHOP_LINK)
        whenever(connectShop.answerTo(any()))
            .thenReturn(PaykitShopAnswer("old", sharesUsdt = true, message = byteArrayOf()))
        mockStatic(Log::class.java).use {
            sut.confirmAuthorize(SHOP_LINK)
            advanceUntilIdle()
        }

        stubOtherLink()
        repeat(2) {
            assertFalse(sut.uiState.value.showsAccountChoice)
            sut.returnToPreviousStep(SHOP_LINK)
            assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
            sut.setShareUsdt(false)
            assertTrue(sut.uiState.value.shareUsdt)
            assertTrue(sut.uiState.value.canAuthorize)
            sut.load("pubkyauth://other")
            loadShop(sut, PubkyAuthClaim.WatchOnlyAccountAndUsdt)
        }
    }

    @Test
    fun `a sheet that opened with an answer asks what to share once that is gone`() = test {
        stubUsdtAddress()
        existingAccounts.value = listOf(
            activeAccount(id = "other", accountIndex = 1),
            activeAccount(id = "own", accountIndex = 2).copy(appId = SHOP.appId, sellerPubky = SELLER),
        )
        publicKeyFlow.value = SELLER
        whenever(connectShop.answerTo(any()))
            .thenReturn(PaykitShopAnswer("other", sharesUsdt = true, message = byteArrayOf()), null)
        whenever(connectShop(any(), any(), any())).thenReturn(
            Result.failure(ShopAnswerGoneError()),
            Result.success(AppApprovalOutcome.COMPLETED),
        )
        val sut = createSut()
        loadShop(sut, PubkyAuthClaim.WatchOnlyAccountAndUsdt)
        assertFalse(sut.uiState.value.showsAccountChoice)
        sut.approveWatchOnlyConsent(SHOP_LINK)

        ToastEventBus.events.test {
            sut.confirmAuthorize(SHOP_LINK)
            advanceUntilIdle()
            expectNoEvents()
        }

        verifyBlocking(connectShop) { invoke(any(), argThat { !isAsked && accountId == null }, any()) }
        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
        assertFalse(sut.uiState.value.isAnswered)
        assertFalse(sut.uiState.value.shareUsdt)
        assertEquals("own", sut.uiState.value.selectedAccountId)

        sut.setShareUsdt(true)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        sut.confirmAccountChoice(SHOP_LINK)
        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()

        val address = usdtRepo.paymentEndpoint().getOrThrow().value
        val chosen = ShopChoice("paykit server", accountId = "own", usdtAddress = address, seller = SELLER)
        verifyBlocking(connectShop) { invoke(any(), eq(chosen), any()) }
    }

    @Test
    fun `what the user chose on a sheet still counts once the answer made with it is gone`() = test {
        stubUsdtAddress()
        existingAccounts.value = listOf(activeAccount(id = "old", accountIndex = 1))
        publicKeyFlow.value = SELLER
        whenever(connectShop(any(), any(), any())).thenReturn(Result.failure(PaykitWalletClosedError()))
        val sut = createSut()
        loadShop(sut, PubkyAuthClaim.WatchOnlyAccountAndUsdt)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        sut.selectAccount(SHOP_LINK, "old")
        sut.confirmAccountChoice(SHOP_LINK)
        whenever(connectShop.answerTo(any()))
            .thenReturn(PaykitShopAnswer("old", sharesUsdt = true, message = byteArrayOf()))
        mockStatic(Log::class.java).use {
            sut.confirmAuthorize(SHOP_LINK)
            advanceUntilIdle()
            assertTrue(sut.uiState.value.isAnswered)

            whenever(connectShop.answerTo(any())).thenReturn(null)
            sut.confirmAuthorize(SHOP_LINK)
            advanceUntilIdle()
        }

        val address = usdtRepo.paymentEndpoint().getOrThrow().value
        val chosen = ShopChoice("paykit server", accountId = "old", usdtAddress = address, seller = SELLER)
        verifyBlocking(connectShop, times(2)) { invoke(any(), eq(chosen), any()) }
        val shown = sut.uiState.value
        assertEquals(ApprovalState.Authorize, shown.state)
        assertFalse(shown.isAnswered)
        assertTrue(shown.shareUsdt && shown.canAuthorize)
        assertEquals("old", shown.selectedAccountId)
        assertTrue(shown.showsAccountChoice)
    }

    @Test
    fun `unavailable optional address can be skipped or retried`() = test {
        whenever(usdtRepo.paymentEndpoint()).thenReturn(Result.failure(AppError("Unavailable")))
        val sut = createSut()
        loadShop(sut, PubkyAuthClaim.WatchOnlyAccountAndUsdt)
        assertTrue(sut.uiState.value.canAuthorize)
        assertFalse(sut.uiState.value.shareUsdt)
        assertTrue(sut.uiState.value.usdtUnavailable)
        sut.setShareUsdt(true)
        assertFalse(sut.uiState.value.canAuthorize)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)
        stubUsdtAddress()
        sut.loadUsdtAddress(SHOP_LINK)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.canAuthorize)
        assertFalse(sut.uiState.value.usdtUnavailable)
    }

    @Test
    fun `unfinished new account after a failed authorization drops the account choice`() = test {
        existingAccounts.value = listOf(activeAccount(id = "old", accountIndex = 1))
        whenever(connectShop(any(), any(), any())).thenReturn(Result.failure(PaykitWalletClosedError()))
        val sut = createSut()
        loadShop(sut)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        sut.selectAccount(SHOP_LINK, null)
        sut.confirmAccountChoice(SHOP_LINK)
        whenever(watchOnlyAccountRepo.hasIncompleteSetup(eq(SHOP_LINK), anyOrNull())).thenReturn(true)
        mockStatic(Log::class.java).use {
            sut.confirmAuthorize(SHOP_LINK)
            advanceUntilIdle()
        }
        sut.returnToPreviousStep(SHOP_LINK)

        assertFalse(sut.uiState.value.showsAccountChoice)
        assertNotEquals(ApprovalState.ChooseAccount, sut.uiState.value.state)
    }

    @Test
    fun `a shop is approved for the pubky its sheet showed, not for one signed in since`() = test {
        // One of Ring's, whose session isn't restored yet.
        whenever(pubkyRepo.storedIdentityPublicKey()).thenReturn(SELLER)
        val sut = createSut()
        loadShop(sut, claim = null)
        assertEquals(SELLER, sut.uiState.value.profile?.publicKey)

        publicKeyFlow.value = "pubky5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()

        verifyBlocking(connectShop) { invoke(any(), eq(ShopChoice("paykit server", seller = SELLER)), any()) }
    }

    @Test
    fun `a shop's link for another pubky than a stored one is refused before it is shown`() = test {
        val other = "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        whenever(context.getString(R.string.profile__auth_error_other_pubky, "5jsj...tryo")).thenReturn("Not yours")
        // One of Ring's, whose session isn't restored yet.
        whenever(pubkyRepo.storedIdentityPublicKey()).thenReturn(SELLER)
        whenever(pubkyRepo.parseAuthUrl(SHOP_LINK))
            .thenReturn(Result.success(shopRequest(claim = null).copy(expectedSigner = other)))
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
    fun `an approval that takes over five seconds says that Bitkit finishes it`() = test {
        val outcome = CompletableDeferred<Result<AppApprovalOutcome>>()
        whenever(connectShop(any(), any(), any())).doSuspendableAnswer { outcome.await() }
        val sut = createSut()
        loadShop(sut, claim = null)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)

        sut.confirmAuthorize(SHOP_LINK)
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
    fun `authorizing another link while an approval runs says so and stays possible`() = test {
        val otherUrl = "pubkyauth://signin?caps=/pub/other/:rw"
        val outcome = CompletableDeferred<Result<AppApprovalOutcome>>()
        whenever(connectShop(any(), any(), any())).doSuspendableAnswer { outcome.await() }
        whenever(pubkyRepo.parseAuthUrl(otherUrl)).thenReturn(Result.success(authRequest(otherUrl, "/pub/other/:rw")))
        whenever(pubkyRepo.approveAuth(otherUrl, "/pub/other/:rw", clientId)).thenReturn(Result.success(Unit))
        val sut = createSut()
        loadShop(sut, claim = null)
        sut.confirmAuthorize(SHOP_LINK)
        runCurrent()
        sut.load(otherUrl)
        runCurrent()

        ToastEventBus.events.test {
            sut.effects.test {
                sut.requestAuthorize(otherUrl)
                runCurrent()
                expectNoEvents()
            }
            assertEquals("Authorizing", awaitItem().title)
            assertEquals(ApprovalState.Authorize, sut.uiState.value.state)

            outcome.complete(Result.success(AppApprovalOutcome.UNCONFIRMED))
            assertEquals("Not confirmed", awaitItem().title)
        }

        sut.requestAuthorize(otherUrl)
        sut.confirmAuthorize(otherUrl)
        advanceUntilIdle()
        assertEquals(ApprovalState.Success, sut.uiState.value.state)
    }

    @Test
    fun `an approval that starts while another link asks for the PIN leaves that link's sheet at authorize`() = test {
        val otherUrl = "pubkyauth://signin?caps=/pub/other/:rw"
        whenever(connectShop(any(), any(), any())).doSuspendableAnswer { awaitCancellation() }
        whenever(pubkyRepo.parseAuthUrl(otherUrl)).thenReturn(Result.success(authRequest(otherUrl, "/pub/other/:rw")))
        val sut = createSut()
        sut.load(otherUrl)
        advanceUntilIdle()
        sut.requestAuthorize(otherUrl)
        assertEquals(ApprovalState.Authenticating, sut.uiState.value.state)
        loadShop(sut, claim = null)
        sut.confirmAuthorize(SHOP_LINK)
        runCurrent()
        sut.load(otherUrl)
        runCurrent()
        sut.requestAuthorize(otherUrl)

        ToastEventBus.events.test {
            sut.confirmAuthorize(otherUrl)
            assertEquals("Authorizing", awaitItem().title)
        }

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        verifyBlocking(pubkyRepo, never()) { approveAuth(any(), any(), any()) }
    }

    @Test
    fun `a shop's approval that fails behind another link's sheet is told and leaves that sheet as it is`() = test {
        val outcome = CompletableDeferred<Result<AppApprovalOutcome>>()
        whenever(connectShop(any(), any(), any())).doSuspendableAnswer { outcome.await() }
        stubOtherLink()
        val sut = createSut()
        loadShop(sut, claim = null)
        sut.confirmAuthorize(SHOP_LINK)
        runCurrent()
        sut.load("pubkyauth://other")
        runCurrent()
        val other = sut.uiState.value

        ToastEventBus.events.test {
            outcome.complete(Result.failure(PaykitWalletClosedError()))
            assertEquals("Authorization failed", awaitItem().title)
        }

        assertEquals(other, sut.uiState.value)
        verifyBlocking(paykitAppsRepo, never()) { markTold(any()) }
    }

    @Test
    fun `an approval goes on after the user closed the sheet, and what they have to do is still told`() = test {
        val outcome = CompletableDeferred<Result<AppApprovalOutcome>>()
        var isCanceled = false
        whenever(connectShop(any(), any(), any())).doSuspendableAnswer {
            try {
                outcome.await()
            } catch (e: CancellationException) {
                isCanceled = true
                throw e
            }
        }
        val sut = createSut()
        loadShop(sut, claim = null)
        sut.confirmAuthorize(SHOP_LINK)
        advanceTimeBy(6.seconds)

        sut.effects.test {
            sut.dismiss()
            assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
        }
        sut.cancelLocalAuth(SHOP_LINK)
        sut.onSheetClosed(SHOP_LINK)
        advanceTimeBy(90.seconds)
        assertFalse(isCanceled)

        ToastEventBus.events.test {
            outcome.complete(Result.success(AppApprovalOutcome.UNCONFIRMED))
            assertEquals("Not confirmed", awaitItem().title)
        }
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
        whenever(connectShop(any(), any(), any())).doSuspendableAnswer { outcome.await() }
        stubOtherLink()
        val sut = createSut()
        loadShop(sut, claim = null)
        sut.confirmAuthorize(SHOP_LINK)
        runCurrent()
        sut.load("pubkyauth://other")
        advanceTimeBy(6.seconds)

        sut.load(SHOP_LINK)
        sut.confirmAuthorize(SHOP_LINK)
        runCurrent()
        assertFinishing(sut)

        sut.load("pubkyauth://other")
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
        verifyBlocking(connectShop, times(1)) { invoke(any(), any(), any()) }
    }

    @Test
    fun `a pending approval that is opened again shows what was shared, not what was chosen first`() = test {
        var sent: PaykitShopAnswer? = null
        whenever(connectShop.answerTo(any())).doSuspendableAnswer { sent }
        whenever(connectShop(any(), any(), any())).doSuspendableAnswer {
            sent = PaykitShopAnswer("new", sharesUsdt = false, message = byteArrayOf())
            Result.success(AppApprovalOutcome.PENDING)
        }
        stubUsdtAddress()
        shopOutcomes.value = mapOf(SHOP.appId to AppApprovalOutcome.PENDING)
        stubOtherLink()
        val sut = createSut()
        loadShop(sut, PubkyAuthClaim.WatchOnlyAccountAndUsdt)
        assertTrue(sut.uiState.value.shareUsdt)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()
        sut.load("pubkyauth://other")
        advanceUntilIdle()

        sut.load(SHOP_LINK)

        assertFinishing(sut)
        assertFalse(sut.uiState.value.shareUsdt)
    }

    @Test
    fun `an approval that completes after its sheet was closed is told by a toast`() = test {
        whenever(context.getString(R.string.profile__auth_approval_success)).thenReturn("Authorized")
        val outcomes = List(3) { CompletableDeferred<Result<AppApprovalOutcome>>() }
        val answers = outcomes.iterator()
        whenever(connectShop(any(), any(), any())).doSuspendableAnswer { answers.next().await() }
        stubOtherLink()
        val sut = createSut()

        ToastEventBus.events.test {
            startShop(sut)
            sut.onSheetClosed(SHOP_LINK)
            outcomes[0].complete(Result.success(AppApprovalOutcome.COMPLETED))
            assertEquals("Authorized", awaitItem().title)

            startShop(sut)
            sut.load("pubkyauth://other")
            sut.onSheetClosed(SHOP_LINK)
            outcomes[1].complete(Result.success(AppApprovalOutcome.COMPLETED))
            assertEquals("Authorized", awaitItem().title)

            // Closed and opened again, the sheet shows it itself.
            startShop(sut)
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
    fun `a pending approval that ends unconfirmed says to check the service, and closes its open sheet`() = test {
        ToastEventBus.events.test {
            val open = createSut()
            leavePending(open)
            open.effects.test {
                shopOutcomes.value = mapOf(SHOP.appId to AppApprovalOutcome.UNCONFIRMED)
                assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
            }
            val toast = awaitItem()
            assertEquals("Not confirmed" to "Check the service", toast.title to toast.description)

            val closed = createSut()
            leavePending(closed)
            closed.onSheetClosed(SHOP_LINK)
            shopOutcomes.value = mapOf(SHOP.appId to AppApprovalOutcome.UNCONFIRMED)
            assertEquals("Not confirmed", awaitItem().title)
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
    fun `a shop's link still being read as its pubky signs out is not shown`() = test {
        val gate = CompletableDeferred<Boolean>()
        whenever(watchOnlyAccountRepo.hasIncompleteSetup(any(), anyOrNull()))
            .doSuspendableAnswer { gate.await() }
        val sut = createSut()

        sut.effects.test {
            loadShop(sut)
            signInEnds.emit(Unit)
            advanceUntilIdle()
            expectNoEvents()
            gate.complete(false)
            advanceUntilIdle()

            assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
        }
        assertEquals(PubkyAuthApprovalUiState(authUrl = SHOP_LINK), sut.uiState.value)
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
            whenever(connectShop(any(), any(), any())).doSuspendableAnswer { outcome.await() }
            val sut = createSut()
            loadShop(sut, claim = null)
            ToastEventBus.events.test {
                sut.confirmAuthorize(SHOP_LINK)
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

            whenever(connectShop(any(), any(), any())).thenReturn(Result.success(AppApprovalOutcome.COMPLETED))
            sut.confirmAuthorize(SHOP_LINK)
            advanceUntilIdle()
            assertEquals(ApprovalState.Success, sut.uiState.value.state)
        }
    }

    @Test
    fun `an ordinary sign-in goes on when a sign-in ends`() = test {
        val sut = createSut()
        stubOtherLink()
        sut.load("pubkyauth://other")
        advanceUntilIdle()

        signInEnds.emit(Unit)

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
    }

    @Test
    fun `a pending approval does not stand for a new link of the same shop`() = test {
        val sut = createSut()
        leavePending(sut)

        val newLink = "$SHOP_LINK-2"
        val newRequest = shopRequest(claim = null).copy(rawUrl = newLink)
        whenever(pubkyRepo.parseAuthUrl(newLink)).thenReturn(Result.success(newRequest))
        sut.load(newLink)
        advanceUntilIdle()

        assertEquals(newLink, sut.uiState.value.authUrl)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertFalse(sut.uiState.value.isFinishing)
    }

    @Test
    fun `a dropped approval is asked again when its link is opened again, and never made by itself`() = test {
        shopOutcomes.value = mapOf(SHOP.appId to AppApprovalOutcome.DROPPED)
        whenever(connectShop(any(), any(), any())).thenReturn(Result.success(AppApprovalOutcome.DROPPED))
        val sut = createSut()
        loadShop(sut, claim = null)
        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()

        sut.load(SHOP_LINK)
        advanceUntilIdle()

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        verifyBlocking(connectShop, times(1)) { invoke(any(), any(), any()) }
    }

    @Test
    fun `an unconfirmed or dropped approval closes the sheet and says what to do`() = test {
        val expected = mapOf(
            AppApprovalOutcome.UNCONFIRMED to ("Not confirmed" to "Check the service"),
            AppApprovalOutcome.DROPPED to ("Authorization failed" to "Sign in again"),
        )
        for ((outcome, texts) in expected) {
            whenever(connectShop(any(), any(), any())).thenReturn(Result.success(outcome))
            val sut = createSut()
            loadShop(sut, claim = null)
            ToastEventBus.events.test {
                sut.effects.test {
                    sut.confirmAuthorize(SHOP_LINK)
                    assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
                }
                val toast = awaitItem()
                assertEquals(texts, toast.title to toast.description)
            }
        }
    }

    @Test
    fun `a link refused for good closes the sheet and says why`() = test {
        whenever(context.getString(R.string.profile__auth_error_invalid_url)).thenReturn("Invalid link")
        whenever(context.getString(R.string.profile__auth_error_invalid_capabilities)).thenReturn("Other access")
        val expected = mapOf(
            WalletException.InvalidInput("sign-in link relay") to "Invalid link",
            PubkyAuthRequestError.InvalidBitkitClaimCapabilities to "Other access",
            WalletException.ApprovalRefused() to "Sign in again",
            PubkyCompanionClaimException.EncryptionFailure("x") to "Sign in again",
        )
        for ((error, text) in expected) {
            whenever(connectShop(any(), any(), any())).thenReturn(Result.failure(error))
            val sut = createSut()
            loadShop(sut, claim = null)
            mockStatic(Log::class.java).use {
                ToastEventBus.events.test {
                    sut.effects.test {
                        sut.confirmAuthorize(SHOP_LINK)
                        assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
                    }
                    assertEquals(text, awaitItem().description)
                }
            }
        }
    }

    @Test
    fun `an approval another device has to give keeps the sheet open and says so`() = test {
        whenever(context.getString(R.string.pubky_auth__service_other_signer)).thenReturn("Approve it there")
        whenever(connectShop(any(), any(), any())).thenReturn(Result.failure(WalletException.NotSigner()))
        val sut = createSut()
        loadShop(sut, claim = null)

        ToastEventBus.events.test {
            sut.confirmAuthorize(SHOP_LINK)
            assertEquals("Approve it there", awaitItem().description)
        }
        advanceUntilIdle()
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
    }

    @Test
    fun `an approval that failed can be tried again`() = test {
        whenever(connectShop(any(), any(), any())).thenReturn(
            Result.failure(PaykitWalletClosedError()),
            Result.success(AppApprovalOutcome.COMPLETED),
        )
        val sut = createSut()
        loadShop(sut, claim = null)

        mockStatic(Log::class.java).use {
            sut.confirmAuthorize(SHOP_LINK)
            advanceUntilIdle()
        }
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertFalse(sut.uiState.value.isFinishing)
        verifyBlocking(connectShop, times(1)) { invoke(any(), any(), any()) }

        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()
        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(connectShop, times(2)) { invoke(any(), any(), any()) }
    }

    @Test
    fun `while ring has the shop's link the sheet can be tried again and tells nothing`() = test {
        whenever(connectShop(any(), any(), any())).thenReturn(Result.success(null))
        val sut = createSut()
        loadShop(sut)
        sut.approveWatchOnlyConsent(SHOP_LINK)

        ToastEventBus.events.test {
            sut.confirmAuthorize(SHOP_LINK)
            advanceUntilIdle()
            expectNoEvents()
        }

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertFalse(sut.uiState.value.isFinishing)
        assertFalse(sut.uiState.value.isAnswered)
    }

    @Test
    fun `once ring approved the shop its open sheet goes on without another tap`() = test {
        existingAccounts.value = listOf(activeAccount(id = "old", accountIndex = 1))
        whenever(connectShop(any(), any(), any())).thenReturn(Result.success(null))
        val sut = createSut()
        loadShop(sut, claim = PubkyAuthClaim.WatchOnlyAccountAndUsdt)

        sut.effects.test {
            linksReadyAfterRing.emit("pubkyauth://other")
            advanceUntilIdle()
            assertEquals(ApprovalState.WatchOnlyConsent, sut.uiState.value.state)

            whenever(connectShop.readyAfterRing(SHOP_LINK)).thenReturn(Result.success(keptChoice()))
            whenever(connectShop(any(), any(), any())).thenReturn(Result.success(AppApprovalOutcome.COMPLETED))
            linksReadyAfterRing.emit(SHOP_LINK)
            advanceUntilIdle()
            expectNoEvents()
        }

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        assertFalse(sut.uiState.value.shareUsdt)
        assertFalse(sut.uiState.value.showsAccountChoice)
        linksReadyAfterRing.emit(SHOP_LINK)
        advanceUntilIdle()
        verifyBlocking(connectShop, times(1)) { invoke(any(), any(), any()) }
    }

    @Test
    fun `an open sheet waits for the unlock after ring approved the shop, and keeps what the seller chose`() = test {
        whenever(connectShop(any(), any(), any())).thenReturn(Result.success(null))
        val sut = createSut()
        loadShop(sut, claim = PubkyAuthClaim.WatchOnlyAccountAndUsdt)
        sut.setShareUsdt(false)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()

        isUnlocked.value = false
        whenever(connectShop.readyAfterRing(SHOP_LINK)).thenReturn(Result.success(keptChoice()))
        whenever(connectShop(any(), any(), any())).thenReturn(Result.success(AppApprovalOutcome.COMPLETED))
        linksReadyAfterRing.emit(SHOP_LINK)
        advanceTimeBy(1.minutes)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertFalse(sut.uiState.value.shareUsdt)
        verifyBlocking(connectShop, times(1)) { invoke(any(), any(), any()) }

        isUnlocked.value = true
        advanceUntilIdle()
        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        assertFalse(sut.uiState.value.shareUsdt)
        verifyBlocking(connectShop, times(2)) { invoke(any(), any(), any()) }
    }

    @Test
    fun `a closed sheet goes on once it is opened again after ring approved the shop, and ends there`() = test {
        whenever(connectShop(any(), any(), any())).thenReturn(Result.success(null))
        val sut = createSut()
        loadShop(sut)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()
        sut.onSheetClosed(SHOP_LINK)

        // Nothing is kept once the shop has everything.
        whenever(connectShop.readyAfterRing(SHOP_LINK)).thenReturn(Result.success(keptChoice()), Result.success(null))
        whenever(connectShop(any(), any(), any())).thenReturn(Result.success(AppApprovalOutcome.COMPLETED))
        ToastEventBus.events.test {
            linksReadyAfterRing.emit(SHOP_LINK)
            advanceUntilIdle()
            loadShop(sut)
            expectNoEvents()
        }

        assertEquals(ApprovalState.Success, sut.uiState.value.state)
        verifyBlocking(connectShop, times(2)) { invoke(any(), any(), any()) }
    }

    @Test
    fun `an approval on its way to ring waits for the unlock`() = test {
        val passed = mutableListOf<Boolean>()
        whenever(connectShop(any(), any(), any())).doSuspendableAnswer {
            it.getArgument<ShopSheet>(2).awaitUnlock()
            passed += isUnlocked.value
            Result.success(null)
        }
        isUnlocked.value = false
        val sut = createSut()
        startShop(sut)
        assertTrue(passed.isEmpty())

        isUnlocked.value = true
        advanceUntilIdle()

        assertEquals(listOf(true), passed)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
    }

    @Test
    fun `a sheet that opens for a shop ring approved goes on by itself, and a failure can be tried again`() = test {
        whenever(connectShop.readyAfterRing(SHOP_LINK)).thenReturn(Result.success(keptChoice(usdtAddress = "0x1")))
        whenever(connectShop(any(), any(), any())).thenReturn(Result.failure(PaykitWalletClosedError()))
        val sut = createSut()

        loadShop(sut, claim = PubkyAuthClaim.WatchOnlyAccountAndUsdt)

        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertTrue(sut.uiState.value.isAnswered)
        assertTrue(sut.uiState.value.shareUsdt)
        assertTrue(sut.uiState.value.canAuthorize)
        verifyBlocking(connectShop, times(1)) { invoke(any(), any(), any()) }

        whenever(connectShop(any(), any(), any())).thenReturn(Result.success(AppApprovalOutcome.COMPLETED))
        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()
        assertEquals(ApprovalState.Success, sut.uiState.value.state)
    }

    @Test
    fun `a sheet that opens once ring approved bitkit asks ring for the shop with what the seller chose`() = test {
        val account = activeAccount(id = "old", accountIndex = 1)
        existingAccounts.value = listOf(account)
        val kept = keptChoice(step = PaykitRingShopState.Step.SIGNING_IN, accountId = account.id)
        whenever(connectShop.readyAfterRing(SHOP_LINK)).thenReturn(Result.success(kept))
        whenever(connectShop(any(), any(), any())).thenReturn(Result.success(null))
        val sut = createSut()

        loadShop(sut, claim = PubkyAuthClaim.WatchOnlyAccountAndUsdt)

        verifyBlocking(connectShop, times(1)) { invoke(any(), any(), any()) }
        val shown = sut.uiState.value
        assertEquals(ApprovalState.Authorize, shown.state)
        assertFalse(shown.isAnswered)
        assertFalse(shown.shareUsdt)
        assertTrue(shown.showsAccountChoice)
        assertEquals(account.id, shown.selectedAccountId)
    }

    @Test
    fun `a sheet that opens after the time of an approved link closes and says to start again`() = test {
        whenever(connectShop.readyAfterRing(SHOP_LINK)).thenReturn(Result.failure(PaykitRingShopTimedOutError()))
        val sut = createSut()

        ToastEventBus.events.test {
            sut.effects.test {
                loadShop(sut)
                assertEquals(PubkyAuthApprovalEffect.Dismiss, awaitItem())
            }
            assertEquals("Sign in again", awaitItem().description)
        }
        verifyBlocking(connectShop, never()) { invoke(any(), any(), any()) }
    }

    @Test
    fun `leaving the sheet stops the wait for ring to approve bitkit, which never says bitkit finishes it`() = test {
        var isCanceled = false
        whenever(connectShop(any(), any(), any())).doSuspendableAnswer {
            isAskingRing.value = true
            try {
                awaitCancellation()
            } finally {
                isAskingRing.value = false
                isCanceled = true
            }
        }
        val sut = createSut()
        loadShop(sut)
        sut.approveWatchOnlyConsent(SHOP_LINK)
        sut.confirmAuthorize(SHOP_LINK)
        advanceTimeBy(6.seconds)
        assertEquals(ApprovalState.Authorizing, sut.uiState.value.state)
        assertFalse(sut.uiState.value.isFinishing)

        sut.onSheetClosed("pubkyauth://other")
        assertFalse(isCanceled)
        sut.onSheetClosed(SHOP_LINK)
        advanceUntilIdle()

        assertTrue(isCanceled)
        assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
        assertFalse(sut.uiState.value.isFinishing)
    }

    @Test
    fun `an approval that needs ring once its sheet was closed is told to have failed if it was to go on`() = test {
        whenever(context.getString(R.string.authorized_apps__try_again)).thenReturn("Try again")
        for (isSlow in listOf(false, true)) {
            val opening = CompletableDeferred<Unit>()
            val wasOpen = mutableListOf<Boolean>()
            whenever(connectShop(any(), any(), any())).doSuspendableAnswer {
                val sheet = it.getArgument<ShopSheet>(2)
                wasOpen += sheet.isOpen
                opening.await()
                wasOpen += sheet.isOpen
                Result.failure(ShopSheetClosedError())
            }
            val sut = createSut()

            ToastEventBus.events.test {
                startShop(sut)
                if (isSlow) advanceTimeBy(6.seconds)
                sut.onSheetClosed(SHOP_LINK)
                opening.complete(Unit)
                advanceUntilIdle()

                if (isSlow) assertEquals("Try again", awaitItem().description)
                expectNoEvents()
            }
            assertEquals(listOf(true, false), wasOpen)
            assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
            assertFalse(sut.uiState.value.isFinishing)
        }
    }

    @Test
    fun `an approval to ask for again shows the link once more, and says so if it was to go on`() = test {
        whenever(context.getString(R.string.authorized_apps__try_again)).thenReturn("Try again")
        for (isSlow in listOf(false, true)) {
            whenever(connectShop(any(), any(), any())).doSuspendableAnswer {
                if (isSlow) delay(6.seconds)
                Result.failure(PaykitApprovalAskedAgain())
            }
            val sut = createSut()

            ToastEventBus.events.test {
                startShop(sut)
                advanceUntilIdle()

                if (isSlow) assertEquals("Try again", awaitItem().description)
                expectNoEvents()
            }
            assertEquals(SHOP_LINK, sut.uiState.value.authUrl)
            assertEquals(ApprovalState.Authorize, sut.uiState.value.state)
            assertFalse(sut.uiState.value.isFinishing)
        }
    }

    private suspend fun verifyNothingShared() {
        verifyBlocking(connectShop, never()) { invoke(any(), any(), any()) }
        verifyBlocking(pubkyRepo, never()) { approveAuth(any(), any(), any()) }
    }

    private suspend fun stubUsdtAddress() {
        whenever(usdtRepo.paymentEndpoint())
            .thenReturn(Result.success(Endpoint(MethodId.UsdtArbitrum, "reviewed-address", rawPayload = "{}")))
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
        connectShop = connectShop,
    )

    private fun shopRequest(claim: PubkyAuthClaim? = PubkyAuthClaim.WatchOnlyAccount) =
        authRequest(SHOP_LINK, "/pub/pubky-dispatch/v1/apps/0707.json:rw", claim)
            .copy(serviceNames = listOf("paykit"), shop = SHOP)

    private fun assertFinishing(sut: PubkyAuthApprovalViewModel) {
        assertEquals(SHOP_LINK, sut.uiState.value.authUrl)
        assertEquals(ApprovalState.Authorizing, sut.uiState.value.state)
        assertTrue(sut.uiState.value.isFinishing)
    }

    private suspend fun TestScope.leavePending(sut: PubkyAuthApprovalViewModel) {
        shopOutcomes.value = mapOf(SHOP.appId to AppApprovalOutcome.PENDING)
        whenever(connectShop(any(), any(), any())).thenReturn(Result.success(AppApprovalOutcome.PENDING))
        loadShop(sut, claim = null)
        sut.confirmAuthorize(SHOP_LINK)
        advanceUntilIdle()
    }

    private suspend fun TestScope.loadShop(
        sut: PubkyAuthApprovalViewModel,
        claim: PubkyAuthClaim? = PubkyAuthClaim.WatchOnlyAccount,
    ) {
        whenever(pubkyRepo.parseAuthUrl(SHOP_LINK)).thenReturn(Result.success(shopRequest(claim)))
        sut.load(SHOP_LINK)
        advanceUntilIdle()
    }

    private fun PubkyAuthApprovalViewModel.load(authUrl: String) = load(authUrl, isUnlocked)

    private suspend fun TestScope.startShop(sut: PubkyAuthApprovalViewModel) {
        loadShop(sut, claim = null)
        sut.confirmAuthorize(SHOP_LINK)
        runCurrent()
    }

    /** A link that asks for no shop, so a shop's link opens again after it. */
    private suspend fun stubOtherLink() {
        val request = authRequest("pubkyauth://other", "/pub/other/:rw")
        whenever(pubkyRepo.parseAuthUrl("pubkyauth://other")).thenReturn(Result.success(request))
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

    private fun keptChoice(
        usdtAddress: String? = null,
        step: PaykitRingShopState.Step = PaykitRingShopState.Step.APPROVED,
        accountId: String? = null,
    ) = PaykitRingShopState(
        link = SHOP_LINK,
        pubky = SELLER,
        nonce = "nonce",
        expiresAtMs = Long.MAX_VALUE,
        accountName = "paykit server",
        accountId = accountId,
        usdtAddress = usdtAddress,
        step = step,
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
