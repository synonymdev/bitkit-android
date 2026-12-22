package to.bitkit.models

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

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

    @Test
    fun `forDisplay replaces legacy generated placeholder label with display form`() {
        val rawKey = "3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        val prefixedKey = "pubky$rawKey"
        val legacyLabel = "pubky…yw5xg"

        val fromPrefixed = PubkyProfile.forDisplay(prefixedKey, name = legacyLabel, imageUrl = null)
        val fromRaw = PubkyProfile.forDisplay(rawKey, name = legacyLabel, imageUrl = null)

        assertEquals("3rsd...w5xg", fromPrefixed.name)
        assertEquals(PubkyProfile.placeholder(prefixedKey), fromPrefixed)
        assertEquals("3rsd...w5xg", fromRaw.name)
    }

    @Test
    fun `forDisplay keeps custom labels and labels belonging to another key`() {
        val publicKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"

        assertEquals("pubky…1abcd", PubkyProfile.forDisplay(publicKey, name = "pubky…1abcd", imageUrl = null).name)
        assertEquals("pubky friend", PubkyProfile.forDisplay(publicKey, name = "pubky friend", imageUrl = null).name)
        assertEquals("pubky...yw5xg", PubkyProfile.forDisplay(publicKey, name = "pubky...yw5xg", imageUrl = null).name)
        assertEquals("PUBKY…YW5XG", PubkyProfile.forDisplay(publicKey, name = "PUBKY…YW5XG", imageUrl = null).name)
        assertEquals("pubky", PubkyProfile.forDisplay(publicKey, name = "pubky", imageUrl = null).name)
    }

    @Test
    fun `withNameFallback replaces legacy placeholder and keeps custom labels`() {
        val publicKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        val blankProfile = PubkyProfile(
            publicKey = publicKey,
            name = "",
            bio = "Bio",
            imageUrl = null,
            links = emptyList(),
            status = null,
        )
        val namedProfile = blankProfile.copy(name = "Alice")

        assertEquals("3rsd...w5xg", blankProfile.withNameFallback("pubky…yw5xg").name)
        assertEquals("3rsd...w5xg", blankProfile.withNameFallback(null).name)
        assertEquals("3rsd...w5xg", blankProfile.withNameFallback("   ").name)
        assertEquals("Bob", blankProfile.withNameFallback("Bob").name)
        assertEquals("pubky…1abcd", blankProfile.withNameFallback("pubky…1abcd").name)
        assertEquals("Alice", namedProfile.withNameFallback("pubky…yw5xg").name)
    }

    @Test
    fun `withNameFallback replaces legacy placeholder profile name while preserving tags`() {
        val publicKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        val legacyOverride = PubkyProfile(
            publicKey = publicKey,
            name = "pubky…yw5xg",
            bio = "Bio",
            imageUrl = null,
            links = emptyList(),
            tags = listOf("vip"),
            status = null,
        )
        val otherKeyOverride = legacyOverride.copy(name = "pubky…1abcd")

        val replaced = legacyOverride.withNameFallback("pubky…yw5xg")

        assertEquals("3rsd...w5xg", replaced.name)
        assertEquals(listOf("vip"), replaced.tags)
        assertEquals("Bio", replaced.bio)
        assertEquals("3rsd...w5xg", legacyOverride.withNameFallback(null).name)
        assertEquals("Bob", legacyOverride.withNameFallback("Bob").name)
        assertEquals("pubky…1abcd", otherKeyOverride.withNameFallback("pubky…yw5xg").name)
    }

    @Test
    fun `resolveDisplayName replaces legacy placeholder and blank values while keeping custom names`() {
        val publicKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"

        assertEquals("3rsd...w5xg", PubkyProfile.resolveDisplayName(publicKey, "pubky…yw5xg"))
        assertEquals("3rsd...w5xg", PubkyProfile.resolveDisplayName(publicKey, null))
        assertEquals("3rsd...w5xg", PubkyProfile.resolveDisplayName(publicKey, "   "))
        assertEquals("Alice", PubkyProfile.resolveDisplayName(publicKey, "Alice"))
        assertEquals("pubky…1abcd", PubkyProfile.resolveDisplayName(publicKey, "pubky…1abcd"))
    }

    @Test
    fun `reads Bitkit's profile copy from its paykit document`() {
        val json = """
            {"version":1,"kind":"paykit.profile","display_name":"Alice",
            "image_uri":"pubky://key/pub/paykit/files/avatar.jpg",
            "extra":{"name":"Old","bio":"Bio","links":[{"label":"Site","url":"https://example.com"}],
            "tags":["friend"]}}
        """.trimIndent()

        val profile = PubkyProfileData.fromBitkitProfileCopy(json.encodeToByteArray())

        assertEquals(
            PubkyProfileData(
                name = "Alice",
                bio = "Bio",
                image = "pubky://key/pub/paykit/files/avatar.jpg",
                links = listOf(PubkyProfileDataLink("Site", "https://example.com")),
                tags = listOf("friend"),
            ),
            profile,
        )
        assertFailsWith<BitkitProfileCopyUnsupportedError> {
            PubkyProfileData.fromBitkitProfileCopy("""{"version":1,"kind":"other"}""".encodeToByteArray())
        }
    }

    @Test
    fun `writes Bitkit's profile copy as its paykit document`() {
        val data = PubkyProfileData(
            name = "Alice",
            bio = "Bio",
            image = "pubky://key/pub/pubky.app/files/0000000000000",
            tags = listOf("friend"),
        )

        val document = data.toBitkitProfileCopy()

        val json = Json.parseToJsonElement(document.decodeToString()).jsonObject
        assertEquals(1, json.getValue("version").jsonPrimitive.int)
        assertEquals("paykit.profile", json.getValue("kind").jsonPrimitive.content)
        assertEquals("Alice", json.getValue("display_name").jsonPrimitive.content)
        assertEquals(data.image, json.getValue("image_uri").jsonPrimitive.content)
        val tags = json.getValue("extra").jsonObject.getValue("tags").jsonArray
        assertEquals(listOf("friend"), tags.map { it.jsonPrimitive.content })
        assertEquals(data, PubkyProfileData.fromBitkitProfileCopy(document))
        val blankName = Json.parseToJsonElement(data.copy(name = " ").toBitkitProfileCopy().decodeToString())
        assertNull(blankName.jsonObject["display_name"])
    }

    @Test
    fun `reads a profile copy whose fields are missing or null as empty`() {
        val json = """{"version":1,"kind":"paykit.profile","extra":{"name":null,"links":null,"tags":null}}"""

        val profile = PubkyProfileData.fromBitkitProfileCopy(json.encodeToByteArray())

        assertEquals(PubkyProfileData(name = "", bio = ""), profile)
    }

    @Test
    fun `fails to read a profile copy whose extra is not a profile`() {
        val json = """{"version":1,"kind":"paykit.profile","extra":{"tags":"friend"}}"""

        assertFailsWith<IllegalArgumentException> { PubkyProfileData.fromBitkitProfileCopy(json.encodeToByteArray()) }
    }

    @Test
    fun `toPubkyProfile converts correctly`() {
        val data = PubkyProfileData(
            name = "Satoshi",
            bio = "Bio",
            image = "pubky://img",
            links = listOf(PubkyProfileDataLink("X", "https://x.com/s")),
            tags = listOf("Founder"),
        )
        val profile = data.toPubkyProfile("pubkyabc123")

        assertEquals("pubkyabc123", profile.publicKey)
        assertEquals("Satoshi", profile.name)
        assertEquals("Bio", profile.bio)
        assertEquals("pubky://img", profile.imageUrl)
        assertEquals(1, profile.links.size)
        assertEquals("X", profile.links[0].label)
        assertEquals(listOf("Founder"), profile.tags)
        assertNull(profile.status)
    }

    @Test
    fun `PubkyProfile toProfileData converts correctly`() {
        val profile = PubkyProfile(
            publicKey = "pubkyabc",
            name = "Alice",
            bio = "Hello",
            imageUrl = "pubky://img",
            links = listOf(PubkyProfileLink("Email", "alice@example.com")),
            tags = listOf("Designer"),
            status = null,
        )
        val data = profile.toProfileData()

        assertEquals("Alice", data.name)
        assertEquals("Hello", data.bio)
        assertEquals("pubky://img", data.image)
        assertEquals(1, data.links.size)
        assertEquals("Email", data.links[0].label)
        assertEquals(listOf("Designer"), data.tags)
    }
}
