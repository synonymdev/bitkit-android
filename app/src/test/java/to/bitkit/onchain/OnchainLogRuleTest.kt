package to.bitkit.onchain

import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The support log is shared: no transaction id, address or account key above debug where the wallet's money passes. */
class OnchainLogRuleTest {
    private val names = Regex("\\\$\\{[^}]*}|\\\$\\w+")
    private val calls = Regex("Logger\\.(info|warn|error)\\(")
    private val identifying = Regex("tx_?id(?!s\\.size)|address|xpub|outpoint", RegexOption.IGNORE_CASE)

    // A flag
    private val peerLog = "Collected peer support summary"
    private val allowed = setOf("PreActivityMetadataRepo.kt \$searchByAddress")

    private val files = listOf(
        "data/SparkPayoutChain.kt",
        "repositories/ActivityRepo.kt",
        "repositories/LightningRepo.kt",
        "repositories/OnchainOpenPaymentsRepo.kt",
        "repositories/PaykitPaymentProofRepo.kt",
        "repositories/PreActivityMetadataRepo.kt",
        "repositories/RbfBoostRepo.kt",
        "repositories/SparkExitDriver.kt",
        "repositories/SparkExitRepo.kt",
        "repositories/SparkRepo.kt",
        "repositories/TransferRepo.kt",
        "repositories/WalletRepo.kt",
        "repositories/WatchOnlyAccountRepo.kt",
        "services/CoreService.kt",
        "services/MigrationService.kt",
        "ui/screens/transfer/SparkFundingViewModel.kt",
        "ui/screens/wallets/send/SendCoinSelectionViewModel.kt",
        "ui/screens/wallets/send/SendPendingViewModel.kt",
        "usecases/EarlierPaymentUseCase.kt",
        "viewmodels/ActivityDetailViewModel.kt",
        "viewmodels/AppViewModel.kt",
    )

    @Test
    fun `no log above debug names a transaction, an address or an account`() {
        val root = File("src/main/java/to/bitkit")
        val wallet = File(root, "onchain").listFiles { file -> file.extension == "kt" }.orEmpty().toList()
        assertTrue(wallet.isNotEmpty())

        val sources = wallet + files.map { File(root, it) }
        val found = sources.flatMap { identifyingLogs(it.name, it.readText()) }

        assertEquals(emptyList(), found)
    }

    @Test
    fun `the rule finds a name in a call over several lines and leaves debug alone`() {
        val source = """
            Logger.warn(
                "Failed (at" + tail(1) +
                    "${'$'}{outcome.txid}",
            )
            Logger.debug("Found '${'$'}txid'")
            Logger.info("Dropped '${'$'}{skippedTxids.size}'")
            Logger.info("Paid '${'$'}{it.address}'")
        """.trimIndent()

        val peer = "${'$'}{it.address}"
        assertEquals(listOf("a.kt:1 ${'$'}{outcome.txid}", "a.kt:7 $peer"), identifyingLogs("a.kt", source))
    }

    private fun identifyingLogs(file: String, source: String): List<String> = calls.findAll(source).flatMap { call ->
        val text = source.substring(call.range.last, endOfCall(source, call.range.last))
            // The host of a Lightning peer
            .let { if (peerLog in it) it.replace("${'$'}{it.address}", "") else it }
        val line = source.take(call.range.first).count { it == '\n' } + 1
        names.findAll(text).map { it.value }
            .filter { identifying.containsMatchIn(it) && "$file $it" !in allowed }
            .map { "$file:$line $it" }
    }.toList()

    /** Counts the parentheses of the code, and not those in its texts. */
    private fun endOfCall(source: String, open: Int): Int {
        val inside = ArrayDeque<Char>()
        var index = open
        while (index < source.length) {
            val char = source[index]
            if (inside.lastOrNull() == '"') {
                when {
                    char == '\\' -> index++
                    char == '"' -> inside.removeLast()
                    source.startsWith("${'$'}{", index) -> {
                        inside += '{'
                        index++
                    }
                }
            } else {
                when (char) {
                    '(', '{', '"' -> inside += char
                    ')', '}' -> inside.removeLastOrNull()
                }
                if (inside.isEmpty()) return index
            }
            index++
        }
        return source.length
    }
}
