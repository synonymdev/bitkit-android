package to.bitkit.services.paykit

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.paykit.AllowList
import com.synonym.paykit.AllowedPeer
import com.synonym.paykit.KeptPeer
import com.synonym.paykit.ListAnswer
import com.synonym.paykit.ListCall
import com.synonym.paykit.ListEndpoint
import com.synonym.paykit.ListWaitReason
import com.synonym.paykit.ListWaitingForEndpoints
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PrivateListEndpoint
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import dagger.Lazy
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.RouteHintHop
import org.lightningdevkit.ldknode.RoutingFees
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.PrivatePaykitReservationData
import to.bitkit.data.PrivatePaykitReservationStore
import to.bitkit.data.SettingsData
import to.bitkit.ext.create
import to.bitkit.ext.createChannelDetails
import to.bitkit.ext.toHex
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.services.AddressDerivationInfo
import to.bitkit.services.CoreService
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitContactListsTest : BaseUnitTest(StandardTestDispatcher()) {
    companion object {
        private const val EXPIRY_SECONDS = 2_592_000uL
        private const val SCID = 7uL
        private const val USDT = "0xusdt"
        private val NOW = Instant.fromEpochSeconds(1_700_000_000)
        private val ALICE_BYTES = ByteArray(32) { 1 }
        private val BOB_BYTES = ByteArray(32) { 2 }
        private val CAROL_BYTES = ByteArray(32) { 3 }
        private val ALICE = checkNotNull(PubkyPublicKeyFormat.fromBytes(ALICE_BYTES))
        private val BOB = checkNotNull(PubkyPublicKeyFormat.fromBytes(BOB_BYTES))
        private val CAROL = checkNotNull(PubkyPublicKeyFormat.fromBytes(CAROL_BYTES))
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val synced = LightningState(nodeLifecycleState = NodeLifecycleState.Running, lastSuccessfulSyncAt = 1L)
    private val lightningState = MutableStateFlow(synced)
    private val sparkState = MutableStateFlow(SparkState(isReady = true))
    private val activitiesChanged = MutableStateFlow(0L)
    private val isWiping = MutableStateFlow(false)
    private val nodeChannel = createChannelDetails()
        .copy(channelId = "channel", inboundScidAlias = SCID, isChannelReady = true)

    /** What the wallet did, in order. */
    private val steps = mutableListOf<String>()
    private val sent = mutableListOf<Pair<String, List<PrivateListEndpoint>>>()
    private val peers = mutableListOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null))
    private val denied = mutableListOf<ByteArray>()
    private val deleted = mutableSetOf<String>()
    private val waiting = mutableMapOf<String, ListWaitReason>()
    private val usedAddresses = mutableSetOf<String>()

    /** The addresses and payment hashes the activities can't be read for. */
    private val unreadable = mutableSetOf<String>()

    /** What happens at each look for payments in the activities, before it is answered. */
    private var onLook: suspend () -> Unit = {}

    /** Those the server says hold money, and each it was asked about. */
    private val fundedAddresses = mutableSetOf<String>()
    private val askedAddresses = mutableListOf<String>()
    private var canAskServer = true
    private var answerTime = Duration.ZERO

    /** What happens before the server answers. */
    private var onAsk: suspend () -> Unit = {}

    /** When the node last synced, which it does all the time while the server answers. */
    private var lastSync: () -> Instant? = { now }
    private val unwatchedAddresses = mutableSetOf<String>()
    private val paidInvoices = mutableSetOf<String>()
    private var canReceive = true
    private var hasRouteHints = true
    private var isMadeBySpark = false
    private var appId = byteArrayOf(1)
    private var isReadToEnd = true

    /** What the wallet says of a contact, and what it says instead of its allow list. */
    private var keptPeer: () -> KeptPeer = { KeptPeer.KEPT }
    private var onAllowList: () -> Unit = {}
    private var enrolledAppId: () -> String? = { appId.toHex() }
    private var channels: List<String>? = listOf("channel")

    /** Whether an invoice for a contact goes to Spark now; null while that can't be told. */
    private var goesToSpark: Boolean? = null

    private var isInvoiceFailing = false

    /** Which of the invoices asked for fail, counted from one, and which of those made have no route hints. */
    private val failingInvoices = mutableSetOf<Int>()
    private val hintlessInvoices = mutableSetOf<String>()
    private var askedInvoices = 0

    /** What happens before an invoice is made. */
    private var onInvoice: suspend () -> Unit = {}
    private var isUsdtEnabled = false
    private var isRestoring = false
    private var isBackupUploaded = true
    private var isBackupStuck = false
    private var onBackup: () -> Unit = {}

    /** The addresses another phone reserved as well, and those it gave to someone else. */
    private val reservedElsewhere = mutableSetOf<String>()
    private val givenElsewhere = mutableSetOf<String>()
    private var now = NOW
    private val refusals = ArrayDeque<String>()

    /** A list Paykit kept although it can't send it: it refuses another with the same address or invoice. */
    private var held: List<PrivateListEndpoint>? = null

    // Whether the app ends while Paykit is asked for the one it holds.
    private var isHeldCutShort = false
    private val withdrawalRefusals = ArrayDeque<String?>()
    private var addresses = 0
    private var invoices = 0

    // How often Paykit was asked to send what waits.
    private var queued = 0

    private val addressReservationRepo = mock<PrivatePaykitAddressReservationRepo>()
    private var reservations = addressReservationRepo
    private val lightningRepo = mock<LightningRepo>()
    private val activityRepo = mock<ActivityRepo>()
    private val backupRepo = mock<BackupRepo>()
    private val sparkRepo = mock<SparkRepo> {
        on { state } doReturn sparkState
        on { canReceive() } doAnswer { sparkState.value.run { isReady && !isExiting } }
        on { madeInvoice(any(), any()) } doAnswer { isMadeBySpark }
    }
    private val requests = mock<PaykitWalletRequests> {
        on { isUsdtEnabled } doReturn suspend { this@PaykitContactListsTest.isUsdtEnabled }
    }

    /** The wallet open now, when a test says so. */
    private var openWallet: NativeWallet? = null

    private val sut by lazy { createSut() }

    @Before
    fun setUp() = test {
        whenever(addressReservationRepo.newContactAddress(any(), eq(true))).doSuspendableAnswer {
            steps += "address"
            Result.success("bcrt1qaddress${++addresses}")
        }
        whenever(addressReservationRepo.newContactAddresses(any(), eq(true), any())).doSuspendableAnswer { invocation ->
            val contacts = invocation.getArgument<List<String>>(0)
            val shouldContinue = invocation.getArgument<() -> Boolean>(2)
            val results = LinkedHashMap<String, Result<String>>(contacts.size)
            var failed = false
            val iterator = contacts.iterator()
            while (iterator.hasNext() && !failed && shouldContinue()) {
                val contact = iterator.next()
                val res = addressReservationRepo.newContactAddress(contact, true)
                results[contact] = res
                failed = res.isFailure
            }
            results
        }
        whenever(addressReservationRepo.areUsed(any())).doSuspendableAnswer {
            onLook()
            (it.getArgument<Collection<String>>(0) - unreadable).associateWith(usedAddresses::contains)
        }
        whenever(addressReservationRepo.isFunded(any())).doSuspendableAnswer {
            val asked = it.getArgument<String>(0)
            askedAddresses += asked
            onAsk()
            now += answerTime
            if (canAskServer) asked in fundedAddresses else null
        }
        whenever(addressReservationRepo.unwatchedAddresses(any()))
            .thenAnswer { it.getArgument<Collection<String>>(0).filter(unwatchedAddresses::contains).toSet() }
        whenever(addressReservationRepo.startSending(any(), any(), any())).thenAnswer {
            val address = it.getArgument<String>(1)
            address !in givenElsewhere && (it.getArgument<Boolean>(2) || address !in reservedElsewhere)
        }
        whenever(addressReservationRepo.startSending(any())).doSuspendableAnswer { invocation ->
            val entries = invocation.getArgument<Map<String, Pair<String, Boolean>>>(0)
            entries.entries.mapNotNull { (contact, entry) ->
                contact.takeIf { addressReservationRepo.startSending(contact, entry.first, entry.second) }
            }.toSet()
        }
        whenever(lightningRepo.lightningState).thenReturn(lightningState)
        whenever(lightningRepo.lastOnchainSyncAt).thenAnswer { lastSync() }
        whenever(lightningRepo.canReceive()).thenAnswer { canReceive }
        whenever(lightningRepo.contactEndpointGoesToSpark()).thenAnswer { goesToSpark }
        whenever(lightningRepo.getChannels())
            .thenAnswer { channels?.map { id -> nodeChannel.copy(channelId = id) } }
        whenever(lightningRepo.createInvoice(anyOrNull(), eq(""), eq(EXPIRY_SECONDS.toUInt()), eq(true)))
            .doSuspendableAnswer {
                steps += "invoice"
                val isFailing = ++askedInvoices in failingInvoices || isInvoiceFailing
                onInvoice()
                if (isFailing) Result.failure(AppError("offline")) else Result.success("invoice${++invoices}")
            }
        whenever(activityRepo.activitiesChanged).thenReturn(activitiesChanged)
        whenever(activityRepo.getActivity(any(), any())).doSuspendableAnswer {
            val hash = it.getArgument<String>(0)
            if (hash in unreadable) return@doSuspendableAnswer Result.failure<Activity?>(AppError("no database"))
            Result.success(Activity.Lightning(received(hash)).takeIf { hash in paidInvoices })
        }
        whenever(backupRepo.isWiping).thenReturn(isWiping)
        whenever(backupRepo.isRestoreInProgress()).thenAnswer { isRestoring }
        whenever(backupRepo.backUpWalletBeforeSending()).doSuspendableAnswer {
            steps += "backup"
            onBackup()
            if (isBackupStuck) awaitCancellation()
            isBackupUploaded
        }
        whenever(requests.usdtEndpoint()).thenReturn(ListEndpoint(PaykitUsdtProfile.IDENTIFIER, USDT))
        whenever(requests.wasLastReadToEnd(any())).thenAnswer { isReadToEnd }
        whenever(requests.refusalCode(any())).thenAnswer {
            (it.getArgument<Throwable>(0) as? WalletException.NotSent)?.failure?.code()
        }
    }

    private fun createSut(
        file: PaykitJsonFile<PaykitContactListsRecord> = PaykitJsonFile(
            folder.root.resolve("contact-lists.json"),
            PaykitContactListsRecord.serializer(),
        ) {
            PaykitContactListsRecord()
        },
    ) = PaykitContactLists(
        file = file,
        addressReservationRepo = Lazy { reservations },
        lightningRepo = Lazy { lightningRepo },
        sparkRepo = Lazy { sparkRepo },
        activityRepo = Lazy { activityRepo },
        backupRepo = Lazy { backupRepo },
        requests = Lazy { requests },
        parseInvoice = ::invoice,
        isOpen = { openWallet == null || it === openWallet },
        enrolledAppId = { enrolledAppId() },
        deletedContacts = { deleted },
        onQueued = { queued++ },
        clock = object : Clock {
            override fun now() = this@PaykitContactListsTest.now
        },
    )

    private fun invoice(bolt11: String): Bolt11Invoice {
        val hop = RouteHintHop("node", SCID, 0u, null, null, RoutingFees(0u, 0u))
        return mock {
            on { paymentHash() } doReturn bolt11.replace("invoice", "HASH")
            on { routeHints() } doReturn
                if (hasRouteHints && bolt11 !in hintlessInvoices) listOf(listOf(hop)) else emptyList()
            on { secondsSinceEpoch() } doReturn now.epochSeconds.toULong()
            on { expiryTimeSeconds() } doReturn EXPIRY_SECONDS
        }
    }

    private fun received(hash: String) = LightningActivity.create(
        id = hash,
        txType = PaymentType.RECEIVED,
        status = PaymentState.SUCCEEDED,
        value = 1uL,
        invoice = "",
        timestamp = 1uL,
    )

    private suspend fun wallet(): NativeWallet {
        val wallet = mock<NativeWallet>()
        whenever(wallet.appId()).thenReturn(appId)
        whenever(wallet.keptPeer(any())).thenAnswer { keptPeer() }
        whenever(wallet.allowList()).thenAnswer {
            onAllowList()
            AllowList(peers = peers.toList(), deny = denied.toList(), flagged = emptyList(), inviteCodes = emptyList())
        }
        whenever(wallet.queueLists(any())).thenAnswer { queue(it.getArgument(0)) }
        whenever(wallet.listsWaitingForEndpoints()).thenAnswer {
            waiting.map { (contact, reason) ->
                ListWaitingForEndpoints(checkNotNull(PubkyPublicKeyFormat.toBytes(contact)), reason)
            }
        }
        return wallet
    }

    private fun queue(calls: List<ListCall>) = calls.map { call ->
        when (call) {
            is ListCall.Publish -> answer(call.recipient) {
                refusals.removeFirstOrNull()?.let(::refuse)
                val endpoints = call.endpoints
                if (endpoints == held && isHeldCutShort) throw CancellationException()
                if (endpoints == held) refuse("transport")
                if (endpoints.any { it in held.orEmpty() }) refuse("endpoint_reused")
                steps += "send"
                sent += checkNotNull(PubkyPublicKeyFormat.fromBytes(call.recipient)) to endpoints
            }
            is ListCall.Withdraw -> answer(call.recipient) {
                steps += "withdraw"
                withdrawalRefusals.removeFirstOrNull()?.let(::refuse)
            }
        }
    }

    private fun answer(recipient: ByteArray, send: () -> Unit): ListAnswer {
        val error = runCatching(send).exceptionOrNull()
        return ListAnswer(recipient, null, error?.let { it as? WalletException ?: throw it })
    }

    private fun publishing(contacts: List<String>) = argThat<List<ListCall>> {
        map { (it as? ListCall.Publish)?.recipient?.let(PubkyPublicKeyFormat::fromBytes) } == contacts
    }

    private fun withdrawing(vararg contacts: String) = argThat<List<ListCall>> {
        map { (it as? ListCall.Withdraw)?.recipient?.let(PubkyPublicKeyFormat::fromBytes) } == contacts.toList()
    }

    // Alice goes in the first call, Bob in the next. Carol can still be added.
    private fun twoGroups(): List<String> {
        peers += (4..10).map { n -> AllowedPeer(ByteArray(32) { n.toByte() }, kept = true, reply = null) }
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        return peers.map { checkNotNull(PubkyPublicKeyFormat.fromBytes(it.pubky)) }
    }

    // Enough for several groups of lists being made.
    private fun manyContacts(): List<String> {
        peers += (11..66).map { n -> AllowedPeer(ByteArray(32) { n.toByte() }, kept = true, reply = null) }
        return twoGroups()
    }

    /** The real ones, on a wallet that counts what it is asked. */
    private suspend fun realReservations(asked: MutableList<String>): PrivatePaykitAddressReservationRepo {
        val ledger = MutableStateFlow(PrivatePaykitReservationData())
        val store = mock<PrivatePaykitReservationStore> { on { data } doReturn ledger }
        whenever(store.update(any())).thenAnswer {
            ledger.update(it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0))
        }
        var revealed = 0
        whenever(lightningRepo.newAddressInfoForType(any())).doSuspendableAnswer {
            Result.success(AddressDerivationInfo("bcrt1qaddress${++revealed}", revealed))
        }
        whenever(lightningRepo.revealReceiveAddresses(any(), any())).thenReturn(Result.success(Unit))
        whenever(lightningRepo.getAddressBalance(any())).doSuspendableAnswer {
            asked += "server"
            Result.success(0uL)
        }
        val coreService = mock<CoreService>()
        whenever(coreService.isAddressUsed(any())).thenAnswer {
            asked += "history"
            false
        }
        whenever(coreService.getAddressUsage(any())).thenAnswer {
            asked += "history"
            it.getArgument<Collection<String>>(0).associateWith { Result.success(false) }
        }
        return PrivatePaykitAddressReservationRepo(
            ioDispatcher = testDispatcher,
            reservationStore = store,
            settingsStore = mock { on { data } doReturn flowOf(SettingsData()) },
            coreService = coreService,
            lightningRepo = lightningRepo,
            cacheStore = mock { on { data } doReturn flowOf(AppCacheData()) },
            keychain = mock(),
            backupRepo = { backupRepo },
        )
    }

    // None of them is in the allow list as read, which has only Alice.
    private fun imported(): List<String> = manyContacts().drop(1).also { peers.subList(1, peers.size).clear() }

    private fun refuse(code: String): Nothing =
        throw WalletException.NotSent(mock<WalletFailure> { on { code() } doReturn code })

    // Such an invoice names no channel.
    private fun makeOnSpark() {
        goesToSpark = true
        isMadeBySpark = true
        hasRouteHints = false
    }

    private fun makeOnChannel() {
        goesToSpark = false
        isMadeBySpark = false
        hasRouteHints = true
    }

    /** Opens the wallet and reads its feed whole once. */
    private suspend fun TestScope.open(
        lists: PaykitContactLists = sut,
        wallet: NativeWallet? = null,
    ): Job {
        val native = wallet ?: wallet()
        return backgroundScope.launch { lists.follow(native) }.also { read(lists) }
    }

    /** The feed of the open wallet is read whole, which sends all that Paykit kept, unless [hasSentAll] is false. */
    private fun TestScope.read(lists: PaykitContactLists = sut, hasSentAll: Boolean = true) {
        lists.onRead(lists.onReading(), hasSentAll)
        lists.afterReceive()
        runCurrent()
    }

    /** The server keeps [contact], as the end of a save. */
    private fun TestScope.save(wallet: NativeWallet, contact: ByteArray) {
        peers += AllowedPeer(contact, kept = true, reply = null)
        sut.contactSaved(wallet, checkNotNull(PubkyPublicKeyFormat.fromBytes(contact)))
        sut.contactsSaved()
        runCurrent()
    }

    private fun TestScope.close(job: Job) {
        job.cancel()
        runCurrent()
    }

    private fun seen() = sent.toList().also { sent.clear() }

    private fun list(number: Int) = listOf(
        PrivateListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, "invoice$number", singleUse = true),
        onchain(number),
    )

    private fun onchain(number: Int) = PrivateListEndpoint(
        identifier = checkNotNull(PaykitBitcoin.onchainIdentifier("bcrt1qaddress$number")),
        payload = "bcrt1qaddress$number",
        singleUse = true,
    )

    @Test
    fun `every contact gets a list of their own, backed up before it goes out`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)

        open()

        assertEquals(listOf(ALICE to list(1), BOB to list(2)), seen())
        assertEquals(listOf("invoice", "address", "invoice", "address", "backup", "send", "send"), steps)
        assertEquals(mapOf("hash1" to ALICE, "hash2" to BOB), sut.contactsByPaymentHash())

        steps.clear()
        read()
        assertEquals(emptyList(), steps)
    }

    @Test
    fun `lists go out and come back eight at a time`() = test {
        val contacts = twoGroups()
        val wallet = wallet()

        close(open(wallet = wallet))
        assertEquals(contacts, seen().map { it.first })
        sut.whileDeletingAll { sut.takeAllBack(wallet, contacts) { it() } }

        inOrder(wallet) {
            verify(wallet).queueLists(publishing(contacts.take(8)))
            verify(wallet).queueLists(publishing(listOf(BOB)))
            contacts.chunked(8).forEach { verify(wallet).queueLists(withdrawing(*it.toTypedArray())) }
        }
        verify(wallet, times(2 + 2)).queueLists(any())
    }

    @Test
    fun `those taken back as the identity leaves stay so once the time for the others ran out`() = test {
        val contacts = twoGroups()
        val wallet = wallet()
        close(open(wallet = wallet))
        val asked = mutableListOf<Int>()
        doSuspendableAnswer {
            val lists = it.getArgument<List<ListCall>>(0)
            asked += lists.size
            if (asked.size == 2) awaitCancellation()
            queue(lists)
        }.whenever(wallet).queueLists(any())

        sut.withdrawAll(wallet)
        assertEquals(listOf(8, contacts.size - 8), asked)
        assertTrue(sut.hasListsToWithdraw("01"))

        // Only the others are left for the next sign-in.
        sut.withdrawAll(wallet)
        assertEquals(contacts.size - 8, asked.drop(2).single())
        assertFalse(sut.hasListsToWithdraw("01"))
    }

    @Test
    fun `eight lists are made first and then twenty four at a time, and all go out eight at a time`() = test {
        val contacts = manyContacts()
        val wallet = wallet()
        val calls = mutableListOf<Pair<Int, Int>>()
        doAnswer {
            val lists = it.getArgument<List<ListCall>>(0)
            calls += addresses to lists.size
            queue(lists)
        }.whenever(wallet).queueLists(any())

        open(wallet = wallet)

        assertEquals(contacts, seen().map { it.first })
        val made = listOf(8) + List(3) { 8 + 24 } + List(3) { 8 + 24 + 24 } + List(2) { contacts.size }
        assertEquals(made zip (List(8) { 8 } + 1), calls)
    }

    @Test
    fun `a contact added while a group goes out goes before the rest of it`() = test {
        val contacts = manyContacts()
        val wallet = wallet()
        doSuspendableAnswer {
            sut.contactsSaving(wallet, listOf(CAROL))
            sut.contactSaved(wallet, CAROL)
            queue(it.getArgument(0))
        }.whenever(wallet).queueLists(publishing(contacts.subList(8, 16)))

        open(wallet = wallet)

        assertEquals(contacts.take(16) + CAROL + contacts.drop(16), seen().map { it.first })
        assertEquals(contacts.size + 1, addresses)
    }

    @Test
    fun `a sign-out waits for no more than eight lists of a group and takes all back`() = test {
        val contacts = manyContacts()
        val wallet = wallet()
        doSuspendableAnswer {
            delay(1.5.seconds)
            queue(it.getArgument(0))
        }.whenever(wallet).queueLists(publishing(contacts.subList(8, 16)))
        open(wallet = wallet)

        sut.withdrawAll(wallet)
        runCurrent()

        assertEquals(contacts.take(16), seen().map { it.first })
        assertEquals(8 + 24, steps.count { it == "withdraw" })
        assertFalse(sut.hasListsToWithdraw("01"))
    }

    @Test
    fun `one refused list holds up no other in the call and only that one is tried again`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        val wallet = wallet()
        refusals += "transport"

        open(wallet = wallet)

        verify(wallet).queueLists(publishing(listOf(ALICE, BOB)))
        assertEquals(listOf(BOB to list(2)), seen())
        assertEquals(1, queued)
        now += 1.minutes
        read()

        verify(wallet).queueLists(publishing(listOf(ALICE)))
        verify(wallet, times(2)).queueLists(any())
        assertEquals(listOf(ALICE to list(1)), seen())
    }

    @Test
    fun `lists count as sent only once paykit answered for each of the call`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        val wallet = wallet()
        doAnswer { queue(it.getArgument(0)).take(1) }.whenever(wallet).queueLists(publishing(listOf(ALICE, BOB)))
        open(wallet = wallet)
        doAnswer { queue(it.getArgument(0)) }.whenever(wallet).queueLists(publishing(listOf(ALICE, BOB)))

        now += 1.minutes
        read()
        read()

        verify(wallet, times(2)).queueLists(publishing(listOf(ALICE, BOB)))
        verify(wallet, times(2)).queueLists(any())
    }

    @Test
    fun `a list paykit took isn't sent again when the second try of another one is cut short`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        refusals += listOf("transport", "transport")
        val job = open()
        held = list(2)
        isHeldCutShort = true
        now += 1.days + 1.seconds
        read()
        close(job)
        assertEquals(listOf(ALICE to listOf(list(3).first(), onchain(1))), seen())
        held = null

        open(createSut())

        assertEquals(listOf(BOB to list(2)), seen())
    }

    @Test
    fun `a list paykit holds goes out unchanged after the wallet closed while another one was sent`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        refusals += listOf("transport", "transport")
        val wallet = wallet()
        val job = open(wallet = wallet)
        held = list(2)
        doAnswer { invocation ->
            val calls = invocation.getArgument<List<ListCall>>(0)
            queue(calls.drop(1)).let { listOf(ListAnswer(ALICE_BYTES, null, WalletException.Closed())) + it }
        }.whenever(wallet).queueLists(publishing(listOf(ALICE, BOB)))
        now += 1.days + 1.seconds
        read()
        close(job)
        assertEquals(emptyList(), seen())
        held = null

        open(createSut())

        assertEquals(listOf(ALICE to listOf(list(3).first(), onchain(1)), BOB to list(2)), seen())
    }

    @Test
    fun `a list paykit holds goes out unchanged after a removal stopped the try with a fresh invoice`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        refusals += listOf("transport", "transport")
        val wallet = wallet()
        open(wallet = wallet)
        val isAsked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        whenever(addressReservationRepo.startSending(any())).doSuspendableAnswer {
            isAsked.complete(Unit)
            answer.await()
            it.getArgument<Map<String, Pair<String, Boolean>>>(0).keys
        }
        now += 1.days + 1.seconds
        read()
        assertTrue(isAsked.isCompleted)

        val removal = async {
            sut.removing(wallet, ALICE) { peers.removeIf { it.pubky.contentEquals(ALICE_BYTES) } }
        }
        runCurrent()
        refusals += "endpoint_reused"
        answer.complete(Unit)
        runCurrent()

        assertTrue(removal.isCompleted)
        assertEquals(listOf(BOB to list(2)), seen())
    }

    @Test
    fun `a list goes out as paykit may hold it after the app ended before it answered for a fresh invoice`() = test {
        for (holdsEarlier in listOf(true, false)) {
            folder.root.resolve("contact-lists.json").delete()
            addresses = 0
            invoices = 0
            val wallet = wallet()
            refusals += "transport"
            val first = createSut()
            val job = open(first, wallet = wallet)
            doSuspendableAnswer { awaitCancellation() }.whenever(wallet).queueLists(any())
            now += 1.days + 1.seconds
            read(first)
            close(job)
            assertEquals(2, invoices)

            if (holdsEarlier) refusals += "endpoint_reused"
            now += 1.days + 1.seconds
            open(createSut())

            val expected = if (holdsEarlier) list(1) else listOf(list(2).first(), onchain(1))
            assertEquals(listOf(ALICE to expected), seen(), "holds the earlier one: $holdsEarlier")
        }
    }

    @Test
    fun `a list is replaced when the invoice paykit may hold was paid while the app was closed`() = test {
        val wallet = wallet()
        refusals += "transport"
        val first = createSut()
        val job = open(first, wallet = wallet)
        doSuspendableAnswer { awaitCancellation() }.whenever(wallet).queueLists(any())
        now += 1.days + 1.seconds
        read(first)
        close(job)
        assertEquals(2, invoices)

        paidInvoices += "hash1"
        now += 1.days + 1.seconds
        open(createSut())

        assertEquals(listOf(ALICE to listOf(list(3).first(), onchain(2))), seen())
    }

    @Test
    fun `a new channel replaces a list only once paykit answered for its fresh invoice`() = test {
        makeOnChannel()
        val wallet = wallet()
        refusals += "transport"
        val first = createSut()
        val job = open(first, wallet = wallet)
        doSuspendableAnswer { awaitCancellation() }.whenever(wallet).queueLists(any())
        now += 1.days + 1.seconds
        read(first)
        close(job)
        assertEquals(2, invoices)

        channels = listOf("channel", "second")
        val next = createSut()
        open(next)
        assertEquals(listOf(ALICE to listOf(list(2).first(), onchain(1))), seen())

        read(next)
        assertEquals(listOf(ALICE to listOf(list(3).first(), onchain(2))), seen())
    }

    @Test
    fun `no list goes out any more once a sign-out took all back while an invoice was made`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        val wallet = wallet()
        refusals += listOf("transport", "transport")
        close(open(wallet = wallet))
        now += 1.days + 1.seconds
        val invoice = CompletableDeferred<Result<String>>()
        whenever(lightningRepo.createInvoice(anyOrNull(), eq(""), eq(EXPIRY_SECONDS.toUInt()), eq(true)))
            .doSuspendableAnswer { invoice.await() }
        open(wallet = wallet)

        sut.withdrawAll(wallet)
        invoice.complete(Result.success("invoice3"))
        runCurrent()

        assertEquals(emptyList(), seen())
        verify(wallet, never()).queueLists(withdrawing(ALICE, BOB))
        assertTrue(sut.hasListsToWithdraw("01"), "The next sign-in takes them back")
        sut.withdrawAll(wallet)
        verify(wallet).queueLists(withdrawing(ALICE, BOB))
        assertFalse(sut.hasListsToWithdraw("01"))
    }

    @Test
    fun `an invoice still being made as a sign-out takes all lists back ends in no list`() = test {
        val wallet = wallet()
        var invoice = CompletableDeferred<Unit>()
        onInvoice = { invoice.await() }
        open(wallet = wallet)

        sut.withdrawAll(wallet)
        invoice.complete(Unit)
        runCurrent()
        assertEquals(1, askedInvoices)
        assertEquals(0, addresses)

        // Nor does one being added.
        peers.clear()
        invoice = CompletableDeferred()
        sut.contactsSaving(wallet, listOf(BOB))
        sut.contactSaved(wallet, BOB)
        runCurrent()
        sut.withdrawAll(wallet)
        invoice.complete(Unit)
        runCurrent()

        assertEquals(2, askedInvoices)
        assertEquals(0, addresses)
        assertEquals(emptyList(), seen())
        assertFalse(sut.hasListsToWithdraw("01"))
    }

    @Test
    fun `a list paykit refused isn't tried again as it was once a sign-out took all back`() = test {
        val wallet = wallet()
        refusals += "transport"
        close(open(wallet = wallet))
        now += 1.days + 1.seconds
        held = list(1)
        val answer = CompletableDeferred<Unit>()
        doSuspendableAnswer {
            answer.await()
            queue(it.getArgument(0))
        }.whenever(wallet).queueLists(publishing(listOf(ALICE)))
        clearInvocations(wallet)
        open(wallet = wallet)

        sut.withdrawAll(wallet)
        answer.complete(Unit)
        runCurrent()

        verify(wallet).queueLists(any())
        sut.withdrawAll(wallet)
        verify(wallet).queueLists(withdrawing(ALICE))
        assertFalse(sut.hasListsToWithdraw("01"))
    }

    @Test
    fun `only the contact whose endpoint was reused gets a new address`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        val wallet = wallet()
        refusals += "endpoint_reused"

        open(wallet = wallet)

        verify(wallet).queueLists(publishing(listOf(ALICE, BOB)))
        assertEquals(listOf(BOB to list(2)), seen())
        now += 1.minutes
        read()

        verify(wallet).queueLists(publishing(listOf(ALICE)))
        assertEquals(listOf(ALICE to list(3)), seen())
        assertEquals(3, addresses)
    }

    @Test
    fun `a peer who isn't a contact or is blocked gets none`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = false, reply = null)
        peers += AllowedPeer(CAROL_BYTES, kept = true, reply = null)
        denied += CAROL_BYTES

        open()

        assertEquals(listOf(ALICE), seen().map { it.first })
    }

    @Test
    fun `a list that was used or can't be paid any more is replaced whole, once`() = test {
        val changes = listOf<Pair<String, (Int) -> Unit>>(
            "used" to { waiting[ALICE] = ListWaitReason.USED },
            "expiring" to { waiting[ALICE] = ListWaitReason.EXPIRING },
            "requested" to { waiting[ALICE] = ListWaitReason.REQUESTED },
            "waiting for another reason" to { waiting[ALICE] = ListWaitReason.OTHER },
            "address paid" to { usedAddresses += "bcrt1qaddress$it" },
            "invoice paid" to { paidInvoices += "hash$it" },
            "address type off" to { unwatchedAddresses += "bcrt1qaddress$it" },
            "invoice expired" to { now += 30.days },
            "channel closed" to { channels = listOf("other") },
        )
        open()
        assertEquals(listOf(ALICE to list(1)), seen())

        changes.forEachIndexed { index, (name, change) ->
            change(index + 1)
            activitiesChanged.update { it + 1 }
            read()
            assertEquals(listOf(ALICE to list(index + 2)), seen(), name)

            waiting.clear()
            read()
            assertEquals(emptyList(), seen(), name)
        }
    }

    @Test
    fun `a list that didn't reach its contact is replaced at most once a day, but at once when they ask`() = test {
        open()
        assertEquals(listOf(ALICE to list(1)), seen())
        waiting[ALICE] = ListWaitReason.NOT_DELIVERED

        for (number in 2..3) {
            now += 1.days - 1.seconds
            read()
            assertEquals(emptyList(), seen())

            now += 1.seconds
            read()
            assertEquals(listOf(ALICE to list(number)), seen())
        }

        waiting[ALICE] = ListWaitReason.REQUESTED
        read()
        assertEquals(listOf(ALICE to list(4)), seen())
    }

    @Test
    fun `an invoice spark made is replaced once spark exits, not while it only isn't connected`() = test {
        // No channel of the node is in its route hints.
        channels = emptyList()
        open()
        assertEquals(listOf(ALICE to list(1)), seen())

        sparkState.update { SparkState(isReady = false) }
        read()
        assertEquals(emptyList(), seen())

        canReceive = false
        sparkState.update { SparkState(isExiting = true) }
        read()
        assertEquals(listOf(ALICE to listOf(onchain(2))), seen())
    }

    @Test
    fun `an invoice spark made is replaced at once when a channel came that takes it, and still names its contact`() =
        test {
            channels = emptyList()
            makeOnSpark()
            open()
            assertEquals(listOf(ALICE to list(1)), seen())

            channels = listOf("channel")
            read()
            assertEquals(emptyList(), seen(), "Its inbound is too small")

            makeOnChannel()
            read()
            assertEquals(listOf(ALICE to list(2)), seen())
            assertEquals(mapOf("hash1" to ALICE, "hash2" to ALICE), sut.contactsByPaymentHash())
            read()
            assertEquals(emptyList(), seen())
        }

    @Test
    fun `an invoice of the channels is replaced at once when spark became ready to take it`() = test {
        sparkState.update { SparkState(hasStartFailed = true) }
        open()
        assertEquals(listOf(ALICE to list(1)), seen())

        sparkState.update { SparkState(isReady = true) }
        makeOnSpark()
        read()
        assertEquals(listOf(ALICE to list(2)), seen())
        read()
        assertEquals(emptyList(), seen())
    }

    @Test
    fun `an invoice of the channels is replaced once when another channel became ready, not when spark did`() = test {
        sparkState.update { SparkState(isReady = false) }
        makeOnChannel()
        open()
        assertEquals(listOf(ALICE to list(1)), seen())

        sparkState.update { SparkState(isReady = true) }
        read()
        assertEquals(emptyList(), seen(), "The channels still take it")

        channels = listOf("channel", "second")
        read()
        assertEquals(listOf(ALICE to list(2)), seen())
        read()
        assertEquals(emptyList(), seen())

        channels = listOf("channel")
        read()
        assertEquals(emptyList(), seen(), "Its other channel is still there")
    }

    @Test
    fun `an invoice spark made stays when a channel became ready that can't take it`() = test {
        channels = emptyList()
        makeOnSpark()
        open()
        assertEquals(listOf(ALICE to list(1)), seen())

        channels = listOf("channel")
        read()

        assertEquals(emptyList(), seen())
    }

    @Test
    fun `an inbound that moves around the limit replaces a list at most once a day`() = test {
        open()
        assertEquals(listOf(ALICE to list(1)), seen())

        for ((number, makeOnOther) in listOf(2 to ::makeOnSpark, 3 to ::makeOnChannel)) {
            makeOnOther()
            now += 1.days - 1.seconds
            read()
            assertEquals(emptyList(), seen())

            now += 1.seconds
            read()
            assertEquals(listOf(ALICE to list(number)), seen())
        }
    }

    @Test
    fun `a list still unsent gets the other invoice and keeps its address`() = test {
        channels = emptyList()
        makeOnSpark()
        refusals += "transport"
        open()
        assertEquals(emptyList(), seen())

        channels = listOf("channel")
        makeOnChannel()
        now += 1.minutes
        read()

        val invoice = PrivateListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, "invoice2", singleUse = true)
        assertEquals(listOf(ALICE to listOf(invoice, onchain(1))), seen())
        assertEquals(1, addresses)
    }

    @Test
    fun `lists kept without what was ready stay and still name their contact until their invoice moves`() = test {
        close(open())
        assertEquals(listOf(ALICE to list(1)), seen())
        val file = folder.root.resolve("contact-lists.json")
        val kept = file.readText()
        file.writeText(kept.replace(""","rails":["spark","channel"]""", ""))
        assertNotEquals(kept, file.readText())

        val lists = createSut()
        open(lists)
        assertEquals(emptyList(), seen())
        assertEquals(mapOf("hash1" to ALICE), lists.contactsByPaymentHash())

        makeOnSpark()
        read(lists)
        assertEquals(listOf(ALICE to list(2)), seen())
        assertEquals(mapOf("hash1" to ALICE, "hash2" to ALICE), lists.contactsByPaymentHash())
    }

    @Test
    fun `an invoice spark made stays while the channel that is to take it names no way to it`() = test {
        channels = emptyList()
        makeOnSpark()
        open()
        seen()

        channels = listOf("channel")
        makeOnChannel()
        hasRouteHints = false
        repeat(2) { read() }

        assertEquals(emptyList(), seen())
        assertEquals(1, addresses)
        assertEquals(2, invoices)
    }

    @Test
    fun `an invoice stays while the node can't tell its channels`() = test {
        open()
        seen()

        channels = null
        read()

        assertEquals(emptyList(), seen())
    }

    @Test
    fun `a list without an invoice is replaced once the wallet can take lightning`() = test {
        canReceive = false
        open()
        assertEquals(listOf(ALICE to listOf(onchain(1))), seen())

        canReceive = true
        read()

        val invoice = PrivateListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, "invoice1", singleUse = true)
        assertEquals(listOf(ALICE to listOf(invoice, onchain(2))), seen())
    }

    @Test
    fun `an invoice without route hints is left out, and none is made again until the channels change`() = test {
        hasRouteHints = false
        open()
        assertEquals(listOf(ALICE to listOf(onchain(1))), seen())

        steps.clear()
        read()

        assertEquals(emptyList(), steps)

        hasRouteHints = true
        channels = listOf("other")
        read()
        assertEquals(listOf(ALICE to list(2)), seen())
    }

    @Test
    fun `an invoice spark made needs no route hints`() = test {
        hasRouteHints = false
        isMadeBySpark = true

        open()

        assertEquals(listOf(ALICE to list(1)), seen())
    }

    @Test
    fun `a list saved before the app was closed goes out as it is, and no other is made`() = test {
        refusals += "transport"
        val first = open()
        assertEquals(emptyList(), seen())
        close(first)

        // Paykit still speaks of the list before.
        waiting[ALICE] = ListWaitReason.USED
        val reopened = createSut()
        refusals += "transport"
        open(reopened)
        assertEquals(emptyList(), seen())
        waiting.clear()
        now += 1.minutes
        read(reopened)

        assertEquals(listOf(ALICE to list(1)), seen())
        assertEquals(1, addresses)
    }

    @Test
    fun `an address counts as the contact's for good before its list starts to go out`() = test {
        val wallet = wallet()

        open(wallet = wallet)

        inOrder(addressReservationRepo, wallet) {
            verify(addressReservationRepo).startSending(ALICE, "bcrt1qaddress1", isBackedUp = false)
            verify(wallet).queueLists(publishing(listOf(ALICE)))
        }
    }

    @Test
    fun `a list still to be sent stays back once it can't be used any more, until a new one takes its place`() = test {
        val changes = listOf<Pair<String, () -> Unit>>(
            "address paid" to { usedAddresses += "bcrt1qaddress$addresses" },
            "invoice paid" to { paidInvoices += "hash$invoices" },
            "address type off" to { unwatchedAddresses += "bcrt1qaddress$addresses" },
            "invoice expired" to { now += 30.days },
            "channel closed" to { channels = listOf("other") },
            "usdt on" to { isUsdtEnabled = true },
        )
        for ((name, change) in changes) {
            folder.root.resolve("contact-lists.json").delete()
            refusals += "transport"
            val lists = createSut()
            val job = open(lists)
            assertEquals(emptyList(), seen(), name)
            change()
            activitiesChanged.update { it + 1 }
            now += 1.minutes

            isInvoiceFailing = true
            read(lists)
            assertEquals(emptyList(), seen(), name)
            isInvoiceFailing = false
            read(lists)

            assertEquals(ALICE to "bcrt1qaddress$addresses", seen().single().let { it.first to it.second[1].payload })
            close(job)
        }
    }

    @Test
    fun `a list still to be sent stays back while spark connects only if it can't be used any more`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        canReceive = false
        refusals += listOf("transport", "transport")
        open()
        usedAddresses += "bcrt1qaddress1"
        activitiesChanged.update { it + 1 }
        now += 1.minutes

        sparkState.value = SparkState(isSupported = true)
        read()

        assertEquals(listOf(BOB to listOf(onchain(2))), seen())
    }

    @Test
    fun `a list still to be sent that only lacks an invoice goes out when none can be made`() = test {
        canReceive = false
        refusals += "transport"
        open()
        canReceive = true
        isInvoiceFailing = true
        now += 1.minutes

        read()

        assertEquals(listOf(ALICE to listOf(onchain(1))), seen())
    }

    @Test
    fun `a list no finished backup holds is backed up again before the next try`() = test {
        isBackupUploaded = false
        refusals += listOf("transport", "transport", "transport")
        val first = open()
        assertEquals(listOf("invoice", "address", "backup"), steps)
        steps.clear()

        now += 1.minutes
        isBackupUploaded = true
        read()
        assertEquals(listOf("backup"), steps)
        steps.clear()

        now += 2.minutes
        read()
        close(first)
        open(createSut())

        assertEquals(listOf("send"), steps)
        assertEquals(listOf(ALICE to list(1)), seen())
    }

    @Test
    fun `a list saved before a crash cut its backup short is backed up before it goes out`() = test {
        isBackupStuck = true
        close(open())
        assertEquals(emptyList(), seen())
        steps.clear()
        isBackupStuck = false

        open(createSut())

        assertEquals(listOf("backup", "send"), steps)
        assertEquals(listOf(ALICE to list(1)), seen())
    }

    @Test
    fun `an address the backup shows another phone took too goes to nobody, and a new one is made at once`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        for (uploaded in listOf(true, false)) {
            folder.root.resolve("contact-lists.json").delete()
            steps.clear()
            isBackupUploaded = uploaded
            reservedElsewhere += "bcrt1qaddress${addresses + 1}"
            val number = addresses

            val job = open(createSut())

            assertEquals(listOf(BOB to list(number + 2), ALICE to list(number + 3)), seen(), "$uploaded")
            val made = listOf("invoice", "address")
            assertEquals(made + made + listOf("backup", "send") + made + listOf("backup", "send"), steps)
            close(job)
        }
    }

    @Test
    fun `lists in one backup all count as backed up before the first of them goes out`() = test {
        val contacts = manyContacts()
        val wallet = wallet()
        doAnswer {
            // The backup comes back through the other phone, which so counts all its addresses as reserved.
            reservedElsewhere += List(8 + 24) { n -> "bcrt1qaddress${n + 1}" }
            queue(it.getArgument(0))
        }.whenever(wallet).queueLists(publishing(contacts.subList(8, 16)))

        open(wallet = wallet)

        verify(wallet).queueLists(publishing(contacts.subList(16, 24)))
        assertEquals(contacts.mapIndexed { n, contact -> contact to list(n + 1) }, seen())
    }

    @Test
    fun `a list in the backup is replaced only once another phone gave its address to someone else`() = test {
        refusals += listOf("transport", "transport")
        val first = open()
        reservedElsewhere += "bcrt1qaddress1"
        now += 1.minutes
        read()
        // The second try was refused too, so the list was still the first one.
        assertEquals(0, refusals.size)
        assertEquals(1, addresses)
        close(first)
        givenElsewhere += "bcrt1qaddress1"

        open(createSut())

        assertEquals(listOf(ALICE to list(2)), seen())
    }

    @Test
    fun `a list that can't be sent is tried less and less often, and other contacts' lists go out`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        refusals += "transport"
        open()
        assertEquals(listOf(BOB to list(2)), seen())

        for (pause in listOf(1, 2, 4, 8, 16, 32, 60, 60)) {
            refusals += "transport"
            now += pause.minutes - 1.seconds
            read()
            assertEquals(1, refusals.size, "$pause")
            now += 1.seconds
            read()
            assertEquals(0, refusals.size, "$pause")
        }
        now += 1.hours
        read()

        assertEquals(listOf(onchain(1)), seen().single().second.drop(1))
        assertEquals(2, addresses)
    }

    @Test
    fun `a list with an address Paykit doesn't name keeps no other contact from theirs`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        whenever(addressReservationRepo.newContactAddress(eq(ALICE), eq(true))).thenReturn(Result.success("unknown"))

        open()

        assertEquals(listOf(BOB), seen().map { it.first })
    }

    // Paykit counts the 30 days of a list from when it takes it.
    @Test
    fun `a list that waited more than a day goes out with a fresh invoice`() = test {
        refusals += listOf("transport", "transport")
        close(open())
        now += 1.days
        close(open(createSut()))
        assertEquals(1, invoices)
        now += 1.seconds

        val lists = createSut()
        open(lists)

        assertEquals(listOf(ALICE to listOf(list(2).first(), onchain(1))), seen())
        assertEquals(1, steps.count { it == "backup" }, "A backup holds the address already")
        assertEquals(mapOf("hash2" to ALICE), lists.contactsByPaymentHash(), "Paykit never held the first one")

        paidInvoices += "hash2"
        activitiesChanged.value++
        runCurrent()
        assertEquals(onchain(2), seen().single().second.last(), "A payment to the fresh invoice counts")
    }

    @Test
    fun `an invoice sent before still names the contact however long the next list can't be sent`() = test {
        open()
        assertEquals(listOf(ALICE to list(1)), seen())
        waiting[ALICE] = ListWaitReason.USED
        refusals += "transport"
        read()
        waiting.clear()

        repeat(29 * 24) {
            refusals.clear()
            refusals += "transport"
            now += 1.hours + 1.seconds
            read()
        }

        assertEquals(emptyList(), seen())
        assertEquals(ALICE, sut.contactsByPaymentHash()["hash1"])
        assertEquals(ALICE, sut.contactsByPaymentHash()["hash2"], "Paykit may hold it although the call failed")
    }

    // It kept the list although the call failed. It takes a changed one only with another address.
    @Test
    fun `a list paykit holds already goes out unchanged however long it waited`() = test {
        refusals += listOf("transport", "endpoint_reused")
        open()
        now += 1.days + 1.seconds

        read()
        read()

        assertEquals(listOf(ALICE to list(1)), seen())
        assertEquals(1, addresses)
    }

    // The contact can get it from Paykit at any time. An invoice more at each try would push its own out of the record.
    @Test
    fun `a payment to a list paykit holds still names the contact however often it was tried`() = test {
        held = list(1)
        open()

        repeat(101) {
            now += 1.hours + 1.seconds
            read()
        }

        assertEquals(ALICE, sut.contactsByPaymentHash()["hash1"])
        assertEquals(2, invoices)
        held = null
        now += 1.hours
        read()
        assertEquals(listOf(ALICE to list(1)), seen())
    }

    @Test
    fun `a list whose fresh invoice paykit refuses only after a restart is replaced and still names the contact`() =
        test {
            refusals += listOf("transport", "transport")
            close(open())
            now += 1.days + 1.seconds
            // The app ends before Paykit answers.
            close(open(createSut()))
            held = list(1)

            val lists = createSut()
            open(lists)
            now += 1.minutes
            read(lists)

            assertEquals(listOf(ALICE to listOf(list(3).first(), onchain(2))), seen())
            assertEquals(List(3) { ALICE }, listOf("hash1", "hash2", "hash3").map(lists.contactsByPaymentHash()::get))
        }

    @Test
    fun `a list that waited goes out as it is when no invoice can be made`() = test {
        val withoutInvoice = listOf({ isInvoiceFailing = true }, { hasRouteHints = false }, { canReceive = false })
        for (change in withoutInvoice) {
            folder.root.listFiles()?.forEach { it.delete() }
            isInvoiceFailing = false
            hasRouteHints = true
            canReceive = true
            refusals += "transport"
            close(open(createSut()))
            val held = listOf(list(invoices).first(), onchain(addresses))
            change()
            now += 1.days + 1.seconds

            close(open(createSut()))

            assertEquals(listOf(ALICE to held), seen())
        }
    }

    @Test
    fun `lists stay with the contacts while the wallet is closed, and none is sent or made at the next open`() = test {
        close(open())
        assertEquals(listOf(ALICE to list(1)), seen())
        steps.clear()

        open(createSut())

        assertEquals(emptyList(), steps)
    }

    @Test
    fun `an invoice that can't be made takes no address and leaves the list for the next pass`() = test {
        open()
        seen()
        steps.clear()
        isInvoiceFailing = true
        usedAddresses += "bcrt1qaddress1"
        activitiesChanged.update { it + 1 }

        read()
        assertEquals(listOf("invoice"), steps)
        isInvoiceFailing = false
        read()

        assertEquals(listOf(ALICE to list(2)), seen())
    }

    @Test
    fun `spark makes four invoices at a time, and the node one`() = test {
        manyContacts()
        for ((isSpark, atOnce) in listOf(true to 4, false to 1)) {
            goesToSpark = isSpark
            var making = 0
            var most = 0
            onInvoice = {
                most = maxOf(most, ++making)
                delay(1.seconds)
                making--
            }
            folder.root.resolve("contact-lists.json").delete()

            val following = open(createSut())
            advanceTimeBy(1.hours)

            assertEquals(peers.size, seen().size)
            assertEquals(atOnce, most)
            close(following)
        }
    }

    @Test
    fun `the node makes one invoice at a time also when a channel takes over from spark on the way`() = test {
        manyContacts()
        goesToSpark = true
        var making = 0
        val besideOthers = mutableListOf<Int>()
        onInvoice = {
            besideOthers += ++making
            delay(1.seconds)
            making--
            goesToSpark = false
        }

        open()
        advanceTimeBy(1.hours)

        assertEquals(listOf(1, 2, 3, 4) + List(peers.size - 4) { 1 }, besideOthers)
    }

    @Test
    fun `an invoice that fails keeps the ones made beside it, and no more are asked for`() = test {
        val contacts = manyContacts()
        goesToSpark = true
        failingInvoices += 2

        open()

        assertEquals(contacts.take(4) - contacts[1], seen().map { it.first })
        assertEquals(4, askedInvoices)
        assertEquals(3, addresses)
        read()
        assertEquals((contacts - contacts.take(4).toSet() + contacts[1]).toSet(), seen().map { it.first }.toSet())
    }

    @Test
    fun `one invoice without route hints leaves the next lists theirs when others beside it had some`() = test {
        peers += (4..10).map { n -> AllowedPeer(ByteArray(32) { n.toByte() }, kept = true, reply = null) }
        goesToSpark = true
        hintlessInvoices += "invoice4"

        open()

        assertEquals(List(8) { if (it == 3) 1 else 2 }, seen().map { (_, endpoints) -> endpoints.size })
    }

    @Test
    fun `a removal waits for no invoice still being made, and takes no address for the contact`() = test {
        val wallet = wallet()
        onInvoice = { awaitCancellation() }
        val following = open(wallet = wallet)

        withTimeoutOrNull(1.seconds) { sut.removing(wallet, ALICE) { peers.clear() } } ?: error("It waited")

        close(following)
        assertEquals(0, addresses)
    }

    @Test
    fun `a payment that came while the app was closed is noticed at the next open`() = test {
        close(open())
        seen()
        paidInvoices += "hash1"

        open(createSut())

        assertEquals(listOf(ALICE to list(2)), seen())
    }

    @Test
    fun `a payment the activities miss is found once the app starts again`() = test {
        close(open())
        seen()
        fundedAddresses += "bcrt1qaddress1"

        open(createSut())

        assertEquals(listOf(ALICE to list(2)), seen())
    }

    @Test
    fun `the server is asked about an unpaid address once a day, not at every sync or open`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        repeat(3) { close(open()) }
        open()
        seen()
        repeat(5) {
            activitiesChanged.update { it + 1 }
            runCurrent()
        }
        assertEquals(listOf("bcrt1qaddress1", "bcrt1qaddress2"), askedAddresses)

        now += 1.days
        fundedAddresses += "bcrt1qaddress2"
        activitiesChanged.update { it + 1 }
        runCurrent()

        assertEquals(listOf(BOB to list(3)), seen())
        assertEquals(
            List(2) { listOf("bcrt1qaddress1", "bcrt1qaddress2") }.flatten() + "bcrt1qaddress3",
            askedAddresses,
        )

        askedAddresses.clear()
        now -= 1.days
        activitiesChanged.update { it + 1 }
        runCurrent()
        assertTrue("bcrt1qaddress1" in askedAddresses, "A clock set back doesn't put the next request off")
    }

    @Test
    fun `the server isn't asked about the address of a list that is replaced anyway`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        open()
        seen()
        askedAddresses.clear()
        waiting[ALICE] = ListWaitReason.USED
        now += 1.days

        activitiesChanged.update { it + 1 }
        runCurrent()

        assertEquals(listOf("bcrt1qaddress2", "bcrt1qaddress3"), askedAddresses)
        assertEquals(listOf(ALICE to list(3)), seen())
    }

    @Test
    fun `a list still to be sent stays back while its payments can't be looked up`() = test {
        for ((part, next) in listOf("bcrt1qaddress1" to 2, "hash3" to 4)) {
            val lists = createSut()
            refusals += "transport"
            val following = open(lists)
            assertEquals(emptyList(), seen(), part)
            unreadable += part
            now += 1.hours

            activitiesChanged.update { it + 1 }
            runCurrent()
            assertEquals(emptyList(), seen(), part)

            // Looked up again although no activity changed since.
            unreadable -= part
            usedAddresses += part
            paidInvoices += part
            read(lists)
            assertEquals(listOf(ALICE to list(next)), seen(), part)
            close(following)
            // So the next round starts with a new list.
            waiting[ALICE] = ListWaitReason.USED
        }
    }

    @Test
    fun `a new list goes out although the payments to the one before can't be looked up`() = test {
        open()
        seen()
        unreadable += "bcrt1qaddress1"
        waiting[ALICE] = ListWaitReason.USED

        activitiesChanged.update { it + 1 }
        runCurrent()

        assertEquals(ALICE to list(2), seen().first())
    }

    @Test
    fun `an address the server couldn't be asked about is asked about at the next sync`() = test {
        open()
        seen()
        askedAddresses.clear()
        now += 1.days
        fundedAddresses += "bcrt1qaddress1"
        canAskServer = false
        activitiesChanged.update { it + 1 }
        runCurrent()
        read()
        assertEquals(listOf("bcrt1qaddress1"), askedAddresses)
        assertEquals(emptyList(), seen())
        canAskServer = true

        activitiesChanged.update { it + 1 }
        runCurrent()

        assertEquals(listOf(ALICE to list(2)), seen())
    }

    // The node says "no money" when the server doesn't answer. Its own syncs then fail too, without an error here.
    @Test
    fun `no address is asked about while the node doesn't sync, and each once it does again`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        open()
        askedAddresses.clear()
        now += 1.days
        listOf(now, null).forEach { syncedAt ->
            lastSync = { syncedAt }
            now += 61.seconds
            activitiesChanged.update { it + 1 }
            runCurrent()
        }
        assertEquals(emptyList(), askedAddresses)
        lastSync = { now }

        repeat(2) { read() }

        assertEquals(listOf("bcrt1qaddress1", "bcrt1qaddress2"), askedAddresses)
    }

    @Test
    fun `an address asked about when the server just went away is asked about again once it answers`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        open()
        seen()
        askedAddresses.clear()
        now += 1.days
        val syncedAt = now
        lastSync = { syncedAt }
        now += 55.seconds
        answerTime = 10.seconds
        activitiesChanged.update { it + 1 }
        runCurrent()
        assertEquals(listOf("bcrt1qaddress1", "bcrt1qaddress2"), askedAddresses)
        askedAddresses.clear()
        lastSync = { now }
        fundedAddresses += "bcrt1qaddress1"

        read()

        assertEquals(listOf("bcrt1qaddress1", "bcrt1qaddress2", "bcrt1qaddress3"), askedAddresses)
        assertEquals(listOf(ALICE to list(3)), seen())
    }

    @Test
    fun `a sync from before the clock was set back doesn't count`() = test {
        open()
        seen()
        val syncedAt = now
        lastSync = { syncedAt }
        now -= 1.seconds
        activitiesChanged.update { it + 1 }
        runCurrent()
        lastSync = { now }
        fundedAddresses += "bcrt1qaddress1"

        read()

        assertEquals(listOf(ALICE to list(2)), seen())
    }

    @Test
    fun `a payment the server showed once counts also after it was spent`() = test {
        open()
        seen()
        now += 1.days
        fundedAddresses += "bcrt1qaddress1"
        isInvoiceFailing = true
        activitiesChanged.update { it + 1 }
        runCurrent()
        fundedAddresses.clear()
        isInvoiceFailing = false

        read()

        assertEquals(listOf(ALICE to list(2)), seen())
    }

    @Test
    fun `an address only the server knows as paid stays due until its list is replaced`() = test {
        open()
        seen()
        now += 1.days
        fundedAddresses += "bcrt1qaddress1"
        isInvoiceFailing = true
        repeat(3) {
            activitiesChanged.update { it + 1 }
            runCurrent()
        }
        isInvoiceFailing = false

        read()

        assertEquals(listOf(ALICE to list(2)), seen())
    }

    @Test
    fun `an address the activities show as paid isn't asked about`() = test {
        open()
        seen()
        askedAddresses.clear()
        usedAddresses += "bcrt1qaddress1"
        now += 1.days

        activitiesChanged.update { it + 1 }
        runCurrent()

        assertEquals(listOf(ALICE to list(2)), seen())
        assertEquals(listOf("bcrt1qaddress2"), askedAddresses)
    }

    @Test
    fun `new lists take one look at the history a group, and the server is asked about each address once`() = test {
        for ((count, groups) in listOf(10 to 2, 60 to 4, 200 to 9)) {
            peers.clear()
            peers += (1..count).map { AllowedPeer(ByteArray(32) { _ -> it.toByte() }, kept = true, reply = null) }
            folder.root.resolve("contact-lists.json").delete()
            val asked = mutableListOf<String>()
            reservations = realReservations(asked)

            val following = open(createSut())

            assertEquals(count, seen().map { (_, endpoints) -> endpoints.last().payload }.distinct().size)
            assertEquals(groups to count, asked.count { it == "history" } to asked.count { it == "server" })
            // The next check of the lists asks the server for none of them.
            activitiesChanged.update { it + 1 }
            runCurrent()
            assertEquals(groups + 1 to count, asked.count { it == "history" } to asked.count { it == "server" })
            close(following)
        }
    }

    @Test
    fun `new addresses that were paid before go to nobody, and only their contacts get another`() = test {
        peers += listOf(BOB_BYTES, CAROL_BYTES).map { AllowedPeer(it, kept = true, reply = null) }
        usedAddresses += "bcrt1qaddress1"
        fundedAddresses += listOf("bcrt1qaddress2", "bcrt1qaddress4")

        open()

        // The invoice of a list nobody was told of stays good.
        assertEquals(
            listOf(
                ALICE to listOf(list(1).first(), onchain(6)),
                BOB to listOf(list(2).first(), onchain(5)),
                CAROL to list(3),
            ),
            seen(),
        )
        assertEquals(3, invoices)
        verify(addressReservationRepo).confirmUnpaid(listOf(6, 5, 3).map { "bcrt1qaddress$it" })
    }

    @Test
    fun `an old payment noted while the server is asked keeps its address from counting as the contact's`() = test {
        onAsk = {
            onAsk = {}
            usedAddresses += "bcrt1qaddress1"
            activitiesChanged.update { it + 1 }
        }

        open()

        assertEquals("bcrt1qaddress2", seen().single().second.last().payload)
        verify(addressReservationRepo).confirmUnpaid(listOf("bcrt1qaddress2"))
        verify(addressReservationRepo, never()).confirmUnpaid(listOf("bcrt1qaddress1"))
    }

    @Test
    fun `an address asked about as a restore begins counts as the contact's only once that ended`() = test {
        onAsk = {
            onAsk = {}
            isRestoring = true
        }

        open()

        assertEquals(emptyList(), seen())
        verify(addressReservationRepo, never()).confirmUnpaid(listOf("bcrt1qaddress1"))

        isRestoring = false
        read()

        assertEquals(listOf(ALICE to list(1)), seen())
        verify(addressReservationRepo).confirmUnpaid(listOf("bcrt1qaddress1"))
    }

    @Test
    fun `a payment noted while new lists are backed up keeps the paid one back`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        onBackup = {
            onBackup = {}
            usedAddresses += "bcrt1qaddress1"
            activitiesChanged.update { it + 1 }
        }

        open()

        assertEquals(listOf(BOB to list(2), ALICE to listOf(list(1).first(), onchain(3))), seen())
    }

    @Test
    fun `new lists wait for a server that doesn't answer once for eight of them and go out all the same`() = test {
        val contacts = manyContacts()
        val syncedAt = now
        lastSync = { syncedAt }
        answerTime = 61.seconds

        open()

        assertEquals(List(contacts.size) { "bcrt1qaddress${it + 1}" }, askedAddresses)
        assertEquals(contacts, seen().map { it.first })
        askedAddresses.clear()
        answerTime = Duration.ZERO
        lastSync = { now }

        read()

        assertEquals(List(contacts.size) { "bcrt1qaddress${it + 1}" }, askedAddresses)
    }

    @Test
    fun `a server that doesn't answer is asked about each new address once, also when another was paid`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        val syncedAt = now
        lastSync = { syncedAt }
        answerTime = 61.seconds
        usedAddresses += "bcrt1qaddress1"

        open()

        assertEquals(listOf(2, 3).map { "bcrt1qaddress$it" }, askedAddresses)
        assertEquals(setOf(ALICE to listOf(list(1).first(), onchain(3)), BOB to list(2)), seen().toSet())
    }

    @Test
    fun `a new address that holds money goes to nobody, however long ago the last sync was`() = test {
        val syncedAt = now
        lastSync = { syncedAt }
        now += 61.seconds
        fundedAddresses += "bcrt1qaddress1"

        open()

        assertEquals(listOf(ALICE to listOf(list(1).first(), onchain(2))), seen())
    }

    @Test
    fun `the server is asked about eight addresses at a time`() = test {
        val contacts = manyContacts()
        var asking = 0
        var most = 0
        onAsk = {
            most = maxOf(most, ++asking)
            delay(1.seconds)
            asking--
        }

        open()
        advanceTimeBy(1.hours)

        assertEquals(contacts, seen().map { it.first })
        assertEquals(contacts.size, askedAddresses.size)
        assertEquals(8, most)
    }

    @Test
    fun `new lists the app closed on are looked up before they go out, and no address is given twice`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        onLook = { awaitCancellation() }
        close(open())
        assertEquals(emptyList(), seen())
        onLook = {}
        usedAddresses += "bcrt1qaddress1"

        open(createSut())

        assertEquals(listOf(ALICE to listOf(list(1).first(), onchain(3)), BOB to list(2)), seen())
        assertEquals(3, addresses)
    }

    @Test
    fun `no more lists are made in a pass once one failed`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        usedAddresses += "bcrt1qaddress1"
        whenever(addressReservationRepo.newContactAddress(eq(BOB), eq(true)))
            .thenReturn(Result.failure(AppError("full")))

        open()

        assertEquals(1, addresses)
        assertEquals(emptyList(), seen())
    }

    @Test
    fun `endpoints paykit takes no more are replaced by new ones, which go out after the same pause`() = test {
        refusals += listOf("endpoint_reused", "endpoint_reused")
        open()
        repeat(3) { read() }
        assertEquals(2, addresses)

        now += 1.minutes
        repeat(3) { read() }
        assertEquals(3, addresses)
        assertEquals(emptyList(), seen())

        now += 2.minutes
        read()
        assertEquals(listOf(ALICE to list(3)), seen())
    }

    @Test
    fun `a payment, a channel or spark that changes is noticed without another read of the feed`() = test {
        open()
        seen()

        usedAddresses += "bcrt1qaddress1"
        activitiesChanged.update { it + 1 }
        runCurrent()
        assertEquals(listOf(ALICE to list(2)), seen())

        canReceive = false
        channels = emptyList()
        lightningState.update { it.copy(channels = persistentListOf(nodeChannel)) }
        runCurrent()
        assertEquals(listOf(ALICE to listOf(onchain(3))), seen())

        canReceive = true
        sparkState.update { SparkState(isReady = false) }
        runCurrent()
        assertEquals(1, seen().size)
    }

    @Test
    fun `an app of the identity starts without the lists another one sent`() = test {
        close(open())
        seen()
        appId = byteArrayOf(2)

        open(createSut())

        assertEquals(listOf(ALICE to list(2)), seen())
    }

    @Test
    fun `an app that leaves before its first pass takes back no list of the one before it`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        val wallet = wallet()
        val following = open(wallet = wallet)
        withdrawalRefusals += "transport"
        sut.removing(wallet, BOB) { peers.removeAt(1) }
        close(following)
        steps.clear()

        appId = byteArrayOf(2)
        createSut().withdrawAll(wallet())

        assertEquals(emptyList(), steps)
    }

    @Test
    fun `a withdrawal that failed before the first pass is still owed as the identity leaves`() = test {
        val wallet = wallet()
        withdrawalRefusals += "transport"

        sut.removing(wallet, ALICE) { peers.clear() }

        assertTrue(sut.hasListsToWithdraw("01"))
        sut.withdrawAll(wallet)
        assertFalse(sut.hasListsToWithdraw("01"))
    }

    @Test
    fun `a deletion of all contacts before the first pass takes back no list of the app before`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        val wallet = wallet()
        val following = open(wallet = wallet)
        withdrawalRefusals += "transport"
        sut.removing(wallet, BOB) { peers.removeAt(1) }
        close(following)
        steps.clear()

        appId = byteArrayOf(2)
        val restarted = createSut()
        restarted.whileDeletingAll { restarted.takeAllBack(wallet(), emptyList()) { it() } }

        assertEquals(emptyList(), steps)
    }

    @Test
    fun `a contact deleted by itself as the deletion of all begins has their list taken back too`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        steps.clear()

        sut.whileDeletingAll {
            sut.removing(wallet, ALICE) { peers.clear() }
            sut.takeAllBack(wallet, emptyList()) { it() }
        }

        assertEquals(listOf("withdraw"), steps)
    }

    @Test
    fun `who ever sent this app a list is remembered, also once removed, until another app takes over`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        assertFalse(sut.hasSentList(ALICE))

        sut.listsReceived(wallet, setOf(ALICE))
        sut.listsReceived(wallet, setOf(BOB))
        sut.removing(wallet, BOB) {}
        sut.withdrawAll(wallet)
        sut.forgetAll()

        val restarted = createSut()
        assertEquals(listOf(true, true, false), listOf(ALICE, BOB, CAROL).map { restarted.hasSentList(it) })

        appId = byteArrayOf(2)
        val next = wallet()
        assertEquals(listOf(false, false), listOf(ALICE, BOB).map { restarted.hasSentList(it) }, "It got none yet")
        // The feed is read before the first pass.
        restarted.listsReceived(next, setOf(CAROL))
        open(restarted, next)
        assertEquals(listOf(false, false, true), listOf(ALICE, BOB, CAROL).map { restarted.hasSentList(it) })
    }

    @Test
    fun `without an app of the identity, nobody sent it a list`() {
        folder.root.resolve("contact-lists.json").writeText("""{"senders":["$ALICE"]}""")

        for (enrolled in listOf<() -> String?>({ null }, { throw AppError("unreadable") })) {
            enrolledAppId = enrolled
            assertFalse(createSut().hasSentList(ALICE))
        }
    }

    @Test
    fun `who sent the first list is remembered without asking the wallet, which may be busy`() = test {
        val wallet = wallet()

        sut.listsReceived(wallet, setOf(ALICE))

        verifyBlocking(wallet, never()) { appId() }
        open(wallet = wallet)
        assertTrue(sut.hasSentList(ALICE), "The first pass knows which app it is")
    }

    @Test
    fun `a list that a wallet closed meanwhile received is not remembered for the open one`() = test {
        openWallet = wallet()

        sut.listsReceived(wallet(), setOf(ALICE))

        assertFalse(sut.hasSentList(ALICE))
    }

    @Test
    fun `no list is made while spark connects, as it would lack lightning, but one is if spark can't start`() = test {
        canReceive = false
        sparkState.update { SparkState(isSupported = true) }
        open()
        assertEquals(emptyList(), steps)

        sparkState.update { it.copy(hasStartFailed = true) }
        read()

        assertEquals(listOf(ALICE to listOf(onchain(1))), seen())
    }

    @Test
    fun `nothing is made before the node synced, nor during a restore or a wipe`() = test {
        lightningState.update { LightningState(nodeLifecycleState = NodeLifecycleState.Running) }
        isRestoring = true
        open()
        assertEquals(emptyList(), steps)

        lightningState.update { synced }
        runCurrent()
        assertEquals(emptyList(), steps)
        isRestoring = false
        isWiping.update { true }
        read()
        assertEquals(emptyList(), steps)

        isWiping.update { false }
        read()
        assertEquals(1, seen().size)
    }

    @Test
    fun `usdt joins the list while it is on, and stays payable`() = test {
        open()
        seen()

        isUsdtEnabled = true
        read()

        assertEquals(
            listOf(ALICE to list(2) + PrivateListEndpoint(PaykitUsdtProfile.IDENTIFIER, USDT, singleUse = false)),
            seen(),
        )
    }

    @Test
    fun `a contact saved gets a list at once, but only after the feed was read whole`() = test {
        val wallet = wallet()
        backgroundScope.launch { sut.follow(wallet) }
        runCurrent()
        sut.contactsSaved()
        runCurrent()
        assertEquals(emptyList(), seen())
        read()
        assertEquals(listOf(ALICE), seen().map { it.first })

        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        sut.contactsSaved()
        runCurrent()

        assertEquals(listOf(BOB), seen().map { it.first })
    }

    @Test
    fun `a contact's list is made beside their save and goes out once it ended, before contacts are read`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        seen()
        steps.clear()
        whenever(wallet.allowList()).thenAnswer {
            steps += "read"
            AllowList(peers = peers.toList(), deny = emptyList(), flagged = emptyList(), inviteCodes = emptyList())
        }

        sut.contactsSaving(wallet, listOf(BOB))
        runCurrent()
        assertEquals(listOf("invoice", "address", "backup"), steps)
        assertEquals(1, queued)

        save(wallet, BOB_BYTES)
        assertEquals(listOf(BOB to list(2)), seen())
        assertEquals(listOf("invoice", "address", "backup", "send", "read"), steps)
        assertEquals(2, queued, "Paykit is told to send it")
        read()
        assertEquals(emptyList(), seen())
    }

    @Test
    fun `a contact's list goes out right after their save, whatever else the lists wait for`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        seen()
        whenever(wallet.listsWaitingForEndpoints()).doSuspendableAnswer { awaitCancellation() }

        sut.contactsSaving(wallet, listOf(BOB))
        runCurrent()
        save(wallet, BOB_BYTES)

        assertEquals(listOf(BOB to list(2)), seen())
    }

    @Test
    fun `a save that fails sends nothing and leaves its list for the next`() = test {
        val wallet = wallet()
        val following = open(wallet = wallet)
        seen()
        keptPeer = { KeptPeer.NOT_KEPT }

        sut.contactsSaving(wallet, listOf(BOB))
        runCurrent()
        sut.contactsSaved()
        read()
        assertEquals(emptyList(), seen())

        // Also when the wallet closes before the save ends.
        sut.contactsSaving(wallet, listOf(CAROL))
        runCurrent()
        close(following)
        sut.contactsSaved()
        open(wallet = wallet)
        assertEquals(emptyList(), seen())
        assertFalse("withdraw" in steps, "Neither got one")

        sut.contactsSaving(wallet, listOf(BOB, CAROL))
        save(wallet, BOB_BYTES)
        sut.contactsSaving(wallet, listOf(CAROL))
        save(wallet, CAROL_BYTES)
        assertEquals(listOf(BOB to list(2), CAROL to list(3)), seen())
        assertEquals(3, addresses)
    }

    @Test
    fun `a contact removed in another app keeps no list the app ended on while sending it`() = test {
        val wallet = wallet()
        doSuspendableAnswer { awaitCancellation() }.whenever(wallet).queueLists(publishing(listOf(ALICE)))
        close(open(wallet = wallet))
        peers.clear()
        keptPeer = { KeptPeer.NOT_KEPT }

        open(createSut(), wallet)

        assertEquals(1, steps.count { it == "withdraw" })
    }

    @Test
    fun `a contact removed in another app keeps no list from before one paykit refused`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        assertEquals(1, seen().size)
        waiting[ALICE] = ListWaitReason.USED
        refusals += "endpoint_reused"
        read()
        assertEquals(0, refusals.size)
        peers.clear()
        sut.allowList(wallet)
        read()
        assertFalse("withdraw" in steps, "Still a contact")

        // Also while the next try to send her one waits.
        keptPeer = { KeptPeer.NOT_KEPT }
        read()

        assertEquals(1, steps.count { it == "withdraw" })
    }

    @Test
    fun `a contact removed in another app keeps no list from before a save that failed`() = test {
        canReceive = false
        val wallet = wallet()
        open(wallet = wallet)
        assertEquals(1, seen().size)
        peers.clear()
        keptPeer = { KeptPeer.NOT_KEPT }

        canReceive = true
        sut.contactsSaving(wallet, listOf(ALICE))
        runCurrent()
        assertEquals(2, addresses, "Lightning makes another list")
        sut.contactsSaved()
        runCurrent()

        assertEquals(1, steps.count { it == "withdraw" })
        assertEquals(emptyList(), seen())
    }

    @Test
    fun `a save that fails leaves a withdrawal still owed to be tried again`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        withdrawalRefusals += "transport"
        sut.removing(wallet, ALICE) { peers.clear() }
        steps.clear()
        now += 1.hours

        sut.contactsSaving(wallet, listOf(ALICE))
        runCurrent()
        assertTrue("address" in steps, "The list is made beside the save")
        assertFalse("withdraw" in steps, "It would take back the list just made")
        sut.contactsSaved()
        read()

        assertEquals(1, steps.count { it == "withdraw" }, "Alice was deleted and still holds the list sent before")
        assertFalse(sut.hasListsToWithdraw("01"))
    }

    @Test
    fun `nothing is withdrawn any more once a contact saved again got their new list`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        withdrawalRefusals += "transport"
        sut.removing(wallet, ALICE) { peers.clear() }
        steps.clear()
        seen()
        now += 1.hours

        sut.contactsSaving(wallet, listOf(ALICE))
        runCurrent()
        save(wallet, ALICE_BYTES)
        assertEquals(listOf(ALICE to list(2)), seen())
        // Removed in another app of the identity since.
        peers.clear()
        now += 1.hours
        read()

        assertFalse("withdraw" in steps)
    }

    @Test
    fun `a contact removed or blocked right after their save gets no list`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        seen()
        listOf({ peers.removeAll { it.pubky.contentEquals(BOB_BYTES) } }, { denied += BOB_BYTES }).forEach { end ->
            val backup = CompletableDeferred<Unit>()
            whenever(backupRepo.backUpWalletBeforeSending()).doSuspendableAnswer {
                backup.await()
                true
            }
            sut.contactsSaving(wallet, listOf(BOB))
            save(wallet, BOB_BYTES)
            sut.removing(wallet, BOB) { end() }
            backup.complete(Unit)
            read()
            assertEquals(emptyList(), seen())
        }
        verify(wallet, times(2)).queueLists(withdrawing(BOB))
    }

    @Test
    fun `contacts saved one after the other each get their own list`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        seen()
        val backup = CompletableDeferred<Unit>()
        whenever(backupRepo.backUpWalletBeforeSending()).doSuspendableAnswer {
            backup.await()
            true
        }

        listOf(BOB to BOB_BYTES, CAROL to CAROL_BYTES).forEach { (contact, bytes) ->
            sut.contactsSaving(wallet, listOf(contact))
            save(wallet, bytes)
        }
        backup.complete(Unit)
        runCurrent()

        assertEquals(listOf(BOB to list(2), CAROL to list(3)), seen())
    }

    @Test
    fun `a contact added while the others get new lists goes before the rest of them`() = test {
        val contacts = twoGroups()
        val wallet = wallet()
        open(wallet = wallet)
        assertEquals(contacts, seen().map { it.first })
        val answer = CompletableDeferred<Unit>()
        doSuspendableAnswer {
            answer.await()
            queue(it.getArgument(0))
        }.whenever(wallet).queueLists(publishing(contacts.take(8)))

        channels = listOf("other")
        read()
        sut.contactsSaving(wallet, listOf(CAROL))
        save(wallet, CAROL_BYTES)
        answer.complete(Unit)
        runCurrent()

        assertEquals(contacts.take(8) + CAROL + BOB, seen().map { it.first })
    }

    @Test
    fun `the first lists of an import go out before the ninth is made, and one added alone goes before the rest`() =
        test {
            val imported = imported()
            val wallet = wallet()
            open(wallet = wallet)
            seen()
            var madeBefore = 0
            doSuspendableAnswer {
                madeBefore = addresses
                sut.contactsSaving(wallet, listOf(CAROL))
                sut.contactSaved(wallet, CAROL)
                queue(it.getArgument(0))
            }.whenever(wallet).queueLists(publishing(imported.take(8)))

            sut.contactsSaving(wallet, imported)
            imported.forEach { sut.contactSaved(wallet, it) }
            runCurrent()

            assertEquals(1 + 8, madeBefore)
            assertEquals(imported.take(8) + CAROL + imported.drop(8), seen().map { it.first })
        }

    @Test
    fun `lists made while an import is saved go out before more are made once it ended`() = test {
        val imported = imported()
        val wallet = wallet()
        open(wallet = wallet)
        seen()
        steps.clear()
        onBackup = {
            if (addresses == 1 + 16) imported.forEach { sut.contactSaved(wallet, it) }
        }

        sut.contactsSaving(wallet, imported)
        runCurrent()

        assertEquals(16, steps.take(steps.indexOf("send")).count { it == "address" })
        assertEquals(imported.toSet(), seen().map { it.first }.toSet())
        assertEquals(1 + imported.size, addresses)
    }

    @Test
    fun `a contact removed between two groups of an import gets no list, and the others get theirs`() = test {
        val imported = imported()
        val wallet = wallet()
        open(wallet = wallet)
        seen()
        val answer = CompletableDeferred<Unit>()
        doSuspendableAnswer {
            answer.await()
            queue(it.getArgument(0))
        }.whenever(wallet).queueLists(publishing(imported.take(8)))
        sut.contactsSaving(wallet, imported)
        imported.forEach { sut.contactSaved(wallet, it) }
        runCurrent()

        val removal = launch { sut.removing(wallet, imported[20]) {} }
        runCurrent()
        answer.complete(Unit)
        removal.join()
        runCurrent()

        assertEquals(imported - imported[20], seen().map { it.first })
        assertEquals(1 + imported.size - 1, addresses)
    }

    @Test
    fun `a contact another phone removed or blocked while a group is made gets no list, and the others do`() = test {
        val contacts = manyContacts()
        val wallet = wallet()
        onInvoice = {
            if (askedInvoices == 6) {
                denied += peers[4].pubky
                peers.removeAt(2)
            }
        }

        open(wallet = wallet)

        assertEquals(contacts - contacts[2] - contacts[4], seen().map { it.first })
        // Once as the pass begins, and once before each of the four groups.
        verify(wallet, times(1 + 4)).allowList()
    }

    @Test
    fun `lists wait for the next pass when the contacts can't be read before they go out`() = test {
        val contacts = manyContacts()
        var reads = 0
        onAllowList = { if (++reads == 2) refuse("transport") }

        open()
        assertEquals(emptyList(), seen())
        assertEquals(8, addresses)

        read()
        assertEquals(contacts, seen().map { it.first })
        assertEquals(contacts.size, addresses)
    }

    @Test
    fun `an invoice that fails ends the making, and the lists made before go out`() = test {
        val contacts = manyContacts()
        failingInvoices += 12

        open()

        assertEquals(contacts.take(11), seen().map { it.first })
        assertEquals(11, addresses)
        assertEquals(12, steps.count { it == "invoice" })
        read()
        assertEquals(contacts.drop(11), seen().map { it.first })
    }

    @Test
    fun `a contact saved while the backup server can't be reached gets their list after one try`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        seen()
        steps.clear()
        isBackupUploaded = false

        sut.contactsSaving(wallet, listOf(BOB))
        save(wallet, BOB_BYTES)

        assertEquals(listOf(BOB to list(2)), seen())
        assertEquals(1, steps.count { it == "backup" })
    }

    @Test
    fun `a save that ends after its wallet closed gives nothing out in the next one`() = test {
        val closed = wallet()
        val following = open(wallet = closed)
        seen()
        sut.contactsSaving(closed, listOf(BOB))
        close(following)
        open(wallet = wallet())

        sut.contactSaved(closed, BOB)
        sut.contactsSaved()
        runCurrent()

        assertEquals(emptyList(), seen())
    }

    @Test
    fun `the allow list is read again only after a change here or after a while, and any read of it counts`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        read()
        now += 14.minutes
        read()
        // The second one before the first list went out.
        verify(wallet, times(2)).allowList()

        now += 1.minutes
        read()
        verify(wallet, times(3)).allowList()

        now += 14.minutes
        sut.allowList(wallet)
        now += 14.minutes
        read()
        assertEquals(listOf(ALICE), sut.contacts(wallet))
        verify(wallet, times(4)).allowList()

        sut.contactsSaved()
        runCurrent()
        verify(wallet, times(5)).allowList()
    }

    @Test
    fun `a contact removed here is no contact right after that, however recently the allow list was read`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        read()
        assertEquals(listOf(ALICE), sut.contacts(wallet))

        sut.removing(wallet, ALICE) { peers.clear() }
        assertEquals(emptyList(), sut.contacts(wallet))

        // Also when nobody hears that they are gone.
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        sut.contactsSaved()
        assertEquals(listOf(BOB), sut.contacts(wallet))
        assertFailsWith<IllegalStateException> {
            sut.removing<Unit>(wallet, BOB) {
                peers.clear()
                error("no answer")
            }
        }
        assertEquals(emptyList(), sut.contacts(wallet))
    }

    @Test
    fun `a removal without an answer that arrives later takes the contact out of the list read before it`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        fun readFeed(hasSentAll: Boolean) = sut.onRead(sut.onReading(), hasSentAll)
        readFeed(hasSentAll = true)
        val overtaken = sut.onReading()
        assertFailsWith<WalletException.OutcomeUnknown> {
            sut.removing<Unit>(wallet, ALICE) {
                throw WalletException.OutcomeUnknown(mock<WalletFailure> { on { keptBatch() } doReturn ByteArray(1) })
            }
        }
        assertEquals(listOf(ALICE), sut.contacts(wallet))
        assertTrue(sut.hasPendingRemoval())
        assertTrue(sut.isLeaving(wallet, ALICE))
        assertFalse(sut.isLeaving(wallet, BOB))

        // Neither a read that began before the removal nor one that couldn't send it settles it.
        sut.onRead(overtaken, hasSentAll = true)
        assertEquals(listOf(ALICE), sut.contacts(wallet))
        readFeed(hasSentAll = false)
        assertEquals(listOf(ALICE), sut.contacts(wallet))
        assertTrue(sut.hasPendingRemoval())
        assertTrue(sut.isLeaving(wallet, ALICE))

        peers.clear()
        readFeed(hasSentAll = true)
        assertFalse(sut.isLeaving(wallet, ALICE))
        assertEquals(emptyList(), sut.contacts(wallet))
        assertFalse(sut.hasPendingRemoval())

        // One that began before the removal and ends last changes nothing.
        clearInvocations(wallet)
        sut.onRead(overtaken, hasSentAll = true)
        assertFalse(sut.hasPendingRemoval())
        assertEquals(emptyList(), sut.contacts(wallet))
        verify(wallet, never()).allowList()
    }

    @Test
    fun `a removal that arrives late shows on the server at once, and in what was read with the next read`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        assertFailsWith<WalletException.OutcomeUnknown> {
            sut.removing<Unit>(wallet, ALICE) {
                throw WalletException.OutcomeUnknown(mock<WalletFailure> { on { keptBatch() } doReturn ByteArray(1) })
            }
        }
        assertEquals(listOf(ALICE), sut.contacts(wallet))

        // As with the next message to anybody.
        peers.clear()
        sut.onRead(sut.onReading(), hasSentAll = true)
        assertEquals(emptyList(), sut.contacts(wallet))

        // One removed on another phone, of which nothing tells here.
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        sut.contactsSaved()
        assertEquals(listOf(BOB), sut.contacts(wallet))
        peers.clear()
        assertEquals(listOf(BOB), sut.contacts(wallet))
        assertEquals(emptyList(), sut.allowList(wallet).contacts())
        assertEquals(emptyList(), sut.contacts(wallet))
    }

    @Test
    fun `a deleted contact gets no list while their removal can still arrive, nor once it did`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        seen()
        deleted += ALICE
        assertFailsWith<WalletException.OutcomeUnknown> {
            sut.removing<Unit>(wallet, ALICE) {
                throw WalletException.OutcomeUnknown(mock<WalletFailure> { on { keptBatch() } doReturn ByteArray(1) })
            }
        }

        // The server has them until it arrives, which any call can bring about, and the list read before even longer.
        read(hasSentAll = false)
        assertEquals(emptyList(), seen())
        peers.clear()
        activitiesChanged.update { it + 1 }
        runCurrent()
        assertEquals(emptyList(), seen())
        read()
        assertEquals(emptyList(), seen())

        // Saved again on another phone, of which nothing tells here.
        peers += AllowedPeer(ALICE_BYTES, kept = true, reply = null)
        now += 15.minutes
        read()
        assertEquals(listOf(ALICE to list(2)), seen())
    }

    @Test
    fun `a contact whose removal surely failed gets a new list without waiting for what was kept`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        read()
        seen()

        assertFailsWith<WalletException.RetryLater> {
            sut.removing<Unit>(wallet, ALICE) { throw WalletException.RetryLater(mock<WalletFailure>()) }
        }
        read(hasSentAll = false)

        assertEquals(listOf(ALICE to list(2)), seen())
        assertFalse(sut.isLeaving(wallet, ALICE))
    }

    // Unlike a deletion, nothing else notes whom an import blocks.
    @Test
    fun `a contact blocked without an answer gets no list until all that was kept is sent, or they are saved again`() =
        test {
            val wallet = wallet()
            open(wallet = wallet)
            seen()
            suspend fun block() = assertFailsWith<WalletException.OutcomeUnknown> {
                sut.removing<Unit>(wallet, ALICE) {
                    throw WalletException.OutcomeUnknown(
                        mock<WalletFailure> { on { keptBatch() } doReturn ByteArray(1) },
                    )
                }
            }

            block()
            read(hasSentAll = false)
            assertEquals(emptyList(), seen())
            read()
            assertEquals(listOf(ALICE to list(2)), seen())

            block()
            sut.contactSaved(wallet, ALICE)
            sut.contactsSaved()
            read(hasSentAll = false)
            assertEquals(listOf(ALICE to list(3)), seen())

            // What was kept goes with the store, so the next identity's contact isn't held back.
            block()
            sut.reload()
            read(hasSentAll = false)
            assertEquals(listOf(ALICE to list(4)), seen())
        }

    @Test
    fun `a removal is pending while any deletion is under way, and one cut short until all that was kept is sent`() =
        test {
            val wallet = wallet()
            open(wallet = wallet)
            sut.onRead(sut.onReading(), hasSentAll = true)
            assertFalse(sut.hasPendingRemoval())

            sut.onDeletionBegins(listOf(ALICE))
            sut.onDeletionBegins(listOf(ALICE, BOB))
            sut.removing(wallet, ALICE) { peers.clear() }
            sut.onRead(sut.onReading(), hasSentAll = true)
            assertTrue(sut.hasPendingRemoval())
            assertTrue(sut.isBeingDeleted(BOB))
            assertTrue(sut.isLeaving(wallet, BOB))
            sut.onDeletionEnded(listOf(ALICE, BOB))
            assertTrue(sut.hasPendingRemoval())
            assertTrue(sut.isBeingDeleted(ALICE))
            assertFalse(sut.isBeingDeleted(BOB))
            sut.onDeletionEnded(listOf(ALICE))
            assertFalse(sut.hasPendingRemoval())
            assertFalse(sut.isBeingDeleted(ALICE))

            assertNull(withTimeoutOrNull(3.seconds) { sut.removing(wallet, ALICE) { awaitCancellation() } })
            assertTrue(sut.hasPendingRemoval())
            sut.onRead(sut.onReading(), hasSentAll = true)
            assertFalse(sut.hasPendingRemoval())
        }

    @Test
    fun `only contacts whose removal may still arrive are pending after a deletion of all that failed`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        sut.onRead(sut.onReading(), hasSentAll = true)

        // It failed before the wallet was asked.
        assertFailsWith<AppError> { sut.removingAll(wallet, listOf(ALICE, BOB)) { throw AppError("full") } }
        assertFalse(sut.hasPendingRemoval())

        val refused = WalletException.NotSent(mock<WalletFailure>())
        val unknown = AppError("unknown")
        val failures = sut.removingAll(wallet, listOf(ALICE, BOB)) { mapOf(ALICE to refused, BOB to unknown) }

        assertEquals(mapOf(ALICE to refused, BOB to unknown), failures)
        assertTrue(sut.hasPendingRemoval())
        assertFalse(sut.isLeaving(wallet, ALICE))
        assertTrue(sut.isLeaving(wallet, BOB))
    }

    @Test
    fun `feed reads leave the list of contacts as read once everything kept was sent`() = test {
        val wallet = wallet()
        // A removal from before the start can still arrive with the first one.
        assertEquals(listOf(ALICE), sut.contacts(wallet))
        peers.clear()
        sut.onRead(sut.onReading(), hasSentAll = true)
        assertEquals(emptyList(), sut.contacts(wallet))
        clearInvocations(wallet)

        repeat(3) {
            sut.onRead(sut.onReading(), hasSentAll = true)
            sut.contacts(wallet)
        }

        verify(wallet, never()).allowList()
    }

    @Test
    fun `a contact's list is withdrawn before they are removed, and a pass under way gives them no other`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        val wallet = wallet()
        open(wallet = wallet)
        seen()
        steps.clear()
        // The pass is making Alice's list while Bob is removed.
        val invoice = CompletableDeferred<Unit>()
        usedAddresses += listOf("bcrt1qaddress1", "bcrt1qaddress2")
        activitiesChanged.update { it + 1 }
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            invoice.await()
            Result.success("invoice${++invoices}")
        }
        read()

        val removal = launch {
            sut.removing(wallet, BOB) {
                steps += "remove"
                peers.removeAll { it.pubky.contentEquals(BOB_BYTES) }
            }
        }
        runCurrent()
        invoice.complete(Unit)
        removal.join()
        read()

        assertTrue(steps.indexOf("withdraw") in 0..<steps.indexOf("remove"), "$steps")
        assertEquals(listOf(ALICE), seen().map { it.first })
        // A late payment to the withdrawn list still names them.
        assertEquals(BOB, sut.contactsByPaymentHash()["hash2"])
    }

    @Test
    fun `a removal the wallet closed before its turn leaves the next wallet's list alone`() = test {
        val closed = wallet()
        openWallet = closed
        val following = open(wallet = closed)
        assertEquals(listOf(ALICE to list(1)), seen())
        val other = CompletableDeferred<Unit>()
        launch { sut.removing(closed, BOB) { other.await() } }
        val stale = async { runCatching { sut.removing(closed, ALICE) { steps += "remove" } } }
        runCurrent()

        close(following)
        val next = wallet()
        openWallet = next
        other.complete(Unit)

        assertIs<PaykitWalletClosedError>(stale.await().exceptionOrNull())
        assertFalse("remove" in steps)
        verify(closed, never()).queueLists(withdrawing(ALICE))
        // The next wallet still knows the list, so the contact gets no other.
        open(wallet = next)
        assertEquals(emptyList(), seen())
    }

    @Test
    fun `a withdrawal that fails at a removal is repeated until paykit kept it`() = test {
        val wallet = wallet()
        val following = open(wallet = wallet)
        steps.clear()
        withdrawalRefusals += listOf("transport", "transport", "transport", "list_delivery_unknown")

        sut.removing(wallet, ALICE) { peers.clear() }
        repeat(3) { read() }
        assertEquals(List(2) { "withdraw" }, steps, "At once, then after a pause")
        now += 1.minutes
        read()
        assertEquals(List(3) { "withdraw" }, steps)

        // Also once the app starts again.
        close(following)
        val restarted = createSut()
        assertTrue(restarted.hasListsToWithdraw("01"))
        open(restarted, wallet)
        repeat(3) {
            now += 1.hours
            read(restarted)
        }
        assertEquals(List(4) { "withdraw" }, steps)
        assertFalse(restarted.hasListsToWithdraw("01"))
    }

    @Test
    fun `a contact added again after a failed withdrawal gets a list, and nothing is withdrawn any more`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        seen()
        withdrawalRefusals += "transport"
        sut.removing(wallet, ALICE) { peers.clear() }
        steps.clear()

        peers += AllowedPeer(ALICE_BYTES, kept = true, reply = null)
        sut.contactsSaved()
        repeat(3) {
            now += 1.hours
            read()
        }

        assertEquals(listOf(ALICE to list(2)), seen())
        assertFalse("withdraw" in steps)
    }

    @Test
    fun `the list of a contact removed or blocked in another app is taken back until paykit kept that`() = test {
        for (answer in listOf(KeptPeer.NOT_KEPT, KeptPeer.BLOCKED)) {
            val wallet = wallet()
            val following = open(wallet = wallet)
            assertEquals(1, seen().size)
            keptPeer = { answer }
            read()
            assertFalse("withdraw" in steps, "Still a contact as last read")

            peers.clear()
            now += 15.minutes
            withdrawalRefusals += "transport"
            val asked = queued
            read()
            assertEquals(asked, queued, "Paykit refused the withdrawal")
            now += 1.hours
            repeat(2) { read() }

            assertEquals(2, steps.count { it == "withdraw" })
            assertEquals(asked + 1, queued)
            verify(wallet, times(1)).keptPeer(any())
            assertEquals(emptyList(), seen())
            close(following)
            steps.clear()
            peers += AllowedPeer(ALICE_BYTES, kept = true, reply = null)
        }
    }

    @Test
    fun `a list stays while the wallet doesn't say that who holds it is no contact`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        peers.clear()
        val answers = listOf<() -> KeptPeer>({ KeptPeer.KEPT }, { KeptPeer.UNKNOWN }, { refuse("transport") })
        for (answer in answers) {
            keptPeer = answer
            now += 15.minutes
            read()
        }
        verify(wallet, times(answers.size)).keptPeer(any())

        keptPeer = { KeptPeer.NOT_KEPT }
        isReadToEnd = false
        now += 15.minutes
        read()
        assertFalse("withdraw" in steps, "It can't know before it read the feed to its end")

        isReadToEnd = true
        read()
        assertEquals(1, steps.count { it == "withdraw" })
    }

    @Test
    fun `no list is taken back after a failed read of the contacts, nor from one being saved again`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        keptPeer = { KeptPeer.NOT_KEPT }
        peers.clear()
        onAllowList = { refuse("transport") }
        now += 15.minutes
        read()
        verify(wallet, never()).keptPeer(any())

        // The save begins while the contacts are read.
        onAllowList = { sut.contactsSaving(wallet, listOf(ALICE)) }
        read()
        verify(wallet, never()).keptPeer(any())
        assertFalse("withdraw" in steps)

        onAllowList = {}
        sut.contactsSaved()
        runCurrent()
        assertEquals(1, steps.count { it == "withdraw" }, "The save failed")
    }

    @Test
    fun `a contact whose removal was cut short gets a new list`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        seen()
        doSuspendableAnswer { awaitCancellation() }.whenever(wallet).queueLists(withdrawing(ALICE))

        assertNull(withTimeoutOrNull(3.seconds) { sut.removing(wallet, ALICE) {} })
        read()

        assertEquals(listOf(ALICE to list(2)), seen())
    }

    @Test
    fun `a contact removed here and added again in another app gets a list without a restart`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        seen()
        sut.removing(wallet, ALICE) { peers.clear() }
        read()
        assertEquals(emptyList(), seen())

        peers += AllowedPeer(ALICE_BYTES, kept = true, reply = null)
        now += 15.minutes
        read()

        assertEquals(listOf(ALICE to list(2)), seen())
    }

    @Test
    fun `once all lists were withdrawn a contact gets a new one, also when the time for it ran out`() = test {
        val wallet = wallet()
        close(open(wallet = wallet))
        seen()
        doSuspendableAnswer { awaitCancellation() }.whenever(wallet).queueLists(withdrawing(ALICE))

        assertTrue(sut.hasListsToWithdraw("01"))
        assertEquals(Unit, withTimeoutOrNull(3.seconds) { sut.withdrawAll(wallet) })
        assertTrue(sut.hasListsToWithdraw("01"))
        open()

        assertEquals(listOf(ALICE to list(2)), seen())
        assertEquals(setOf("hash1", "hash2"), sut.contactsByPaymentHash().keys)
    }

    @Test
    fun `only a pass that gave paykit lists or withdrawals to send asks for them to go out, once for all`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        val wallet = wallet()
        open(wallet = wallet)
        assertEquals(2, seen().size)
        assertEquals(1, queued)

        read()
        assertEquals(1, queued, "Nothing was due")

        peers += AllowedPeer(CAROL_BYTES, kept = true, reply = null)
        sut.contactsSaved()
        runCurrent()
        val carol = seen().single().first
        assertEquals(checkNotNull(PubkyPublicKeyFormat.fromBytes(CAROL_BYTES)), carol)
        assertEquals(2, queued, "A new contact's list")

        withdrawalRefusals += "transport"
        sut.removing(wallet, carol) { peers.removeAt(2) }
        assertEquals(2, queued, "Paykit refused the withdrawal")
        read()
        assertEquals(3, queued, "The next pass repeats it")

        val bob = checkNotNull(PubkyPublicKeyFormat.fromBytes(BOB_BYTES))
        sut.removing(wallet, bob) { peers.removeAt(1) }
        assertEquals(4, queued, "A removed contact's withdrawal goes out at once")
        read()
        assertEquals(4, queued)

        waiting[ALICE] = ListWaitReason.USED
        refusals += "transport"
        read()
        assertEquals(emptyList(), seen())
        assertEquals(4, queued, "Paykit took nothing")
    }

    @Test
    fun `no list goes out while a call the user waits for has the wallet, and all go after it`() = test {
        val contacts = twoGroups()
        val wallet = wallet()
        val answer = CompletableDeferred<Unit>()
        doSuspendableAnswer {
            answer.await()
            queue(it.getArgument(0))
        }.whenever(wallet).queueLists(publishing(contacts.take(8)))
        open(wallet = wallet)

        val duringCall = sut.withoutLists {
            answer.complete(Unit)
            runCurrent()
            read()
            seen().map { it.first }
        }

        assertEquals(contacts.take(8), duringCall, "Only those already on their way")
        runCurrent()
        assertEquals(listOf(BOB), seen().map { it.first })
    }

    @Test
    fun `a deletion of all contacts takes each list back once, before the first of them goes`() = test {
        val bob = checkNotNull(PubkyPublicKeyFormat.fromBytes(BOB_BYTES))
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        val wallet = wallet()
        open(wallet = wallet)
        seen()
        steps.clear()

        sut.whileDeletingAll {
            sut.takeAllBack(wallet, listOf(ALICE, bob)) { it() }
            // Neither has a list, and both are still contacts, one of them just added.
            sut.contactSaved(wallet, bob)
            sut.contactsSaved()
            read()
            assertEquals(emptyList(), seen())
            // Another deletion that ends meanwhile changes nothing.
            sut.onDeletionBegins(listOf(ALICE))
            sut.onDeletionEnded(listOf(ALICE))
            read()
            sut.removingAll(wallet, listOf(ALICE, bob)) {
                peers.forEach { steps += "remove" }
                peers.clear()
                emptyMap()
            }
        }

        assertEquals(listOf("withdraw", "withdraw", "remove", "remove"), steps)
        assertFalse(sut.hasListsToWithdraw("01"))
    }

    @Test
    fun `lists that take over three seconds each are all taken back, each step within its thirty seconds`() = test {
        val contacts = twoGroups()
        val wallet = wallet()
        doSuspendableAnswer {
            delay(3.5.seconds * it.getArgument<List<ListCall>>(0).size)
            queue(it.getArgument(0))
        }.whenever(wallet).queueLists(any())

        sut.whileDeletingAll {
            sut.takeAllBack(wallet, contacts) { step -> withTimeoutOrNull(30.seconds) { step() } ?: error("silent") }
        }

        assertEquals(List(contacts.size) { "withdraw" }, steps)
    }

    @Test
    fun `a pass under way sends no list once a deletion of all contacts began`() = test {
        val contacts = twoGroups()
        val wallet = wallet()
        // The first call is on its way out while the deletion begins, and Bob's comes after it.
        val answer = CompletableDeferred<Unit>()
        doSuspendableAnswer {
            answer.await()
            steps += "arrive"
            queue(it.getArgument(0))
        }.whenever(wallet).queueLists(publishing(contacts.take(8)))
        open(wallet = wallet)
        val deletion = launch {
            sut.whileDeletingAll {
                sut.takeAllBack(wallet, contacts) { it() }
                contacts.chunked(8).forEach { group ->
                    sut.removingAll(wallet, group) {
                        peers.subList(0, group.size).clear()
                        emptyMap()
                    }
                }
            }
        }
        runCurrent()
        answer.complete(Unit)
        deletion.join()

        assertEquals(contacts.take(8), seen().map { it.first })
        assertEquals(8, addresses, "No other list was made")
        val arrivals = steps.filter { it == "arrive" || it == "withdraw" }
        assertEquals(listOf("arrive") + List(contacts.size) { "withdraw" }, arrivals)
    }

    @Test
    fun `a pass that read the contacts before a deletion of all sends no list once that is over`() = test {
        val wallet = wallet()
        // Another app of the identity removes Alice while the pass waits for its answer.
        val answer = CompletableDeferred<Unit>()
        whenever(wallet.allowList()).doSuspendableAnswer {
            val known = peers.toList()
            answer.await()
            AllowList(known, deny = emptyList(), flagged = emptyList(), inviteCodes = emptyList())
        }
        open(wallet = wallet)

        sut.whileDeletingAll { sut.takeAllBack(wallet, emptyList()) { it() } }
        peers.clear()
        answer.complete(Unit)
        runCurrent()

        assertEquals(emptyList(), seen())
    }

    @Test
    fun `a contact added just before a deletion of all gets no list once that is over`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        seen()
        // Bob's first list waits while another app of the identity removes both.
        val answer = CompletableDeferred<Unit>()
        whenever(backupRepo.awaitReservationImport()).doSuspendableAnswer { answer.await() }
        sut.contactsSaving(wallet, listOf(BOB))
        sut.contactSaved(wallet, BOB)
        runCurrent()
        peers.clear()

        sut.whileDeletingAll { sut.takeAllBack(wallet, emptyList()) { it() } }
        answer.complete(Unit)
        runCurrent()

        assertEquals(emptyList(), seen())
    }

    @Test
    fun `an invoice being made as a deletion of all contacts begins ends in no list`() = test {
        val wallet = wallet()
        val answer = CompletableDeferred<Unit>()
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            answer.await()
            Result.success("invoice")
        }
        open(wallet = wallet)
        // Another app of the identity removed Alice, so the deletion knows of nobody.
        peers.clear()

        val deletion = launch { sut.whileDeletingAll { sut.takeAllBack(wallet, emptyList()) { it() } } }
        runCurrent()
        answer.complete(Unit)
        deletion.join()
        runCurrent()

        assertEquals(0, addresses)
        assertEquals(emptyList(), seen())
    }

    @Test
    fun `a deletion that can't take every list back for now ends there, and the contacts get lists again`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        val bob = checkNotNull(PubkyPublicKeyFormat.fromBytes(BOB_BYTES))
        val wallet = wallet()
        open(wallet = wallet)
        seen()
        steps.clear()
        withdrawalRefusals += listOf(null, "transport")

        assertFailsWith<WalletException.NotSent> {
            sut.whileDeletingAll { sut.takeAllBack(wallet, listOf(ALICE, bob)) { it() } }
        }
        runCurrent()

        // His waits like any that couldn't be sent.
        assertEquals(listOf(ALICE), seen().map { it.first }, "At once, without another read")
        now += 1.hours
        read()
        assertEquals(listOf(bob), seen().map { it.first })
        assertEquals(2, steps.count { it == "withdraw" }, "The new lists take the place of the ones before")
    }

    @Test
    fun `taking all lists back fails with what can pass and forgets the one refused for good`() = test {
        val wallet = wallet()
        withdrawalRefusals += listOf("transport", "dispatch_not_admitted")

        val error = assertFailsWith<WalletException.NotSent> {
            sut.whileDeletingAll { sut.takeAllBack(wallet, listOf(ALICE, BOB)) { it() } }
        }

        assertEquals("transport", error.failure.code())
        verify(wallet).queueLists(withdrawing(ALICE, BOB))
        assertTrue(sut.hasListsToWithdraw("01"))
        sut.takeAllBack(wallet, emptyList()) { it() }
        verify(wallet).queueLists(withdrawing(ALICE))
        verify(wallet, times(2)).queueLists(any())
        assertFalse(sut.hasListsToWithdraw("01"))
    }

    @Test
    fun `a deletion of all contacts ends while an earlier write still has to go before a withdrawal`() = test {
        val wallet = wallet()
        open(wallet = wallet)

        for (code in listOf("kept_batches_ahead", "dispatch_unavailable", "dispatch_stale_epoch", "unpinned")) {
            withdrawalRefusals += code
            val error = assertFailsWith<WalletException.NotSent> {
                sut.whileDeletingAll { sut.takeAllBack(wallet, listOf(ALICE)) { it() } }
            }
            assertEquals(code, error.failure.code())
        }
    }

    @Test
    fun `a deletion of all contacts that gives up waits for no list still on its way out`() = test {
        val wallet = wallet()
        doSuspendableAnswer { awaitCancellation() }.whenever(wallet).queueLists(publishing(listOf(ALICE)))
        open(wallet = wallet)

        val deletion = async {
            runCatching {
                sut.whileDeletingAll {
                    sut.takeAllBack(wallet, listOf(ALICE)) { withTimeoutOrNull(30.seconds) { it() } ?: error("silent") }
                }
            }
        }

        assertEquals("silent", withTimeoutOrNull(31.seconds) { deletion.await() }?.exceptionOrNull()?.message)
    }

    @Test
    fun `a contact paykit refuses for good holds up no deletion of all contacts`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        val bob = checkNotNull(PubkyPublicKeyFormat.fromBytes(BOB_BYTES))
        val wallet = wallet()
        open(wallet = wallet)
        withdrawalRefusals += "dispatch_not_admitted"

        sut.whileDeletingAll {
            sut.takeAllBack(wallet, listOf(ALICE, bob)) { it() }
            // Nor is it tried again at the removal or later, after all was sent.
            sut.removingAll(wallet, listOf(ALICE)) {
                peers.removeAt(0)
                emptyMap()
            }
        }
        now += 1.hours
        read()

        verify(wallet).queueLists(withdrawing(ALICE, BOB))
        assertEquals(2, steps.count { it == "withdraw" })
    }

    @Test
    fun `what paykit refuses for what it was asked ends no deletion of all contacts`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        val codes = listOf(
            "usage",
            "client_usage",
            "invalid_input",
            "message_too_large",
            "body_over_cap",
            "transport_invalid_request",
            "dispatch_too_large",
        )

        for (code in codes) {
            withdrawalRefusals += code
            sut.whileDeletingAll { sut.takeAllBack(wallet, listOf(ALICE)) { it() } }
        }

        verify(wallet, times(codes.size)).queueLists(withdrawing(ALICE))
    }

    @Test
    fun `a deletion of all contacts also takes back what a contact removed before may still hold`() = test {
        val wallet = wallet()
        open(wallet = wallet)
        withdrawalRefusals += "transport"
        sut.removing(wallet, ALICE) { peers.clear() }
        steps.clear()

        sut.takeAllBack(wallet, emptyList()) { it() }

        assertEquals(listOf("withdraw"), steps)
        assertFalse(sut.hasListsToWithdraw("01"))
    }

    @Test
    fun `forgetting all lists takes none back, and each contact gets a new one at the next open`() = test {
        val wallet = wallet()
        close(open(wallet = wallet))
        seen()

        sut.forgetAll()

        verifyBlocking(wallet, never()) { queueLists(argThat { any { it is ListCall.Withdraw } }) }
        assertEquals("hash1", sut.contactsByPaymentHash().keys.single())
        open()
        assertEquals(listOf(ALICE to list(2)), seen())
    }

    @Test
    fun `a list not withdrawn as the identity left is withdrawn once it signs in again`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        val wallet = wallet()
        close(open(wallet = wallet))
        seen()
        steps.clear()
        withdrawalRefusals += listOf("transport", "transport")

        sut.withdrawAll(wallet)
        assertEquals(List(2) { "withdraw" }, steps)
        assertTrue(sut.hasListsToWithdraw("01"))

        // Bob was removed elsewhere meanwhile. Alice's new list takes the place of hers.
        peers.removeAt(1)
        open()
        assertEquals(listOf(ALICE to list(3)), seen())
        assertEquals(3, steps.count { it == "withdraw" })
    }

    @Test
    fun `withdrawing all lists as the identity leaves gives the rest of the time to sending them`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        val wallet = wallet()
        close(open(wallet = wallet))
        var answers = false
        doSuspendableAnswer {
            if (!answers) awaitCancellation()
            queue(it.getArgument(0))
        }.whenever(wallet).queueLists(withdrawing(ALICE, BOB))

        val start = testScheduler.currentTime
        val sentInTime = withTimeoutOrNull(3.seconds) {
            sut.withdrawAll(wallet)
            assertEquals(2.seconds.inWholeMilliseconds, testScheduler.currentTime - start)
            delay(900L)
        }

        assertEquals(Unit, sentInTime)
        verify(wallet).queueLists(withdrawing(ALICE, BOB))
        // Neither had an answer. The next sign-in takes both back.
        assertTrue(sut.hasListsToWithdraw("01"))
        answers = true
        sut.withdrawAll(wallet)
        verify(wallet, times(2)).queueLists(withdrawing(ALICE, BOB))
        assertFalse(sut.hasListsToWithdraw("01"))
    }

    @Test
    fun `a contact whose list can't be withdrawn as the identity leaves keeps no other one from it`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        val wallet = wallet()
        close(open(wallet = wallet))
        withdrawalRefusals += "transport"

        sut.withdrawAll(wallet)

        verify(wallet).queueLists(withdrawing(ALICE, BOB))
        assertTrue(sut.hasListsToWithdraw("01"))
        // Only the one that failed is still owed.
        sut.withdrawAll(wallet)
        verify(wallet).queueLists(withdrawing(ALICE))
        assertEquals(3, steps.count { it == "withdraw" })
        assertFalse(sut.hasListsToWithdraw("01"))
    }

    @Test
    fun `the last hundred invoices of a contact name them`() = test {
        open()
        repeat(100) {
            waiting[ALICE] = ListWaitReason.USED
            read()
        }

        assertEquals((2..101).map { "hash$it" }.toSet(), sut.contactsByPaymentHash().keys)
    }

    private fun distinctContacts(count: Int): List<String> = (1..count).map { n ->
        val bytes = ByteArray(32)
        bytes[0] = (n and 0xff).toByte()
        bytes[1] = ((n ushr 8) and 0xff).toByte()
        bytes[31] = 0x5a
        checkNotNull(PubkyPublicKeyFormat.fromBytes(bytes))
    }

    @Test
    fun `bulk Spark import batches file writes, reservation writes, and wave queueLists across 10, 60, and 200`() =
        test {
            val cases = listOf(
                Triple(10, listOf(8, 2), 2),
                Triple(60, listOf(8, 24, 24, 4), 4),
                Triple(200, listOf(8) + List(8) { 24 }, 9),
            )
            for ((count, expectedCallSizes, waves) in cases) {
                folder.root.resolve("contact-lists.json").delete()
                peers.clear()
                sent.clear()
                queued = 0
                makeOnSpark()
                val contacts = distinctContacts(count)
                val ledger = MutableStateFlow(PrivatePaykitReservationData())
                var reservationWrites = 0
                val store = mock<PrivatePaykitReservationStore> { on { data } doReturn ledger }
                whenever(store.update(any())).thenAnswer {
                    reservationWrites++
                    ledger.update(it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0))
                }
                var revealed = 0
                var ldkReveals = 0
                whenever(lightningRepo.newAddressInfoForType(any())).doSuspendableAnswer {
                    Result.success(AddressDerivationInfo("bcrt1qbatch${++revealed}", revealed))
                }
                whenever(lightningRepo.revealReceiveAddresses(any(), any())).doSuspendableAnswer {
                    ldkReveals++
                    Result.success(Unit)
                }
                whenever(lightningRepo.getAddressBalance(any())).thenReturn(Result.success(0uL))
                val coreService = mock<CoreService>()
                whenever(coreService.isAddressUsed(any())).thenReturn(false)
                whenever(coreService.getAddressUsage(any())).thenAnswer {
                    it.getArgument<Collection<String>>(0).associateWith { Result.success(false) }
                }
                reservations = PrivatePaykitAddressReservationRepo(
                    ioDispatcher = testDispatcher,
                    reservationStore = store,
                    settingsStore = mock { on { data } doReturn flowOf(SettingsData()) },
                    coreService = coreService,
                    lightningRepo = lightningRepo,
                    cacheStore = mock { on { data } doReturn flowOf(AppCacheData()) },
                    keychain = mock(),
                    backupRepo = { backupRepo },
                )
                var fileSaves = 0
                val trackedFile = PaykitJsonFile(
                    folder.root.resolve("contact-lists.json"),
                    PaykitContactListsRecord.serializer(),
                    canWrite = {
                        fileSaves++
                        true
                    },
                ) { PaykitContactListsRecord() }
                val lists = createSut(file = trackedFile)
                val wallet = wallet()
                val callSizes = mutableListOf<Int>()
                doAnswer { invocation ->
                    val calls = invocation.getArgument<List<ListCall>>(0)
                    callSizes += calls.size
                    queue(calls)
                }.whenever(wallet).queueLists(any())

                val job = open(lists, wallet = wallet)
                peers += contacts.map {
                    AllowedPeer(checkNotNull(PubkyPublicKeyFormat.toBytes(it)), kept = true, reply = null)
                }
                lists.contactsSaving(wallet, contacts)
                contacts.forEach { lists.contactSaved(wallet, it) }
                lists.contactsSaved()
                runCurrent()
                close(job)

                assertEquals(expectedCallSizes, callSizes, "N=$count wave queueLists sizes")
                val received = seen()
                assertEquals(contacts.toSet(), received.map { it.first }.toSet(), "N=$count all contacts got lists")
                val given = received.flatMap { it.second }.filter { it.identifier != PaykitBitcoin.LIGHTNING_BOLT11 }
                assertEquals(count, given.map { it.payload }.toSet().size, "N=$count no address went to two contacts")
                assertEquals(3 * waves, reservationWrites, "N=$count reservation writes (alloc + confirm + start)")
                assertEquals(waves - 1, ldkReveals, "N=$count LDK reveals (waves 2..W)")
                assertEquals(1 + 4 * waves, fileSaves, "N=$count contact-lists.json saves")
            }
        }

    @Test
    fun `withdrawAll preempts an in-flight wave queueLists call and halts later import waves`() = test {
        makeOnSpark()
        peers.clear()
        val contacts = distinctContacts(40)
        val wallet = wallet()
        val waveStarted = CompletableDeferred<Unit>()
        var waveCancelled = false
        doSuspendableAnswer { invocation ->
            val calls = invocation.getArgument<List<ListCall>>(0)
            if (calls.size == 24 && calls.first() is ListCall.Publish) {
                waveStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    waveCancelled = true
                }
            }
            queue(calls)
        }.whenever(wallet).queueLists(any())

        val job = open(wallet = wallet)
        peers += contacts.map { AllowedPeer(checkNotNull(PubkyPublicKeyFormat.toBytes(it)), kept = true, reply = null) }
        sut.contactsSaving(wallet, contacts)
        contacts.forEach { sut.contactSaved(wallet, it) }
        sut.contactsSaved()
        waveStarted.await()

        sut.withdrawAll(wallet)
        runCurrent()
        close(job)

        assertTrue(waveCancelled, "Active 24-contact queueLists call must cancel on withdrawAll")
        assertEquals(32, addresses, "Wave 3 must not start allocating during withdrawAll")
        assertEquals(32, steps.count { it == "withdraw" })
        assertFalse(sut.hasListsToWithdraw("01"))
    }

    @Test
    fun `whileDeletingAll preempts an in-flight wave queueLists call and retries unsent lists after failure`() = test {
        makeOnSpark()
        peers.clear()
        val contacts = distinctContacts(32)
        val wallet = wallet()
        val waveStarted = CompletableDeferred<Unit>()
        var waveCancelled = false
        var shouldHold = true
        doSuspendableAnswer { invocation ->
            val calls = invocation.getArgument<List<ListCall>>(0)
            if (shouldHold && calls.size == 24 && calls.first() is ListCall.Publish) {
                shouldHold = false
                waveStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    waveCancelled = true
                }
            }
            queue(calls)
        }.whenever(wallet).queueLists(any())

        val job = open(wallet = wallet)
        peers += contacts.map { AllowedPeer(checkNotNull(PubkyPublicKeyFormat.toBytes(it)), kept = true, reply = null) }
        sut.contactsSaving(wallet, contacts)
        contacts.forEach { sut.contactSaved(wallet, it) }
        sut.contactsSaved()
        waveStarted.await()

        assertFailsWith<AppError> {
            sut.whileDeletingAll { throw AppError("offline") }
        }
        runCurrent()
        close(job)

        assertTrue(waveCancelled)
        assertEquals(contacts.toSet(), seen().map { it.first }.toSet())
    }

    @Test
    fun `partial address failure inside a Spark wave persists earlier contacts and stops deriving`() = test {
        makeOnSpark()
        val contacts = distinctContacts(12)
        peers.clear()
        peers += contacts.map { AllowedPeer(checkNotNull(PubkyPublicKeyFormat.toBytes(it)), kept = true, reply = null) }
        whenever(addressReservationRepo.newContactAddress(eq(contacts[6]), eq(true)))
            .thenReturn(Result.failure(AppError("full")))

        open()

        assertEquals(contacts.take(6), seen().map { it.first })
        assertEquals(6, addresses)
    }

    @Test
    fun `removing one contact preempts an in-flight wave queueLists call and retries the remaining contacts`() = test {
        makeOnSpark()
        peers.clear()
        val contacts = distinctContacts(32)
        val removed = contacts[10]
        val wallet = wallet()
        val waveStarted = CompletableDeferred<Unit>()
        var waveCancelled = false
        var shouldHold = true
        doSuspendableAnswer { invocation ->
            val calls = invocation.getArgument<List<ListCall>>(0)
            if (shouldHold && calls.size == 24 && calls.first() is ListCall.Publish) {
                shouldHold = false
                waveStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    waveCancelled = true
                }
            }
            queue(calls)
        }.whenever(wallet).queueLists(any())

        val job = open(wallet = wallet)
        peers += contacts.map { AllowedPeer(checkNotNull(PubkyPublicKeyFormat.toBytes(it)), kept = true, reply = null) }
        sut.contactsSaving(wallet, contacts)
        contacts.forEach { sut.contactSaved(wallet, it) }
        sut.contactsSaved()
        waveStarted.await()

        sut.removing(wallet, removed) {
            peers.removeIf { PubkyPublicKeyFormat.fromBytes(it.pubky) == removed }
        }
        runCurrent()
        close(job)

        assertTrue(waveCancelled)
        assertEquals((contacts - removed).toSet(), seen().map { it.first }.toSet())
    }

    @Test
    fun `withdrawAll unhalts after a failed final save without reviving withdrawn lists`() = test {
        peers.clear()
        val contacts = distinctContacts(10)
        peers += contacts.map { AllowedPeer(checkNotNull(PubkyPublicKeyFormat.toBytes(it)), kept = true, reply = null) }
        var allowWrite = true
        var failAfterChunkOne = false
        val file = PaykitJsonFile(
            folder.root.resolve("contact-lists.json"),
            PaykitContactListsRecord.serializer(),
            canWrite = { allowWrite },
        ) { PaykitContactListsRecord() }
        val lists = createSut(file = file)
        val wallet = wallet()
        doAnswer { invocation ->
            val calls = invocation.getArgument<List<ListCall>>(0)
            queue(calls)
        }.whenever(wallet).queueLists(any())

        close(open(lists, wallet = wallet))
        assertEquals(contacts.toSet(), seen().map { it.first }.toSet())

        // Allow chunk 1 (8 contacts) to withdraw and clear its withdrawing state, then fail the next disk write
        // so chunk 2 fails and withdrawAll's final cleanup change also throws PaykitWalletClosedError.
        var writesAfterChunkOne = 0
        val gatedFile = PaykitJsonFile(
            folder.root.resolve("contact-lists.json"),
            PaykitContactListsRecord.serializer(),
            canWrite = {
                if (failAfterChunkOne && ++writesAfterChunkOne > 1) allowWrite = false
                allowWrite
            },
        ) { PaykitContactListsRecord() }
        val gatedLists = createSut(file = gatedFile)
        doAnswer { invocation ->
            val calls = invocation.getArgument<List<ListCall>>(0)
            if (calls.size == 8 && calls.first() is ListCall.Withdraw) failAfterChunkOne = true
            queue(calls)
        }.whenever(wallet).queueLists(any())

        assertFailsWith<PaykitWalletClosedError> { gatedLists.withdrawAll(wallet) }

        // Recovery on the same singleton instance: new contacts publish, withdrawn ones are not revived,
        // and the two remaining contacts from chunk 2 still get withdrawn.
        failAfterChunkOne = false
        allowWrite = true
        keptPeer = { KeptPeer.NOT_KEPT }
        steps.clear()
        peers.clear()
        peers += AllowedPeer(CAROL_BYTES, kept = true, reply = null)

        val next = open(gatedLists, wallet = wallet)
        assertEquals(listOf(CAROL), seen().map { it.first })
        assertEquals(2, steps.count { it == "withdraw" })
        close(next)
    }

    @Test
    fun `simultaneous withdrawAll calls stay halted until both end and unhalt after a failed final save`() = test {
        peers.clear()
        val contacts = distinctContacts(10)
        peers += contacts.map { AllowedPeer(checkNotNull(PubkyPublicKeyFormat.toBytes(it)), kept = true, reply = null) }
        var failFirstCleanup = false
        var writesAfterChunkOne = 0
        val file = PaykitJsonFile(
            folder.root.resolve("contact-lists.json"),
            PaykitContactListsRecord.serializer(),
            canWrite = {
                if (!failFirstCleanup) {
                    true
                } else {
                    val n = ++writesAfterChunkOne
                    n !in 2..3
                }
            },
        ) { PaykitContactListsRecord() }
        val lists = createSut(file = file)
        val wallet = wallet()
        close(open(lists, wallet = wallet))
        seen()

        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        doSuspendableAnswer { invocation ->
            val calls = invocation.getArgument<List<ListCall>>(0)
            if (calls.size == 8 && calls.first() is ListCall.Withdraw && !firstEntered.isCompleted) {
                firstEntered.complete(Unit)
                releaseFirst.await()
                failFirstCleanup = true
            } else if (calls.size == 2 && calls.first() is ListCall.Withdraw && !secondEntered.isCompleted) {
                secondEntered.complete(Unit)
                releaseSecond.await()
            }
            queue(calls)
        }.whenever(wallet).queueLists(any())

        val first = async { runCatching { lists.withdrawAll(wallet) } }
        firstEntered.await()
        val second = async { runCatching { lists.withdrawAll(wallet) } }
        runCurrent()
        assertFalse(second.isCompleted)

        releaseFirst.complete(Unit)
        assertIs<PaykitWalletClosedError>(first.await().exceptionOrNull())
        secondEntered.await()

        // Even after first failed and decremented, second still holds isHalted() so no pass publishes yet.
        peers.clear()
        peers += AllowedPeer(CAROL_BYTES, kept = true, reply = null)
        val next = open(lists, wallet = wallet)
        assertEquals(emptyList(), seen())

        releaseSecond.complete(Unit)
        assertTrue(second.await().isSuccess)
        read(lists)
        assertEquals(listOf(CAROL), seen().map { it.first })
        close(next)
    }

    private suspend fun realReservationRepo(): PrivatePaykitAddressReservationRepo {
        val ledger = MutableStateFlow(PrivatePaykitReservationData())
        val store = mock<PrivatePaykitReservationStore> { on { data } doReturn ledger }
        whenever(store.update(any())).thenAnswer {
            ledger.update(it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0))
        }
        whenever(lightningRepo.getAddressBalance(any())).thenReturn(Result.success(0uL))
        val coreService = mock<CoreService>()
        whenever(coreService.isAddressUsed(any())).thenAnswer { it.getArgument<String>(0) in usedAddresses }
        whenever(coreService.getAddressUsage(any())).thenAnswer {
            it.getArgument<Collection<String>>(0).associateWith { addr -> Result.success(addr in usedAddresses) }
        }
        return PrivatePaykitAddressReservationRepo(
            ioDispatcher = testDispatcher,
            reservationStore = store,
            settingsStore = mock { on { data } doReturn flowOf(SettingsData()) },
            coreService = coreService,
            lightningRepo = lightningRepo,
            cacheStore = mock { on { data } doReturn flowOf(AppCacheData()) },
            keychain = mock(),
            backupRepo = { backupRepo },
        )
    }

    @Test
    fun `removing during a stalled first allocation completes immediately without waiting for a second stall`() =
        test {
            makeOnSpark()
            peers.clear()
            val contacts = distinctContacts(3)
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            // All addresses of a group are asked for in the same job, and those of the next group in another.
            var interrupted: Job? = null
            var hasGoneOn = false
            var derived = 0
            whenever(lightningRepo.newAddressInfoForType(any())).doSuspendableAnswer {
                val index = ++derived
                val job = currentCoroutineContext()[Job]
                if (index == 1) {
                    interrupted = job
                    withContext(NonCancellable) {
                        firstEntered.complete(Unit)
                        releaseFirst.await()
                    }
                } else if (job === interrupted) {
                    hasGoneOn = true
                }
                Result.success(AddressDerivationInfo("bcrt1qother$index", index))
            }
            whenever(lightningRepo.revealReceiveAddresses(any(), any())).thenReturn(Result.success(Unit))
            reservations = realReservationRepo()
            val lists = createSut()
            val wallet = wallet()

            val job = open(lists, wallet = wallet)
            peers += contacts.map {
                AllowedPeer(checkNotNull(PubkyPublicKeyFormat.toBytes(it)), kept = true, reply = null)
            }
            lists.contactsSaving(wallet, contacts)
            contacts.forEach { lists.contactSaved(wallet, it) }
            lists.contactsSaved()
            firstEntered.await()

            var removedNow = false
            lists.removing(wallet, contacts[1]) {
                peers.removeIf { PubkyPublicKeyFormat.fromBytes(it.pubky) == contacts[1] }
                removedNow = true
            }
            assertTrue(removedNow, "removing must not wait on stalled address allocation")
            assertFalse(releaseFirst.isCompleted)

            releaseFirst.complete(Unit)
            runCurrent()
            close(job)

            assertFalse(hasGoneOn, "An interrupted group must not ask for another address")
            assertEquals(3, derived)
            assertEquals(setOf(contacts[0], contacts[2]), seen().map { it.first }.toSet())
        }

    @Test
    fun `stalled allocation with existing lists does not block withdrawAll timeout or restore cleared lists`() = test {
        makeOnSpark()
        val wallet = wallet()
        var stallWithdraw = false
        val withdrawnContacts = mutableListOf<String>()
        doSuspendableAnswer { invocation ->
            val calls = invocation.getArgument<List<ListCall>>(0)
            if (calls.firstOrNull() is ListCall.Withdraw) {
                if (stallWithdraw) awaitCancellation()
                calls.forEach { call ->
                    val recipient = (call as ListCall.Withdraw).recipient
                    withdrawnContacts += checkNotNull(PubkyPublicKeyFormat.fromBytes(recipient))
                }
            }
            queue(calls)
        }.whenever(wallet).queueLists(any())

        val job = open(wallet = wallet)
        assertEquals(listOf(ALICE), seen().map { it.first })

        val allocEntered = CompletableDeferred<Unit>()
        val releaseLateAlloc = CompletableDeferred<Unit>()
        var allocCalls = 0
        whenever(addressReservationRepo.newContactAddresses(any(), eq(true), any())).doSuspendableAnswer { invocation ->
            val requested = invocation.getArgument<List<String>>(0)
            allocCalls++
            withContext(NonCancellable) {
                allocEntered.complete(Unit)
                releaseLateAlloc.await()
                requested.mapIndexed { idx, contact -> contact to Result.success("bcrt1qlate$idx") }.toMap()
            }
        }
        peers += listOf(
            AllowedPeer(BOB_BYTES, kept = true, reply = null),
            AllowedPeer(CAROL_BYTES, kept = true, reply = null),
        )
        sut.contactsSaving(wallet, listOf(BOB, CAROL))
        sut.contactSaved(wallet, BOB)
        sut.contactSaved(wallet, CAROL)
        sut.contactsSaved()
        allocEntered.await()

        stallWithdraw = true
        val withdraw = async { sut.withdrawAll(wallet) }
        advanceTimeBy(3.seconds)
        runCurrent()
        withdraw.await()
        assertFalse(releaseLateAlloc.isCompleted, "withdrawAll must finish without waiting on stalled allocation")
        assertTrue(sut.hasListsToWithdraw("01"), "Prior ALICE list must stay pending withdrawal after timeout")

        // Late completion after withdrawAll has already unhalted must neither restore cleared lists nor re-run pass.
        releaseLateAlloc.complete(Unit)
        runCurrent()
        close(job)
        assertEquals(1, allocCalls, "Pass must stop at withdrawal epoch rather than re-allocating after withdrawAll")
        assertEquals(emptyList(), seen())

        stallWithdraw = false
        sut.withdrawAll(wallet)
        assertEquals(listOf(ALICE), withdrawnContacts)
        assertFalse(sut.hasListsToWithdraw("01"))
    }

    @Test
    fun `cancelling open wallet or whileDeletingAll during stalled allocation never reinserts a prior list`() =
        test {
            makeOnSpark()
            var derived = 0
            var stallAllocation = false
            var allocEntered = CompletableDeferred<Unit>()
            var allocCancelled = false
            whenever(lightningRepo.newAddressInfoForType(any())).doSuspendableAnswer {
                if (stallAllocation) {
                    allocEntered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        allocCancelled = true
                    }
                }
                Result.success(AddressDerivationInfo("bcrt1qcanc${++derived}", derived))
            }
            whenever(lightningRepo.revealReceiveAddresses(any(), any())).thenReturn(Result.success(Unit))
            reservations = realReservationRepo()
            val lists = createSut()
            val wallet = wallet()

            // Part 1: cancelling parent feed (closeLocked) unwinds derivation so withdrawAll takes ALICE back.
            val job1 = open(lists, wallet = wallet)
            val aliceAddress = seen().single().second.first { it.identifier != PaykitBitcoin.LIGHTNING_BOLT11 }.payload
            usedAddresses += aliceAddress
            activitiesChanged.update { it + 1 }
            stallAllocation = true
            read(lists)
            allocEntered.await()

            job1.cancel()
            runCurrent()
            assertTrue(allocCancelled, "Parent feed cancel must unwind suspended derivation")
            lists.withdrawAll(wallet)
            assertEquals(1, steps.count { it == "withdraw" })
            assertFalse(lists.hasListsToWithdraw("01"))

            // Part 2: whileDeletingAll leaves producer live, cancels derivation, withdraws ALICE, and never reinserts.
            stallAllocation = false
            steps.clear()
            peers.clear()
            peers += AllowedPeer(ALICE_BYTES, kept = true, reply = null)
            val job2 = open(lists, wallet = wallet)
            val aliceAddress2 = seen().single().second.first { it.identifier != PaykitBitcoin.LIGHTNING_BOLT11 }.payload

            usedAddresses += aliceAddress2
            activitiesChanged.update { it + 1 }
            peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
            now += 15.minutes
            allocEntered = CompletableDeferred()
            allocCancelled = false
            stallAllocation = true
            read(lists)
            allocEntered.await()

            lists.whileDeletingAll {
                runCurrent()
                lists.takeAllBack(wallet, listOf(ALICE, BOB)) { it() }
                peers.removeIf { it.pubky.contentEquals(ALICE_BYTES) }
            }
            assertTrue(allocCancelled, "whileDeletingAll must cancel live stalled derivation")
            assertEquals(2, steps.count { it == "withdraw" })

            stallAllocation = false
            runCurrent()
            close(job2)
            assertEquals(listOf(BOB), seen().map { it.first })
        }

    @Test
    fun `overlapping keepContacts saves stay bounded by FIRST_GROUP and LATER_GROUP`() = test {
        makeOnSpark()
        peers.clear()
        val contacts = distinctContacts(30)
        val wallet = wallet()
        val allocBatchSizes = mutableListOf<Int>()
        val publishCallSizes = mutableListOf<Int>()
        whenever(addressReservationRepo.newContactAddresses(any(), eq(true), any())).doSuspendableAnswer { invocation ->
            val batch = invocation.getArgument<List<String>>(0)
            allocBatchSizes += batch.size
            batch.associateWith { addressReservationRepo.newContactAddress(it, true) }
        }
        doAnswer { invocation ->
            val calls = invocation.getArgument<List<ListCall>>(0)
            if (calls.firstOrNull() is ListCall.Publish) publishCallSizes += calls.size
            queue(calls)
        }.whenever(wallet).queueLists(any())

        val job = open(wallet = wallet)
        peers += contacts.map {
            AllowedPeer(checkNotNull(PubkyPublicKeyFormat.toBytes(it)), kept = true, reply = null)
        }
        contacts.chunked(10).forEach { save ->
            sut.contactsSaving(wallet, save)
            save.forEach { sut.contactSaved(wallet, it) }
            sut.contactsSaved()
        }
        runCurrent()
        close(job)

        assertEquals(listOf(8, 8, 8, 6), allocBatchSizes)
        assertEquals(listOf(8, 8, 8, 6), publishCallSizes)
        assertEquals(contacts.toSet(), seen().map { it.first }.toSet())
    }

    @Test
    fun `removing during startSending before a large wave publish finishes without stalling and survivors progress`() =
        test {
            makeOnSpark()
            peers.clear()
            val contacts = distinctContacts(32)
            val removed = contacts[10]
            val wallet = wallet()
            val sendStartEntered = CompletableDeferred<Unit>()
            val releaseSendStart = CompletableDeferred<Unit>()
            var waveStartSendingCalls = 0
            whenever(addressReservationRepo.startSending(any())).doSuspendableAnswer { invocation ->
                val entries = invocation.getArgument<Map<String, Pair<String, Boolean>>>(0)
                if (entries.size == 24 && ++waveStartSendingCalls == 2) {
                    sendStartEntered.complete(Unit)
                    releaseSendStart.await()
                }
                entries.entries.mapNotNull { (contact, entry) ->
                    contact.takeIf { addressReservationRepo.startSending(contact, entry.first, entry.second) }
                }.toSet()
            }
            var largePublishEntered = false
            doSuspendableAnswer { invocation ->
                val calls = invocation.getArgument<List<ListCall>>(0)
                if (calls.size == 24 && calls.first() is ListCall.Publish) {
                    largePublishEntered = true
                    awaitCancellation()
                }
                queue(calls)
            }.whenever(wallet).queueLists(any())

            val job = open(wallet = wallet)
            peers += contacts.map {
                AllowedPeer(checkNotNull(PubkyPublicKeyFormat.toBytes(it)), kept = true, reply = null)
            }
            sut.contactsSaving(wallet, contacts)
            contacts.forEach { sut.contactSaved(wallet, it) }
            sut.contactsSaved()
            sendStartEntered.await()

            val removal = async {
                sut.removing(wallet, removed) {
                    peers.removeIf { PubkyPublicKeyFormat.fromBytes(it.pubky) == removed }
                }
            }
            runCurrent()
            assertFalse(removal.isCompleted)

            releaseSendStart.complete(Unit)
            runCurrent()
            assertTrue(removal.isCompleted, "removing must finish once sendGroup yields before publish")
            removal.await()
            close(job)

            assertFalse(largePublishEntered, "Large publish must not start while removal is already waiting")
            assertEquals((contacts - removed).toSet(), seen().map { it.first }.toSet())
        }

    @Test
    fun `removing waiting before a held-list retry yields cleanly and retries surviving held lists`() = test {
        peers += AllowedPeer(BOB_BYTES, kept = true, reply = null)
        refusals += listOf("transport", "transport")
        val wallet = wallet()
        val job = open(wallet = wallet)
        assertEquals(emptyList(), seen())

        now += 1.days + 1.seconds
        val initialPublishEntered = CompletableDeferred<Unit>()
        val releaseInitialPublish = CompletableDeferred<Unit>()
        var heldAttemptedForAlice = false
        var firstFreshPublish = true
        doSuspendableAnswer { invocation ->
            val calls = invocation.getArgument<List<ListCall>>(0)
            if (firstFreshPublish && calls.firstOrNull() is ListCall.Publish) {
                firstFreshPublish = false
                refusals += listOf("endpoint_reused", "endpoint_reused")
                initialPublishEntered.complete(Unit)
                releaseInitialPublish.await()
            } else if (
                calls.any { it is ListCall.Publish && it.recipient.contentEquals(ALICE_BYTES) }
            ) {
                heldAttemptedForAlice = true
            }
            queue(calls)
        }.whenever(wallet).queueLists(any())

        val passTrigger = launch { read() }
        initialPublishEntered.await()

        val removal = async {
            sut.removing(wallet, ALICE) { peers.removeIf { it.pubky.contentEquals(ALICE_BYTES) } }
        }
        runCurrent()
        assertFalse(removal.isCompleted)

        releaseInitialPublish.complete(Unit)
        runCurrent()
        assertTrue(removal.isCompleted, "removing must finish before held-list retry publishes")
        removal.await()
        passTrigger.join()
        close(job)

        assertFalse(heldAttemptedForAlice, "Held-list retry must not publish to the removed contact")
        assertEquals(listOf(BOB to list(2)), seen())
    }
}
