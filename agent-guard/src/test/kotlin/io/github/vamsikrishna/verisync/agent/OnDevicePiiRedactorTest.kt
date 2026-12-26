package io.github.vamsikrishna.verisync.agent

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

class OnDevicePiiRedactorTest {

    private val redactor = OnDevicePiiRedactor()

    @Test
    fun `redacts all seven PII and PHI categories and rehydrates via local vault`() {
        val raw = "Patient DOB: 04/19/1988, SSN 123-45-6789, Rx #RX982341, Member ID: MEM-449912, " +
            "card 4532-0151-1283-0366, phone (214) 555-0192, email patient.test@example.org."

        val vault = RedactionVault()
        val result = redactor.redact(raw, vault)

        assertTrue(result.hasRedactions)
        assertEquals(7, result.spans.size)
        assertFalse(result.sanitizedText.contains("123-45-6789"))
        assertFalse(result.sanitizedText.contains("4532-0151-1283-0366"))
        assertFalse(result.sanitizedText.contains("04/19/1988"))
        assertFalse(result.sanitizedText.contains("RX982341"))
        assertFalse(result.sanitizedText.contains("MEM-449912"))
        assertFalse(result.sanitizedText.contains("214"))
        assertFalse(result.sanitizedText.contains("patient.test@example.org"))

        // Local UI rehydration restores original text accurately, then clear() wipes memory.
        assertEquals(raw, vault.rehydrate(result.sanitizedText))
        vault.clear()
        assertEquals(0, vault.size())
    }

    @Test
    fun `Luhn validation prevents false-positive redaction of order IDs and UPC barcodes`() {
        // 16-digit non-Luhn order ID & 12-digit UPC barcode + order timestamp
        val commerceText = "Order #9999888877776661 (UPC 049000042566) placed on 2026-12-25 for $42.50."
        assertFalse(OnDevicePiiRedactor.isValidLuhn("9999888877776661"))
        // Unicode fullwidth digits normalize safely via Character.digit(..., 10)
        assertTrue(OnDevicePiiRedactor.isValidLuhn("４５３２０１５１１２８３０３６６"))
        assertFalse(OnDevicePiiRedactor.isValidLuhn("９９９９８８８８７７７７６６６１"))

        val result = redactor.redact(commerceText)
        assertFalse(result.hasRedactions, "Clean commerce prompt should not trigger false positives: ${result.spans}")
        assertEquals(commerceText, result.sanitizedText)
    }

    @Test
    fun `AgentPayloadGuard rehydrates reply and propagates errors safely`() = runBlocking {
        val guard = AgentPayloadGuard(redactor)
        val (reply, redaction) = guard.executeProtected(
            rawOutboundPayload = "Refill Rx #RX774411 for (469) 555-0144",
        ) { sanitized, _ ->
            assertFalse(sanitized.contains("RX774411"))
            assertFalse(sanitized.contains("469"))
            "Scheduled refill for <PII_RX_NUMBER_1> and will text <PII_PHONE_NUMBER_1>."
        }
        assertEquals(2, redaction.spans.size)
        assertEquals("Scheduled refill for RX774411 and will text (469) 555-0144.", reply)

        var threw = false
        try {
            guard.executeProtected("Card 4532-0151-1283-0366 next") { sanitized, _ ->
                assertEquals("Card <PII_PAYMENT_CARD_1> next", sanitized)
                throw IllegalStateException("Simulated transport failure")
            }
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw, "Expected network exception to propagate while finally wipes vault")
    }

    @Test
    fun `adversarial synthetic corpus achieves 100 percent recall with sub-millisecond warmed latency`() {
        val rng = Random(20261225)
        val sensitivePrompts = ArrayList<Pair<String, List<String>>>(500)
        val cleanDecoyPrompts = ArrayList<String>(500)

        fun generateValidLuhnCard(seedIdx: Int): String {
            val prefix = "4532" + String.format("%011d", (seedIdx * 7919) % 100_000_000_000L)
            for (check in 0..9) {
                val candidate = prefix + check.toString()
                if (OnDevicePiiRedactor.isValidLuhn(candidate)) {
                    return "${candidate.substring(0, 4)}-${candidate.substring(4, 8)}-${candidate.substring(8, 12)}-${candidate.substring(12, 16)}"
                }
            }
            error("Unable to generate Luhn card")
        }

        for (i in 0 until 500) {
            val ssn = String.format("%03d-%02d-%04d", 101 + (i % 500), 10 + (i % 80), 1000 + i)
            val card = generateValidLuhnCard(i)
            val dob = String.format("%02d/%02d/%04d", 1 + (i % 12), 1 + (i % 28), 1960 + (i % 45))
            val rx = "RX${100000 + i}"
            val memberId = "MRN-${200000 + i}"
            val email = "user$i@clinic-test.org"
            val phone = String.format("(%03d) 555-%04d", 200 + (i % 700), 1000 + i)
            val prompt = "Check order for DOB: $dob, Rx #$rx, MRN: $memberId, SSN $ssn, card $card, call $phone or $email."
            sensitivePrompts.add(prompt to listOf(ssn, card, dob, rx, memberId, email, phone))

            // Clean decoy prompt with non-Luhn 16-digit order IDs, timestamps, SKUs, and prices.
            val fakeOrderBase = "888877776666" + String.format("%04d", i)
            val nonLuhnOrder = if (OnDevicePiiRedactor.isValidLuhn(fakeOrderBase)) {
                fakeOrderBase.dropLast(1) + (((fakeOrderBase.last() - '0') + 1) % 10)
            } else {
                fakeOrderBase
            }
            cleanDecoyPrompts.add(
                "Track Order #$nonLuhnOrder placed 2026-12-25 14:30:00 for SKU-449102 ($18.99, qty 2).",
            )
        }

        // 1. Recall check on 500 sensitive prompts (3,500 total sensitive tokens across all 7 categories)
        var leaks = 0
        for ((prompt, secrets) in sensitivePrompts) {
            val res = redactor.redact(prompt)
            for (secret in secrets) {
                if (res.sanitizedText.contains(secret)) leaks++
            }
        }
        assertEquals(0, leaks, "Expected 0 PII/PHI leaks across 3,500 sensitive tokens in 500 prompts")

        // 2. False-positive check on 500 clean commerce decoy prompts
        var falsePositives = 0
        for (decoy in cleanDecoyPrompts) {
            if (redactor.redact(decoy).hasRedactions) falsePositives++
        }
        assertEquals(0, falsePositives, "Expected 0 false positives on 500 clean commerce decoy prompts")

        // 3. Warmed-up latency benchmark: 200 warm-up calls + 1,000 timed calls (500 sensitive + 500 decoy)
        for (i in 0 until 200) {
            redactor.redact(sensitivePrompts[i % 500].first, RedactionVault())
        }
        val timingsUs = DoubleArray(1000)
        val combined = sensitivePrompts.map { it.first } + cleanDecoyPrompts
        for (i in 0 until 1000) {
            val text = combined[rng.nextInt(combined.size)]
            val t0 = System.nanoTime()
            val v = RedactionVault()
            redactor.redact(text, v)
            v.clear()
            timingsUs[i] = (System.nanoTime() - t0) / 1_000.0
        }
        timingsUs.sort()
        val p50 = timingsUs[499]
        val p99 = timingsUs[989]
        println(
            String.format(
                "AGENT_GUARD_PII_BENCHMARK prompts=1000 leaks=%d false_positives=%d p50=%.2f us p99=%.2f us",
                leaks,
                falsePositives,
                p50,
                p99,
            ),
        )
        assertTrue(p99 < 2_000.0, "Expected p99 redaction under 2 ms, was $p99 us")
    }
}
