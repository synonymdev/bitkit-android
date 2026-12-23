package to.bitkit.data.dto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

@Serializable
data class ReleaseInfoDTO(
    val platforms: Platforms,
)

@Serializable
data class Platforms(
    val android: PlatformDetails,
)

@Serializable
data class PlatformDetails(
    val version: String,
    val buildNumber: JsonPrimitive,
    val minimumSupportedBuild: JsonPrimitive,
) {
    // The default Int serializer also accepts quoted numbers. Only numeric fields can gate startup.
    private fun JsonPrimitive.build(): Int? = if (isString) null else intOrNull

    fun updateFor(currentBuild: Int): AppUpdate? {
        val latest = buildNumber.build() ?: return null
        val minimum = minimumSupportedBuild.build() ?: return null
        return when {
            currentBuild <= 0 || version.isBlank() || minimum !in 1..latest -> null
            currentBuild < minimum -> AppUpdate.REQUIRED
            currentBuild < latest -> AppUpdate.OPTIONAL
            else -> null
        }
    }
}

enum class AppUpdate { REQUIRED, OPTIONAL }
