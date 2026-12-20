package to.bitkit.services

import com.synonym.paykit.IdentityStatus
import com.synonym.paykit.PaykitAppRegistry
import com.synonym.paykit.PaykitException
import com.synonym.paykit.PaykitIdentitySecretKey
import com.synonym.paykit.PaykitSdk
import com.synonym.paykit.PaymentRequestRead
import com.synonym.paykit.PubkyIdentityCapability
import com.synonym.paykit.PubkyLocalSecretKey
import com.synonym.paykit.PubkySessionAccess
import com.synonym.paykit.PubkySessionBootstrap
import com.synonym.paykit.PubkySessionBootstrapResult
import com.synonym.paykit.paykitAuthorizerSessionCapabilities
import com.synonym.paykit.pubkyAppProfileSessionCapabilities
import com.synonym.paykit.pubkyPublicKeyFromSecret
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.PubkyStore
import to.bitkit.data.PubkyStoreData
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.ext.runSuspendCatching
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

class PaykitSdkServiceWipeTest {
    companion object {
        private const val RING_PUBKY = "3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private val REMOTE_STEP_TIMEOUT = 15.seconds
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `wipe drains a cancelled active read and rejects queued work`() = runTest {
        for (requests in listOf(false, true)) {
            val sdk = mock<PaykitSdk>()
            val releaseRead = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            whenever { sdk.identityStatus() }.doSuspendableAnswer {
                releaseRead.await()
                events += "read finished"
                IdentityStatus(RING_PUBKY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE)
            }
            whenever { sdk.readPaymentRequests(RING_PUBKY, null) }.doSuspendableAnswer {
                releaseRead.await()
                events += "read finished"
                PaymentRequestRead(
                    IdentityStatus(RING_PUBKY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE),
                    emptyList(),
                )
            }
            whenever { sdk.contactRecords() }.thenReturn(emptyList())
            val service = PaykitSdkService(mock(), mock(), mock(), settingsStore = mock()) { sdk }
            val read = async { if (requests) service.readPaymentRequests(RING_PUBKY) else service.identityStatus() }
            runCurrent()
            val queued = async {
                assertFailsWith<PaykitException.Storage> {
                    if (requests) service.readPaymentRequests(RING_PUBKY) else service.contactRecords()
                }
            }
            runCurrent()
            read.cancel()
            val wipe = async { service.withWalletWipe { events += "wipe" } }
            runCurrent()
            assertFalse(read.isCompleted)
            assertFalse(wipe.isCompleted)
            assertEquals(emptyList(), events)
            releaseRead.complete(Unit)

            assertFailsWith<CancellationException> { read.await() }
            assertEquals("wallet_wipe_in_progress", queued.await().code)
            wipe.await()
            assertEquals(listOf("read finished", "wipe"), events)
            verify(sdk, never()).contactRecords()
            verify(sdk, times(if (requests) 1 else 0)).readPaymentRequests(RING_PUBKY, null)
            assertEquals(emptyList(), service.contactRecords())
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `cancelled active session teardown finishes and discards its runtime before fresh work`() = runTest {
        for (forget in listOf(false, true)) {
            val sdk = mock<PaykitSdk>()
            val freshSdk = mock<PaykitSdk>()
            val release = CompletableDeferred<Unit>()
            val signedOut = IdentityStatus(null, PubkyIdentityCapability.SIGNED_OUT)
            whenever { sdk.signOut() }.doSuspendableAnswer {
                release.await()
                signedOut
            }
            whenever { sdk.forgetSessionAccess() }.doSuspendableAnswer {
                release.await()
                signedOut
            }
            whenever { freshSdk.contactRecords() }.thenReturn(emptyList())
            var handlesCreated = 0
            val service = PaykitSdkService(mock(), mock(), mock(), settingsStore = mock()) {
                if (handlesCreated++ == 0) sdk else freshSdk
            }
            val teardown = async {
                if (forget) service.forgetSessionAccess() else service.signOut()
            }
            runCurrent()
            val next = async { service.contactRecords() }
            teardown.cancel()
            runCurrent()
            assertFalse(teardown.isCompleted)
            assertFalse(next.isCompleted)
            release.complete(Unit)

            assertFailsWith<CancellationException> { teardown.await() }
            assertEquals(emptyList(), next.await())
            assertEquals(2, handlesCreated)
            assertEquals(1L, service.backupStateVersion.value)
            verify(sdk, never()).contactRecords()
            verify(freshSdk).contactRecords()
        }
    }

    @Test
    fun `session storage callbacks translate keychain failures and recover on retry`() {
        val keychain = mock<Keychain>()
        val blocking = mock<Keychain.BlockingAccess>()
        whenever(keychain.accessBlocking<Any?>(any())).doAnswer {
            it.getArgument<Keychain.BlockingAccess.() -> Any?>(0).invoke(blocking)
        }
        val provider = PaykitSdkSessionProvider(keychain, mock())
        val session = mock<PubkySessionAccess>()
        whenever(session.exportSessionSecret()).thenReturn("saved-session")
        provider.setLiveSessionAccess(session)
        val key = Keychain.Key.PAYKIT_SESSION.name
        whenever(keychain.loadString(key)).thenAnswer { throw KeychainError.FailedToLoad(key) }
            .thenReturn("saved-session")

        assertEquals(
            "session_load_failed",
            assertFailsWith<PaykitException.Storage> { provider.loadSessionAccess() }.code,
        )
        assertSame(session, provider.loadSessionAccess())
        whenever(blocking.delete(key)).thenAnswer { throw KeychainError.FailedToDelete(key) }.thenAnswer {
            whenever(keychain.loadString(key)).thenReturn(null)
        }

        assertEquals(
            "session_clear_failed",
            assertFailsWith<PaykitException.Storage> { provider.clearSessionAccess() }.code,
        )
        provider.clearSessionAccess()
        assertNull(provider.loadSessionAccess())
    }

    @Test
    fun `wallet wipe drains identity bootstrap and persistence and rejects queued imports`() = runTest {
        val keychain = mock<Keychain>()
        val sdk = mock<PaykitSdk>()
        val bootstrap = mock<PubkySessionBootstrap>()
        val access = mock<PubkySessionAccess>()
        whenever(access.exportSessionSecret()).thenReturn("new-session")
        val result = PubkySessionBootstrapResult(access, RING_PUBKY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE)
        val bootstrapStarted = CompletableDeferred<Unit>()
        val releaseBootstrap = CompletableDeferred<Unit>()
        val persistenceStarted = CompletableDeferred<Unit>()
        val releasePersistence = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        whenever(bootstrap.importSession(eq("active"), anyOrNull(), any())).doSuspendableAnswer {
            events.add("bootstrap")
            bootstrapStarted.complete(Unit)
            releaseBootstrap.await()
            result
        }
        whenever(bootstrap.republishIdentity(any())).thenReturn(true)
        whenever(keychain.upsertString(Keychain.Key.PAYKIT_SESSION.name, "new-session")).doSuspendableAnswer {
            persistenceStarted.complete(Unit)
            releasePersistence.await()
            events.add("persisted")
            Unit
        }
        val store = mock<PubkyStore> { on { data } doReturn flowOf(PubkyStoreData()) }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val service = PaykitSdkService(
            mock(),
            keychain,
            store,
            { bootstrap },
            dispatcher,
            settingsStore = mock(),
        ) { sdk }

        mockStatic(Class.forName("com.synonym.paykit.Paykit_androidKt")).use { native ->
            native.`when`<String> { paykitAuthorizerSessionCapabilities() }.thenReturn("capabilities")
            native.`when`<String> { pubkyAppProfileSessionCapabilities() }.thenReturn("profile")
            val active = async(start = CoroutineStart.UNDISPATCHED) { service.importSession("active") }
            bootstrapStarted.await()
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                assertFailsWith<PaykitException.Storage> { service.importSession("queued") }
            }
            val wipe = async(start = CoroutineStart.UNDISPATCHED) {
                service.withWalletWipe { events.add("cleanup") }
            }
            assertFalse(wipe.isCompleted)
            assertEquals(listOf("bootstrap"), events)

            releaseBootstrap.complete(Unit)
            persistenceStarted.await()
            assertFalse(wipe.isCompleted)
            assertEquals(listOf("bootstrap"), events)
            releasePersistence.complete(Unit)

            assertSame(result, active.await())
            assertEquals("wallet_wipe_in_progress", queued.await().code)
            wipe.await()
            assertEquals(listOf("bootstrap", "persisted", "cleanup"), events)
            verify(bootstrap, never()).importSession(eq("queued"), anyOrNull(), any())
        }
    }

    @Test
    fun `public read waiting to build an sdk when a wipe starts fails without building one`() = runTest {
        val keychain = mock<Keychain>()
        val releaseLocked = CompletableDeferred<Unit>()
        whenever(keychain.upsertString(Keychain.Key.PAYKIT_SESSION.name, "session"))
            .doSuspendableAnswer { releaseLocked.await() }
        val access = mock<PubkySessionAccess>()
        whenever(access.exportSessionSecret()).thenReturn("session")
        val store = mock<PubkyStore>()
        whenever(store.data).thenReturn(flowOf(PubkyStoreData()))
        val sdk = mock<PaykitSdk>()
        whenever(sdk.fetchPubkyFollows(RING_PUBKY, 10_000u)).thenReturn(listOf("follow"))
        var handlesCreated = 0
        val service = PaykitSdkService(
            mock(),
            keychain,
            store,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            bootstrapFactory = { mock() },
            settingsStore = mock(),
        ) {
            handlesCreated++
            sdk
        }

        val locked = async(start = CoroutineStart.UNDISPATCHED) {
            service.activateRegisteredIdentity(
                PubkySessionBootstrapResult(access, RING_PUBKY, PubkyIdentityCapability.PUBLIC_ONLY),
            )
        }
        val read = async(start = CoroutineStart.UNDISPATCHED) {
            assertFailsWith<PaykitException.Storage> { service.fetchPubkyFollows(RING_PUBKY) }
        }
        val wipe = async(start = CoroutineStart.UNDISPATCHED) { service.withWalletWipe { handlesCreated } }
        releaseLocked.complete(Unit)

        locked.await()
        assertEquals("wallet_wipe_in_progress", read.await().code)
        assertEquals(1, wipe.await())
        assertEquals(1, handlesCreated)
        verify(sdk, never()).fetchPubkyFollows(any(), any())
    }

    @Test
    fun `public reads during a wipe are rejected except for the wipe itself`() = runTest {
        val sdk = mock<PaykitSdk>()
        whenever(sdk.contactRecords()).thenReturn(emptyList())
        whenever(sdk.fetchPubkyFollows(RING_PUBKY, 10_000u)).thenReturn(listOf("follow"))
        var handlesCreated = 0
        val service = PaykitSdkService(mock(), mock(), mock(), settingsStore = mock()) {
            handlesCreated++
            sdk
        }
        service.contactRecords()
        val cleanupStarted = CompletableDeferred<Unit>()
        val releaseWipe = CompletableDeferred<Unit>()
        val wipe = async {
            service.withWalletWipe {
                service.contactRecords()
                assertEquals(listOf("follow"), service.fetchPubkyFollows(RING_PUBKY))
                cleanupStarted.complete(Unit)
                releaseWipe.await()
            }
        }
        cleanupStarted.await()

        val rejected = assertFailsWith<PaykitException.Storage> { service.fetchPubkyFollows(RING_PUBKY) }
        assertEquals("wallet_wipe_in_progress", rejected.code)
        verify(sdk, times(1)).fetchPubkyFollows(RING_PUBKY, 10_000u)
        assertEquals(2, handlesCreated)

        releaseWipe.complete(Unit)
        wipe.await()
        assertEquals(listOf("follow"), service.fetchPubkyFollows(RING_PUBKY))
        assertEquals(3, handlesCreated)
    }

    @Test
    fun `public read that a wipe overtakes fails without delaying the wipe`() = runTest {
        val sdk = mock<PaykitSdk>()
        whenever(sdk.contactRecords()).thenReturn(emptyList())
        val releaseRead = CompletableDeferred<List<String>>()
        whenever(sdk.fetchPubkyFollows(RING_PUBKY, 10_000u)).doSuspendableAnswer { releaseRead.await() }
        val service = PaykitSdkService(mock(), mock(), mock(), settingsStore = mock()) { sdk }
        service.contactRecords()
        val read = async(start = CoroutineStart.UNDISPATCHED) {
            assertFailsWith<PaykitException.Storage> { service.fetchPubkyFollows(RING_PUBKY) }
        }

        service.withWalletWipe {}
        assertFalse(read.isCompleted)
        releaseRead.complete(listOf("follow"))

        assertEquals("wallet_wipe_in_progress", read.await().code)
    }

    @Test
    fun `a wallet wipe never sets up again the SDK whose setup failed before it`() = runTest {
        val sdk = mock<PaykitSdk>()
        whenever { sdk.initialize() }
            .thenAnswer { throw PaykitException.Transport("transport_error", "Unavailable homeserver") }
            .thenReturn(IdentityStatus(RING_PUBKY, PubkyIdentityCapability.PUBLIC_ONLY))
        whenever { sdk.contactRecords() }.thenReturn(emptyList())
        var setups = 0
        val service = PaykitSdkService(
            mock(),
            mock(),
            mock(),
            ioDispatcher = StandardTestDispatcher(testScheduler),
            platformInitializer = { setups++ },
            settingsStore = mock(),
            sdkFactory = { sdk },
        )

        service.withWalletWipe {
            assertFailsWith<PaykitException.Transport> { service.initialize() }
            assertFailsWith<PaykitException.Transport> { service.contactRecords() }
        }

        assertEquals(1, setups)
        verify(sdk, times(1)).initialize()
        // Once the wipe is over, setting the SDK up works again
        service.initialize()
        assertEquals(emptyList(), service.contactRecords())
        verify(sdk, times(2)).initialize()
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `an abandoned cleanup whose registry read returns after the wipe saves no key generation and syncs nothing`() =
        runTest {
            val oldSdk = mock<PaykitSdk>()
            val newSdk = mock<PaykitSdk>()
            var sdk = oldSdk
            val registryStarted = CompletableDeferred<Unit>()
            val releaseRegistry = CompletableDeferred<Unit>()
            val registry = mock<PaykitAppRegistry> { on { keyGeneration }.thenReturn(2uL) }
            whenever(oldSdk.paykitAppRegistry(RING_PUBKY)).doSuspendableAnswer {
                registryStarted.complete(Unit)
                releaseRegistry.await()
                registry
            }
            val keychain = mock<Keychain>()
            val storageKey = "${Keychain.Key.PAYKIT_KEY_GENERATION.name}:$RING_PUBKY"
            val root = mock<PubkyLocalSecretKey>()
            val key = mock<PaykitIdentitySecretKey> { on { keyGeneration() }.thenReturn(2uL) }
            whenever(root.derivePaykitIdentitySecretKey(any())).thenReturn(key)

            mockStatic(Class.forName("com.synonym.paykit.Paykit_androidKt")).use { native ->
                native.`when`<String> { pubkyPublicKeyFromSecret(root) }.thenReturn(RING_PUBKY)
                mockConstruction(PaykitSdkSessionProvider::class.java) { provider, _ ->
                    whenever(provider.loadLocalSecretKey()).thenReturn(root)
                }.use {
                    val service = PaykitSdkService(
                        mock(),
                        keychain,
                        mock(),
                        ioDispatcher = StandardTestDispatcher(testScheduler),
                        settingsStore = mock(),
                    ) { sdk }

                    val cleanup = service.withWalletWipe {
                        // As the wipe's remote cleanup step runs it: detached, then abandoned at its bound. It is left
                        // running, as a native call that does not end on cancellation leaves its caller
                        val cleanup = async(currentCoroutineContext().minusKey(Job)) {
                            runSuspendCatching { service.syncPublicEndpoints(emptyList()) }
                        }
                        registryStarted.await()
                        withTimeoutOrNull(REMOTE_STEP_TIMEOUT) { cleanup.await() }
                        cleanup
                    }
                    sdk = newSdk
                    releaseRegistry.complete(Unit)

                    val failure = cleanup.await().exceptionOrNull()

                    verify(keychain, never()).upsertString(eq(storageKey), any())
                    verify(oldSdk, never()).syncPublicEndpointsWithReceivingDetails(any())
                    verify(newSdk, never()).syncPublicEndpointsWithReceivingDetails(any())
                    assertIs<PaykitException.Storage>(failure)
                }
            }
        }
}
