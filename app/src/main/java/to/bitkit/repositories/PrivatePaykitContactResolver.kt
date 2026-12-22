package to.bitkit.repositories

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import to.bitkit.di.IoDispatcher
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.PaykitWalletRequests
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/** Tells which contact made a received payment, by the address or invoice that only this contact was given. */
@Singleton
class PrivatePaykitContactResolver @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val addressReservationRepo: Provider<PrivatePaykitAddressReservationRepo>,
    private val requests: Provider<PaykitWalletRequests>,
) {
    internal val reservationVersion: Long
        get() = addressReservationRepo.get().attributionVersion

    internal suspend fun receivedPaymentContacts(): PaykitReceivedPaymentContacts = withContext(ioDispatcher) {
        requests.get().receivedPaymentContacts()
    }

    suspend fun contactPublicKeyForPrivateInvoicePaymentHash(paymentHash: String): String? {
        if (paymentHash.isBlank()) return null
        return receivedPaymentContacts().contactsForPaymentHash(paymentHash).singleOrNull()
    }

    suspend fun contactPublicKeyForReservedAddress(address: String): String? = withContext(ioDispatcher) {
        addressReservationRepo.get().contactPublicKeyForReservedAddress(address)
    }

    /** Whether this wallet gave [address] to a contact, with a request or otherwise, so it is one of its own. */
    suspend fun isGivenAddress(address: String): Boolean =
        contactPublicKeyForReservedAddress(address) != null || withContext(ioDispatcher) {
            requests.get().hasRequestAddress(address)
        }

    /**
     * The contact who was given [receivingAddress], unless one of the transaction's [addresses] was given to another:
     * a transaction that pays for two contacts names neither.
     */
    suspend fun contactPublicKeyForPrivateOnchainAddresses(
        receivingAddress: String?,
        addresses: Collection<String>,
    ): String? {
        if (receivingAddress.isNullOrBlank() || receivingAddress !in addresses) return null
        val shared = receivedPaymentContacts()
        val reserved = addresses.distinct().associateWith { contactPublicKeyForReservedAddress(it) }
        val receiving = listOfNotNull(reserved[receivingAddress]) +
            shared.contactsForAddresses(listOf(receivingAddress))
        val contact = receiving.mapNotNull(PubkyPublicKeyFormat::normalized).distinct().singleOrNull() ?: return null
        val all = reserved.values.filterNotNull() + shared.contactsForAddresses(addresses)
        return contact.takeIf {
            all.mapNotNull(PubkyPublicKeyFormat::normalized).distinct().singleOrNull() == contact &&
                receivedPaymentContacts() == shared
        }
    }
}
