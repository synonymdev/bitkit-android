package to.bitkit.models

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import to.bitkit.ext.ellipsisMiddle
import to.bitkit.utils.AppError
import com.synonym.bitkitcore.PubkyProfile as SdkPubkyProfile

/** pubky.app profile name limits from pubky-app-specs. */
const val PROFILE_NAME_MIN_LENGTH = 3
const val PROFILE_NAME_MAX_LENGTH = 50
const val PROFILE_LINKS_MAX_COUNT = 5

/** pubky.app counts code points, not UTF-16 chars. */
fun isValidProfileName(name: String) = name.trim().let { it.codePointCount(0, it.length) } in
    PROFILE_NAME_MIN_LENGTH..PROFILE_NAME_MAX_LENGTH

fun String.takeCodePoints(max: Int) =
    if (codePointCount(0, length) <= max) this else substring(0, offsetByCodePoints(0, max))

@Immutable
data class PubkyProfileLink(val label: String, val url: String)

@Stable
data class PubkyProfile(
    val publicKey: String,
    val name: String,
    val bio: String,
    val imageUrl: String?,
    val links: List<PubkyProfileLink>,
    val tags: List<String> = emptyList(),
    val status: String?,
) {
    companion object {
        private const val LEGACY_TRUNCATED_PK_LENGTH = 11
        private const val PUBKY_PREFIX = "pubky"

        fun fromPubkyProfile(publicKey: String, sdkProfile: SdkPubkyProfile): PubkyProfile {
            return PubkyProfile(
                publicKey = publicKey,
                name = sdkProfile.name,
                bio = sdkProfile.bio ?: "",
                imageUrl = sdkProfile.image,
                links = sdkProfile.links.orEmpty().map { PubkyProfileLink(label = it.title, url = it.url) },
                tags = emptyList(),
                status = sdkProfile.status,
            )
        }

        fun placeholder(publicKey: String) = PubkyProfile(
            publicKey = publicKey,
            name = PubkyPublicKeyFormat.display(publicKey),
            bio = "",
            imageUrl = null,
            links = emptyList(),
            tags = emptyList(),
            status = null,
        )

        fun forDisplay(
            publicKey: String,
            name: String?,
            imageUrl: String?,
        ) = PubkyProfile(
            publicKey = publicKey,
            name = resolveDisplayName(publicKey, name),
            bio = "",
            imageUrl = imageUrl,
            links = emptyList(),
            tags = emptyList(),
            status = null,
        )

        fun resolveDisplayName(publicKey: String, name: String?): String =
            name?.takeUnless { it.isBlank() || isLegacyPlaceholderName(publicKey, it) }
                ?: PubkyPublicKeyFormat.display(publicKey)

        private fun isLegacyPlaceholderName(publicKey: String, name: String): Boolean {
            val prefixedKey = PubkyPublicKeyFormat.bounded(publicKey).let {
                if (it.startsWith(PUBKY_PREFIX)) it else "$PUBKY_PREFIX$it"
            }
            return prefixedKey.length > LEGACY_TRUNCATED_PK_LENGTH &&
                name == prefixedKey.ellipsisMiddle(LEGACY_TRUNCATED_PK_LENGTH)
        }
    }

    val truncatedPublicKey: String
        get() = PubkyPublicKeyFormat.display(publicKey)

    fun withNameFallback(fallbackName: String? = null): PubkyProfile =
        if (name.isBlank() || isLegacyPlaceholderName(publicKey, name)) {
            copy(name = resolveDisplayName(publicKey, fallbackName))
        } else {
            this
        }

    fun toProfileData() = PubkyProfileData(
        name = name,
        bio = bio,
        image = imageUrl,
        links = links.map { PubkyProfileDataLink(label = it.label, url = it.url) },
        tags = tags,
    )
}

/** A contact profile override as backups carry it, and the profile in Bitkit's profile copy. */
@Serializable
data class PubkyProfileDataLink(val label: String, val url: String)

@Serializable
data class PubkyProfileData(
    val name: String,
    val bio: String,
    val image: String? = null,
    val links: List<PubkyProfileDataLink> = emptyList(),
    val tags: List<String> = emptyList(),
) {
    companion object {
        /** Paykit's profile limits (`PaykitProfile::validate`), which v0.1 clients check when they read the copy. */
        private const val PAYKIT_DISPLAY_NAME_MAX_LENGTH = 128
        private const val PAYKIT_IMAGE_URI_MAX_LENGTH = 2048
        private const val BITKIT_PROFILE_COPY_VERSION = 1
        private const val BITKIT_PROFILE_COPY_KIND = "paykit.profile"

        private val copyJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

        /** Reads Bitkit's profile copy: a `paykit.profile` document whose `extra` holds Bitkit's own profile fields. */
        fun fromBitkitProfileCopy(bytes: ByteArray): PubkyProfileData {
            val document = copyJson.decodeFromString<BitkitProfileCopy>(bytes.decodeToString())
            if (document.version != BITKIT_PROFILE_COPY_VERSION || document.kind != BITKIT_PROFILE_COPY_KIND) {
                throw BitkitProfileCopyUnsupportedError()
            }
            // A field left out or null reads as empty; an `extra` that is not Bitkit's fields fails the read, so the
            // copy counts as unread and is never written back without its tags.
            val extra = document.extra?.takeUnless { it is JsonNull }
                ?.let { copyJson.decodeFromJsonElement<BitkitProfileCopyExtra>(it) }
            return PubkyProfileData(
                name = document.displayName ?: extra?.name.orEmpty(),
                bio = extra?.bio.orEmpty(),
                image = document.imageUri ?: extra?.image,
                links = extra?.links.orEmpty(),
                tags = extra?.tags.orEmpty(),
            )
        }

        private fun paykitProfileText(text: String, maxLength: Int): String? = text.takeIf {
            it.isNotBlank() && it.codePointCount(0, it.length) <= maxLength &&
                it.codePoints().noneMatch { point -> Character.getType(point) == Character.CONTROL.toInt() }
        }
    }

    /**
     * Bitkit's profile copy as Paykit v0.1 writes it, so its clients read it too: the profile in `extra`, with the
     * name and avatar Paykit's profile rules accept also in `display_name` and `image_uri`.
     */
    fun toBitkitProfileCopy(): ByteArray = copyJson.encodeToString(
        BitkitProfileCopy(
            version = BITKIT_PROFILE_COPY_VERSION,
            kind = BITKIT_PROFILE_COPY_KIND,
            displayName = paykitProfileText(name, PAYKIT_DISPLAY_NAME_MAX_LENGTH),
            imageUri = image?.let { paykitProfileText(it, PAYKIT_IMAGE_URI_MAX_LENGTH) },
            extra = copyJson.encodeToJsonElement(this),
        ),
    ).encodeToByteArray()

    fun toPubkyProfile(publicKey: String) = PubkyProfile(
        publicKey = publicKey,
        name = name,
        bio = bio,
        imageUrl = image,
        links = links.map { PubkyProfileLink(label = it.label, url = it.url) },
        tags = tags,
        status = null,
    )
}

@Serializable
private data class BitkitProfileCopy(
    val version: Int,
    val kind: String,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("image_uri") val imageUri: String? = null,
    val extra: JsonElement? = null,
)

@Serializable
private data class BitkitProfileCopyExtra(
    val name: String? = null,
    val bio: String? = null,
    val image: String? = null,
    val links: List<PubkyProfileDataLink>? = null,
    val tags: List<String>? = null,
)

class BitkitProfileCopyUnsupportedError : AppError("Unsupported Bitkit profile copy")

@Serializable
data class HomegateResponse(
    val signupCode: String,
    val homeserverPubky: String,
)
