package to.bitkit.repositories

import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.PaykitContactLists
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.test.BaseUnitTest
import javax.inject.Provider
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PrivatePaykitContactResolverTest : BaseUnitTest() {
    companion object {
        private const val CONTACT_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val PAYMENT_HASH = "010203"
        private const val PRIVATE_ADDRESS = "bcrt1qterdweva9vextackckt6pjy0mmuc54g87g6lsq"
    }

    private val addressReservationRepo = mock<PrivatePaykitAddressReservationRepo> {
        on { contacts(any()) } doReturn emptySet()
    }
    private val requests = mock<PaykitWalletRequests>()
    private val contactLists = mock<PaykitContactLists>()

    private lateinit var sut: PrivatePaykitContactResolver

    @Before
    fun setUp() {
        whenever(requests.receivedPaymentContacts()).thenReturn(PaykitReceivedPaymentContacts.Empty)
        sut = PrivatePaykitContactResolver(
            ioDispatcher = testDispatcher,
            addressReservationRepo = Provider { addressReservationRepo },
            requests = Provider { requests },
            contactLists = Provider { contactLists },
        )
    }

    private fun sharedContacts() = mock<PaykitReceivedPaymentContacts> {
        on { withListInvoices(any()) } doReturn mock
    }

    private suspend fun givenTo(vararg contacts: String) {
        whenever(addressReservationRepo.contacts(any())).thenAnswer {
            if (PRIVATE_ADDRESS in it.getArgument<Collection<String>>(0)) contacts.toSet() else emptySet()
        }
    }

    @Test
    fun `shared request invoice hash resolves without local invoice reservations`() = test {
        val shared = sharedContacts()
        whenever(shared.contactsForPaymentHash(PAYMENT_HASH)).thenReturn(setOf(CONTACT_KEY))
        whenever(requests.receivedPaymentContacts()).thenReturn(shared)

        assertEquals(
            PubkyPublicKeyFormat.normalized(CONTACT_KEY),
            sut.contactPublicKeyForPrivateInvoicePaymentHash(PAYMENT_HASH)
        )
    }

    @Test
    fun `a payment to a list's invoice names the contact it was made for`() = test {
        whenever(contactLists.contactsByPaymentHash()).thenReturn(mapOf("0a0b" to CONTACT_KEY))

        assertEquals(CONTACT_KEY, sut.contactPublicKeyForPrivateInvoicePaymentHash("0A0B"))
        assertNull(sut.contactPublicKeyForPrivateInvoicePaymentHash(PAYMENT_HASH))
    }

    @Test
    fun `conflicting local reservation and shared request stay unattributed`() = test {
        val shared = sharedContacts()
        whenever(shared.contactsForAddresses(listOf(PRIVATE_ADDRESS)))
            .thenReturn(setOf(PaykitReceivedPaymentContactsTest.BUYER))
        whenever(requests.receivedPaymentContacts()).thenReturn(shared)
        givenTo(CONTACT_KEY)

        assertNull(sut.contactPublicKeyForPrivateOnchainAddresses(PRIVATE_ADDRESS, listOf(PRIVATE_ADDRESS)))
    }

    @Test
    fun `requests changing while resolving discard old shared request matches`() = test {
        val shared = sharedContacts()
        whenever(shared.contactsForAddresses(listOf(PRIVATE_ADDRESS))).thenReturn(setOf(CONTACT_KEY))
        whenever(requests.receivedPaymentContacts()).thenReturn(shared)
        whenever(addressReservationRepo.contacts(any())).thenAnswer {
            whenever(requests.receivedPaymentContacts()).thenReturn(PaykitReceivedPaymentContacts.Empty)
            emptySet<String>()
        }

        assertNull(sut.contactPublicKeyForPrivateOnchainAddresses(PRIVATE_ADDRESS, listOf(PRIVATE_ADDRESS)))
    }

    @Test
    fun `an unreadable reservation cannot turn a request's match into a contact`() = test {
        val shared = sharedContacts()
        whenever(shared.contactsForAddresses(any())).thenReturn(setOf(CONTACT_KEY))
        whenever(requests.receivedPaymentContacts()).thenReturn(shared)
        whenever(addressReservationRepo.contacts(any()))
            .thenThrow(IllegalStateException("unreadable"))

        assertFailsWith<IllegalStateException> {
            sut.contactPublicKeyForPrivateOnchainAddresses(PRIVATE_ADDRESS, listOf(PRIVATE_ADDRESS))
        }
    }

    @Test
    fun `contactPublicKeyForPrivateInvoicePaymentHash ignores blank hash`() = test {
        val result = sut.contactPublicKeyForPrivateInvoicePaymentHash("")

        assertNull(result)
    }

    @Test
    fun `contactPublicKeyForPrivateOnchainAddresses resolves reserved address`() = test {
        givenTo(CONTACT_KEY)

        val result = sut.contactPublicKeyForPrivateOnchainAddresses(PRIVATE_ADDRESS, listOf(PRIVATE_ADDRESS))

        assertEquals(PubkyPublicKeyFormat.normalized(CONTACT_KEY), result)
    }

    @Test
    fun `an address given with a request or to a contact is this wallet's own`() = test {
        assertFalse(sut.isGivenAddress(PRIVATE_ADDRESS))

        whenever(requests.hasRequestAddress(PRIVATE_ADDRESS)).thenReturn(true)
        assertTrue(sut.isGivenAddress(PRIVATE_ADDRESS))

        whenever(requests.hasRequestAddress(PRIVATE_ADDRESS)).thenReturn(false)
        givenTo(CONTACT_KEY)
        assertTrue(sut.isGivenAddress(PRIVATE_ADDRESS))
    }

    @Test
    fun `an address two contacts hold names nobody, also when a request names one of them`() = test {
        val shared = sharedContacts()
        whenever(shared.contactsForAddresses(any())).thenReturn(setOf(CONTACT_KEY))
        whenever(requests.receivedPaymentContacts()).thenReturn(shared)
        givenTo(CONTACT_KEY, PaykitReceivedPaymentContactsTest.BUYER)

        assertNull(sut.contactPublicKeyForPrivateOnchainAddresses(PRIVATE_ADDRESS, listOf(PRIVATE_ADDRESS)))
        assertTrue(sut.isGivenAddress(PRIVATE_ADDRESS))
    }

    @Test
    fun `unrelated output cannot supply a contact for the receiving address`() = test {
        val outputs = listOf("wallet-address", PRIVATE_ADDRESS)
        givenTo(CONTACT_KEY)

        assertNull(sut.contactPublicKeyForPrivateOnchainAddresses("wallet-address", outputs))
        assertNull(sut.contactPublicKeyForPrivateOnchainAddresses(null, outputs))
        assertNull(sut.contactPublicKeyForPrivateOnchainAddresses(PRIVATE_ADDRESS, listOf("wallet-address")))
    }
}
