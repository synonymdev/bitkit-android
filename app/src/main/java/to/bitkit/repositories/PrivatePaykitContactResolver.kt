package to.bitkit.repositories

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import to.bitkit.di.IoDispatcher
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.PaykitContactLists
import to.bitkit.services.paykit.PaykitMethodAttempt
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
    private val contactLists: Provider<PaykitContactLists>,
) {
    internal val reservationVersion: Long
        get() = addressReservationRepo.get().attributionVersion

    internal suspend fun receivedPaymentContacts(): PaykitReceivedPaymentContacts = withContext(ioDispatcher) {
        requests.get().receivedPaymentContacts().withListInvoices(contactLists.get().contactsByPaymentHash())
    }

    suspend fun contactPublicKeyForPrivateInvoicePaymentHash(paymentHash: String): String? {
        if (paymentHash.isBlank()) return null
        return receivedPaymentContacts().contactsForPaymentHash(paymentHash).singleOrNull()
    }

    /** See [PaykitWalletRequests.paymentsMadeAgain]. */
    suspend fun paymentsMadeAgain(): Map<String, PaykitMethodAttempt> = requests.get().paymentsMadeAgain()

    /** See [PaykitWalletRequests.hasOpenNodePayment]. */
    suspend fun hasOpenNodePayment(paymentHash: String): Boolean = requests.get().hasOpenNodePayment(paymentHash)

    /** Whether this wallet gave [address] to a contact, with a request or otherwise, so it is one of its own. */
    suspend fun isGivenAddress(address: String): Boolean = withContext(ioDispatcher) {
        addressReservationRepo.get().contacts(forAddresses = listOf(address)).isNotEmpty() ||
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
        val contact = shared.contactsHolding(listOf(receivingAddress)).singleOrNull() ?: return null
        return contact.takeIf {
            shared.contactsHolding(addresses).singleOrNull() == contact && receivedPaymentContacts() == shared
        }
    }

    private suspend fun PaykitReceivedPaymentContacts.contactsHolding(addresses: Collection<String>): Set<String> {
        val reserved = withContext(ioDispatcher) { addressReservationRepo.get().contacts(forAddresses = addresses) }
        return (reserved + contactsForAddresses(addresses))
            .mapNotNullTo(mutableSetOf(), PubkyPublicKeyFormat::normalizedStored)
    }
}
