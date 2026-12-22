package to.bitkit.data.dto

import kotlinx.serialization.Serializable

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
    val buildNumber: Int,
    val minimumSupportedBuild: Int,
) {
    fun updateFor(currentBuild: Int): AppUpdate? = when {
        currentBuild <= 0 || version.isBlank() || minimumSupportedBuild !in 1..buildNumber -> null
        currentBuild < minimumSupportedBuild -> AppUpdate.REQUIRED
        currentBuild < buildNumber -> AppUpdate.OPTIONAL
        else -> null
    }
}

enum class AppUpdate { REQUIRED, OPTIONAL }
