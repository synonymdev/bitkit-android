package to.bitkit.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import androidx.datastore.dataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import to.bitkit.di.json
import to.bitkit.utils.Logger
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton

private val Context.privatePaykitReservationDataStore: DataStore<PrivatePaykitReservationData> by dataStore(
    fileName = "private_paykit_reservations.json",
    serializer = PrivatePaykitReservationSerializer,
)

/**
 * Receive addresses another person holds, which Receive must never hand out again: those given to contacts in payment
 * lists and requests, and those published as public endpoints. Which contact got which address is kept for good, so a
 * payment to it is still theirs after they were deleted or the user signed out; only a wallet wipe clears it.
 */
@Singleton
class PrivatePaykitReservationStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val store = context.privatePaykitReservationDataStore

    val data: Flow<PrivatePaykitReservationData> = store.data

    suspend fun update(transform: (PrivatePaykitReservationData) -> PrivatePaykitReservationData) {
        store.updateData(transform)
    }

    suspend fun reset() {
        store.updateData { PrivatePaykitReservationData() }
    }
}

@Serializable
data class PrivatePaykitReservationData(
    val version: Int = 1,
    val reservedReceiveIndexesByAddressType: Map<String, Set<Int>> = emptyMap(),
    /** Every address each contact got, by the contact's normalized public key. */
    val contactAssignmentHistory: Map<String, List<PaykitGivenAddress>> = emptyMap(),
    /** Those of payment lists that never started to go out, so no contact knows them yet. */
    val unsentAddresses: Set<String> = emptySet(),
    /** Those of payment lists not looked up yet or found paid before. Such a payment isn't the contact's. */
    val uncheckedAddresses: Set<String> = emptySet(),
    /** Those made for a contact's next request, which none could have gone out with yet, so no contact knows them. */
    val unsentRequestAddresses: Set<String> = emptySet(),
    val publicAssignments: Map<String, PrivatePaykitStoredAssignmentData> = emptyMap(),
    val quarantinedPublicAddresses: Set<String> = emptySet(),
    val restoredReservedReceiveIndexCeilingsByAddressType: Map<String, Int> = emptyMap(),
    /** The latest reusable receive address issued, so one at or below a ceiling raised later is not reused. */
    val lastReusableReceive: PrivatePaykitStoredAssignmentData? = null,
    @Transient internal val receiptSourceReadable: Boolean = true,
)

@Serializable
data class PrivatePaykitStoredAssignmentData(
    val addressType: String,
    val receiveIndex: Int,
    val address: String = "",
)

/** An address this wallet gave one contact, as both apps keep it. */
@Serializable
data class PaykitGivenAddress(
    val addressType: String,
    val receiveIndex: Int,
    /** Null while only its index is known, until the node has worked it out. */
    val address: String? = null,
)

/** The highest index given of each address type. */
internal fun Map<String, List<PaykitGivenAddress>>.highestIndexes(): Map<String, Int> =
    values.flatten().groupBy({ it.addressType }, { it.receiveIndex }).mapValues { (_, indexes) -> indexes.max() }

internal object PrivatePaykitReservationSerializer : Serializer<PrivatePaykitReservationData> {
    private const val TAG = "PrivatePaykitReservationSerializer"

    override val defaultValue: PrivatePaykitReservationData = PrivatePaykitReservationData()

    override suspend fun readFrom(input: InputStream): PrivatePaykitReservationData =
        runCatching {
            json.decodeFromString<PrivatePaykitReservationData>(input.readBytes().decodeToString())
        }.getOrElse {
            Logger.error("Failed to deserialize PrivatePaykitReservationData", it, context = TAG)
            defaultValue.copy(receiptSourceReadable = false)
        }

    override suspend fun writeTo(t: PrivatePaykitReservationData, output: OutputStream) {
        check(t.receiptSourceReadable) { "Cannot persist an incomplete reservation ledger" }
        output.write(json.encodeToString(t).encodeToByteArray())
    }
}
