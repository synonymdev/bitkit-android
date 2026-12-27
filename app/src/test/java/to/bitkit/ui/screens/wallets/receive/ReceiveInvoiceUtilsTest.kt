package to.bitkit.ui.screens.wallets.receive

import org.junit.Test
import to.bitkit.onchain.OnchainAddressWait
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReceiveInvoiceUtilsTest {

    @Test
    fun `only savings show what an address waits for, and offer nothing nearby meanwhile`() {
        val expected = mapOf(
            OnchainAddressWait.NONE to ReceiveInvoiceDisplayMode.QR,
            OnchainAddressWait.LOADING to ReceiveInvoiceDisplayMode.ONCHAIN_LOADING,
            OnchainAddressWait.FAILED to ReceiveInvoiceDisplayMode.ONCHAIN_ERROR,
            OnchainAddressWait.OFFLINE to ReceiveInvoiceDisplayMode.ONCHAIN_ERROR,
        )
        expected.forEach { (wait, mode) ->
            assertEquals(mode, getReceiveInvoiceDisplayMode(ReceiveTab.SAVINGS, false, false, false, wait))
            assertEquals(
                ReceiveInvoiceDisplayMode.QR,
                getReceiveInvoiceDisplayMode(ReceiveTab.AUTO, false, false, false, wait),
            )
            val request = nearbyReceiveRequest(ReceiveTab.SAVINGS, "bitcoin:", false, false, wait)
            assertEquals("bitcoin:".takeIf { wait == OnchainAddressWait.NONE }, request)
        }
    }

    @Test
    fun `auto shows the plain invoice while there is no address`() {
        val invoice = getInvoiceForTab(
            tab = ReceiveTab.AUTO,
            bip21 = "bitcoin:?lightning=lnbc1",
            bolt11 = "lnbc1",
            canShowBolt11 = true,
            onchainAddress = "",
            isWaitingForAddress = true,
        )
        assertEquals("lnbc1", invoice)
    }

    @Test
    fun `an address counts as shown only where the screen draws it`() {
        val shown = ReceiveTab.entries.filter { isOnchainAddressShown(it, hasInvoiceError = false, isUpdating = false) }
        assertEquals(setOf(ReceiveTab.SAVINGS, ReceiveTab.AUTO), shown.toSet())
        assertEquals(false, isOnchainAddressShown(ReceiveTab.AUTO, hasInvoiceError = false, isUpdating = true))
        assertEquals(false, isOnchainAddressShown(ReceiveTab.AUTO, hasInvoiceError = true, isUpdating = false))
    }

    @Test
    fun `a spark invoice shows while the node is stopped and a cached node invoice waits`() {
        assertTrue(canShowBolt11(isNodeRunning = false, canReceiveWithSpark = true, isBolt11OnSpark = true))
        assertFalse(canShowBolt11(isNodeRunning = false, canReceiveWithSpark = true, isBolt11OnSpark = false))
        assertFalse(canShowBolt11(isNodeRunning = false, canReceiveWithSpark = false, isBolt11OnSpark = true))
        assertTrue(canShowBolt11(isNodeRunning = true, canReceiveWithSpark = false, isBolt11OnSpark = false))
    }

    @Test
    fun `pending updates keep Details on the loading view`() {
        for (tab in listOf(ReceiveTab.AUTO, ReceiveTab.SPENDING)) {
            assertEquals(
                ReceiveInvoiceDisplayMode.LOADING,
                getReceiveInvoiceDisplayMode(tab, hasInvoiceError = false, isUpdating = true, showDetails = true),
            )
        }
    }

    @Test
    fun `terminal invoice failure overrides Details while retry shows loading`() {
        assertEquals(
            ReceiveInvoiceDisplayMode.ERROR,
            getReceiveInvoiceDisplayMode(
                ReceiveTab.AUTO,
                hasInvoiceError = true,
                isUpdating = false,
                showDetails = true,
            ),
        )
        assertEquals(
            ReceiveInvoiceDisplayMode.LOADING,
            getReceiveInvoiceDisplayMode(
                ReceiveTab.AUTO,
                hasInvoiceError = true,
                isUpdating = true,
                showDetails = true,
            ),
        )
    }

    @Test
    fun `pending receive updates hide previous invoices on Auto and Spending`() {
        for (tab in listOf(ReceiveTab.AUTO, ReceiveTab.SPENDING)) {
            assertEquals(
                "",
                getInvoiceForTab(
                    tab = tab,
                    bip21 = "bitcoin:address?lightning=old-invoice",
                    bolt11 = "old-invoice",
                    canShowBolt11 = true,
                    onchainAddress = "address",
                    isReceiveInvoiceUpdating = true,
                ),
            )
        }
    }

    @Test
    fun `getInvoiceForTab HARDWARE returns only the hardware address`() {
        val result = getInvoiceForTab(
            tab = ReceiveTab.HARDWARE,
            bip21 = "bitcoin:software?lightning=lnbc1software",
            bolt11 = "lnbc1software",
            canShowBolt11 = true,
            onchainAddress = "bc1qsoftware",
            hardwareAddress = "bc1qhardware",
        )

        assertEquals("bitcoin:bc1qhardware", result)
    }

    @Test
    fun `getInvoiceForTab HARDWARE applies hardware invoice details`() {
        val result = getInvoiceForTab(
            tab = ReceiveTab.HARDWARE,
            bip21 = "bitcoin:software",
            bolt11 = "",
            canShowBolt11 = true,
            onchainAddress = "bc1qsoftware",
            hardwareAddress = "bc1qhardware",
            hardwareAmountSats = 12_345uL,
            hardwareMessage = "Cold storage",
        )

        assertEquals("bitcoin:bc1qhardware?amount=0.00012345&message=Cold+storage", result)
    }

    @Test
    fun `getInvoiceForTab HARDWARE omits a zero amount`() {
        val result = getInvoiceForTab(
            tab = ReceiveTab.HARDWARE,
            bip21 = "bitcoin:bc1qsoftware",
            bolt11 = "",
            canShowBolt11 = true,
            onchainAddress = "bc1qsoftware",
            hardwareAddress = "bc1qhardware",
            hardwareAmountSats = 0uL,
        )

        assertEquals("bitcoin:bc1qhardware", result)
    }

    private val testAddress = "bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq"
    private val testBolt11 = "lnbc1500n1pn2s39xpp5wyxw0e9fvvf..."

    @Test
    fun `getInvoiceForTab SAVINGS returns BIP21 without lightning parameter`() {
        val bip21WithAmount = "bitcoin:$testAddress?amount=0.001&message=Test&lightning=$testBolt11"

        val result = getInvoiceForTab(
            tab = ReceiveTab.SAVINGS,
            bip21 = bip21WithAmount,
            bolt11 = testBolt11,
            canShowBolt11 = true,
            onchainAddress = testAddress
        )

        assertEquals("bitcoin:$testAddress?amount=0.001&message=Test", result)
    }

    @Test
    fun `getInvoiceForTab SAVINGS preserves amount when lightning is last parameter`() {
        val bip21 = "bitcoin:$testAddress?amount=0.00050000&lightning=$testBolt11"

        val result = getInvoiceForTab(
            tab = ReceiveTab.SAVINGS,
            bip21 = bip21,
            bolt11 = testBolt11,
            canShowBolt11 = true,
            onchainAddress = testAddress
        )

        assertEquals("bitcoin:$testAddress?amount=0.00050000", result)
    }

    @Test
    fun `getInvoiceForTab SAVINGS handles BIP21 without lightning parameter`() {
        val bip21WithoutLightning = "bitcoin:$testAddress?amount=0.002&message=Test"

        val result = getInvoiceForTab(
            tab = ReceiveTab.SAVINGS,
            bip21 = bip21WithoutLightning,
            bolt11 = testBolt11,
            canShowBolt11 = true,
            onchainAddress = testAddress
        )

        assertEquals("bitcoin:$testAddress?amount=0.002&message=Test", result)
    }

    @Test
    fun `getInvoiceForTab SAVINGS returns fallback address when BIP21 is empty`() {
        val result = getInvoiceForTab(
            tab = ReceiveTab.SAVINGS,
            bip21 = "",
            bolt11 = testBolt11,
            canShowBolt11 = true,
            onchainAddress = testAddress
        )

        assertEquals(testAddress, result)
    }

    @Test
    fun `getInvoiceForTab SAVINGS returns fallback when BIP21 only has lightning`() {
        val bip21OnlyLightning = "bitcoin:$testAddress?lightning=$testBolt11"

        val result = getInvoiceForTab(
            tab = ReceiveTab.SAVINGS,
            bip21 = bip21OnlyLightning,
            bolt11 = testBolt11,
            canShowBolt11 = true,
            onchainAddress = testAddress
        )

        assertEquals("bitcoin:$testAddress", result)
    }

    @Test
    fun `getInvoiceForTab AUTO returns full BIP21 when the bolt11 can be paid`() {
        val bip21 = "bitcoin:$testAddress?amount=0.001&lightning=$testBolt11"

        val result = getInvoiceForTab(
            tab = ReceiveTab.AUTO,
            bip21 = bip21,
            bolt11 = testBolt11,
            canShowBolt11 = true,
            onchainAddress = testAddress
        )

        assertEquals(bip21, result)
    }

    @Test
    fun `getInvoiceForTab AUTO returns onchain BIP21 when the bolt11 cannot be paid yet`() {
        val bip21 = "bitcoin:$testAddress?amount=0.001&lightning=$testBolt11"

        val result = getInvoiceForTab(
            tab = ReceiveTab.AUTO,
            bip21 = bip21,
            bolt11 = testBolt11,
            canShowBolt11 = false,
            onchainAddress = testAddress
        )

        assertEquals("bitcoin:$testAddress?amount=0.001", result)
    }

    @Test
    fun `getInvoiceForTab AUTO stays loading until the unified invoice is ready`() {
        val bip21WithoutLightning = "bitcoin:$testAddress?amount=0.001&message=Test"

        val result = getInvoiceForTab(
            tab = ReceiveTab.AUTO,
            bip21 = bip21WithoutLightning,
            bolt11 = testBolt11,
            canShowBolt11 = true,
            onchainAddress = testAddress
        )

        assertEquals("", result)
    }

    @Test
    fun `getInvoiceForTab AUTO returns onchain BIP21 when no lightning and the bolt11 cannot be paid yet`() {
        val bip21WithoutLightning = "bitcoin:$testAddress?amount=0.001&message=Test"

        val result = getInvoiceForTab(
            tab = ReceiveTab.AUTO,
            bip21 = bip21WithoutLightning,
            bolt11 = testBolt11,
            canShowBolt11 = false,
            onchainAddress = testAddress
        )

        assertEquals(bip21WithoutLightning, result)
    }

    @Test
    fun `getInvoiceForTab AUTO returns onchain BIP21 when lightning invoice cannot be created`() {
        val bip21 = "bitcoin:$testAddress?amount=0.001&lightning=$testBolt11"

        val result = getInvoiceForTab(
            tab = ReceiveTab.AUTO,
            bip21 = bip21,
            bolt11 = testBolt11,
            canShowBolt11 = true,
            canCreateLightningInvoice = false,
            onchainAddress = testAddress
        )

        assertEquals("bitcoin:$testAddress?amount=0.001", result)
    }

    @Test
    fun `getInvoiceForTab AUTO detects lightning when it is the first parameter`() {
        val bip21LightningFirst = "bitcoin:$testAddress?lightning=$testBolt11&amount=0.001"

        val result = getInvoiceForTab(
            tab = ReceiveTab.AUTO,
            bip21 = bip21LightningFirst,
            bolt11 = testBolt11,
            canShowBolt11 = true,
            onchainAddress = testAddress
        )

        assertEquals(bip21LightningFirst, result)
    }

    @Test
    fun `getInvoiceForTab SPENDING returns bolt11 when a lightning invoice can be created`() {
        val bip21 = "bitcoin:$testAddress?lightning=$testBolt11"

        val result = getInvoiceForTab(
            tab = ReceiveTab.SPENDING,
            bip21 = bip21,
            bolt11 = testBolt11,
            canShowBolt11 = true,
            onchainAddress = testAddress
        )

        assertEquals(testBolt11, result)
    }

    @Test
    fun `getInvoiceForTab SPENDING returns empty when lightning invoice cannot be created`() {
        val bip21 = "bitcoin:$testAddress?lightning=$testBolt11"

        val result = getInvoiceForTab(
            tab = ReceiveTab.SPENDING,
            bip21 = bip21,
            bolt11 = testBolt11,
            canShowBolt11 = true,
            canCreateLightningInvoice = false,
            onchainAddress = testAddress
        )

        assertEquals("", result)
    }

    @Test
    fun `getInvoiceForTab SPENDING returns empty when the bolt11 cannot be paid yet`() {
        val bip21 = "bitcoin:$testAddress?lightning=$testBolt11"

        val result = getInvoiceForTab(
            tab = ReceiveTab.SPENDING,
            bip21 = bip21,
            bolt11 = testBolt11,
            canShowBolt11 = false,
            onchainAddress = testAddress
        )

        assertEquals("", result)
    }

    @Test
    fun `getSavingsCopyText returns plain address when no extra params`() {
        val bip21 = "bitcoin:$testAddress?lightning=$testBolt11"
        assertEquals(testAddress, getSavingsCopyText(bip21, testAddress))
    }

    @Test
    fun `getSavingsCopyText returns plain address when bip21 has no params`() {
        val bip21 = "bitcoin:$testAddress"
        assertEquals(testAddress, getSavingsCopyText(bip21, testAddress))
    }

    @Test
    fun `getSavingsCopyText returns bip21 without lightning when amount present`() {
        val bip21 = "bitcoin:$testAddress?amount=0.001&lightning=$testBolt11"
        assertEquals("bitcoin:$testAddress?amount=0.001", getSavingsCopyText(bip21, testAddress))
    }

    @Test
    fun `getSavingsCopyText returns bip21 without lightning when message present`() {
        val bip21 = "bitcoin:$testAddress?message=Test&lightning=$testBolt11"
        assertEquals("bitcoin:$testAddress?message=Test", getSavingsCopyText(bip21, testAddress))
    }

    @Test
    fun `getSavingsCopyText returns fallback address when bip21 is empty`() {
        assertEquals(testAddress, getSavingsCopyText("", testAddress))
    }

    @Test
    fun `nearby offers only the request the QR shows`() {
        val request = "bitcoin:bcrt1qold?lightning=lnbcrt1old"
        for (tab in listOf(ReceiveTab.AUTO, ReceiveTab.SPENDING)) {
            assertEquals(request, nearbyReceiveRequest(tab, request, hasInvoiceError = false, isUpdating = false))
            assertNull(nearbyReceiveRequest(tab, request, hasInvoiceError = true, isUpdating = false))
            assertNull(nearbyReceiveRequest(tab, request, hasInvoiceError = false, isUpdating = true))
        }
        assertEquals(
            "bcrt1qold",
            nearbyReceiveRequest(ReceiveTab.SAVINGS, "bcrt1qold", hasInvoiceError = true, isUpdating = true),
        )
        assertNull(nearbyReceiveRequest(ReceiveTab.USDT, "ethereum:0xold", hasInvoiceError = false, isUpdating = false))
    }
}
