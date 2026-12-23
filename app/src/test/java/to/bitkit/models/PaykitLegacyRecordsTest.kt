package to.bitkit.models

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals

/** The stored shapes are what 3.2.1 wrote on the phone, the expected ones what it put in its wallet backup. */
class PaykitLegacyRecordsTest : BaseUnitTest() {
    private val request = """{"paymentRequestId":"r","counterparty":"c"}"""

    @Test
    fun `allowances take the shape the backup had`() {
        val stored = """
            {"statesByIdentity":{"payer":{
              "groups":[{"id":"g","counterparty":"c","allowanceIds":["a"],"createdAtMillis":1796307200250,
                "limits":{"perPaymentUsd":5,"monthlyUsd":12,"perPaymentSats":5000,"monthlySats":12000}}],
              "journal":[{"attemptId":"j","isAutomatic":true,"requestId":$request,"allowanceId":"a","amountSats":700,
                "paymentEndpointIdentifier":"btc-lightning-bolt11","stage":"SUBMITTED",
                "createdAtMillis":1796307201000}],
              "acceptingOfferIds":["c:offer"],"lastTrustedTimeMillis":1796307202000,"ledgerRevisionFloor":9,
              "autoPaidSatsByAllowance":{"c:a":700},"autoPaidRequestIds":[$request],"endedAllowanceIds":["c:ended"],
              "automaticSpends":[{"attemptId":"j","counterparty":"c","allowanceId":"a","amountSats":700,
                "admittedAtMillis":1796307201000}]}}}
        """
        val expected = """
            {"payer":{
              "groups":[{"id":"g","counterparty":"c","allowanceIds":["a"],"createdAt":"2026-12-03T14:13:20.250Z",
                "limits":{"perPaymentUsd":"5","monthlyUsd":"12","perPaymentSats":5000,"monthlySats":12000}}],
              "journal":[{"attemptId":"j","isAutomatic":true,"requestId":$request,"allowanceId":"a","amountSats":700,
                "paymentEndpointIdentifier":"btc-lightning-bolt11","stage":"submitted",
                "createdAt":"2026-12-03T14:13:21.000Z"}],
              "presentedProposalIds":[],"notifiedRequestIds":[],"unannouncedOfferIds":["c:offer"],
              "lastTrustedTime":"2026-12-03T14:13:22.000Z","ledgerRevisionFloor":9,
              "autoPaidSatsByAllowance":{"c:a":700},"autoPaidRequestIds":[$request],"endedAllowanceIds":["c:ended"],
              "automaticSpends":[{"attemptId":"j","counterparty":"c","allowanceId":"a","amountSats":700,
                "admittedAt":"2026-12-03T14:13:21.000Z"}]}}
        """

        assertEquals(parse(expected), PaykitLegacyRecords.allowances(parse(stored)).allowances)
    }

    @Test
    fun `subscriptions and proofs take the shape the backup had`() {
        val stored = """
            {"idsByIdentity":{"payer":[$request]},"subscriptionStatesByIdentity":{
              "payer":{"acceptances":[{"id":$request,"acceptedAt":"2026-12-01T00:00:00.5Z"}],
                "dismissedPaymentIds":[$request]},
              "empty":{"dismissedPaymentIds":[$request]}}}
        """
        val proofs = """
            {"proofs":[{"identity":"payer","requestId":$request,"paymentEndpointIdentifier":"btc-bitcoin-p2wpkh",
              "kind":"Onchain","paymentStarted":true,"onchainAmountSats":7,"hardwareDispatchDenied":true}]}
        """

        assertEquals(
            parse(
                """
                    {"payer":{"acceptances":[{"id":$request,"acceptedAt":"2026-12-01T00:00:00.5Z"}],
                      "presentedProposalIds":[]}}
                """
            ),
            JsonObject(PaykitLegacyRecords.subscriptions(parse(stored)).subscriptions),
        )
        assertEquals(
            listOf<JsonElement>(
                parse(
                    """
                        {"identity":"payer","requestId":$request,"paymentEndpointIdentifier":"btc-bitcoin-p2wpkh",
                          "kind":"bitcoin-onchain-txid","paymentStarted":true,"onchainAmountSats":7,
                          "onchainMatchingTransactionIdsBeforeAttempt":[]}
                    """
                )
            ),
            PaykitLegacyRecords.paymentProofs(parse(proofs)).pendingProofs,
        )
    }

    @Test
    fun `merging keeps every entry of both copies and the outcome a payment has`() {
        val ours = state(
            """
                {"groups":[{"id":"g","allowanceIds":["a1"]}],"autoPaidSatsByAllowance":{"c:a1":5,"c:a2":90},
                 "journal":[{"attemptId":"j1","stage":"sending"},{"attemptId":"j2","stage":"succeeded"}],
                 "ledgerRevisionFloor":10,"lastTrustedTime":null,"automaticSpends":[{"attemptId":"j1"}]}
            """
        )
        val theirs = state(
            """
                {"groups":[{"id":"g","allowanceIds":["a2"]}],"autoPaidSatsByAllowance":{"c:a2":100},
                 "journal":[{"attemptId":"j1","stage":"failed"},{"attemptId":"j2","stage":"unknown"},
                   {"attemptId":"j3","stage":"sent"}],
                 "ledgerRevisionFloor":9,"lastTrustedTime":"2026-12-01T00:00:00.000Z",
                 "automaticSpends":[{"attemptId":"j1"},{"attemptId":"j3"}]}
            """
        )

        val merged = ours.mergedWith(theirs)

        val expected = """
            {"groups":[{"id":"g","allowanceIds":["a2","a1"]}],"autoPaidSatsByAllowance":{"c:a1":5,"c:a2":100},
             "journal":[{"attemptId":"j3","stage":"sent"},{"attemptId":"j1","stage":"failed"},
               {"attemptId":"j2","stage":"succeeded"}],
             "ledgerRevisionFloor":10,"lastTrustedTime":"2026-12-01T00:00:00.000Z",
             "automaticSpends":[{"attemptId":"j3"},{"attemptId":"j1"}]}
        """
        assertEquals(parse(expected), merged.allowances?.jsonObject?.get("payer"))
        assertEquals(merged, merged.mergedWith(theirs), "Merging the same copy again adds nothing")
    }

    @Test
    fun `a request keeps the proof whose payment got further`() {
        fun proof(kind: String, fields: String) = parse(
            """{"identity":"payer","requestId":$request,"kind":"$kind","paymentStarted":true$fields}""",
        )
        fun lightning(fields: String) = proof("bitcoin-bolt11-preimage", fields)
        fun onchain(fields: String) = proof("bitcoin-onchain-txid", fields)
        val started = lightning(""","paymentIdentifier":"h1"""")
        val paid = lightning(""","paymentIdentifier":"h1","proofData":"p1"""")
        val verified = onchain(""","paymentIdentifier":"t1","proofData":"t1","onchainAcceptanceVerified":true""")
        val unverified = onchain(""","paymentIdentifier":"t1","proofData":"t1"""")
        val hardware = JsonObject(unverified + ("onchainWalletId" to JsonPrimitive("trezor")))
        val unstarted = JsonObject(started + ("paymentStarted" to JsonPrimitive(false)))
        val cases = listOf(
            Triple(started, paid, paid),
            Triple(paid, started, paid),
            Triple(unstarted, started, started),
            Triple(hardware, verified, verified),
            Triple(started, verified, verified),
            // Two payments of one request: the one this phone knows is paid stays.
            Triple(paid, lightning(""","paymentIdentifier":"h2","proofData":"p2""""), paid),
            Triple(paid, verified, paid),
            // This phone's own send is still under way, and it settles its proof itself.
            Triple(unverified, verified, unverified),
        )

        for ((ours, theirs, expected) in cases) {
            val merged = PaykitPaymentStateBackup(pendingProofs = listOf(ours))
                .mergedWith(PaykitPaymentStateBackup(pendingProofs = listOf(theirs)))
            assertEquals(listOf<JsonElement>(expected), merged.pendingProofs)
        }
    }

    @Test
    fun `a USDT payment keeps the attempt that got further`() {
        fun attempt(fields: String) = parse("""{"wallet":"w","quoteId":"q"$fields}""")
        val stages = listOf(
            attempt(""","paymentStarted":false,"proof":null"""),
            attempt(""","paymentStarted":true,"proof":null"""),
            attempt(""","paymentStarted":true,"proof":{"type":"t"}"""),
            attempt(""","paymentStarted":true,"proof":{"type":"t"},"proofQueued":true"""),
        )
        fun state(attempt: JsonObject) = PaykitPaymentStateBackup(
            usdt = JsonObject(mapOf("attempts" to JsonArray(listOf(attempt)), "receipts" to JsonArray(emptyList()))),
        )

        for ((earlier, later) in stages.zipWithNext()) {
            assertEquals(state(later), state(earlier).mergedWith(state(later)))
            assertEquals(state(later), state(later).mergedWith(state(earlier)))
        }
    }

    @Test
    fun `a null field is the same entry as a missing one and null holds nothing`() {
        val withNull = """{"paymentRequestId":"r","counterparty":"c","billingPeriodStartsAt":null}"""
        val ours = PaykitPaymentStateBackup(
            acceptedOneTimeRequests = parse("""{"payer":[$request]}"""),
            sentReceipts = JsonNull,
        )
        val theirs = PaykitPaymentStateBackup(
            acceptedOneTimeRequests = parse("""{"payer":[$withNull],"other":[$request]}"""),
            sentReceipts = parse("""{"payer":["m"]}"""),
        )

        val merged = ours.mergedWith(theirs)

        assertEquals(parse("""{"payer":[$request],"other":[$request]}"""), merged.acceptedOneTimeRequests)
        assertEquals(parse("""{"payer":["m"]}"""), merged.sentReceipts)
        assertEquals(JsonArray(emptyList()), JsonArray(merged.pendingProofs))
    }

    private fun state(allowance: String) = PaykitPaymentStateBackup(allowances = parse("""{"payer":$allowance}"""))

    private fun parse(value: String) = Json.parseToJsonElement(value).jsonObject
}
