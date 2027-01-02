package to.bitkit.data

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.lightningdevkit.ldknode.Network
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether a Spark withdrawal's payout transaction is mined, asked of the Esplora chain Spark reads. Unlike the payout
 * address's unspent outputs, the transaction's status still answers once the contact has spent the payout.
 */
@Singleton
class SparkPayoutChain @Inject constructor(
    private val client: HttpClient,
) {
    companion object {
        private const val TAG = "SparkPayoutChain"

        /** How many confirmations rule out a transaction that spends the same coins: one block can be reorganized. */
        const val RULED_OUT_CONFIRMATIONS = 6u

        private val TXID = Regex("[0-9a-fA-F]{64}")
        private val json = Json { ignoreUnknownKeys = true }

        /** The Esplora to ask on [network]: the one Spark reads there, or null where the app knows none. */
        fun esploraUrl(network: Network, regtestUrl: String? = Env.sparkRegtestEsploraUrl()): String? = when (network) {
            Network.BITCOIN -> Env.bitkitEsploraUrl
            Network.REGTEST -> regtestUrl
            else -> null
        }
    }

    /** Whether [txid] is in a block; null when this network has no Esplora to ask or the lookup failed. */
    suspend fun isMined(txid: String): Boolean? {
        val baseUrl = esploraUrl(Env.network) ?: return null
        return runSuspendCatching {
            val response = client.get("$baseUrl/tx/$txid/status")
            // Spark can list a payout before it is broadcast, and the chain then knows no such transaction yet.
            if (response.status == HttpStatusCode.NotFound) return@runSuspendCatching false
            check(response.status.isSuccess()) { "status ${response.status.value}" }
            json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("confirmed").jsonPrimitive.boolean
        }.getOrElse {
            Logger.warn("Failed to look up Spark payout transaction '$txid'", it, context = TAG)
            null
        }
    }

    /**
     * The txid of the confirmed transaction that spent output [vout] of [txid]. One other than [own] counts only with
     * [RULED_OUT_CONFIRMATIONS], as until then [own] could still confirm in its place. Null when none is known, this
     * network has no Esplora to ask or the lookup failed.
     */
    suspend fun confirmedSpender(txid: String, vout: UInt, own: String): String? {
        val baseUrl = esploraUrl(Env.network) ?: return null
        return runSuspendCatching {
            // Read before the spend and after: a reorganization between the two can drop it and add blocks, or take some
            // away. The lower one counts.
            val tipBefore = runSuspendCatching { tipHeight(baseUrl) }
            val response = client.get("$baseUrl/tx/$txid/outspend/$vout")
            if (response.status == HttpStatusCode.NotFound) return@runSuspendCatching null
            check(response.status.isSuccess()) { "status ${response.status.value}" }
            val outspend = json.parseToJsonElement(response.bodyAsText()).jsonObject
            if (!outspend.getValue("spent").jsonPrimitive.boolean) return@runSuspendCatching null
            val status = outspend.getValue("status").jsonObject
            if (!status.getValue("confirmed").jsonPrimitive.boolean) return@runSuspendCatching null
            // A caller takes another txid as proof that [own] can't go through, so a broken one is no answer.
            val spender = outspend.getValue("txid").jsonPrimitive.content
            check(TXID.matches(spender)) { "invalid txid '$spender'" }
            if (spender.equals(own, ignoreCase = true)) return@runSuspendCatching spender
            val tip = minOf(tipBefore.getOrThrow(), tipHeight(baseUrl))
            val confirmations = tip - status.getValue("block_height").jsonPrimitive.long + 1
            spender.takeIf { confirmations >= RULED_OUT_CONFIRMATIONS.toLong() }
        }.getOrElse {
            Logger.warn("Failed to look up what spent output '$vout' of '$txid'", it, context = TAG)
            null
        }
    }

    private suspend fun tipHeight(baseUrl: String): Long {
        val response = client.get("$baseUrl/blocks/tip/height")
        check(response.status.isSuccess()) { "status ${response.status.value}" }
        return response.bodyAsText().trim().toLong()
    }
}
