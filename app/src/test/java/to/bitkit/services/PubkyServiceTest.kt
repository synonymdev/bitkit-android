package to.bitkit.services

import com.synonym.bitkitcore.PubkyAuthDetails
import com.synonym.bitkitcore.PubkyClientConfig
import com.synonym.bitkitcore.PubkyCompanionClaimException
import com.synonym.bitkitcore.PubkyException
import com.synonym.bitkitcore.PubkyGrantSession
import com.synonym.bitkitcore.parsePubkyAuthUrl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.invocation.Invocation
import org.mockito.invocation.InvocationOnMock
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.mockito.stubbing.Answer
import to.bitkit.async.ServiceQueue
import to.bitkit.data.PubkyStore
import to.bitkit.data.PubkyStoreData
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.ext.isPubkyConnectionFailure
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyProfileData
import to.bitkit.test.BaseUnitTest
import to.bitkit.usecases.isBeforeSending
import to.bitkit.utils.AppError
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class PubkyServiceTest : BaseUnitTest() {
    companion object {
        private const val PUBLIC_KEY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val AUTH_URL = "pubkyauth://signin_grant?caps=/pub/example/:rw"

        /** The JVM class holding bitkit-core's top-level functions, which Kotlin cannot name. */
        private const val CORE_FUNCTIONS_CLASS = "com.synonym.bitkitcore.Bitkitcore_androidKt"
        private const val REVOKE = "pubkyRevokeGrantSession"
        private const val REVOKE_FOR_PATH = "pubkyRevokeGrantsForPath"
        private const val APP_PATH = "/pub/pubky-dispatch/v1/apps/3f2a.json"
        private const val LEGACY_ROOT = "pubky://5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy/pub/paykit/v0/"
        private const val OTHER_KEY = "pubky8pinxras6zsc3sbqsn3qf55pibmzu3hehk7ojynbcg3mzr7xq9oh"
        private const val DISPATCH_CAPABILITIES =
            "/pub/pubky-dispatch/v1/:rw,/priv/pubky-dispatch/v1/signer-backup.json:rw"
        private const val WALLET_CAPABILITIES = "$DISPATCH_CAPABILITIES,/priv/paykit/v1/payer/:rw," +
            "/priv/paykit/v1/payee/:rw,/priv/paykit/v1/settlements/:rw"
    }

    private val keychain = mock<Keychain>()
    private val pubkyStore = mock<PubkyStore>()
    private val sut = PubkyService(keychain = keychain, pubkyStore = pubkyStore)
    private val coreCalls = mutableListOf<String>()
    private val sessionGets = mutableListOf<List<Any?>>()
    private val publicReads = mutableListOf<Any?>()
    private val puts = mutableListOf<ByteArray>()
    private var signInCapabilities = ""
    private var hasPreparedLook = false
    private val looksTaken = mutableListOf<Boolean>()
    private val clientConfig = mock<PubkyClientConfig>()
    private val configured = mutableListOf<String>()

    @Test
    fun `sign-out keeps the session when the revocation fails so a retry revokes it`() = test {
        val session = mock<PubkyGrantSession>()
        whenever(session.sessionSecret).thenReturn("session-secret")
        whenever(session.publicKey).thenReturn(PUBLIC_KEY)
        whenever(pubkyStore.data).thenReturn(flowOf(PubkyStoreData()))
        sut.activateRegisteredIdentity(session, "secret")

        // Static mocks hold only on the thread that made them, so this runs on the queue signOut uses.
        ServiceQueue.PUBKY.background {
            mockCoreFunctions { if (it.method.name == REVOKE) throw PubkyException.Transport("offline") }
                .use { assertFailsWith<AppError> { sut.signOut() } }
        }

        assertEquals("session-secret", sut.sessionSecret(PUBLIC_KEY))
        verify(keychain, never()).delete(Keychain.Key.PAYKIT_SESSION.name)
        verify(keychain, never()).delete(Keychain.Key.PUBKY_SECRET_KEY.name)
    }

    @Test
    fun `every Pubky call configures the client first, once`() = test {
        onPubkyQueue {
            sut.validatePublicKey(PUBLIC_KEY)
            sut.fetchBitkitProfileCopy(OTHER_KEY)
        }

        assertEquals(listOf("defaultPubkyClientConfig", "pubkyConfigureClient"), configured)
        assertEquals(listOf("normalizePubkyPublicKey", "fetchPubkyFileBounded"), coreCalls)
    }

    @Test
    fun `a sign-up is tried again with the same code while the connection fails`() = test {
        val registered = grantSession("session-secret", "/pub/pubky.app/:rw")
        val codes = signUpCodes(
            { throw PubkyException.Transport("PKARR failure") },
            { throw PubkyException.Transport("PKARR failure") },
            { registered },
        ) { assertEquals(registered, sut.registerIdentity("secret", "homeserver", "code")) }

        assertEquals(listOf("code", "code", "code"), codes)
    }

    @Test
    fun `a sign-up gives up after the third failed connection`() = test {
        val offline: () -> PubkyGrantSession = { throw PubkyException.Transport("PKARR failure") }

        val codes = signUpCodes(offline, offline, offline) {
            val error = assertFailsWith<AppError> { sut.registerIdentity("secret", "homeserver", "code") }
            assertTrue(error.isPubkyConnectionFailure())
        }

        assertEquals(3, codes.size)
    }

    @Test
    fun `no try of a sign-up from a link takes the look of an open form`() = test {
        whenever(pubkyStore.data).thenReturn(flowOf(PubkyStoreData()))
        val registered = grantSession("session-secret", "/pub/pubky.app/:rw")
        val firstTry = CompletableDeferred<Unit>()
        signUpCodes(
            {
                firstTry.complete(Unit)
                throw PubkyException.Transport("PKARR failure")
            },
            { registered },
            { registered },
        ) {
            sut.prepareSignUp(PUBLIC_KEY)
            val signUp = async { sut.registerIdentity("secret", "homeserver", "code") }
            firstTry.await()
            // The form looks once more between the two tries.
            runSuspendCatching { sut.prepareSignUp(PUBLIC_KEY) }
            signUp.await()
            assertEquals(listOf(false, false), looksTaken)

            // Once it is over, a form's own sign-up takes its look again.
            assertTrue(sut.prepareSignUp(PUBLIC_KEY))
            sut.signUp("secret", "homeserver", "code")
        }

        assertEquals(listOf(false, false, true), looksTaken)
    }

    @Test
    fun `a sign-up the homeserver refuses is not tried again`() = test {
        val codes = signUpCodes({ throw PubkyException.Identity("Identity record is invalid") }) {
            assertFailsWith<AppError> { sut.registerIdentity("secret", "homeserver", "code") }
        }

        assertEquals(listOf("code"), codes)
    }

    @Test
    fun `removing the Paykit v0_1 payment endpoints deletes each past a failure and a full page but no state`() = test {
        signInWith(capabilities = "/pub/pubky.app/:rw,/pub/paykit/:rw")
        val deleted = mutableListOf<String>()
        val flatPage = (1..100).map { "${LEGACY_ROOT}private/receipts/$it" }
        val listed = mapOf(
            "$LEGACY_ROOT|null" to flatPage,
            "$LEGACY_ROOT|${flatPage.last()}" to listOf(
                "${LEGACY_ROOT}onchain",
                "${LEGACY_ROOT}app-registry.json",
                "${LEGACY_ROOT}shared-state.bin",
                "${LEGACY_ROOT}shared-state-writes/",
                "${LEGACY_ROOT}shared-state-writes/1",
            ),
            "${LEGACY_ROOT}apps/bitkit/endpoints/|null" to listOf("${LEGACY_ROOT}apps/bitkit/endpoints/lightning"),
        )

        val result = ServiceQueue.PUBKY.background {
            mockCoreFunctions {
                val name = it.method.name.substringBefore('-')
                coreCalls += name
                when (name) {
                    "listPubkyDirectoryPage" -> listed["${it.arguments[0]}|${it.arguments[1]}"].orEmpty()
                    "pubkySessionDelete" -> {
                        val path = it.arguments[1] as String
                        deleted += path
                        if (path.endsWith("onchain")) throw PubkyException.WriteFailed("responded with an error: 500 ")
                        Unit
                    }
                    else -> null
                }
            }.use { runSuspendCatching { sut.removeLegacyPaymentEndpoints(PUBLIC_KEY) } }
        }

        assertTrue(result.isFailure)
        assertEquals(listOf("/pub/paykit/v0/onchain", "/pub/paykit/v0/apps/bitkit/endpoints/lightning"), deleted)
    }

    @Test
    fun `removing the Paykit v0_1 payment endpoints fails on any listing error and ends on a repeated cursor`() = test {
        signInWith(capabilities = "/pub/pubky.app/:rw,/pub/paykit/:rw")
        val deleted = mutableListOf<String>()
        // Core lists a missing directory as an empty page, so an error naming a 404 is still a failure.
        var listingFails = true
        val stuckPage = listOf("${LEGACY_ROOT}onchain") + (2..100).map { "${LEGACY_ROOT}private/receipts/$it" }
        var listings = 0

        val results = ServiceQueue.PUBKY.background {
            mockCoreFunctions {
                when (it.method.name.substringBefore('-')) {
                    "listPubkyDirectoryPage" -> {
                        if (listingFails) throw PubkyException.Transport("list Pubky directory: HTTP 404 relay page")
                        listings++
                        if (it.arguments[0] == LEGACY_ROOT) stuckPage else emptyList()
                    }
                    "pubkySessionDelete" -> {
                        deleted += it.arguments[1] as String
                        Unit
                    }
                    else -> null
                }
            }.use {
                val failed = runSuspendCatching { sut.removeLegacyPaymentEndpoints(PUBLIC_KEY) }
                listingFails = false
                failed to runSuspendCatching { sut.removeLegacyPaymentEndpoints(PUBLIC_KEY) }
            }
        }

        assertTrue(results.first.isFailure)
        assertTrue(results.second.isSuccess)
        // The flat folder twice (the second page repeats the first's last entry), then Bitkit's endpoints folder once.
        assertEquals(3, listings)
        // The repeated page is not listed again, so its endpoint is deleted once.
        assertEquals(listOf("/pub/paykit/v0/onchain"), deleted)
    }

    @Test
    fun `a sign-out whose caller stops waiting ends there and keeps the session`() = test {
        signInWith(capabilities = "/pub/pubky.app/:rw,/pub/paykit/:rw")
        // Ends by itself, so a sign-out that outlives its caller fails the test instead of hanging it.
        val slow: suspend () -> Unit = { delay(2.seconds) }

        // On the real queue, whose own job ignores that the caller gave up.
        val result = ServiceQueue.PUBKY.background {
            @Suppress("UNCHECKED_CAST")
            mockCoreFunctions {
                if (it.method.name != REVOKE) return@mockCoreFunctions null
                slow.startCoroutineUninterceptedOrReturn((it as Invocation).rawArguments.last() as Continuation<Unit>)
            }.use { withTimeoutOrNull(100.milliseconds) { sut.signOut() } }
        }

        assertNull(result)
        // Nothing of the abandoned call runs later, when another identity may be signed in.
        assertEquals("session-secret", sut.sessionSecret(PUBLIC_KEY))
        verify(keychain, never()).delete(Keychain.Key.PAYKIT_SESSION.name)
    }

    @Test
    fun `a revoked session is gone here although the homeserver didn't answer, and its keys stay saved`() = test {
        signInWith(capabilities = "/pub/pubky.app/:rw")

        ServiceQueue.PUBKY.background {
            mockCoreFunctions { if (it.method.name == REVOKE) throw PubkyException.Transport("offline") }
                .use { assertFailsWith<AppError> { sut.revokeSession() } }
        }

        assertNull(sut.sessionSecret(PUBLIC_KEY))
        verify(keychain, never()).delete(any())
    }

    @Test
    fun `a grant is over only when the homeserver says so, and asking leaves the session saved`() = test {
        var refusal: Exception? = null
        val asked = mutableListOf<Any?>()

        val answers = ServiceQueue.PUBKY.background {
            mockCoreFunctions { call ->
                if (call.method.name.substringBefore('-') == REVOKE) {
                    asked += call.arguments[0]
                    refusal?.let { throw it }
                }
                Unit
            }.use {
                val isOver = sut.isGrantOver("refused-secret")
                refusal = PubkyException.Identity("revoke Pubky grant session (HTTP 401)")
                isOver to sut.isGrantOver("refused-secret")
            }
        }

        assertEquals(true to false, answers)
        assertEquals(listOf<Any?>("refused-secret", "refused-secret"), asked)
        verify(keychain, never()).delete(any())
    }

    @Test
    fun `an app's grant that stands isn't ended by asking, and is over only when the homeserver says so`() = test {
        val unauthorized = PubkyException.Identity("restore Pubky grant session (HTTP 401)")
        val cases = listOf(
            Triple(null, null, true),
            Triple(unauthorized, null, false),
            Triple(unauthorized, PubkyException.Transport("offline"), null),
            Triple(PubkyException.Transport("offline"), null, null),
            Triple(PubkyException.Identity("restore Pubky grant session (authentication failure)"), null, null),
        )
        for ((restore, revoke, isStanding) in cases) {
            val asked = mutableListOf<String>()
            val answer = ServiceQueue.PUBKY.background {
                mockCoreFunctions { call ->
                    val name = call.method.name.substringBefore('-').also { asked += it }
                    (if (name == REVOKE) revoke else restore)?.let { throw it }
                    if (name == REVOKE) return@mockCoreFunctions Unit
                    // The user can decline any path but this one.
                    val held = "/pub/pubky-dispatch/v1/apps/1ui67gx683i4nh5hmgbywkrkgc.json:rw"
                    if (call.arguments[2] != held) throw PubkyException.Identity("do not cover ${call.arguments[2]}")
                    grantSession("app-secret", held)
                }.use { sut.isAppGrantStanding("app-secret", appId = "94ebee99fe3e6ba1737c59820a288a33") }
            }

            assertEquals(isStanding, answer)
            assertEquals(restore == unauthorized, REVOKE in asked)
        }
        verify(keychain, never()).upsertString(any(), any())
        verify(keychain, never()).delete(any())
    }

    @Test
    fun `the session sign-out deletes no Paykit v0_1 payment endpoints`() = test {
        signInWith(capabilities = "/pub/pubky.app/:rw,/pub/paykit/:rw")

        onPubkyQueue { sut.signOut() }

        assertTrue("listPubkyDirectoryPage" !in coreCalls)
        assertTrue("pubkySessionDelete" !in coreCalls)
        assertTrue(REVOKE in coreCalls)
    }

    @Test
    fun `a session granted with the v0_1 Paykit scope only still restores`() = test {
        whenever(pubkyStore.data).thenReturn(flowOf(PubkyStoreData()))
        val held = "/pub/paykit/:rw"

        val result = ServiceQueue.PUBKY.background {
            mockCoreFunctions {
                when (it.method.name.substringBefore('-')) {
                    "pubkyAppProfileSessionCapabilities" -> "/pub/pubky.app/:rw"
                    "pubkyImportGrantSession" -> {
                        val required = (it.arguments[2] as String).split(',')
                        if (!held.split(',').containsAll(required)) {
                            throw PubkyException.Identity("Pubky session capabilities do not cover $required")
                        }
                        grantSession("old-secret", held)
                    }
                    else -> null
                }
            }.use { runSuspendCatching { sut.importSession("old-secret") } }
        }

        assertTrue(result.isSuccess, "A pre-3.2.0 session failed to restore: ${result.exceptionOrNull()}")
    }

    @Test
    fun `an import without the key the keychain doesn't give out names that as its cause`() = test {
        val unread = KeychainError.FailedToLoad(Keychain.Key.PUBKY_SECRET_KEY.name)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenAnswer { throw unread }

        onPubkyQueue {
            assertSame(unread, assertFailsWith<AppError> { sut.importSession("secret") }.cause)
        }
    }

    @Test
    fun `ensureDispatchSession revokes the session it replaces`() = test {
        signInWith(capabilities = "/pub/pubky.app/:rw")
        val extended = grantSession(secret = "extended-secret", capabilities = WALLET_CAPABILITIES)
        val revoked = mutableListOf<Any?>()

        ServiceQueue.PUBKY.background {
            mockCoreFunctions {
                when (it.method.name.substringBefore('-')) {
                    "pubkyPublicKeyFromSecret" -> PUBLIC_KEY
                    "pubkyAppProfileSessionCapabilities" -> "/pub/pubky.app/:rw"
                    "pubkyGrantSignIn" -> extended
                    REVOKE -> revoked.add(it.arguments[0]).let { _ -> Unit }
                    else -> null
                }
            }.use { sut.ensureDispatchSession("secret") }
        }

        assertEquals("extended-secret", sut.sessionSecret(PUBLIC_KEY))
        assertEquals(listOf<Any?>("session-secret"), revoked)
    }

    @Test
    fun `ensureDispatchSession keeps a session that already has the paths of the wallet`() = test {
        assertFalse(sut.lacksDispatchAccess(), "No session")
        signInWith(capabilities = "/pub/pubky.app/:rw,$WALLET_CAPABILITIES")
        assertFalse(sut.lacksDispatchAccess())

        val replaced = onPubkyQueue { sut.ensureDispatchSession("secret") }

        assertFalse(replaced)
        assertTrue("pubkyGrantSignIn" !in coreCalls)
    }

    @Test
    fun `ensureDispatchSession replaces a session without the paths of the wallet by one sign-in`() = test {
        // The second is from before Paykit had folders of its own.
        for (held in listOf("/pub/pubky.app/:rw", "/pub/pubky.app/:rw,$DISPATCH_CAPABILITIES")) {
            coreCalls.clear()
            signInWith(capabilities = held)
            assertTrue(sut.lacksDispatchAccess(), held)
            val extended = grantSession(secret = "extended-secret", capabilities = WALLET_CAPABILITIES)

            val replaced = onPubkyQueue(signIn = extended) { sut.ensureDispatchSession("secret") }

            assertTrue(replaced, held)
            assertEquals(1, coreCalls.count { it == "pubkyGrantSignIn" }, held)
            assertEquals("extended-secret", sut.sessionSecret(PUBLIC_KEY), held)
            assertTrue(signInCapabilities.split(',').containsAll(WALLET_CAPABILITIES.split(',')), held)
            assertTrue("/pub/paykit/:rw" in signInCapabilities.split(','), held)
        }
    }

    @Test
    fun `the secret for the wallet's paths is only of a session that has them, also when it is replaced meanwhile`() =
        test {
            assertNull(sut.dispatchSessionSecret(PUBLIC_KEY), "No session")
            whenever(pubkyStore.data).thenReturn(flowOf(PubkyStoreData()))
            val narrow = grantSession("session-secret", capabilities = "/pub/pubky.app/:rw")
            sut.activateRegisteredIdentity(narrow, "secret")
            assertNull(sut.dispatchSessionSecret(PUBLIC_KEY))

            val extended = grantSession("extended-secret", WALLET_CAPABILITIES)
            whenever(narrow.publicKey).thenAnswer {
                runBlocking { sut.activateRegisteredIdentity(extended, "secret") }
                PUBLIC_KEY
            }
            // On another thread, as the replacement needs the queue that this test can run on.
            val secret = withContext(Dispatchers.Default) { sut.dispatchSessionSecret(PUBLIC_KEY) }
            assertNull(secret, "Replaced as it is read")

            assertEquals("extended-secret", sut.dispatchSessionSecret(PUBLIC_KEY))
            assertNull(sut.dispatchSessionSecret(OTHER_KEY))
        }

    @Test
    fun `a session refresh keeps the dispatch paths the session already holds`() = test {
        signInWith(capabilities = "/pub/pubky.app/:rw,$WALLET_CAPABILITIES")
        val refreshed = grantSession(secret = "refreshed-secret", capabilities = WALLET_CAPABILITIES)

        onPubkyQueue(signIn = refreshed) { sut.signIn("secret") }

        assertTrue(signInCapabilities.split(',').containsAll(WALLET_CAPABILITIES.split(',')))
        assertEquals("refreshed-secret", sut.sessionSecret(PUBLIC_KEY))
    }

    @Test
    fun `signInForDispatch brings the paths of the wallet, also without a session before it`() = test {
        whenever(pubkyStore.data).thenReturn(flowOf(PubkyStoreData()))
        val signedIn = grantSession(secret = "wallet-secret", capabilities = WALLET_CAPABILITIES)
        for (held in listOf(null, "/pub/pubky.app/:rw", "/pub/pubky.app/:rw,$WALLET_CAPABILITIES")) {
            coreCalls.clear()
            held?.let { signInWith(capabilities = it) }

            onPubkyQueue(signIn = signedIn) { sut.signInForDispatch("secret") }

            assertEquals(1, coreCalls.count { it == "pubkyGrantSignIn" }, held)
            assertTrue(signInCapabilities.split(',').containsAll(WALLET_CAPABILITIES.split(',')), held)
            assertEquals("wallet-secret", sut.dispatchSessionSecret(PUBLIC_KEY), held)
        }
    }

    @Test
    fun `a session refresh adds no dispatch paths the session lacks`() = test {
        signInWith(capabilities = "/pub/pubky.app/:rw")
        val refreshed = grantSession(secret = "refreshed-secret", capabilities = "/pub/pubky.app/:rw")

        onPubkyQueue(signIn = refreshed) { sut.signIn("secret") }

        assertFalse(signInCapabilities.split(',').any { it in WALLET_CAPABILITIES.split(',') })
    }

    @Test
    fun `a sign-in of another identity carries no dispatch paths over`() = test {
        signInWith(capabilities = "/pub/pubky.app/:rw,$WALLET_CAPABILITIES")
        val other = grantSession(secret = "other-secret", capabilities = "/pub/pubky.app/:rw")

        onPubkyQueue(keyOwner = OTHER_KEY, signIn = other) { sut.signIn("other") }

        assertFalse(signInCapabilities.split(',').any { it in WALLET_CAPABILITIES.split(',') })
    }

    @Test
    fun `ensureDispatchSession refuses a key of another identity`() = test {
        signInWith(capabilities = "/pub/pubky.app/:rw")

        assertFailsWith<AppError> { onPubkyQueue(keyOwner = OTHER_KEY) { sut.ensureDispatchSession("secret") } }

        assertTrue("pubkyGrantSignIn" !in coreCalls)
        assertEquals("session-secret", sut.sessionSecret(PUBLIC_KEY))
    }

    @Test
    fun `the profile copy is read through the own session and publicly for others`() = test {
        signInWith(capabilities = "/pub/pubky.app/:rw")
        val copy = PubkyProfileData(name = "Alice", bio = "", tags = listOf("friend"))

        val own = onPubkyQueue(file = copy.toBitkitProfileCopy()) { sut.fetchBitkitProfileCopy(PUBLIC_KEY) }
        val other = onPubkyQueue(file = null) { sut.fetchBitkitProfileCopy(OTHER_KEY) }

        assertEquals(copy, own)
        assertNull(other)
        assertEquals(listOf("session-secret", "/pub/paykit/profile.json"), sessionGets.single())
        assertEquals("pubky://${OTHER_KEY.removePrefix("pubky")}/pub/paykit/profile.json", publicReads.single())
    }

    @Test
    fun `the profile copy is written and deleted only for the signed-in identity`() = test {
        signInWith(capabilities = "/pub/pubky.app/:rw")
        val copy = PubkyProfileData(name = "Alice", bio = "", tags = listOf("friend"))

        onPubkyQueue { sut.publishBitkitProfileCopy(copy, PUBLIC_KEY) }
        onPubkyQueue(file = null) { sut.deleteBitkitProfileCopy(PUBLIC_KEY) }
        onPubkyQueue(file = copy.toBitkitProfileCopy()) { sut.deleteBitkitProfileCopy(PUBLIC_KEY) }
        assertFailsWith<AppError> { onPubkyQueue { sut.publishBitkitProfileCopy(copy, OTHER_KEY) } }

        assertEquals(copy, PubkyProfileData.fromBitkitProfileCopy(puts.single()))
        assertEquals(1, coreCalls.count { it == "pubkySessionDelete" })
    }

    @Test
    fun `a profile copy another device deleted first counts as deleted`() = test {
        signInWith(capabilities = "/pub/pubky.app/:rw")
        val copy = PubkyProfileData(name = "Alice", bio = "", tags = emptyList()).toBitkitProfileCopy()
        val missing = PubkyException.WriteFailed(
            "delete failed: Request failed: Server responded with an error: 404 Not Found",
        )
        val failed = PubkyException.WriteFailed("delete failed: Request failed: Server responded with an error: 500 x")

        onPubkyQueue(file = copy, deleteError = missing) { sut.deleteBitkitProfileCopy(PUBLIC_KEY) }
        assertFailsWith<AppError> {
            onPubkyQueue(file = copy, deleteError = failed) { sut.deleteBitkitProfileCopy(PUBLIC_KEY) }
        }
    }

    @Test
    fun `approval accepts an http relay and the client the user approved`() {
        withAuthDetails(relay = "https://relay.example/inbox/", clientId = "example.app") {
            assertEquals("example.app", sut.validatedApprovalClientId(AUTH_URL, "example.app"))
        }
    }

    @Test
    fun `approval refuses a relay that is not an http url`() {
        withAuthDetails(relay = "ftp://relay.example/inbox/", clientId = "example.app") {
            assertFailsWith<PubkyAuthRequestError.InvalidUrl> {
                sut.validatedApprovalClientId(AUTH_URL, "example.app")
            }
        }
    }

    @Test
    fun `approval refuses a request whose client changed since the user approved it`() {
        withAuthDetails(relay = "https://relay.example/inbox/", clientId = "other.app") {
            assertFailsWith<PubkyAuthRequestError.RequesterChanged> {
                sut.validatedApprovalClientId(AUTH_URL, "example.app")
            }
        }
    }

    @Test
    fun `a message for a shop goes to its link as it was signed`() = test {
        val message = byteArrayOf(2, 1, 0)
        val sent = mutableListOf<List<Any?>>()

        ServiceQueue.PUBKY.background {
            mockCoreFunctions {
                assertEquals("pubkyDeliverCompanionMessage", it.method.name)
                sent += it.arguments.take(4)
                Unit
            }.use { sut.deliverCompanionMessage(AUTH_URL, "watch-only-account-v1", message) }
        }

        assertEquals(listOf(AUTH_URL, "x-bitkit-claim", "watch-only-account-v1", message), sent.single())
    }

    @Test
    fun `a message that failed tells whether the shop may have it`() = test {
        val message = byteArrayOf(2)
        val failures = listOf(
            PubkyCompanionClaimException.InvalidAuthUrl("no link") to true,
            PubkyCompanionClaimException.InvalidClaim("too long") to true,
            PubkyCompanionClaimException.EncryptionFailure("no secret") to true,
            PubkyCompanionClaimException.RelayDeliveryFailure("no answer") to false,
        )

        for ((failure, isBeforeSending) in failures) {
            val result = ServiceQueue.PUBKY.background {
                mockCoreFunctions { throw failure }.use {
                    runSuspendCatching { sut.deliverCompanionMessage(AUTH_URL, "watch-only-account-v1", message) }
                }
            }

            assertSame(failure, result.exceptionOrNull())
            assertEquals(isBeforeSending, failure.isBeforeSending(), failure::class.simpleName)
        }
    }

    @Test
    fun `the grants of a disconnected app end by the path of its record`() = test {
        val ended = mutableListOf<List<Any?>>()

        ServiceQueue.PUBKY.background {
            mockCoreFunctions {
                assertEquals(REVOKE_FOR_PATH, it.method.name.substringBefore('-'))
                ended += it.arguments.take(2)
                2u
            }.use { sut.endAppGrants(path = APP_PATH, secretKeyHex = "secret") }
        }

        assertEquals(listOf("defaultPubkyClientConfig", "pubkyConfigureClient"), configured)
        assertEquals(listOf<Any?>("secret", APP_PATH), ended.single())
    }

    @Test
    fun `grants that couldn't be ended fail, so that they are ended later`() = test {
        val failures = listOf(PubkyException.Transport("offline"), PubkyException.Identity("refused"))

        for (failure in failures) {
            ServiceQueue.PUBKY.background {
                mockCoreFunctions { throw failure }.use {
                    assertFailsWith<AppError> { sut.endAppGrants(path = APP_PATH, secretKeyHex = "secret") }
                }
            }
        }
    }

    private fun withAuthDetails(relay: String, clientId: String, block: () -> Unit) {
        val details = mock<PubkyAuthDetails>()
        whenever(details.relay).thenReturn(relay)
        whenever(details.clientId).thenReturn(clientId)
        mockStatic(Class.forName(CORE_FUNCTIONS_CLASS)).use {
            it.`when`<PubkyAuthDetails> { parsePubkyAuthUrl(AUTH_URL) }.thenReturn(details)
            block()
        }
    }

    /** bitkit-core's functions are static on the JVM; [answer] stands in for each one called on this thread. */
    private fun mockCoreFunctions(answer: (InvocationOnMock) -> Any?) =
        mockStatic(
            Class.forName(CORE_FUNCTIONS_CLASS),
            Answer {
                when (it.method.name.substringBefore('-')) {
                    "defaultPubkyClientConfig" -> clientConfig.also { _ -> configured += "defaultPubkyClientConfig" }
                    "pubkyConfigureClient" -> null.also { _ -> configured += "pubkyConfigureClient" }
                    else -> answer(it)
                }
            },
        )

    /** Runs [block] with bitkit-core giving [answers] to its sign-ups in turn, and returns the code each one used. */
    private suspend fun signUpCodes(
        vararg answers: () -> PubkyGrantSession,
        block: suspend () -> Unit,
    ): List<String> {
        val codes = mutableListOf<String>()
        // Opened and closed on the queue it holds on, while [block] waits on the test's own clock.
        val core = ServiceQueue.PUBKY.background {
            mockCoreFunctions {
                when (it.method.name.substringBefore('-')) {
                    "pubkyPrepareGrantSignUp" -> true.also { _ -> hasPreparedLook = true }
                    "pubkyDiscardPreparedGrantSignUp" -> null.also { _ -> hasPreparedLook = false }
                    "pubkyGrantSignUp" -> {
                        looksTaken += hasPreparedLook
                        hasPreparedLook = false
                        codes += it.arguments[2] as String
                        answers[codes.lastIndex]()
                    }
                    "pubkyAppProfileSessionCapabilities" -> "/pub/pubky.app/:rw"
                    else -> null
                }
            }
        }
        try {
            block()
        } finally {
            ServiceQueue.PUBKY.background { core.close() }
        }
        return codes
    }

    private suspend fun signInWith(capabilities: String) {
        whenever(pubkyStore.data).thenReturn(flowOf(PubkyStoreData()))
        sut.activateRegisteredIdentity(grantSession("session-secret", capabilities), "secret")
    }

    private fun grantSession(secret: String, capabilities: String) = mock<PubkyGrantSession> {
        on { sessionSecret } doReturn secret
        on { publicKey } doReturn PUBLIC_KEY
        on { this.capabilities } doReturn capabilities
    }

    /** Runs [block] on the queue [PubkyService] uses, with bitkit-core answering as a homeserver holding [file]. */
    private suspend fun <T> onPubkyQueue(
        keyOwner: String = PUBLIC_KEY,
        signIn: PubkyGrantSession? = null,
        file: ByteArray? = null,
        deleteError: Throwable? = null,
        block: suspend () -> T,
    ): T = ServiceQueue.PUBKY.background {
        mockCoreFunctions {
            val name = it.method.name.substringBefore('-')
            coreCalls += name
            when (name) {
                "pubkyPublicKeyFromSecret" -> keyOwner
                "pubkyAppProfileSessionCapabilities" -> "/pub/pubky.app/:rw"
                "pubkyGrantSignIn" -> signIn.also { _ -> signInCapabilities = it.arguments[2] as String }
                "pubkySessionGet" -> file.also { _ -> sessionGets += listOf(it.arguments[0], it.arguments[1]) }
                "fetchPubkyFileBounded" -> file.also { _ -> publicReads += it.arguments[0] }
                "pubkySessionPut" -> puts.add(it.arguments[2] as ByteArray).let { _ -> null }
                "pubkySessionDelete" -> deleteError?.let { error -> throw error }
                "listPubkyDirectoryPage" -> emptyList<String>()
                else -> null
            }
        }.use { block() }
    }
}
