package to.bitkit.services

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import to.bitkit.data.dto.ReleaseInfoDTO
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.utils.AppError
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AppUpdaterService @Inject constructor(
    private val client: HttpClient,
) {

    // The shared feed also carries iOS policy, which Android never evaluates.
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun getReleaseInfo(): ReleaseInfoDTO {
        val response: HttpResponse = client.get(Env.RELEASE_URL)
        return when (response.status.isSuccess()) {
            true -> {
                val responseBody = runSuspendCatching {
                    json.decodeFromString<ReleaseInfoDTO>(response.bodyAsText())
                }.getOrElse {
                    throw AppUpdaterError.InvalidResponse(it.message.orEmpty())
                }
                responseBody
            }

            else -> throw AppUpdaterError.InvalidResponse(
                "Failed to fetch release info: ${response.status}"
            )
        }
    }
}

sealed class AppUpdaterError(message: String) : AppError(message) {
    class InvalidResponse(override val message: String) : AppUpdaterError(message)
}
