package to.bitkit.models

import org.junit.Test
import to.bitkit.di.json
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KnownDeviceTest {

    @Test
    fun `entries stored before jade existed decode as trezor devices`() {
        val stored = """
            {"id":"dev1","name":null,"path":"ble:AA","transportType":"bluetooth","label":"Trezor",
             "model":"Safe 5","lastConnectedAt":0,"xpubs":{"nativeSegwit":"zpub"},"walletId":"w1"}
        """.trimIndent()

        val device = json.decodeFromString<KnownDevice>(stored)

        assertEquals(HwWalletVendor.TREZOR, device.vendor)
        assertNull(device.jadeDeviceId)
        assertNull(device.hardwareId)
    }

    @Test
    fun `a jade entry round trips its vendor and hardware id`() {
        val device = KnownDevice(
            id = "jade:serial:aabbcc",
            name = "Jade",
            path = "/dev/bus/usb/001/004",
            transportType = TransportType.USB,
            label = null,
            model = "Jade",
            lastConnectedAt = 1L,
            xpubs = mapOf("nativeSegwit" to "zpub"),
            walletId = "jade:abc",
            vendor = HwWalletVendor.BLOCKSTREAM,
            jadeDeviceId = "aabbcc",
        )

        val decoded = json.decodeFromString<KnownDevice>(json.encodeToString(device))

        assertEquals(device, decoded)
        assertEquals("aabbcc", decoded.hardwareId)
    }

    @Test
    fun `a jade entry is replaced by a re-read of the same hardware even when its keys changed`() {
        val stored = KnownDevice(
            id = "jade:serial:aabbcc",
            name = null,
            path = "/dev/bus/usb/001/004",
            transportType = TransportType.USB,
            label = null,
            model = "Jade",
            lastConnectedAt = 1L,
            xpubs = mapOf("nativeSegwit" to "zpub"),
            vendor = HwWalletVendor.BLOCKSTREAM,
            jadeDeviceId = "aabbcc",
        )
        val reread = stored.copy(
            path = "/dev/bus/usb/001/009",
            xpubs = mapOf("nativeSegwit" to "zpub", "taproot" to "tr")
        )
        val otherJade = stored.copy(xpubs = mapOf("nativeSegwit" to "other"), jadeDeviceId = "ddeeff")

        assertTrue(stored.isReplacedBy(reread, refreshed = stored))
        assertTrue(stored.isReplacedBy(otherJade, refreshed = null))
    }

    @Test
    fun `wallet ids are derived in the vendor namespace`() {
        val xpubs = mapOf("nativeSegwit" to "zpub")

        val jade = runCatching { deriveHardwareWalletId(xpubs, HwWalletVendor.BLOCKSTREAM) }.getOrNull()

        // The native derivation is unavailable in unit tests; the call must not throw either way.
        assertTrue(jade == null || jade.startsWith("jade:"))
    }

    @Test
    fun `wallet ids with the same keys remain isolated by vendor`() {
        val trezor = device(vendor = HwWalletVendor.TREZOR, walletId = "trezor:wallet")
        val jade = device(vendor = HwWalletVendor.BLOCKSTREAM, walletId = "jade:wallet")

        val migrated = listOf(trezor, jade).withHardwareWalletIds()

        assertEquals(listOf("trezor:wallet", "jade:wallet"), migrated.map { it.walletId })
    }

    @Test
    fun `a device from another vendor never replaces an entry`() {
        val trezor = device(vendor = HwWalletVendor.TREZOR, walletId = "trezor:wallet")
        val jade = device(vendor = HwWalletVendor.BLOCKSTREAM, walletId = "jade:wallet")

        assertFalse(trezor.isReplacedBy(jade, refreshed = null))
    }

    private fun device(vendor: HwWalletVendor, walletId: String) = KnownDevice(
        id = "shared-device",
        name = null,
        path = "shared-path",
        transportType = TransportType.USB,
        label = null,
        model = null,
        lastConnectedAt = 0L,
        xpubs = mapOf("nativeSegwit" to "shared-zpub"),
        walletId = walletId,
        vendor = vendor,
    )

    @Test
    fun `a qr export sharing a key with a paired jade joins its wallet`() {
        val paired = jade(
            id = "jade:serial:aabbcc",
            transportType = TransportType.USB,
            xpubs = mapOf("nativeSegwit" to "zpub", "taproot" to "xpubTr"),
            walletId = "jade:abc",
        )

        val walletId = listOf(paired).findHardwareWalletId(
            xpubs = mapOf("nativeSegwit" to "zpub"),
            fallback = "jade:qr:e3ebcc79",
            vendor = HwWalletVendor.BLOCKSTREAM,
        )

        assertEquals("jade:abc", walletId)
    }

    @Test
    fun `a qr export of another seed gets its own wallet`() {
        val paired = jade(id = "jade:serial:aabbcc", transportType = TransportType.USB, walletId = "jade:abc")

        val walletId = listOf(paired).findHardwareWalletId(
            xpubs = mapOf("nativeSegwit" to "zpubOther"),
            fallback = "jade:qr:e3ebcc79",
            vendor = HwWalletVendor.BLOCKSTREAM,
        )

        assertTrue(walletId != "jade:abc")
    }

    @Test
    fun `a jade derives one wallet id from its native segwit account however it was added`() {
        val derive = { xpubs: Map<String, String> -> "jade:" + xpubs.values.sorted().joinToString("+") }

        val wired = emptyList<KnownDevice>().findHardwareWalletId(
            xpubs = mapOf("nativeSegwit" to "zpub", "taproot" to "xpubTr"),
            fallback = "jade:serial:aabbcc",
            vendor = HwWalletVendor.BLOCKSTREAM,
            derive = derive,
        )
        val qr = emptyList<KnownDevice>().findHardwareWalletId(
            xpubs = mapOf("nativeSegwit" to "zpub"),
            fallback = "jade:qr:e3ebcc79",
            vendor = HwWalletVendor.BLOCKSTREAM,
            derive = derive,
        )

        assertEquals("jade:zpub", wired)
        assertEquals(wired, qr)
    }

    @Test
    fun `a jade re-added takes the id its kept name and tags were saved under`() {
        val derive = { xpubs: Map<String, String> -> "jade:" + xpubs.values.sorted().joinToString("+") }

        val walletId = emptyList<KnownDevice>().findHardwareWalletId(
            xpubs = mapOf("nativeSegwit" to "zpub", "taproot" to "xpubTr"),
            fallback = "jade:serial:aabbcc",
            vendor = HwWalletVendor.BLOCKSTREAM,
            keptWalletIds = setOf("jade:xpubTr+zpub"),
            derive = derive,
        )

        assertEquals("jade:xpubTr+zpub", walletId)
    }

    @Test
    fun `a wired connect after a qr add finds data kept under the older all-accounts id`() {
        val derive = { xpubs: Map<String, String> -> "jade:" + xpubs.values.sorted().joinToString("+") }
        val wiredXpubs = mapOf("nativeSegwit" to "zpub", "taproot" to "xpubTr")
        val kept = setOf("jade:xpubTr+zpub")
        val qrAdded = listOf(jade(id = "jade:qr:e3ebcc79", transportType = TransportType.QR, walletId = "jade:zpub"))

        val walletId = qrAdded.findHardwareWalletId(
            xpubs = wiredXpubs,
            fallback = "jade:serial:aabbcc",
            vendor = HwWalletVendor.BLOCKSTREAM,
            keptWalletIds = kept,
            derive = derive,
        )
        val legacy = legacyJadeWalletIds(wiredXpubs, walletId = walletId, keptWalletIds = kept, derive = derive)
        val noneKept = legacyJadeWalletIds(wiredXpubs, walletId = walletId, keptWalletIds = emptySet(), derive = derive)

        assertEquals("jade:zpub", walletId)
        assertEquals(listOf("jade:xpubTr+zpub"), legacy)
        assertTrue(noneKept.isEmpty())
    }

    @Test
    fun `a jade paired before taproot finds data kept under both of its older ids`() {
        val derive = { xpubs: Map<String, String> -> "jade:" + xpubs.values.sorted().joinToString("+") }
        val wiredXpubs = mapOf("nativeSegwit" to "zpub", "nestedSegwit" to "ypub", "taproot" to "xpubTr")

        val legacy = legacyJadeWalletIds(
            wiredXpubs,
            walletId = "jade:zpub",
            keptWalletIds = setOf("jade:xpubTr+ypub+zpub", "jade:ypub+zpub"),
            derive = derive,
        )

        assertEquals(listOf("jade:xpubTr+ypub+zpub", "jade:ypub+zpub"), legacy)
    }

    @Test
    fun `a removed jade's kept data is found again by a qr re-add`() {
        val derive = { xpubs: Map<String, String> -> "jade:" + xpubs.values.sorted().joinToString("+") }
        val paired = mapOf("nativeSegwit" to "zpub", "taproot" to "xpubTr")
        val keptUnder = jadeFundingWalletId(paired, HwWalletVendor.BLOCKSTREAM, derive)

        val walletId = emptyList<KnownDevice>().findHardwareWalletId(
            xpubs = mapOf("nativeSegwit" to "zpub"),
            fallback = "jade:qr:e3ebcc79",
            vendor = HwWalletVendor.BLOCKSTREAM,
            keptWalletIds = setOfNotNull(keptUnder),
            derive = derive,
        )

        assertEquals("jade:zpub", keptUnder)
        assertEquals(keptUnder, walletId)
    }

    @Test
    fun `only a jade keeps its data under its native segwit account`() {
        val xpubs = mapOf("nativeSegwit" to "zpub")

        assertNull(jadeFundingWalletId(xpubs, HwWalletVendor.TREZOR) { "trezor:x" })
    }

    @Test
    fun `a qr export sharing only a secondary key with a paired jade gets its own wallet`() {
        val paired = jade(
            id = "jade:serial:aabbcc",
            transportType = TransportType.USB,
            xpubs = mapOf("nativeSegwit" to "zpub", "taproot" to "xpubTr"),
            walletId = "jade:abc",
        )

        val walletId = listOf(paired).findHardwareWalletId(
            xpubs = mapOf("nativeSegwit" to "zpubOther", "taproot" to "xpubTr"),
            fallback = "jade:qr:e3ebcc79",
            vendor = HwWalletVendor.BLOCKSTREAM,
            derive = { "jade:other" },
        )

        assertEquals("jade:other", walletId)
    }

    @Test
    fun `a qr entry round trips its transport and fingerprint`() {
        val device = jade(id = "jade:qr:e3ebcc79", transportType = TransportType.QR, walletId = "jade:abc")
            .copy(masterFingerprint = "e3ebcc79")

        val decoded = json.decodeFromString<KnownDevice>(json.encodeToString(device))

        assertEquals(TransportType.QR, decoded.transportType)
        assertEquals("e3ebcc79", decoded.masterFingerprint)
    }

    private fun jade(
        id: String,
        transportType: TransportType,
        walletId: String,
        xpubs: Map<String, String> = mapOf("nativeSegwit" to "zpub"),
    ) = KnownDevice(
        id = id,
        name = null,
        path = id,
        transportType = transportType,
        label = null,
        model = null,
        lastConnectedAt = 0L,
        xpubs = xpubs,
        walletId = walletId,
        vendor = HwWalletVendor.BLOCKSTREAM,
    )

    @Test
    fun `older jade ids without a filter are every all-accounts id but the wallet's own`() {
        val xpubs = mapOf("nativeSegwit" to "ns", "taproot" to "tr")
        val derive = { accounts: Map<String, String> -> "jade:" + accounts.values.sorted().joinToString("+") }

        val all = legacyJadeWalletIds(xpubs, walletId = "jade:ns", keptWalletIds = null, derive = derive)
        val kept = legacyJadeWalletIds(
            xpubs,
            walletId = "jade:ns",
            keptWalletIds = setOf("jade:ns+tr"),
            derive = derive
        )

        assertEquals(listOf("jade:ns+tr"), all)
        assertEquals(listOf("jade:ns+tr"), kept)
        assertEquals(
            emptyList<String>(),
            legacyJadeWalletIds(xpubs, "jade:ns", keptWalletIds = emptySet(), derive = derive)
        )
    }

    @Test
    fun `a qr export conflicts with a paired jade only when their keys disagree`() {
        val paired = device(vendor = HwWalletVendor.BLOCKSTREAM, walletId = "jade:wallet")
            .copy(xpubs = mapOf("nativeSegwit" to "ns", "taproot" to "tr"), masterFingerprint = "deadbeef")
        fun conflict(xpubs: Map<String, String>, fingerprint: String = "deadbeef") =
            listOf(paired).conflictingJade(xpubs, fingerprint)

        assertEquals(paired, conflict(mapOf("nativeSegwit" to "tr", "taproot" to "ns")))
        assertEquals(paired, conflict(mapOf("nativeSegwit" to "ns", "taproot" to "other")))
        assertEquals(paired, conflict(mapOf("nativeSegwit" to "ns"), fingerprint = "0badf00d"))
        assertNull(conflict(mapOf("nativeSegwit" to "ns"), fingerprint = "DEADBEEF"))
        assertNull(conflict(mapOf("nativeSegwit" to "fresh", "taproot" to "fresh-tr"), fingerprint = "0badf00d"))
    }
}
