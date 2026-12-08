package to.bitkit.models

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class PubkyProfileTest {

    @Test
    fun `placeholder name omits the pubky prefix`() {
        val publicKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        val profile = PubkyProfile.placeholder(publicKey)

        assertEquals("3rsd...w5xg", profile.name)
        assertEquals(publicKey, profile.publicKey)
        assertFalse(profile.name.startsWith("pubky"))
    }

    @Test
    fun `forDisplay keeps a name and falls back without the pubky prefix`() {
        val publicKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"

        assertEquals("Alice", PubkyProfile.forDisplay(publicKey, name = "Alice", imageUrl = null).name)
        assertEquals("3rsd...w5xg", PubkyProfile.forDisplay(publicKey, name = null, imageUrl = null).name)
    }
}
