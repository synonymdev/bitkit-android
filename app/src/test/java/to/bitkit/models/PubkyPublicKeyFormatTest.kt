package to.bitkit.models

import to.bitkit.ext.fromHex
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PubkyPublicKeyFormatTest {

    @Test
    fun `bounded trims lowercases and caps input`() {
        val overlongInput =
            "  PUBKY3RSDUHCXPW74SNWYCT86M38C63J3PQ8X4YCQIKXG64ROIK8YW5XGextra  "

        val bounded = PubkyPublicKeyFormat.bounded(overlongInput)

        assertEquals(PubkyPublicKeyFormat.maximumInputLength, bounded.length)
        assertEquals("pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg", bounded)
    }

    @Test
    fun `normalized accepts prefixed and unprefixed keys`() {
        val rawKey = "3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        val prefixedKey = "pubky$rawKey"

        assertEquals(prefixedKey, PubkyPublicKeyFormat.normalized(rawKey))
        assertEquals(prefixedKey, PubkyPublicKeyFormat.normalized(prefixedKey))
    }

    @Test
    fun `normalized rejects invalid keys`() {
        assertNull(PubkyPublicKeyFormat.normalized("pubkyshort"))
        assertNull(
            PubkyPublicKeyFormat.normalized(
                "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5x0",
            ),
        )
    }

    @Test
    fun `a key followed by more text is no key`() {
        val key = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"

        assertNull(PubkyPublicKeyFormat.normalized("${key}x"))
        assertNull(PubkyPublicKeyFormat.canonicalized("${key}x"))
        assertEquals(key, PubkyPublicKeyFormat.normalized("  $key  "))
    }

    @Test
    fun `a prefixed key cut to the length of a bare one is not read as another key`() {
        val cut = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg".dropLast(5)

        assertEquals(52, cut.length)
        assertNull(PubkyPublicKeyFormat.normalized(cut))
        assertNull(PubkyPublicKeyFormat.canonicalized(cut.uppercase()))
        assertFalse(PubkyPublicKeyFormat.matches(PubkyPublicKeyFormat.canonicalized(cut), cut))
    }

    @Test
    fun `a stored bare key that starts with the letters of the prefix is read whole`() {
        val bare = "pubky" + "b".repeat(46) + "y"
        val prefixed = "pubky$bare"

        assertEquals(prefixed, PubkyPublicKeyFormat.normalizedStored(bare))
        assertEquals(prefixed, PubkyPublicKeyFormat.normalizedStored(prefixed))
        assertEquals(prefixed, PubkyPublicKeyFormat.canonicalizedStored(bare))
        assertEquals(bare, PubkyPublicKeyFormat.bare(bare))
        assertEquals(bare, PubkyPublicKeyFormat.bare(prefixed))
        assertTrue(PubkyPublicKeyFormat.matches(bare, bare))
        assertTrue(PubkyPublicKeyFormat.matches(bare, prefixed))
        assertContentEquals(PubkyPublicKeyFormat.toBytes(prefixed), assertNotNull(PubkyPublicKeyFormat.toBytes(bare)))
        assertEquals(PubkyPublicKeyFormat.display(prefixed), PubkyPublicKeyFormat.display(bare))
        assertNull(PubkyPublicKeyFormat.normalizedStored("${prefixed}y"))
        assertNull(PubkyPublicKeyFormat.normalizedStored("pubkyshort"))
    }

    @Test
    fun `a key that starts with the letters of the prefix is accepted with the prefix`() {
        val prefixedKey = "pubkypubky" + "y".repeat(47)

        assertEquals(prefixedKey, PubkyPublicKeyFormat.normalized(prefixedKey))
    }

    @Test
    fun `canonicalized clears final padding bits`() {
        val nonCanonicalKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        val canonicalKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"

        assertEquals(canonicalKey, PubkyPublicKeyFormat.canonicalized(nonCanonicalKey))
        assertEquals(canonicalKey, PubkyPublicKeyFormat.canonicalized(canonicalKey))
    }

    @Test
    fun `redacted shortens normalized pubky keys`() {
        val rawKey = "3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"

        assertEquals("pubky3r…k8yw5xg", PubkyPublicKeyFormat.redacted(rawKey))
    }

    @Test
    fun `display normalizes and shortens a prefixed key`() {
        val key = "  PUBKY3RSDUHCXPW74SNWYCT86M38C63J3PQ8X4YCQIKXG64ROIK8YW5X  "

        assertEquals("3rsd...yw5x", PubkyPublicKeyFormat.display(key))
    }

    @Test
    fun `display leaves a short raw key unchanged`() {
        assertEquals("short", PubkyPublicKeyFormat.display("pubkyshort"))
    }

    @Test
    fun `matches compares equivalent pubky representations`() {
        val rawKey = "3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        val prefixedKey = "pubky$rawKey"

        assertTrue(PubkyPublicKeyFormat.matches(rawKey, prefixedKey))
        assertFalse(PubkyPublicKeyFormat.matches(prefixedKey, "pubkyinvalid"))
    }

    @Test
    fun `key bytes convert to and from z-base-32 most significant bit first`() {
        val zeros = ByteArray(32)
        val ones = ByteArray(32) { -1 }

        assertEquals("pubky" + "y".repeat(52), PubkyPublicKeyFormat.fromBytes(zeros))
        assertEquals("pubky" + "9".repeat(51) + "o", PubkyPublicKeyFormat.fromBytes(ones))
        val bytes = ByteArray(32) { (it * 37 + 11).toByte() }
        val key = checkNotNull(PubkyPublicKeyFormat.fromBytes(bytes))
        assertContentEquals(bytes, PubkyPublicKeyFormat.toBytes(key))
        assertContentEquals(bytes, PubkyPublicKeyFormat.toBytes(key.removePrefix("pubky").uppercase()))
    }

    @Test
    fun `key bytes reject other lengths and invalid keys`() {
        assertNull(PubkyPublicKeyFormat.fromBytes(ByteArray(31)))
        assertNull(PubkyPublicKeyFormat.toBytes("pubkyshort"))
    }

    @Test
    fun `the id of an app is written as paykit writes it`() {
        assertEquals(
            "1ui67gx683i4nh5hmgbywkrkgc",
            PubkyPublicKeyFormat.zBase32("94ebee99fe3e6ba1737c59820a288a33".fromHex()),
        )
    }
}
