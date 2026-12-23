package to.bitkit.services.paykit

import com.synonym.paykit.SignedStatement
import org.junit.Test
import to.bitkit.ext.fromHex
import to.bitkit.ext.toHex
import to.bitkit.test.BaseUnitTest
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The values are the Paykit Server's own fixture for its USDT statement. */
class PaykitShopMessageTest : BaseUnitTest() {
    companion object {
        private const val REQUEST_HASH = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
        private const val SELLER = "d04ab232742bb4ab3a1368bd4615e4e6d0224ab71a016baf8520a332c9778737"
        private const val USDT_ADDRESS = "00112233445566778899aabbccddeeff00112233"
        private const val SIGNED_USDT = "0000001d7061796b69742d7365727665722f76312f757364742d61646472657373" +
            "00000020$REQUEST_HASH" + "00000020$SELLER" + "00000014$USDT_ADDRESS"
        private const val APPENDED_USDT = USDT_ADDRESS +
            "a4a64b95b19f486639157d77aac4a6bf2fd8c16cf7a06c1f9b569f5c8d37db29" +
            "c3538f6bce961edfa8a5037cdfb6caab100abbbc1d79c423e8930dcb1964cd01"

        /** An Ed25519 private key in PKCS #8, up to its 32-byte seed. */
        private const val PKCS8_PREFIX = "302e020100300506032b657004220420"
    }

    private val certificate = ByteArray(670) { it.toByte() }
    private val account = ByteArray(84) { 1 }
    private val signedBytes = mutableListOf<ByteArray>()

    @Test
    fun `the USDT statement has the bytes the server reads`() = test {
        val message = create(USDT_ADDRESS.fromHex())

        assertEquals(SIGNED_USDT, signedBytes[1].toHex())
        assertEquals(APPENDED_USDT, message.copyOfRange(message.size - 84, message.size).toHex())
    }

    @Test
    fun `the message is the version, the account, its signature and the certificate`() = test {
        val message = create(usdtAddress = null)

        val label = PaykitShopMessage.ACCOUNT_LABEL.encodeToByteArray()
        val signed = lengthPrefixed(label, REQUEST_HASH.fromHex(), SELLER.fromHex(), account)
        assertEquals("paykit-server/v1/watch-only-account", PaykitShopMessage.ACCOUNT_LABEL)
        assertContentEquals(signed, signedBytes.single())
        assertContentEquals(byteArrayOf(2) + account + sign(signed) + certificate, message)
    }

    @Test
    fun `two statements under different certificates make no message`() = test {
        val certificates = listOf(byteArrayOf(1), byteArrayOf(2)).iterator()

        assertFailsWith<IllegalStateException> {
            PaykitShopMessage.create(ByteArray(32), ByteArray(32), account, USDT_ADDRESS.fromHex()) { _, _ ->
                SignedStatement(ByteArray(64), certificates.next())
            }
        }
    }

    private suspend fun create(usdtAddress: ByteArray?) = PaykitShopMessage.create(
        requestHash = REQUEST_HASH.fromHex(),
        seller = SELLER.fromHex(),
        account = account,
        usdtAddress = usdtAddress,
    ) { label, fields ->
        val bytes = lengthPrefixed(label.encodeToByteArray(), *fields.toTypedArray())
        signedBytes += bytes
        SignedStatement(sign(bytes), certificate)
    }

    private fun lengthPrefixed(vararg parts: ByteArray) = parts.fold(byteArrayOf()) { bytes, part ->
        bytes + ByteBuffer.allocate(Int.SIZE_BYTES).putInt(part.size).array() + part
    }

    private fun sign(bytes: ByteArray): ByteArray {
        val key = PKCS8EncodedKeySpec((PKCS8_PREFIX + "22".repeat(32)).fromHex())
        return Signature.getInstance("Ed25519").run {
            initSign(KeyFactory.getInstance("Ed25519").generatePrivate(key))
            update(bytes)
            sign()
        }
    }
}
