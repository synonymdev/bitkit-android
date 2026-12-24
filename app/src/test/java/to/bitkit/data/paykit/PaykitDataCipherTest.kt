package to.bitkit.data.paykit

import org.junit.Test
import javax.crypto.AEADBadTagException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PaykitDataCipherTest {
    companion object {
        private const val NONCE_LENGTH = 12
    }

    private val key = ByteArray(32) { it.toByte() }
    private val value = "value".encodeToByteArray()

    private val sut = PaykitDataCipher(key.copyOf())

    @Test
    fun `each seal of a value has its own nonce, and the same key opens them`() {
        val sealed = List(100) { sut.seal(value) }

        assertEquals(100, sealed.map { it.copyOf(NONCE_LENGTH).toHexString() }.distinct().size)
        val other = PaykitDataCipher(key.copyOf())
        sealed.forEach { assertContentEquals(value, other.open(it)) }
        assertContentEquals(ByteArray(0), sut.open(sut.seal(ByteArray(0))))
    }

    @Test
    fun `a value that is cut short, changed or sealed with another key does not open`() {
        val sealed = sut.seal(value)

        for (size in sealed.indices) {
            assertFailsWith<AEADBadTagException>("$size bytes") { sut.open(sealed.copyOf(size)) }
        }
        for (index in sealed.indices) {
            val changed = sealed.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            assertFailsWith<AEADBadTagException>("byte $index") { sut.open(changed) }
        }
        assertFailsWith<AEADBadTagException> { PaykitDataCipher(PaykitDataCipher.newKey()).open(sealed) }
    }

    @Test
    fun `the bytes of the key are cleared once it is taken`() {
        val bytes = key.copyOf()

        PaykitDataCipher(bytes)

        assertContentEquals(ByteArray(key.size), bytes)
    }
}
