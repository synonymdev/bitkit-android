package to.bitkit.repositories

import com.synonym.bitkitcore.AddressType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.PaykitGivenAddress
import to.bitkit.data.PrivatePaykitReservationData
import to.bitkit.data.PrivatePaykitReservationSerializer
import to.bitkit.data.PrivatePaykitReservationStore
import to.bitkit.data.PrivatePaykitStoredAssignmentData
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.json
import to.bitkit.models.BackupCategory
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.WalletBackupV1
import to.bitkit.services.AddressDerivationInfo
import to.bitkit.services.CoreService
import to.bitkit.test.BaseUnitTest
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class PrivatePaykitAddressReservationRepoTest : BaseUnitTest() {
    companion object {
        private const val CONTACT_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val OTHER_CONTACT_KEY = "pubky4rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val PRIVATE_ADDRESS = "bcrt1qterdweva9vextackckt6pjy0mmuc54g87g6lsq"
    }

    private val reservationStore = mock<PrivatePaykitReservationStore>()
    private val settingsStore = mock<SettingsStore>()
    private val coreService = mock<CoreService>()
    private val lightningRepo = mock<LightningRepo>()
    private val cacheStore = mock<CacheStore>()
    private val backupRepo = mock<BackupRepo>()
    private val keychain = mock<Keychain>()
    private val keychainValues = mutableMapOf<String, String>()
    private val cacheData = MutableStateFlow(AppCacheData())
    private val reservationData = MutableStateFlow(PrivatePaykitReservationData())
    private val settingsData = MutableStateFlow(SettingsData())
    private val lightningState = MutableStateFlow(
        LightningState(nodeLifecycleState = NodeLifecycleState.Running),
    )

    private lateinit var sut: PrivatePaykitAddressReservationRepo

    @Before
    fun setUp() {
        whenever(reservationStore.data).thenReturn(reservationData)
        whenever { reservationStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0)
            reservationData.value = transform(reservationData.value)
        }
        whenever(settingsStore.data).thenReturn(settingsData)
        whenever { settingsStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(SettingsData) -> SettingsData>(0)
            settingsData.update(transform)
        }
        whenever(cacheStore.data).thenReturn(cacheData)
        whenever { cacheStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            cacheData.update(transform)
        }
        whenever(lightningRepo.lightningState).thenReturn(lightningState)
        whenever(keychain.exists(any())).thenAnswer { it.getArgument<String>(0) in keychainValues }
        whenever(keychain.loadString(any())).thenAnswer { keychainValues[it.getArgument<String>(0)] }
        whenever { keychain.upsertString(any(), any()) }.thenAnswer {
            keychainValues[it.getArgument(0)] = it.getArgument(1)
            Unit
        }
        whenever { keychain.delete(any()) }.thenAnswer {
            keychainValues.remove(it.getArgument<String>(0))
            Unit
        }

        whenever { coreService.isAddressUsed(any()) }.thenReturn(false)
        whenever { lightningRepo.getAddressBalance(any()) }.thenReturn(Result.success(0u))

        sut = createSut()
    }

    private fun createSut() = PrivatePaykitAddressReservationRepo(
        ioDispatcher = testDispatcher,
        reservationStore = reservationStore,
        settingsStore = settingsStore,
        coreService = coreService,
        lightningRepo = lightningRepo,
        cacheStore = cacheStore,
        keychain = keychain,
        backupRepo = { backupRepo },
    )

    private suspend fun backup(): WalletBackupV1 = json.decodeFromString(
        json.encodeToString(
            WalletBackupV1(
                createdAt = 1,
                transfers = emptyList(),
                privatePaykitHighestReservedReceiveIndexByAddressType = sut.backupSnapshot().getOrThrow(),
                paykitGivenAddresses = sut.givenAddressesSnapshot(),
            ),
        ),
    )

    private suspend fun PrivatePaykitAddressReservationRepo.restoreFrom(backup: WalletBackupV1) = restoreBackup(
        backup.privatePaykitHighestReservedReceiveIndexByAddressType,
        givenAddresses = backup.paykitGivenAddresses.orEmpty(),
    ).getOrThrow()

    private suspend fun stubDerivation() {
        var revealed = -1
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).doSuspendableAnswer {
            revealed++
            Result.success(AddressDerivationInfo("bcrt1q$revealed", revealed))
        }
        whenever(lightningRepo.revealReceiveAddresses(any(), any())).doSuspendableAnswer {
            revealed = maxOf(revealed, it.getArgument(0))
            Result.success(Unit)
        }
    }

    @Test
    fun `public addresses exclude Receive and private assignments without contact attribution`() = test {
        cacheData.value = AppCacheData(onchainAddress = "bcrt1qreceive")
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo("bcrt1qreceive", 0)),
            Result.success(AddressDerivationInfo("bcrt1qpublic", 1)),
            Result.success(AddressDerivationInfo(PRIVATE_ADDRESS, 2)),
            Result.success(AddressDerivationInfo("bcrt1qnext", 3)),
        )
        whenever(lightningRepo.revealReceiveAddresses(any(), any())).thenReturn(Result.success(Unit))

        assertEquals("bcrt1qpublic", sut.currentOrRotatedPublicAddress(CONTACT_KEY).getOrThrow())
        assertEquals(PRIVATE_ADDRESS, sut.newContactAddress(CONTACT_KEY).getOrThrow())
        assertEquals("bcrt1qnext", sut.nextReusableReceiveAddress().getOrThrow())
        assertEquals(setOf(1, 2), reservationData.value.reservedReceiveIndexesByAddressType["nativeSegwit"])
        assertEquals(1, reservationData.value.publicAssignments[CONTACT_KEY]?.receiveIndex)
        assertEquals(
            mapOf(CONTACT_KEY to listOf(PaykitGivenAddress("nativeSegwit", 2, PRIVATE_ADDRESS))),
            reservationData.value.contactAssignmentHistory,
        )
        assertNull(sut.contact(forAddresses = listOf("bcrt1qpublic")))
        assertEquals("bcrt1qreceive", cacheData.value.onchainAddress)
    }

    @Test
    fun `public assignment survives restart and rotates without releasing exposed indexes`() = test {
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo("bcrt1qpublic", 1)),
            Result.success(AddressDerivationInfo("bcrt1qrotated", 2)),
        )
        whenever(lightningRepo.revealReceiveAddresses(any(), any())).thenReturn(Result.success(Unit))
        whenever(lightningRepo.getAddressBalance(any())).thenReturn(Result.success(0u))
        assertEquals("bcrt1qpublic", sut.currentOrRotatedPublicAddress(CONTACT_KEY).getOrThrow())
        sut = createSut()
        assertEquals("bcrt1qpublic", sut.currentOrRotatedPublicAddress(CONTACT_KEY).getOrThrow())
        whenever(coreService.isAddressUsed("bcrt1qpublic")).thenReturn(true)
        assertEquals("bcrt1qrotated", sut.currentOrRotatedPublicAddress(CONTACT_KEY).getOrThrow())
        assertEquals(setOf(1, 2), reservationData.value.reservedReceiveIndexesByAddressType["nativeSegwit"])
        assertEquals(mapOf("nativeSegwit" to 2), sut.backupSnapshot().getOrThrow())
    }

    @Test
    fun `public address rotates once it holds a balance and stays reserved while its use is unknown`() = test {
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo("bcrt1qpublic", 1)),
            Result.success(AddressDerivationInfo("bcrt1qrotated", 2)),
        )
        whenever(lightningRepo.revealReceiveAddresses(any(), any())).thenReturn(Result.success(Unit))
        whenever(lightningRepo.getAddressBalance(any())).thenReturn(Result.success(0u))
        assertEquals("bcrt1qpublic", sut.currentOrRotatedPublicAddress(CONTACT_KEY).getOrThrow())
        whenever(lightningRepo.getAddressBalance("bcrt1qpublic")).thenReturn(Result.success(1u))
        assertEquals("bcrt1qrotated", sut.currentOrRotatedPublicAddress(CONTACT_KEY).getOrThrow())
        assertEquals("bcrt1qrotated", reservationData.value.publicAssignments[CONTACT_KEY]?.address)
        val before = reservationData.value
        val backupVersion = sut.backupStateVersion.value
        whenever(coreService.isAddressUsed("bcrt1qrotated"))
            .doSuspendableAnswer { throw PrivatePaykitAddressReservationError.AddressReservationFailed }
        assertTrue(sut.currentOrRotatedPublicAddress(CONTACT_KEY).isFailure)
        assertEquals(before, reservationData.value)
        assertEquals(backupVersion, sut.backupStateVersion.value)
        verify(lightningRepo, times(2)).newAddressInfoForType(any())
        // The stored address is offered as it is, never derived again.
        verify(lightningRepo, never()).addressInfoForType(any(), any())
        whenever(reservationStore.reset()).thenAnswer { reservationData.value = PrivatePaykitReservationData() }
        sut.clear()
        assertNull(reservationData.value.publicAssignments[CONTACT_KEY])
    }

    @Test
    fun `public assignments are scoped to profile identity`() = test {
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo("bcrt1qfirst", 1)),
            Result.success(AddressDerivationInfo("bcrt1qsecond", 2)),
        )
        whenever(lightningRepo.revealReceiveAddresses(any(), any())).thenReturn(Result.success(Unit))
        sut.currentOrRotatedPublicAddress(CONTACT_KEY.removePrefix("pubky")).getOrThrow()
        sut.currentOrRotatedPublicAddress(OTHER_CONTACT_KEY).getOrThrow()
        assertEquals(setOf(CONTACT_KEY, OTHER_CONTACT_KEY), reservationData.value.publicAssignments.keys)
        assertTrue(reservationData.value.contactAssignmentHistory.isEmpty())
    }

    @Test
    fun `failed reservation write cannot become a reusable public assignment`() = test {
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo("bcrt1qfailed", 1)),
            Result.success(AddressDerivationInfo("bcrt1qdurable", 2)),
        )
        var failWrite = true
        whenever(reservationStore.update(any())).thenAnswer {
            if (failWrite) error("disk unavailable")
            val transform = it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0)
            reservationData.update(transform)
        }
        assertTrue(sut.currentOrRotatedPublicAddress(CONTACT_KEY).isFailure)
        assertTrue(reservationData.value.publicAssignments.isEmpty())
        failWrite = false
        assertEquals("bcrt1qdurable", sut.currentOrRotatedPublicAddress(CONTACT_KEY).getOrThrow())
        assertEquals("bcrt1qdurable", reservationData.value.publicAssignments[CONTACT_KEY]?.address)
    }

    @Test
    fun `concurrent public allocation waits for durable persistence and reuses the same assignment`() = test {
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        val writing = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo("bcrt1qpublic", 1)),
        )
        whenever(lightningRepo.getAddressBalance(any())).thenReturn(Result.success(0u))
        whenever(reservationStore.update(any())).doSuspendableAnswer {
            writing.complete(Unit)
            resume.await()
            val transform = it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0)
            reservationData.update(transform)
        }
        val first = async { sut.currentOrRotatedPublicAddress(CONTACT_KEY) }
        writing.await()
        val second = async { sut.currentOrRotatedPublicAddress(CONTACT_KEY) }
        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)
        assertTrue(reservationData.value.publicAssignments.isEmpty())
        resume.complete(Unit)
        assertEquals("bcrt1qpublic", first.await().getOrThrow())
        assertEquals("bcrt1qpublic", second.await().getOrThrow())
        verify(lightningRepo, times(1)).newAddressInfoForType(AddressType.P2WPKH)
    }

    @Test
    fun `legacy public address remains quarantined through backup and becomes an indexed reservation`() = test {
        settingsData.value = SettingsData(legacyPublicAddressQuarantinePending = true)
        cacheData.value = AppCacheData(onchainAddress = PRIVATE_ADDRESS)
        assertTrue(sut.isUnavailableForReusableReceive(PRIVATE_ADDRESS))
        assertFalse(settingsData.value.legacyPublicAddressQuarantinePending)
        val legacy = sut.quarantinedPublicAddressesSnapshot()
        assertEquals(setOf(PRIVATE_ADDRESS), legacy)
        sut.restoreBackup(mapOf("nativeSegwit" to 4), legacy).getOrThrow()
        whenever(lightningRepo.revealReceiveAddresses(any(), any())).thenReturn(Result.success(Unit))
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo(PRIVATE_ADDRESS, 5)),
            Result.success(AddressDerivationInfo("bcrt1qsafe", 6)),
        )
        assertEquals("bcrt1qsafe", sut.nextReusableReceiveAddress().getOrThrow())
        assertEquals(setOf(5), reservationData.value.reservedReceiveIndexesByAddressType["nativeSegwit"])
        assertEquals(mapOf("nativeSegwit" to 5), sut.backupSnapshot().getOrThrow())
        assertEquals(legacy, sut.quarantinedPublicAddressesSnapshot())
    }

    @Test
    fun `restoring an older backup cannot lower reservation floors or reuse public assignments`() = test {
        reservationData.value = PrivatePaykitReservationData(
            reservedReceiveIndexesByAddressType = mapOf("nativeSegwit" to setOf(10)),
            publicAssignments = mapOf(
                CONTACT_KEY to PrivatePaykitStoredAssignmentData("nativeSegwit", 10, PRIVATE_ADDRESS),
            ),
        )
        sut.restoreBackup(mapOf("nativeSegwit" to 2)).getOrThrow()
        assertTrue(reservationData.value.publicAssignments.isEmpty())
        assertEquals(mapOf("nativeSegwit" to 10), sut.backupSnapshot().getOrThrow())
        whenever(lightningRepo.revealReceiveAddresses(10, AddressType.P2WPKH)).thenReturn(Result.success(Unit))
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo("bcrt1qfresh", 11)),
        )
        assertEquals("bcrt1qfresh", sut.currentOrRotatedPublicAddress(CONTACT_KEY).getOrThrow())
    }

    @Test
    fun `failed legacy quarantine persistence leaves migration pending`() = test {
        settingsData.value = SettingsData(legacyPublicAddressQuarantinePending = true)
        cacheData.value = AppCacheData(onchainAddress = PRIVATE_ADDRESS)
        whenever(reservationStore.update(any())).thenThrow(IllegalStateException("disk"))
        assertFailsWith<IllegalStateException> { sut.isUnavailableForReusableReceive(PRIVATE_ADDRESS) }
        assertTrue(settingsData.value.legacyPublicAddressQuarantinePending)
        assertTrue(reservationData.value.quarantinedPublicAddresses.isEmpty())
        verify(lightningRepo, never()).newAddressInfoForType(any())
    }

    @Test
    fun `pending exposure blocks cached and allocated addresses until quarantine is durable`() = test {
        val assignment = PrivatePaykitStoredAssignmentData("nativeSegwit", 1, PRIVATE_ADDRESS)
        reservationData.update {
            it.copy(publicAssignments = mapOf(CONTACT_KEY to assignment))
        }
        val key = Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name
        val reading = """{"type":"reading"}"""
        val source = """{"type":"source","fingerprint":"${"0".repeat(64)}"}"""
        val address = """{"type":"address","address":"$PRIVATE_ADDRESS"}"""
        for (pending in listOf(reading, source, address)) {
            keychain.upsertString(key, pending)
            assertTrue(sut.nextReusableReceiveAddress().isFailure)
            assertTrue(sut.newContactAddress(CONTACT_KEY).isFailure)
            assertTrue(sut.currentOrRotatedPublicAddress(CONTACT_KEY).isFailure)
            assertFailsWith<PrivatePaykitAddressReservationError.PublicAddressRestorePending> {
                sut.isUnavailableForReusableReceive(PRIVATE_ADDRESS)
            }
            assertTrue(sut.backupSnapshot().isFailure)
            assertTrue(sut.restoreBackup(null).isFailure)
            assertEquals(pending, keychain.loadString(key))
        }
        verify(lightningRepo, never()).newAddressInfoForType(any())
        verify(reservationStore, never()).update(any())

        assertFalse(sut.preparePublicAddressRestore())
        assertEquals(setOf(PRIVATE_ADDRESS), reservationData.value.quarantinedPublicAddresses)
        assertTrue(cacheData.value.backupStatuses.getValue(BackupCategory.WALLET).isRequired)
        assertTrue(cacheData.value.backupStatuses.getValue(BackupCategory.METADATA).isRequired)
        assertEquals(reading, keychain.loadString(key))
        sut.finishPublicAddressRestoreWithoutMetadata()
        assertNull(keychain.loadString(key))
        assertTrue(sut.isUnavailableForReusableReceive(PRIVATE_ADDRESS))
    }

    @Test
    fun `malformed public address recovery records remain blocked and unchanged`() = test {
        val key = Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name
        val records = listOf(
            "",
            PRIVATE_ADDRESS,
            "{",
            """{"type":"unknown"}""",
            """{"type":"reading","address":"$PRIVATE_ADDRESS"}""",
            """{"type":"source","fingerprint":""}""",
            """{"type":"source"}""",
            """{"type":"address","address":""}""",
        )
        for (record in records) {
            keychain.upsertString(key, record)
            assertFailsWith<Exception> { sut.preparePublicAddressRestore() }
            assertFailsWith<Exception> { sut.finishPublicAddressRestoreWithoutMetadata() }
            assertEquals(record, keychain.loadString(key))
            assertTrue(sut.nextReusableReceiveAddress().isFailure)
            assertTrue(sut.backupSnapshot().isFailure)
        }
        verify(reservationStore, never()).update(any())
        verify(lightningRepo, never()).newAddressInfoForType(any())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `exposure recovery waits for an admitted allocation before blocking new allocations`() = test {
        val allocationStarted = CompletableDeferred<Unit>()
        val finishAllocation = CompletableDeferred<Unit>()
        whenever(lightningRepo.newAddressInfoForType(any())).doSuspendableAnswer {
            allocationStarted.complete(Unit)
            finishAllocation.await()
            Result.success(AddressDerivationInfo("bcrt1qreceive", 0))
        }
        val allocation = async { sut.nextReusableReceiveAddress() }
        allocationStarted.await()
        val recovery = async { sut.preparePublicAddressRestore() }
        runCurrent()
        assertFalse(recovery.isCompleted)
        assertFalse(keychain.exists(Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name))

        finishAllocation.complete(Unit)
        assertEquals("bcrt1qreceive", allocation.await().getOrThrow())
        assertFalse(recovery.await())
        assertTrue(keychain.exists(Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name))
        assertTrue(sut.nextReusableReceiveAddress().isFailure)
        verify(lightningRepo, times(1)).newAddressInfoForType(any())
    }

    @Test
    fun `backupSnapshot keeps highest active and restored private indexes`() = test {
        reservationData.value = PrivatePaykitReservationData(
            reservedReceiveIndexesByAddressType = mapOf("nativeSegwit" to setOf(1, 4)),
            restoredReservedReceiveIndexCeilingsByAddressType = mapOf(
                "nativeSegwit" to 3,
                "taproot" to 2,
            ),
        )

        val result = sut.backupSnapshot().getOrThrow()

        assertEquals(
            mapOf(
                "nativeSegwit" to 4,
                "taproot" to 2,
            ),
            result,
        )
    }

    @Test
    fun `a 3_2 backup raises only the highest index and forgets no given address`() = test {
        val given = mapOf(CONTACT_KEY to listOf(PaykitGivenAddress("nativeSegwit", 1, PRIVATE_ADDRESS)))
        reservationData.value = PrivatePaykitReservationData(
            reservedReceiveIndexesByAddressType = mapOf("nativeSegwit" to setOf(1)),
            contactAssignmentHistory = given,
        )
        val backup = json.decodeFromString<WalletBackupV1>(
            """{"version":1,"createdAt":1,"transfers":[],
            "privatePaykitHighestReservedReceiveIndexByAddressType":{"nativeSegwit":2}}""",
        )

        sut.restoreFrom(backup)

        assertEquals(
            PrivatePaykitReservationData(
                contactAssignmentHistory = given,
                restoredReservedReceiveIndexCeilingsByAddressType = mapOf("nativeSegwit" to 2),
            ),
            reservationData.value,
        )
        assertEquals(CONTACT_KEY, sut.contact(forAddresses = listOf(PRIVATE_ADDRESS)))
    }

    @Test
    fun `a restored record joins the one on this device`() = test {
        fun given(index: Int) = PaykitGivenAddress("nativeSegwit", index, "bcrt1q$index")
        reservationData.value = PrivatePaykitReservationData(
            reservedReceiveIndexesByAddressType = mapOf("nativeSegwit" to setOf(0, 1)),
            contactAssignmentHistory = mapOf(CONTACT_KEY to listOf(given(0).copy(address = null), given(1))),
        )
        sut.restoreBackup(
            highestReservedReceiveIndexByAddressType = null,
            givenAddresses = mapOf(
                CONTACT_KEY.removePrefix("pubky") to listOf(given(0), given(1), given(2)),
                "unreadable" to listOf(given(9)),
            ),
        ).getOrThrow()

        assertEquals(
            mapOf(CONTACT_KEY to listOf(given(0), given(1), given(2)), "unreadable" to listOf(given(9))),
            sut.givenAddressesSnapshot(),
        )
        assertEquals(mapOf("nativeSegwit" to 9), sut.backupSnapshot().getOrThrow())
    }

    @Test
    fun `a restore on a new phone keeps who got which address and gives none of them again`() = test {
        stubDerivation()
        val list = sut.newContactAddress(CONTACT_KEY).getOrThrow()
        val request = sut.newContactAddress(OTHER_CONTACT_KEY).getOrThrow()
        val backup = backup()
        reservationData.value = PrivatePaykitReservationData()
        stubDerivation()
        sut = createSut()

        sut.restoreFrom(backup)

        assertEquals(CONTACT_KEY, sut.contact(forAddresses = listOf(list)))
        assertEquals(OTHER_CONTACT_KEY, sut.contact(forAddresses = listOf(request)))
        assertEquals("bcrt1q2", sut.newContactAddress(CONTACT_KEY).getOrThrow())
        assertEquals("bcrt1q3", sut.nextReusableReceiveAddress().getOrThrow())
    }

    @Test
    fun `an old payment to the address of a new list doesn't name its contact, nor after a restore`() = test {
        stubDerivation()
        val new = sut.newContactAddress(CONTACT_KEY, isForList = true).getOrThrow()
        val paidBefore = sut.newContactAddress(CONTACT_KEY, isForList = true).getOrThrow()
        assertNull(sut.contact(forAddresses = listOf(new)), "It may turn out paid before too")
        sut.confirmUnpaid(listOf(new))
        // The app starts again.
        sut = createSut()
        assertEquals(listOf(CONTACT_KEY, null), listOf(new, paidBefore).map { sut.contact(listOf(it)) })
        val backup = backup()

        // On this phone, and then on a new one.
        repeat(2) {
            sut.restoreFrom(backup)

            assertEquals(listOf(CONTACT_KEY, null), listOf(new, paidBefore).map { sut.contact(listOf(it)) })
            assertEquals(mapOf("nativeSegwit" to 1), sut.backupSnapshot().getOrThrow(), "Both stay reserved")
            reservationData.value = PrivatePaykitReservationData()
            sut = createSut()
        }
    }

    @Test
    fun `the address of a list names its contact once that starts to go out`() = test {
        stubDerivation()
        val address = sut.newContactAddress(CONTACT_KEY, isForList = true).getOrThrow()

        assertTrue(sut.startSending(CONTACT_KEY, address, isBackedUp = false))

        assertEquals(CONTACT_KEY, sut.contact(listOf(address)))
    }

    @Test
    fun `the address of a new list is reserved without waiting for the history or the server`() = test {
        stubDerivation()
        whenever(coreService.isAddressUsed(any())).doSuspendableAnswer { awaitCancellation() }
        whenever(lightningRepo.getAddressBalance(any())).doSuspendableAnswer { awaitCancellation() }

        val address = withTimeout(1.seconds) { sut.newContactAddress(CONTACT_KEY, isForList = true).getOrThrow() }

        assertTrue(sut.isUnavailableForReusableReceive(address))
    }

    @Test
    fun `a ledger read without what is still to be looked up loads and keeps every reservation`() = test {
        stubDerivation()
        val address = sut.newContactAddress(CONTACT_KEY, isForList = true).getOrThrow()
        val stored = json.encodeToJsonElement(reservationData.value).jsonObject
        assertTrue("uncheckedAddresses" in stored)

        val without = JsonObject(stored - "uncheckedAddresses").toString()
        reservationData.value = PrivatePaykitReservationSerializer.readFrom(without.byteInputStream())
        stubDerivation()
        sut = createSut()

        assertTrue(reservationData.value.receiptSourceReadable)
        assertEquals(mapOf("nativeSegwit" to 0), sut.backupSnapshot().getOrThrow())
        assertTrue(sut.isUnavailableForReusableReceive(address))
        assertNotEquals(address, sut.newContactAddress(OTHER_CONTACT_KEY).getOrThrow())
    }

    @Test
    fun `an address far past the gap limit is revealed after a restore`() = test {
        whenever(lightningRepo.revealReceiveAddresses(any(), any())).thenReturn(Result.success(Unit))
        sut.restoreBackup(
            highestReservedReceiveIndexByAddressType = null,
            givenAddresses = mapOf(CONTACT_KEY to listOf(3, 57).map { PaykitGivenAddress("nativeSegwit", it) }),
        ).getOrThrow()

        lightningState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Initializing)
        sut.reconcileReservedIndexesWithLdk()
        verify(lightningRepo, never()).revealReceiveAddresses(any(), any())

        lightningState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        sut.reconcileReservedIndexesWithLdk()
        verify(lightningRepo).revealReceiveAddresses(57, AddressType.P2WPKH)
    }

    @Test
    fun `one address type that fails to reveal doesn't stop the others`() = test {
        reservationData.value = PrivatePaykitReservationData(
            reservedReceiveIndexesByAddressType = mapOf(
                "nativeSegwit" to setOf(41),
                "taproot" to setOf(3),
                "legacy" to setOf(5),
            ),
        )
        settingsData.value = SettingsData(addressTypesToMonitor = listOf("nativeSegwit", "taproot"))
        whenever(lightningRepo.revealReceiveAddresses(41, AddressType.P2WPKH))
            .thenReturn(Result.failure(IllegalStateException("wallet busy")))
        whenever(lightningRepo.revealReceiveAddresses(3, AddressType.P2TR)).thenReturn(Result.success(Unit))

        sut.reconcileReservedIndexesWithLdk()

        verify(lightningRepo).revealReceiveAddresses(41, AddressType.P2WPKH)
        verify(lightningRepo).revealReceiveAddresses(3, AddressType.P2TR)
        verify(lightningRepo, never()).revealReceiveAddresses(any(), eq(AddressType.P2PKH))
    }

    @Test
    fun `a restore watches every type someone holds an address of`() = test {
        settingsData.value = SettingsData(addressTypesToMonitor = listOf("nativeSegwit"))
        sut.restoreBackup(
            highestReservedReceiveIndexByAddressType = mapOf("legacy" to 1, "unknown" to 1),
            givenAddresses = mapOf(CONTACT_KEY to listOf(PaykitGivenAddress("taproot", 3))),
        ).getOrThrow()

        sut.monitorReservedAddressTypes()

        assertEquals(setOf("legacy", "taproot"), sut.reservedAddressTypes())
        assertEquals(listOf("nativeSegwit", "legacy", "taproot"), settingsData.value.addressTypesToMonitor)
    }

    @Test
    fun `stopWatching keeps the selected type and those someone holds an address of`() = test {
        settingsData.value = SettingsData(
            selectedAddressType = "nestedSegwit",
            addressTypesToMonitor = listOf("nativeSegwit", "nestedSegwit", "taproot", "legacy"),
        )
        sut.restoreBackup(mapOf("taproot" to 3), givenAddresses = emptyMap()).getOrThrow()

        sut.stopWatching(setOf("nestedSegwit", "taproot", "legacy"))

        assertEquals(listOf("nativeSegwit", "nestedSegwit", "taproot"), settingsData.value.addressTypesToMonitor)
    }

    @Test
    fun `a type counts as held for an address shown in public before, which is kept without its index`() = test {
        settingsData.value = SettingsData(addressTypesToMonitor = listOf("nativeSegwit", "taproot", "legacy"))
        sut.quarantinePublicAddress("bcrt1ppublic")

        sut.stopWatching(setOf("taproot", "legacy"))

        assertEquals(listOf("nativeSegwit", "taproot"), settingsData.value.addressTypesToMonitor)
        assertEquals(setOf("taproot"), sut.reservedAddressTypes())
    }

    @Test
    fun `a merged address another phone showed in public has its type watched, once`() = test {
        settingsData.value = SettingsData(addressTypesToMonitor = listOf("nativeSegwit"))
        val exposed = setOf("bcrt1ppublic")

        assertTrue(sut.mergeBackup(emptyMap(), exposed, emptyMap()).getOrThrow())
        assertEquals(listOf("nativeSegwit", "taproot"), settingsData.value.addressTypesToMonitor)

        // One switched off since then stays off.
        settingsData.value = SettingsData(addressTypesToMonitor = listOf("nativeSegwit"))
        assertFalse(sut.mergeBackup(emptyMap(), exposed, emptyMap()).getOrThrow())
        assertEquals(listOf("nativeSegwit"), settingsData.value.addressTypesToMonitor)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a type stays watched when unused ones are removed right before a merge saves its addresses`() = test {
        settingsData.value = SettingsData(
            addressTypesToMonitor = listOf("nativeSegwit", "taproot"),
            legacyPublicAddressQuarantinePending = true,
        )
        val merging = CompletableDeferred<Unit>()
        whenever(cacheStore.data).thenReturn(
            flow {
                merging.await()
                emit(AppCacheData())
            }
        )
        val merge = async { sut.mergeBackup(mapOf("taproot" to 3), emptySet(), emptyMap()) }
        runCurrent()

        sut.stopWatching(setOf("taproot"))
        merging.complete(Unit)

        assertTrue(merge.await().getOrThrow())
        assertEquals(listOf("nativeSegwit", "taproot"), settingsData.value.addressTypesToMonitor)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a type stays watched when a merge comes while unused ones are being removed`() = test {
        settingsData.value = SettingsData(addressTypesToMonitor = listOf("nativeSegwit", "taproot"))
        val removing = CompletableDeferred<Unit>()
        var isFirst = true
        whenever { settingsStore.update(any()) }.doSuspendableAnswer {
            if (isFirst) {
                isFirst = false
                removing.await()
            }
            settingsData.update(it.getArgument<(SettingsData) -> SettingsData>(0))
        }
        val removal = async { sut.stopWatching(setOf("taproot")) }
        runCurrent()
        val merge = async { sut.mergeBackup(mapOf("taproot" to 3), emptySet(), emptyMap()) }
        runCurrent()

        removing.complete(Unit)
        removal.await()

        assertTrue(merge.await().getOrThrow())
        assertEquals(listOf("nativeSegwit", "taproot"), settingsData.value.addressTypesToMonitor)
    }

    @Test
    fun `mergeBackup raises ceilings and adds exclusions while keeping assignments`() = test {
        val given = PaykitGivenAddress("nativeSegwit", 1, PRIVATE_ADDRESS)
        reservationData.value = PrivatePaykitReservationData(
            reservedReceiveIndexesByAddressType = mapOf("nativeSegwit" to setOf(1)),
            contactAssignmentHistory = mapOf(CONTACT_KEY to listOf(given)),
            restoredReservedReceiveIndexCeilingsByAddressType = mapOf("taproot" to 6),
        )

        assertTrue(sut.mergeBackup(mapOf("nativeSegwit" to 4, "taproot" to 2), setOf("old"), emptyMap()).getOrThrow())

        assertEquals(
            PrivatePaykitReservationData(
                reservedReceiveIndexesByAddressType = mapOf("nativeSegwit" to setOf(1)),
                contactAssignmentHistory = mapOf(CONTACT_KEY to listOf(given)),
                quarantinedPublicAddresses = setOf("old"),
                restoredReservedReceiveIndexCeilingsByAddressType = mapOf("taproot" to 6, "nativeSegwit" to 4),
            ),
            reservationData.value,
        )
        val version = sut.backupStateVersion.value
        assertFalse(sut.mergeBackup(mapOf("nativeSegwit" to 1), setOf("old"), emptyMap()).getOrThrow())
        assertEquals(version, sut.backupStateVersion.value)
    }

    @Test
    fun `mergeBackup keeps the addresses either device gave, and one both gave names nobody`() = test {
        val shared = PaykitGivenAddress("nativeSegwit", 1, PRIVATE_ADDRESS)
        val theirs = PaykitGivenAddress("nativeSegwit", 2, "address2")
        reservationData.value = PrivatePaykitReservationData(
            contactAssignmentHistory = mapOf(CONTACT_KEY to listOf(shared)),
        )
        assertEquals(CONTACT_KEY, sut.contact(listOf(PRIVATE_ADDRESS)))
        val given = mapOf(CONTACT_KEY to listOf(theirs), OTHER_CONTACT_KEY to listOf(shared))

        assertTrue(sut.mergeBackup(emptyMap(), emptySet(), given).getOrThrow())

        assertEquals(
            mapOf(CONTACT_KEY to listOf(shared, theirs), OTHER_CONTACT_KEY to listOf(shared)),
            reservationData.value.contactAssignmentHistory,
        )
        assertNull(sut.contact(listOf(PRIVATE_ADDRESS)))
        assertEquals(CONTACT_KEY, sut.contact(listOf("address2")))
        val version = sut.backupStateVersion.value
        assertFalse(sut.mergeBackup(emptyMap(), emptySet(), given).getOrThrow())
        assertEquals(version, sut.backupStateVersion.value)
    }

    @Test
    fun `an address given here is taken elsewhere once a merged copy reserved up to it or excludes it`() = test {
        givesAddressesFrom12()
        sut.mergeBackup(mapOf("nativeSegwit" to 11, "taproot" to 40), emptySet(), emptyMap()).getOrThrow()
        val given = List(3) { sut.newContactAddress(CONTACT_KEY).getOrThrow() }
        assertEquals(emptyList(), given.filter { !sut.startSending(CONTACT_KEY, it, isBackedUp = false) })

        sut.mergeBackup(mapOf("nativeSegwit" to 12), setOf("address14"), emptyMap()).getOrThrow()

        val taken = given.filter { !sut.startSending(CONTACT_KEY, it, isBackedUp = false) }
        assertEquals(listOf("address12", "address14"), taken)
    }

    @Test
    fun `an address in the backup is taken elsewhere only once another phone gave it to someone else`() = test {
        givesAddressesFrom12()
        val given = List(3) { sut.newContactAddress(CONTACT_KEY).getOrThrow() }
        // The other phone counts the merged addresses among its own, and knows whose they are.
        val merged = mapOf(CONTACT_KEY to listOf(PaykitGivenAddress("nativeSegwit", 12, "address12")))
        sut.mergeBackup(mapOf("nativeSegwit" to 14), emptySet(), merged).getOrThrow()
        assertEquals(emptyList(), given.filter { !sut.startSending(CONTACT_KEY, it, isBackedUp = true) })

        val theirs = mapOf(OTHER_CONTACT_KEY to listOf(PaykitGivenAddress("nativeSegwit", 13)))
        sut.mergeBackup(mapOf("nativeSegwit" to 14), emptySet(), theirs).getOrThrow()

        val taken = given.filter { !sut.startSending(CONTACT_KEY, it, isBackedUp = true) }
        assertEquals(listOf("address13"), taken)
    }

    @Test
    fun `an address whose list never went out is only the other device's once that reserved it too`() = test {
        givesAddressesFrom12()
        val unsent = List(2) { sut.newContactAddress(CONTACT_KEY, isForList = true).getOrThrow() }
        val sent = sut.newContactAddress(CONTACT_KEY, isForList = true).getOrThrow()
        assertTrue(sut.startSending(CONTACT_KEY, sent, isBackedUp = false))
        val request = sut.newContactAddress(CONTACT_KEY).getOrThrow()
        val reserved = reservationData.value.reservedReceiveIndexesByAddressType
        // The other device gave the first to someone else, the second to the same contact and the rest to nobody.
        val theirs = PaykitGivenAddress("nativeSegwit", 12, unsent[0])
        val same = PaykitGivenAddress("nativeSegwit", 13, unsent[1])
        val given = mapOf(OTHER_CONTACT_KEY to listOf(theirs), CONTACT_KEY to listOf(same))

        sut.mergeBackup(mapOf("nativeSegwit" to 15), emptySet(), given).getOrThrow()

        assertEquals(OTHER_CONTACT_KEY, sut.contact(listOf(unsent[0])))
        listOf(unsent[1], sent, request).forEach { assertEquals(CONTACT_KEY, sut.contact(listOf(it)), it) }
        assertEquals(reserved, reservationData.value.reservedReceiveIndexesByAddressType)
        assertFalse(sut.startSending(CONTACT_KEY, unsent[0], isBackedUp = true))
        // The other device may have sent the second, so a copy that lacks it doesn't take it out any more.
        sut.mergeBackup(mapOf("nativeSegwit" to 16), emptySet(), emptyMap()).getOrThrow()
        assertEquals(CONTACT_KEY, sut.contact(listOf(unsent[1])))
    }

    @Test
    fun `an unsent address another copy shows in public is no longer the contact's, and still never given again`() =
        test {
            givesAddressesFrom12()
            val unsent = sut.newContactAddress(CONTACT_KEY, isForList = true).getOrThrow()
            val sent = sut.newContactAddress(CONTACT_KEY, isForList = true).getOrThrow()
            assertTrue(sut.startSending(CONTACT_KEY, sent, isBackedUp = false))
            val reserved = reservationData.value.reservedReceiveIndexesByAddressType

            // An address Paykit v0.1 showed in public can come without the index it has.
            sut.mergeBackup(emptyMap(), setOf(unsent, sent), emptyMap()).getOrThrow()

            assertNull(sut.contact(listOf(unsent)))
            assertEquals(CONTACT_KEY, sut.contact(listOf(sent)))
            assertFalse(sut.startSending(CONTACT_KEY, unsent, isBackedUp = false))
            assertEquals(reserved, reservationData.value.reservedReceiveIndexesByAddressType)
            assertTrue(sut.isUnavailableForReusableReceive(unsent))
        }

    @Test
    fun `a merge cancelled right after its write still keeps an address from going out`() = test {
        givesAddressesFrom12()
        val unsent = sut.newContactAddress(CONTACT_KEY, isForList = true).getOrThrow()
        var isLost = true
        whenever(reservationStore.update(any())).doSuspendableAnswer {
            val transform = it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0)
            reservationData.value = transform(reservationData.value)
            if (isLost) throw CancellationException("Committed write lost its acknowledgement")
        }

        assertFailsWith<CancellationException> {
            sut.mergeBackup(mapOf("nativeSegwit" to 12), setOf("bcrt1qpublic"), emptyMap())
        }
        isLost = false

        assertFalse(sut.startSending(CONTACT_KEY, unsent, isBackedUp = false))
        assertEquals(mapOf("nativeSegwit" to 12), sut.restoredCeilings())
        assertEquals(setOf("bcrt1qpublic"), sut.quarantinedPublicAddressesSnapshot())
    }

    @Test
    fun `a contact's next request keeps the address prepared for it until one takes it`() = test {
        stubDerivation()
        val prepared = sut.prepareRequestAddress(CONTACT_KEY).getOrThrow()
        // The app is closed before a request goes out.
        sut = createSut()

        assertEquals(prepared, sut.prepareRequestAddress(CONTACT_KEY).getOrThrow())
        assertEquals(setOf(prepared), reservationData.value.unsentRequestAddresses)
        assertEquals(mapOf("nativeSegwit" to setOf(0)), reservationData.value.reservedReceiveIndexesByAddressType)
        // A backup names the contact already, and nothing else hands it out.
        assertEquals(
            mapOf(CONTACT_KEY to listOf(PaykitGivenAddress("nativeSegwit", 0, prepared))),
            sut.givenAddressesSnapshot(),
        )
        assertTrue(sut.isUnavailableForReusableReceive(prepared))
        assertNotEquals(prepared, sut.newContactAddress(CONTACT_KEY, isForList = true).getOrThrow())
        assertNotEquals(prepared, sut.prepareRequestAddress(OTHER_CONTACT_KEY).getOrThrow())

        assertTrue(sut.takeRequestAddress(prepared))

        assertFalse(sut.takeRequestAddress(prepared))
        sut = createSut()
        assertNotEquals(prepared, sut.prepareRequestAddress(CONTACT_KEY).getOrThrow())
        assertEquals(CONTACT_KEY, sut.contact(listOf(prepared)))
    }

    @Test
    fun `a request takes only a prepared address of the type selected now`() = test {
        stubDerivation()
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2TR))
            .thenReturn(Result.success(AddressDerivationInfo("bcrt1p0", 0)))
        val prepared = sut.prepareRequestAddress(CONTACT_KEY).getOrThrow()

        settingsData.update { it.copy(selectedAddressType = "taproot") }

        repeat(2) { assertEquals("bcrt1p0", sut.prepareRequestAddress(CONTACT_KEY).getOrThrow()) }
        settingsData.update { it.copy(selectedAddressType = "nativeSegwit") }
        assertEquals(prepared, sut.prepareRequestAddress(CONTACT_KEY).getOrThrow())
    }

    @Test
    fun `a prepared address another phone reserved too never goes out with a request`() = test {
        val merges = listOf<suspend () -> Unit>(
            { sut.mergeBackup(mapOf("nativeSegwit" to 12), emptySet(), emptyMap()).getOrThrow() },
            { sut.mergeBackup(emptyMap(), setOf("address12"), emptyMap()).getOrThrow() },
            {
                // Given to the same contact there, so it stays theirs, with a request of that phone.
                val given = mapOf(CONTACT_KEY to listOf(PaykitGivenAddress("nativeSegwit", 12, "address12")))
                sut.mergeBackup(mapOf("nativeSegwit" to 12), emptySet(), given).getOrThrow()
            },
        )
        for ((index, merge) in merges.withIndex()) {
            reservationData.value = PrivatePaykitReservationData()
            sut = createSut()
            givesAddressesFrom12()
            assertEquals("address12", sut.prepareRequestAddress(CONTACT_KEY).getOrThrow())

            merge()

            assertFalse(sut.takeRequestAddress("address12"), "$index")
            assertEquals("address13", sut.prepareRequestAddress(CONTACT_KEY).getOrThrow(), "$index")
        }
    }

    @Test
    fun `a prepared address that was paid meanwhile is replaced`() = test {
        stubDerivation()
        val paid = sut.prepareRequestAddress(CONTACT_KEY).getOrThrow()
        whenever(coreService.isAddressUsed(paid)).thenReturn(true)

        val next = sut.prepareRequestAddress(CONTACT_KEY).getOrThrow()

        assertNotEquals(paid, next)
        assertEquals(setOf(next), reservationData.value.unsentRequestAddresses)
        assertEquals(mapOf("nativeSegwit" to setOf(0, 1)), reservationData.value.reservedReceiveIndexesByAddressType)
        // The other phone's backup, merged only now, says who paid it.
        val given = mapOf(OTHER_CONTACT_KEY to listOf(PaykitGivenAddress("nativeSegwit", 0, paid)))
        sut.mergeBackup(mapOf("nativeSegwit" to 0), emptySet(), given).getOrThrow()
        assertEquals(OTHER_CONTACT_KEY, sut.contact(forAddresses = listOf(paid)))
        assertEquals(CONTACT_KEY, sut.contact(forAddresses = listOf(next)))
        // The server was only asked as it was made, so a request never waits for that.
        verify(lightningRepo, times(1)).getAddressBalance(paid)
    }

    @Test
    fun `a prepared address a request takes while it is found paid stays the contact's`() = test {
        stubDerivation()
        val prepared = sut.prepareRequestAddress(CONTACT_KEY).getOrThrow()
        whenever(coreService.isAddressUsed(prepared)).doSuspendableAnswer { sut.takeRequestAddress(prepared) }

        assertNotEquals(prepared, sut.prepareRequestAddress(CONTACT_KEY).getOrThrow())

        assertEquals(CONTACT_KEY, sut.contact(forAddresses = listOf(prepared)))
    }

    @Test
    fun `a wipe takes the prepared addresses with it`() = test {
        stubDerivation()
        whenever(reservationStore.reset()).thenAnswer { reservationData.value = PrivatePaykitReservationData() }
        val prepared = sut.prepareRequestAddress(CONTACT_KEY).getOrThrow()

        sut.clear()

        assertFalse(sut.takeRequestAddress(prepared))
        assertNotEquals(prepared, sut.prepareRequestAddress(CONTACT_KEY).getOrThrow())
    }

    private suspend fun givesAddressesFrom12() {
        whenever(lightningRepo.revealReceiveAddresses(any(), any())).thenReturn(Result.success(Unit))
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo(address = "address12", index = 12)),
            Result.success(AddressDerivationInfo(address = "address13", index = 13)),
            Result.success(AddressDerivationInfo(address = "address14", index = 14)),
            Result.success(AddressDerivationInfo(address = "address15", index = 15)),
        )
    }

    @Test
    fun `nextReusableReceiveAddress skips restored private receive indexes`() = test {
        reservationData.value = PrivatePaykitReservationData(
            restoredReservedReceiveIndexCeilingsByAddressType = mapOf("nativeSegwit" to 2),
        )
        whenever(lightningRepo.revealReceiveAddresses(2, AddressType.P2WPKH)).thenReturn(Result.success(Unit))
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo(address = "address3", index = 3)),
        )

        val result = sut.nextReusableReceiveAddress(AddressType.P2WPKH).getOrThrow()

        assertEquals("address3", result)
        verify(lightningRepo).revealReceiveAddresses(2, AddressType.P2WPKH)
    }

    @Test
    fun `nextReusableReceiveAddress advances past high restored private receive ceiling`() = test {
        reservationData.value = PrivatePaykitReservationData(
            restoredReservedReceiveIndexCeilingsByAddressType = mapOf("nativeSegwit" to 505),
        )
        whenever(lightningRepo.revealReceiveAddresses(505, AddressType.P2WPKH)).thenReturn(Result.success(Unit))
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo(address = "address506", index = 506)),
        )

        val result = sut.nextReusableReceiveAddress(AddressType.P2WPKH).getOrThrow()

        assertEquals("address506", result)
        verify(lightningRepo).revealReceiveAddresses(505, AddressType.P2WPKH)
    }

    @Test
    fun `an issued receive address a ceiling raised later covers is unavailable`() = test {
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo(address = "address3", index = 3)),
        )
        assertEquals("address3", sut.nextReusableReceiveAddress(AddressType.P2WPKH).getOrThrow())
        assertFalse(sut.isUnavailableForReusableReceive("address3"))

        sut.mergeBackup(mapOf("nativeSegwit" to 3), emptySet(), emptyMap()).getOrThrow()

        assertTrue(sut.isUnavailableForReusableReceive("address3"))
        verify(lightningRepo, never()).addressInfosForType(any(), any(), any(), any())
    }

    @Test
    fun `a merged ceiling below this device's own reservation still covers the issued receive address`() = test {
        whenever(lightningRepo.revealReceiveAddresses(any(), any())).thenReturn(Result.success(Unit))
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo(address = "address12", index = 12)),
            Result.success(AddressDerivationInfo(address = "address13", index = 13)),
        )
        assertEquals("address12", sut.nextReusableReceiveAddress(AddressType.P2WPKH).getOrThrow())
        assertEquals("address13", sut.newContactAddress(CONTACT_KEY).getOrThrow())

        sut.mergeBackup(mapOf("nativeSegwit" to 12), emptySet(), emptyMap()).getOrThrow()

        assertTrue(
            sut.isUnavailableForReusableReceive("address12"),
            "Receive still offers index 12, which the other device reserved for a contact",
        )
    }

    @Test
    fun `isUnavailableForReusableReceive does not scan restored private receive ceilings by address`() = test {
        reservationData.value = PrivatePaykitReservationData(
            restoredReservedReceiveIndexCeilingsByAddressType = mapOf("nativeSegwit" to 505),
        )

        val result = sut.isUnavailableForReusableReceive(PRIVATE_ADDRESS)

        assertFalse(result)
        verify(lightningRepo, never()).addressInfosForType(any(), any(), any(), any())
    }

    @Test
    fun `unreadable reservation ledger withholds receive addresses and backup ceilings`() = test {
        reservationData.value = PrivatePaykitReservationData(receiptSourceReadable = false)

        assertTrue(runCatching { sut.isUnavailableForReusableReceive(PRIVATE_ADDRESS) }.isFailure)
        assertTrue(sut.newContactAddress(CONTACT_KEY).isFailure)
        assertTrue(sut.nextReusableReceiveAddress(AddressType.P2WPKH).isFailure)
        assertTrue(sut.backupSnapshot().isFailure)
        assertTrue(runCatching { sut.quarantinedPublicAddressesSnapshot() }.isFailure)
        verify(lightningRepo, never()).newAddressInfoForType(any())
        verify(reservationStore, never()).update(any())
    }

    @Test
    fun `failed reservation persistence cannot expose the unacknowledged address on retry`() = test {
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo(address = PRIVATE_ADDRESS, index = 1)),
        )
        whenever(reservationStore.update(any())).doSuspendableAnswer { throw IOException("Reservation write refused") }
        whenever(coreService.isAddressUsed(PRIVATE_ADDRESS)).thenReturn(false)
        whenever(lightningRepo.getAddressBalance(PRIVATE_ADDRESS)).thenReturn(Result.success(0u))

        assertTrue(sut.newContactAddress(CONTACT_KEY).exceptionOrNull() is IOException)
        assertTrue(sut.newContactAddress(CONTACT_KEY).isFailure)
        assertTrue(reservationData.value.contactAssignmentHistory.isEmpty())
    }

    @Test
    fun `lost reservation write acknowledgement reloads committed state`() = test {
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo(address = PRIVATE_ADDRESS, index = 1)),
        )
        whenever(coreService.isAddressUsed(PRIVATE_ADDRESS)).thenReturn(false)
        whenever(lightningRepo.getAddressBalance(PRIVATE_ADDRESS)).thenReturn(Result.success(0u))
        whenever(reservationStore.update(any())).doSuspendableAnswer {
            val transform = it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0)
            reservationData.value = transform(reservationData.value)
            throw CancellationException("Committed write lost its acknowledgement")
        }
        assertFailsWith<CancellationException> { sut.newContactAddress(CONTACT_KEY) }
        assertEquals(CONTACT_KEY, sut.contact(forAddresses = listOf(PRIVATE_ADDRESS)))
        assertEquals(mapOf("nativeSegwit" to 1), sut.backupSnapshot().getOrThrow())
        assertTrue(sut.backupStateVersion.value > 0)
        verify(lightningRepo).newAddressInfoForType(AddressType.P2WPKH)
    }

    @Test
    fun `no list, request or Receive ever shares an address`() = test {
        cacheData.value = AppCacheData(onchainAddress = "bcrt1q0")
        stubDerivation()

        val given = listOf(
            sut.newContactAddress(CONTACT_KEY),
            sut.newContactAddress(OTHER_CONTACT_KEY),
            sut.newContactAddress(CONTACT_KEY),
            sut.newContactAddress(CONTACT_KEY),
        ).map { it.getOrThrow() }

        assertEquals(listOf("bcrt1q1", "bcrt1q2", "bcrt1q3", "bcrt1q4"), given)
        assertEquals("bcrt1q5", sut.nextReusableReceiveAddress().getOrThrow())
        given.forEach { assertTrue(sut.isUnavailableForReusableReceive(it)) }
        assertFalse(sut.isUnavailableForReusableReceive("bcrt1q5"))
        verify(lightningRepo, never()).addressInfoForType(any(), any())
    }

    @Test
    fun `a Savings address is no one's and stays reserved`() = test {
        cacheData.value = AppCacheData(onchainAddress = "bcrt1q2")
        reservationData.value = PrivatePaykitReservationData(
            contactAssignmentHistory = mapOf(CONTACT_KEY to listOf(PaykitGivenAddress("nativeSegwit", 1, "bcrt1q1"))),
            restoredReservedReceiveIndexCeilingsByAddressType = mapOf("nativeSegwit" to 1),
        )
        stubDerivation()

        assertEquals("bcrt1q3", sut.nextSavingsAddress().getOrThrow())

        assertEquals(mapOf("nativeSegwit" to 3), sut.backupSnapshot().getOrThrow())
        assertNull(sut.contact(forAddresses = listOf("bcrt1q3")))
        assertEquals("bcrt1q4", sut.newContactAddress(CONTACT_KEY).getOrThrow())
        verify(lightningRepo, never()).newAddress()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `Savings takes the node's next address when the reservations fail or don't answer`() = test {
        stubDerivation()
        whenever(lightningRepo.newAddress()).thenReturn(Result.success("bcrt1qnode"))

        whenever(reservationStore.update(any())).doSuspendableAnswer { throw IOException("disk full") }
        assertEquals("bcrt1qnode", sut.nextSavingsAddress().getOrThrow())

        whenever(reservationStore.update(any())).doSuspendableAnswer { awaitCancellation() }
        val before = testScheduler.currentTime
        assertEquals("bcrt1qnode", sut.nextSavingsAddress().getOrThrow())
        assertEquals(3_000, testScheduler.currentTime - before)

        whenever(lightningRepo.newAddress()).thenReturn(Result.failure(IOException("node stopped")))
        assertTrue(sut.nextSavingsAddress().isFailure)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a Savings address waits for the reservations another phone's backup brings, but not for long`() = test {
        stubDerivation()
        var isImportStuck = false
        whenever(backupRepo.awaitReservationImport()).doSuspendableAnswer {
            if (isImportStuck) awaitCancellation()
            delay(1.seconds)
            sut.mergeBackup(mapOf("nativeSegwit" to 7), emptySet(), emptyMap()).getOrThrow()
            Unit
        }
        assertEquals("bcrt1q8", sut.nextSavingsAddress().getOrThrow())

        isImportStuck = true
        val before = testScheduler.currentTime
        assertEquals("bcrt1q9", sut.nextSavingsAddress().getOrThrow())
        assertEquals(2_000, testScheduler.currentTime - before)
    }

    @Test
    fun `a Savings address is still reserved when it takes a while after an import that doesn't end`() = test {
        stubDerivation()
        whenever(lightningRepo.newAddress()).thenReturn(Result.success("bcrt1qnode"))
        whenever(backupRepo.awaitReservationImport()).doSuspendableAnswer { awaitCancellation() }
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).doSuspendableAnswer {
            delay(1_500)
            Result.success(AddressDerivationInfo("bcrt1qreserved", 5))
        }

        assertEquals("bcrt1qreserved", sut.nextSavingsAddress().getOrThrow())
        assertEquals(mapOf("nativeSegwit" to 5), sut.backupSnapshot().getOrThrow())
    }

    @Test
    fun `an address taken while the wallet is wiped isn't recorded in the next wallet`() = test {
        stubDerivation()
        whenever(reservationStore.reset()).thenAnswer { reservationData.value = PrivatePaykitReservationData() }
        whenever(lightningRepo.newAddress()).thenReturn(Result.success("bcrt1qnode"))
        val allocations = listOf<suspend () -> Any>(
            { sut.newContactAddress(CONTACT_KEY) },
            { sut.prepareRequestAddress(CONTACT_KEY) },
            { sut.nextSavingsAddress() },
            { sut.nextReusableReceiveAddress() },
            { sut.currentOrRotatedPublicAddress(CONTACT_KEY) },
        )
        var wipedVersion = 0L
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).doSuspendableAnswer {
            sut.clear()
            wipedVersion = sut.backupStateVersion.value
            Result.success(AddressDerivationInfo("bcrt1qold", 1))
        }
        for ((index, allocate) in allocations.withIndex()) {
            allocate()

            assertEquals(PrivatePaykitReservationData(), reservationData.value, "$index")
            assertEquals(wipedVersion, sut.backupStateVersion.value, "$index: nothing to back up")
        }
    }

    @Test
    fun `the case of a legacy address counts, that of a SegWit address doesn't`() = test {
        val legacy = "mipcBbFg9gMiCh81Kj8tqqdgoZub1ZJRfn"
        reservationData.value = PrivatePaykitReservationData(
            contactAssignmentHistory = mapOf(
                CONTACT_KEY to listOf(PaykitGivenAddress("legacy", 1, legacy)),
                OTHER_CONTACT_KEY to listOf(PaykitGivenAddress("nativeSegwit", 1, "bcrt1qlist")),
            ),
        )

        assertEquals(CONTACT_KEY, sut.contact(forAddresses = listOf(legacy)))
        assertNull(sut.contact(forAddresses = listOf(legacy.replace('F', 'f'))))
        assertEquals(OTHER_CONTACT_KEY, sut.contact(forAddresses = listOf("BCRT1QLIST")))
    }

    @Test
    fun `a Savings address doesn't keep Receive from showing its own while the node is off`() = test {
        stubDerivation()
        val shown = sut.nextReusableReceiveAddress().getOrThrow()
        sut.nextSavingsAddress().getOrThrow()
        sut = createSut()
        whenever(lightningRepo.addressInfoForType(any(), any())).thenReturn(Result.failure(IOException("node off")))

        assertFalse(sut.isUnavailableForReusableReceive(shown))
    }

    @Test
    fun `the record tells who got an address, also after a restart`() = test {
        stubDerivation()
        val list = sut.newContactAddress(CONTACT_KEY.removePrefix("pubky")).getOrThrow()
        val request = sut.newContactAddress(CONTACT_KEY).getOrThrow()
        val other = sut.newContactAddress(OTHER_CONTACT_KEY).getOrThrow()

        sut = createSut()

        assertEquals(CONTACT_KEY, sut.contact(forAddresses = listOf(list.uppercase())))
        assertEquals(CONTACT_KEY, sut.contact(forAddresses = listOf(list, request, "bcrt1qchange")))
        assertEquals(OTHER_CONTACT_KEY, sut.contact(forAddresses = listOf(other)))
        assertNull(sut.contact(forAddresses = listOf(request, other)))
        assertNull(sut.contact(forAddresses = listOf("bcrt1qunknown")))
        assertEquals(
            listOf(
                PaykitGivenAddress("nativeSegwit", 0, list),
                PaykitGivenAddress("nativeSegwit", 1, request),
            ),
            reservationData.value.contactAssignmentHistory[CONTACT_KEY],
        )
    }

    @Test
    fun `a used address is never given to a contact`() = test {
        stubDerivation()
        whenever(coreService.isAddressUsed("bcrt1q0")).thenReturn(true)
        whenever(lightningRepo.getAddressBalance("bcrt1q1")).thenReturn(Result.success(1u))

        assertEquals("bcrt1q2", sut.newContactAddress(CONTACT_KEY).getOrThrow())
    }

    @Test
    fun `addresses are told apart by what came to them and by whether the node watches their type`() = test {
        val addresses = listOf("bcrt1q0", "bcrt1q1", "bcrt1p2", "bcrt1q3")
        whenever(coreService.getAddressUsage(addresses)).thenReturn(
            mapOf(
                "bcrt1q0" to Result.success(true),
                "bcrt1q1" to Result.success(false),
                "bcrt1p2" to Result.success(false),
                "bcrt1q3" to Result.failure(IllegalStateException("unreadable")),
            ),
        )
        settingsData.value = SettingsData(addressTypesToMonitor = listOf("nativeSegwit"))

        assertEquals(mapOf("bcrt1q0" to true, "bcrt1q1" to false, "bcrt1p2" to false), sut.areUsed(addresses))
        assertEquals(setOf("bcrt1p2"), sut.unwatchedAddresses(addresses))
        assertEquals(emptyMap(), sut.areUsed(emptyList()))
    }

    @Test
    fun `an address the server can't be asked about isn't taken for an unpaid one`() = test {
        whenever(lightningRepo.getAddressBalance("bcrt1q1")).thenReturn(Result.success(1u))
        whenever(lightningRepo.getAddressBalance("bcrt1q2")).thenReturn(Result.failure(IOException("no node")))
        val addresses = List(3) { "bcrt1q$it" }

        assertEquals(listOf(false, true, null), addresses.map { sut.isFunded(it) })

        lightningState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        assertEquals(listOf(null, null, null), addresses.map { sut.isFunded(it) })
    }

    @Test
    fun `a check of many unpaid addresses asks the server for none of them`() = test {
        val addresses = List(50) { "bcrt1qlist$it" }
        whenever(coreService.getAddressUsage(addresses)).thenReturn(addresses.associateWith { Result.success(false) })

        assertEquals(addresses.associateWith { false }, sut.areUsed(addresses))

        verify(lightningRepo, never()).getAddressBalance(any())
    }

    @Test
    fun `a contact gets no address while it can't be recorded`() = test {
        stubDerivation()
        whenever(reservationStore.update(any())).thenAnswer { error("disk unavailable") }

        assertTrue(sut.newContactAddress(CONTACT_KEY).isFailure)
    }

    @Test
    fun `an address two contacts hold names nobody`() = test {
        val shared = PaykitGivenAddress("nativeSegwit", 1, PRIVATE_ADDRESS)
        val own = PaykitGivenAddress("nativeSegwit", 2, "bcrt1qown")
        reservationData.value = PrivatePaykitReservationData(
            contactAssignmentHistory = mapOf(
                CONTACT_KEY to listOf(shared, own),
                OTHER_CONTACT_KEY to listOf(shared),
            ),
        )

        assertNull(sut.contact(forAddresses = listOf(PRIVATE_ADDRESS)))
        assertEquals(CONTACT_KEY, sut.contact(forAddresses = listOf("bcrt1qown")))
        assertTrue(sut.isUnavailableForReusableReceive(PRIVATE_ADDRESS))
    }

    @Test
    fun `the addresses 3_2_1 gave contacts are still theirs`() = test {
        val stored = """
            {"version":1,"reservedReceiveIndexesByAddressType":{"nativeSegwit":[1,2]},
            "contactAssignments":{"$CONTACT_KEY":{"addressType":"nativeSegwit","receiveIndex":2,"address":"bcrt1qnew"}},
            "contactAssignmentHistory":{"$CONTACT_KEY":[
            {"addressType":"nativeSegwit","receiveIndex":1,"address":"$PRIVATE_ADDRESS"},
            {"addressType":"nativeSegwit","receiveIndex":2,"address":"bcrt1qnew"}]},
            "publicAssignments":{},"quarantinedPublicAddresses":[],
            "restoredReservedReceiveIndexCeilingsByAddressType":{}}
        """.trimIndent()
        reservationData.value = PrivatePaykitReservationSerializer.readFrom(stored.byteInputStream())

        assertEquals(CONTACT_KEY, sut.contact(forAddresses = listOf(PRIVATE_ADDRESS)))
        assertEquals(CONTACT_KEY, sut.contact(forAddresses = listOf("bcrt1qnew")))
        assertTrue(sut.isUnavailableForReusableReceive("bcrt1qnew"))
    }

    @Test
    fun `an address known only by its index is worked out once the node can`() = test {
        reservationData.value = PrivatePaykitReservationData(
            contactAssignmentHistory = mapOf(CONTACT_KEY to listOf(PaykitGivenAddress("nativeSegwit", 1))),
        )
        whenever(lightningRepo.addressInfoForType(AddressType.P2WPKH, 1)).thenReturn(
            Result.failure(IllegalStateException("unavailable")),
            Result.success(AddressDerivationInfo(address = PRIVATE_ADDRESS, index = 1)),
        )

        assertNull(sut.contact(forAddresses = listOf(PRIVATE_ADDRESS)))
        val version = sut.attributionVersion
        assertEquals(CONTACT_KEY, sut.contact(forAddresses = listOf(PRIVATE_ADDRESS)))
        assertTrue(sut.attributionVersion > version)
        verify(lightningRepo, times(2)).addressInfoForType(AddressType.P2WPKH, 1)
    }

    @Test
    fun `a wipe while an address is worked out keeps it out of the next wallet`() = test {
        val given = listOf(PaykitGivenAddress("nativeSegwit", 1))
        reservationData.value = PrivatePaykitReservationData(contactAssignmentHistory = mapOf(CONTACT_KEY to given))
        whenever(reservationStore.reset()).thenAnswer { reservationData.value = PrivatePaykitReservationData() }
        var restoredVersion = 0L
        whenever(lightningRepo.addressInfoForType(AddressType.P2WPKH, 1)).doSuspendableAnswer {
            sut.clear()
            sut.restoreBackup(null, givenAddresses = mapOf(OTHER_CONTACT_KEY to given)).getOrThrow()
            restoredVersion = sut.backupStateVersion.value
            Result.success(AddressDerivationInfo(address = PRIVATE_ADDRESS, index = 1))
        }

        assertNull(sut.contact(forAddresses = listOf(PRIVATE_ADDRESS)))

        assertEquals(mapOf(OTHER_CONTACT_KEY to given), sut.givenAddressesSnapshot())
        assertEquals(restoredVersion, sut.backupStateVersion.value, "Nothing to back up")
    }

    @Test
    fun `thousands of given addresses are compared without working any out`() = test {
        val given = List(2_000) { PaykitGivenAddress("nativeSegwit", it, "bcrt1q$it") }
        reservationData.value = PrivatePaykitReservationData(
            reservedReceiveIndexesByAddressType = mapOf("nativeSegwit" to given.map { it.receiveIndex }.toSet()),
            contactAssignmentHistory = given.groupBy { "contact-${it.receiveIndex % 50}" },
        )

        assertTrue(sut.isUnavailableForReusableReceive("bcrt1q1999"))
        assertFalse(sut.isUnavailableForReusableReceive(PRIVATE_ADDRESS))
        assertEquals("contact-49", sut.contact(forAddresses = listOf("bcrt1q1999")))
        verify(lightningRepo, never()).addressInfoForType(any(), any())
        verify(lightningRepo, never()).addressInfosForType(any(), any(), any(), any())
    }

    @Test
    fun `newContactAddresses and startSending batch a wave into one store write and one reveal each`() = test {
        stubDerivation()
        val contacts = List(24) { i ->
            val bytes = ByteArray(32)
            bytes[0] = (i + 1).toByte()
            bytes[31] = 0x5a
            checkNotNull(PubkyPublicKeyFormat.fromBytes(bytes))
        }
        // Seed one prior reservation so prepareReusableReceive exercises revealReceiveAddresses.
        sut.newContactAddress(CONTACT_KEY, isForList = true).getOrThrow()
        var storeWrites = 0
        whenever { reservationStore.update(any()) }.thenAnswer {
            storeWrites++
            val transform = it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0)
            reservationData.value = transform(reservationData.value)
        }
        var reveals = 0
        whenever(lightningRepo.revealReceiveAddresses(any(), any())).doSuspendableAnswer {
            reveals++
            Result.success(Unit)
        }

        val results = sut.newContactAddresses(contacts, isForList = true)

        assertEquals(24, results.size)
        assertTrue(results.values.all { it.isSuccess })
        assertEquals(1, storeWrites, "One DataStore write for all 24 reservations")
        assertEquals(1, reveals, "One LDK reveal for the whole batch")
        val allocated = results.mapValues { it.value.getOrThrow() }
        assertEquals(24, allocated.values.toSet().size)
        assertTrue(allocated.values.all { it in reservationData.value.unsentAddresses })
        assertTrue(allocated.values.all { it in reservationData.value.uncheckedAddresses })

        sut.confirmUnpaid(allocated.values)
        assertEquals(2, storeWrites)

        val sending = sut.startSending(allocated.mapValues { (_, addr) -> addr to true })
        assertEquals(contacts.toSet(), sending)
        assertEquals(3, storeWrites, "One DataStore write for batch startSending")
        assertTrue(allocated.values.none { it in reservationData.value.unsentAddresses })
    }

    @Test
    fun `newContactAddresses persists earlier addresses before mid-batch failure and stops deriving`() = test {
        var calls = 0
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).doSuspendableAnswer {
            when (++calls) {
                1 -> Result.success(AddressDerivationInfo("bcrt1q0", 0))
                2 -> Result.success(AddressDerivationInfo("bcrt1q1", 1))
                else -> Result.failure(IOException("node offline"))
            }
        }
        val third = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        val fourth = "pubky6rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"

        val results = sut.newContactAddresses(listOf(CONTACT_KEY, OTHER_CONTACT_KEY, third, fourth), isForList = true)

        assertEquals(3, calls)
        assertEquals("bcrt1q0", results[CONTACT_KEY]?.getOrThrow())
        assertEquals("bcrt1q1", results[OTHER_CONTACT_KEY]?.getOrThrow())
        assertTrue(results[third]?.isFailure == true)
        assertNull(results[fourth])
        assertEquals(setOf(0, 1), reservationData.value.reservedReceiveIndexesByAddressType["nativeSegwit"])
        assertEquals(setOf("bcrt1q0", "bcrt1q1"), reservationData.value.unsentAddresses)
    }

    @Test
    fun `newContactAddresses returns failure and no unpersisted addresses when wiped before persist`() = test {
        whenever(reservationStore.reset()).thenAnswer { reservationData.value = PrivatePaykitReservationData() }
        var calls = 0
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).doSuspendableAnswer {
            if (++calls == 2) sut.clear()
            Result.success(AddressDerivationInfo("bcrt1q$calls", calls))
        }

        val results = sut.newContactAddresses(listOf(CONTACT_KEY, OTHER_CONTACT_KEY), isForList = true)

        assertTrue(results.values.all { it.isFailure })
        assertTrue(reservationData.value.reservedReceiveIndexesByAddressType.isEmpty())
        assertTrue(reservationData.value.unsentAddresses.isEmpty())
    }

    @Test
    fun `newContactAddresses returns no address when the save fails and never offers those again`() = test {
        stubDerivation()
        var isDiskFull = true
        whenever { reservationStore.update(any()) }.thenAnswer {
            if (isDiskFull) throw IOException("disk full")
            val transform = it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0)
            reservationData.value = transform(reservationData.value)
        }

        val failed = sut.newContactAddresses(listOf(CONTACT_KEY, OTHER_CONTACT_KEY), isForList = true)

        assertTrue(failed.isNotEmpty() && failed.values.all { it.isFailure })
        assertTrue(reservationData.value.contactAssignmentHistory.isEmpty())
        isDiskFull = false

        val given = sut.newContactAddresses(listOf(CONTACT_KEY, OTHER_CONTACT_KEY), isForList = true)

        assertEquals(listOf("bcrt1q2", "bcrt1q3"), given.values.map { it.getOrThrow() })
        assertEquals(setOf("bcrt1q2", "bcrt1q3"), reservationData.value.unsentAddresses)
    }

    @Test
    fun `newContactAddresses saves the addresses made before it is cancelled, but none of a wiped wallet`() = test {
        whenever(reservationStore.reset()).thenAnswer { reservationData.value = PrivatePaykitReservationData() }
        for (isWiped in listOf(false, true)) {
            val isLastAsked = CompletableDeferred<Unit>()
            var index = -1
            whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).doSuspendableAnswer {
                if (++index == 1) {
                    isLastAsked.complete(Unit)
                    awaitCancellation()
                }
                Result.success(AddressDerivationInfo("bcrt1q$index", index))
            }
            val batch = async { sut.newContactAddresses(listOf(CONTACT_KEY, OTHER_CONTACT_KEY), isForList = true) }
            isLastAsked.await()

            if (isWiped) withTimeout(1.seconds) { sut.clear() }
            batch.cancelAndJoin()

            val expected = if (isWiped) emptySet() else setOf("bcrt1q0")
            assertEquals(expected, reservationData.value.unsentAddresses, "wiped: $isWiped")
            assertEquals(expected.size, reservationData.value.contactAssignmentHistory.size, "wiped: $isWiped")
            sut.clear()
        }
    }

    @Test
    fun `newContactAddresses skips quarantined and ordinary addresses inside a batch`() = test {
        cacheData.value = AppCacheData(onchainAddress = "bcrt1qordinary")
        sut.quarantinePublicAddress("bcrt1qquarantined")
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).thenReturn(
            Result.success(AddressDerivationInfo("bcrt1qordinary", 0)),
            Result.success(AddressDerivationInfo("bcrt1qgood0", 1)),
            Result.success(AddressDerivationInfo("bcrt1qquarantined", 2)),
            Result.success(AddressDerivationInfo("bcrt1qgood1", 3)),
        )
        whenever(lightningRepo.revealReceiveAddresses(any(), any())).thenReturn(Result.success(Unit))

        val results = sut.newContactAddresses(listOf(CONTACT_KEY, OTHER_CONTACT_KEY), isForList = true)

        assertEquals("bcrt1qgood0", results[CONTACT_KEY]?.getOrThrow())
        assertEquals("bcrt1qgood1", results[OTHER_CONTACT_KEY]?.getOrThrow())
        assertEquals(setOf(1, 2, 3), reservationData.value.reservedReceiveIndexesByAddressType["nativeSegwit"])
    }

    @Test
    fun `startSending batch keeps taken-elsewhere contacts out and persists valid unsent ones once`() = test {
        stubDerivation()
        val allocated = sut.newContactAddresses(listOf(CONTACT_KEY, OTHER_CONTACT_KEY), isForList = true)
        val firstAddr = allocated.getValue(CONTACT_KEY).getOrThrow()
        val secondAddr = allocated.getValue(OTHER_CONTACT_KEY).getOrThrow()
        sut.quarantinePublicAddress(firstAddr)
        var storeWrites = 0
        whenever { reservationStore.update(any()) }.thenAnswer {
            storeWrites++
            val transform = it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0)
            reservationData.value = transform(reservationData.value)
        }

        val allowed = sut.startSending(
            mapOf(
                CONTACT_KEY to (firstAddr to true),
                OTHER_CONTACT_KEY to (secondAddr to false),
            ),
        )

        assertEquals(setOf(OTHER_CONTACT_KEY), allowed)
        assertEquals(1, storeWrites)
        assertTrue(firstAddr in reservationData.value.unsentAddresses)
        assertFalse(secondAddr in reservationData.value.unsentAddresses)
    }

    @Test
    fun `newContactAddresses persists earlier valid contacts and fails cleanly on invalid key or duplicates`() = test {
        stubDerivation()
        var storeWrites = 0
        whenever { reservationStore.update(any()) }.thenAnswer {
            storeWrites++
            val transform = it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0)
            reservationData.value = transform(reservationData.value)
        }

        val dup = sut.newContactAddresses(listOf(CONTACT_KEY, CONTACT_KEY), isForList = true)
        assertEquals(1, dup.size)
        assertEquals("bcrt1q0", dup[CONTACT_KEY]?.getOrThrow())
        assertEquals(1, storeWrites)

        val mixed = sut.newContactAddresses(listOf(OTHER_CONTACT_KEY, "not-a-pubky", CONTACT_KEY), isForList = true)
        assertEquals("bcrt1q1", mixed[OTHER_CONTACT_KEY]?.getOrThrow())
        assertTrue(mixed["not-a-pubky"]?.isFailure == true)
        assertNull(mixed[CONTACT_KEY])
        assertEquals(2, storeWrites)
        assertEquals(setOf("bcrt1q0", "bcrt1q1"), reservationData.value.unsentAddresses)
    }

    @Test
    fun `newContactAddresses stops when shouldContinue turns false and persists earlier contacts`() =
        test {
            var keepGoing = true
            var calls = 0
            whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).doSuspendableAnswer {
                when (++calls) {
                    1 -> {
                        keepGoing = false
                        Result.success(AddressDerivationInfo("bcrt1q0", 0))
                    }
                    else -> error("Must not derive later contacts after shouldContinue turns false")
                }
            }
            val third = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"

            val results = sut.newContactAddresses(
                contacts = listOf(CONTACT_KEY, OTHER_CONTACT_KEY, third),
                isForList = true,
                shouldContinue = { keepGoing },
            )

            assertEquals(1, calls)
            assertEquals(setOf(CONTACT_KEY), results.keys)
            assertEquals("bcrt1q0", results[CONTACT_KEY]?.getOrThrow())
            assertEquals(setOf(0), reservationData.value.reservedReceiveIndexesByAddressType["nativeSegwit"])
            assertEquals(setOf("bcrt1q0"), reservationData.value.unsentAddresses)
        }
}
