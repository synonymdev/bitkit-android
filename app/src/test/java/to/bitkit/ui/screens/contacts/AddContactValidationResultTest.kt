package to.bitkit.ui.screens.contacts

import org.junit.Test
import to.bitkit.models.PubkyContactLink
import to.bitkit.models.PubkyProfile
import kotlin.test.assertEquals

class AddContactValidationResultTest {
    private companion object {
        const val VALID_PUBLIC_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"

        // The same key with unused bits set in its last symbol.
        const val NON_CANONICAL_PUBLIC_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
    }

    @Test
    fun `resolveAddContactValidation returns empty for blank input`() {
        assertEquals(
            AddContactValidationResult.Empty,
            resolveAddContactValidation(input = "   ", ownPublicKey = null),
        )
    }

    @Test
    fun `resolveAddContactValidation returns invalid key for bad input`() {
        assertEquals(
            AddContactValidationResult.InvalidKey,
            resolveAddContactValidation(input = "pubkyinvalid", ownPublicKey = null),
        )
    }

    @Test
    fun `resolveAddContactValidation refuses 52 characters that start with the prefix`() {
        val input = "pubky" + "b".repeat(46) + "y"

        for (ownPublicKey in listOf(null, "pubky$input")) {
            assertEquals(
                AddContactValidationResult.InvalidKey,
                resolveAddContactValidation(input = input, ownPublicKey = ownPublicKey),
            )
        }
    }

    @Test
    fun `a key with extra text in the key field is invalid and one with whitespace around it is valid`() {
        val keys = listOf(VALID_PUBLIC_KEY, VALID_PUBLIC_KEY.removePrefix("pubky"))

        for (key in keys) {
            for (extra in listOf("extra", " extra", "\nextra", "          extra")) {
                assertEquals(
                    AddContactValidationResult.InvalidKey,
                    resolveAddContactValidation(PubkyContactLink.boundedKeyOrLink(key + extra), ownPublicKey = null),
                    "$key$extra",
                )
            }
            for (whitespace in listOf(" ", "\n", "\r\n", "          ")) {
                assertEquals(
                    AddContactValidationResult.Valid(normalizedKey = VALID_PUBLIC_KEY),
                    resolveAddContactValidation(
                        PubkyContactLink.boundedKeyOrLink(whitespace + key + whitespace),
                        ownPublicKey = null,
                    ),
                )
            }
        }
    }

    @Test
    fun `a word typed after a shortened key and a space does not complete the key`() {
        var field = PubkyContactLink.boundedKeyOrLink(VALID_PUBLIC_KEY.take(52) + " ")
        for (character in "today") field = PubkyContactLink.boundedKeyOrLink(field + character)

        assertEquals(
            AddContactValidationResult.InvalidKey,
            resolveAddContactValidation(field, ownPublicKey = null),
        )
    }

    @Test
    fun `resolveAddContactValidation returns own key for self`() {
        assertEquals(
            AddContactValidationResult.OwnKey,
            resolveAddContactValidation(input = VALID_PUBLIC_KEY, ownPublicKey = VALID_PUBLIC_KEY),
        )
    }

    @Test
    fun `resolveAddContactValidation returns existing contact for saved contact`() {
        assertEquals(
            AddContactValidationResult.ExistingContact(normalizedKey = VALID_PUBLIC_KEY),
            resolveAddContactValidation(
                input = VALID_PUBLIC_KEY,
                ownPublicKey = null,
                contacts = listOf(PubkyProfile.placeholder(VALID_PUBLIC_KEY)),
            ),
        )
    }

    @Test
    fun `resolveAddContactValidation returns normalized key for valid input`() {
        val rawKey = VALID_PUBLIC_KEY.removePrefix("pubky")

        assertEquals(
            AddContactValidationResult.Valid(normalizedKey = VALID_PUBLIC_KEY),
            resolveAddContactValidation(input = rawKey, ownPublicKey = null),
        )
    }

    @Test
    fun `resolveAddContactValidation matches another encoding of the own key or a saved contact`() {
        assertEquals(
            AddContactValidationResult.OwnKey,
            resolveAddContactValidation(input = NON_CANONICAL_PUBLIC_KEY, ownPublicKey = VALID_PUBLIC_KEY),
        )
        assertEquals(
            AddContactValidationResult.ExistingContact(normalizedKey = VALID_PUBLIC_KEY),
            resolveAddContactValidation(
                input = NON_CANONICAL_PUBLIC_KEY,
                ownPublicKey = null,
                contacts = listOf(PubkyProfile.placeholder(VALID_PUBLIC_KEY)),
            ),
        )
        assertEquals(
            AddContactValidationResult.Valid(normalizedKey = VALID_PUBLIC_KEY),
            resolveAddContactValidation(input = NON_CANONICAL_PUBLIC_KEY, ownPublicKey = null),
        )
    }
}
