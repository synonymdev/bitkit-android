package to.bitkit.services

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import to.bitkit.data.dto.AppUpdate
import to.bitkit.data.dto.PlatformDetails
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class AppUpdaterServiceTest {
    @Test
    fun `only Android builds determine the update in a shared manifest`() = runTest {
        val manifest = """
            {
              "platforms": {
                "ios": {"version":"3.3.0","buildNumber":300,"minimumSupportedBuild":300},
                "android": {"version":"3.3.1","buildNumber":201,"minimumSupportedBuild":200}
              }
            }
        """.trimIndent()
        val engine = MockEngine { respond(manifest) }
        HttpClient(engine).use { client ->
            val policy = AppUpdaterService(client).getReleaseInfo().platforms.android
            assertEquals(
                "https://github.com/synonymdev/bitkit/releases/download/updater-v2/release.json",
                engine.requestHistory.single().url.toString(),
            )
            assertEquals(AppUpdate.REQUIRED, policy.updateFor(199))
            assertEquals(AppUpdate.OPTIONAL, policy.updateFor(200))
            assertNull(policy.updateFor(201))
            assertNull(policy.updateFor(202))
        }
    }

    @Test
    fun `invalid policy does not trigger a prompt`() {
        for (minimum in listOf<Number>(-1, 0, 202, 200.5, 2147483648L)) {
            assertNull(PlatformDetails("3.3.1", JsonPrimitive(201), JsonPrimitive(minimum)).updateFor(199))
        }
        assertNull(PlatformDetails("  ", JsonPrimitive(201), JsonPrimitive(200)).updateFor(199))
        assertNull(PlatformDetails("3.3.1", JsonPrimitive(2147483648L), JsonPrimitive(200)).updateFor(199))
    }

    @Test
    fun `quoted numbers cannot require an update`() = runTest {
        for ((latest, minimum) in listOf("\"201\"" to "200", "201" to "\"200\"")) {
            val manifest = """
                {"platforms":{"android":{"version":"3.3.1","buildNumber":$latest,"minimumSupportedBuild":$minimum}}}
            """.trimIndent()
            HttpClient(MockEngine { respond(manifest) }).use { client ->
                val policy = AppUpdaterService(client).getReleaseInfo().platforms.android
                assertNull(policy.updateFor(199))
            }
        }
    }

    @Test
    fun `failed requests and missing minimum do not prevent a later check`() = runTest {
        val engine = MockEngine.create {
            addHandler { respond("unavailable", HttpStatusCode.ServiceUnavailable) }
            addHandler {
                respond("""{"platforms":{"android":{"version":"3.3.0","buildNumber":200,"critical":true}}}""")
            }
            addHandler {
                respond(
                    """{"platforms":{"android":{"version":"3.3.0","buildNumber":200,"minimumSupportedBuild":200}}}"""
                )
            }
        }
        HttpClient(engine).use { client ->
            val service = AppUpdaterService(client)
            assertFailsWith<AppUpdaterError.InvalidResponse> { service.getReleaseInfo() }
            assertFailsWith<AppUpdaterError.InvalidResponse> { service.getReleaseInfo() }
            val policy = service.getReleaseInfo().platforms.android
            assertEquals(AppUpdate.REQUIRED, policy.updateFor(199))
            assertNull(policy.updateFor(200))
        }
    }
}
