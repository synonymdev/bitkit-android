package to.bitkit.repositories

import org.junit.Test
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.mockito.kotlin.mock
import to.bitkit.services.paykit.PaykitSentRequest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PaykitReceivedPaymentContactsTest {
    companion object {
        /** Synthetic payer identity shared by request fixtures. */
        const val BUYER = "pubky7don8zi885feihpjsyx7t53srod6z1n4xjiyaaxucpqarm6sh85o"

        /** Second payer identity for ambiguous attribution checks. */
        const val OTHER_BUYER = "pubkya3mduedw686dysw8ndr5c1dyry5h8k6i8hzbbmx9gf9k43zq4s9o"

        /** Valid regtest receiving address used by request fixtures. */
        const val ADDRESS = "bcrt1qfn50lqawrce0evh66qrnlt8j447lwmeyqp5gmd"

        /** Distinct regtest address for unrelated-output checks. */
        const val OTHER_ADDRESS = "bcrt1qpsps9chsjnnd3veems9phzlvw42em682rsj8hh"

        /** Regtest invoice sentinel accepted by the test invoice parser. */
        const val INVOICE = "lnbcrt1example"

        /** Payment hash returned by the test invoice parser. */
        val HASH = "ab".repeat(32)
    }

    @Test
    fun `a request's address names its payer`() {
        val contacts = index(request())

        assertEquals(setOf(BUYER), contacts.contactsForAddresses(listOf(ADDRESS)))
        assertTrue(contacts.contactsForAddresses(listOf(OTHER_ADDRESS)).isEmpty())
    }

    @Test
    fun `contact snapshots compare by attribution values not record order or lifecycle`() {
        val first = index(request(), request(payer = OTHER_BUYER))
        val refreshed = index(
            request(payer = OTHER_BUYER, status = PaykitSentRequest.Status.ACCEPTED),
            request(status = PaykitSentRequest.Status.CANCELLED),
        )

        assertEquals(first, refreshed)
        assertEquals(first.hashCode(), refreshed.hashCode())
        assertEquals(PaykitReceivedPaymentContacts.Empty, index(request(address = null)))
    }

    @Test
    fun `terminal request states retain exact destination attribution`() {
        for (status in PaykitSentRequest.Status.entries) {
            assertEquals(setOf(BUYER), index(request(status = status)).contactsForAddresses(listOf(ADDRESS)))
        }
    }

    @Test
    fun `an invalid payer cannot attribute`() {
        val contacts = index(request(payer = "invalid"), request(payer = BUYER + "excess"))

        assertTrue(contacts.contactsForAddresses(listOf(ADDRESS)).isEmpty())
    }

    @Test
    fun `normalized duplicate counterparties remain unique`() {
        val contacts = index(request(), request(payer = BUYER.removePrefix("pubky")))

        assertEquals(setOf(BUYER), contacts.contactsForAddresses(listOf(ADDRESS, ADDRESS)))
    }

    @Test
    fun `same destination shared by different counterparties stays ambiguous`() {
        val contacts = index(request(), request(payer = OTHER_BUYER))

        assertEquals(setOf(BUYER, OTHER_BUYER), contacts.contactsForAddresses(listOf(ADDRESS)))
    }

    @Test
    fun `all output addresses contribute to ambiguity`() {
        val contacts = index(request(), request(payer = OTHER_BUYER, address = OTHER_ADDRESS))

        assertEquals(setOf(BUYER, OTHER_BUYER), contacts.contactsForAddresses(listOf(ADDRESS, OTHER_ADDRESS)))
    }

    @Test
    fun `a request's invoice matches the exact payment hash`() {
        val contacts = index(request(address = null, invoice = INVOICE))

        assertEquals(setOf(BUYER), contacts.contactsForPaymentHash(HASH.uppercase()))
        assertTrue(contacts.contactsForPaymentHash("cd".repeat(32)).isEmpty())
    }

    @Test
    fun `a malformed invoice cannot attribute and leaves the address`() {
        val contacts = index(request(invoice = "invalid-invoice"))

        assertTrue(contacts.contactsForPaymentHash(HASH).isEmpty())
        assertEquals(setOf(BUYER), contacts.contactsForAddresses(listOf(ADDRESS)))
    }

    @Test
    fun `same invoice hash across contacts stays ambiguous`() {
        val contacts = index(request(invoice = INVOICE), request(payer = OTHER_BUYER, invoice = INVOICE))

        assertEquals(setOf(BUYER, OTHER_BUYER), contacts.contactsForPaymentHash(HASH))
    }

    private fun index(vararg requests: PaykitSentRequest) =
        PaykitReceivedPaymentContacts.from(requests.toList()) { value ->
            require(value == INVOICE)
            mock<Bolt11Invoice> { on { paymentHash() }.thenReturn(HASH) }
        }

    private fun request(
        payer: String = BUYER,
        address: String? = ADDRESS,
        invoice: String? = null,
        status: PaykitSentRequest.Status = PaykitSentRequest.Status.REQUESTED,
    ) = PaykitSentRequest(
        id = "order",
        payer = payer,
        sats = 15_000uL,
        note = "",
        createdAtMs = 1,
        invoice = invoice,
        address = address,
        status = status,
    )
}
