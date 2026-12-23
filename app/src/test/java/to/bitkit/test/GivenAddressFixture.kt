package to.bitkit.test

import com.synonym.bitkitcore.AddressType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.PaykitGivenAddress
import to.bitkit.data.PrivatePaykitReservationData
import to.bitkit.data.PrivatePaykitReservationStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.services.AddressDerivationInfo

/**
 * A contact holds [GIVEN], the address the node would hand out next: another phone on this wallet gave it to them and
 * its backup was merged, but this node's counter is behind. The reservations are real; [saveError] fails their store.
 */
class GivenAddressFixture(
    dispatcher: CoroutineDispatcher,
    private val lightningRepo: LightningRepo,
    private val saveError: Throwable? = null,
) {
    companion object {
        const val GIVEN = "bcrt1q5"
        const val PAST_GIVEN = "bcrt1q6"
        private const val GIVEN_INDEX = 5
    }

    private var revealed = GIVEN_INDEX - 1

    val ledger = MutableStateFlow(
        PrivatePaykitReservationData(
            contactAssignmentHistory = mapOf(
                "contact" to listOf(PaykitGivenAddress("nativeSegwit", GIVEN_INDEX, GIVEN)),
            ),
            restoredReservedReceiveIndexCeilingsByAddressType = mapOf("nativeSegwit" to GIVEN_INDEX),
        ),
    )
    private val store = mock<PrivatePaykitReservationStore> {
        on { data } doReturn ledger
        on { update(any()) } doSuspendableAnswer {
            saveError?.let { error -> throw error }
            val change = it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0)
            ledger.value = change(ledger.value)
        }
    }

    val reservations = PrivatePaykitAddressReservationRepo(
        ioDispatcher = dispatcher,
        reservationStore = store,
        settingsStore = mock<SettingsStore> { on { data } doReturn flowOf(SettingsData()) },
        coreService = mock(),
        lightningRepo = lightningRepo,
        cacheStore = mock<CacheStore> { on { data } doReturn flowOf(AppCacheData()) },
        keychain = mock(),
        backupRepo = { mock() },
    )

    fun nextAddress(): AddressDerivationInfo {
        revealed++
        return AddressDerivationInfo("bcrt1q$revealed", revealed)
    }

    fun revealTo(index: Int) {
        revealed = maxOf(revealed, index)
    }

    /** Lets the mocked [lightningRepo] hand out this node's addresses. */
    fun stubLightningRepo() {
        whenever { lightningRepo.newAddress() }.doSuspendableAnswer { Result.success(nextAddress().address) }
        whenever { lightningRepo.newAddressInfoForType(AddressType.P2WPKH) }
            .doSuspendableAnswer { Result.success(nextAddress()) }
        whenever { lightningRepo.revealReceiveAddresses(any(), any()) }
            .doSuspendableAnswer { Result.success(revealTo(it.getArgument(0))) }
    }
}
