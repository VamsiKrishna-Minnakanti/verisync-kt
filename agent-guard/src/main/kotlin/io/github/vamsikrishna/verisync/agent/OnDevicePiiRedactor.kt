package io.github.vamsikrishna.verisync.agent

/**
 * Deterministic, zero-LLM on-device PII/PHI redactor designed for mobile LLM prompts,
 * OCR transcripts, and outbound agent tool payloads.
 *
 * Uses context-aware patterns for clinical identifiers (DOB, Rx, Member ID/MRN) and
 * Luhn checksum validation for payment card numbers so order IDs and UPC barcodes
 * are not mangled by false positives.
 */
public class OnDevicePiiRedactor(
    private val enabledCategories: Set<PiiCategory> = PiiCategory.entries.toSet(),
) {

    private data class CandidateMatch(
        val category: PiiCategory,
        val start: Int,
        val endExclusive: Int,
        val rawValue: String,
        val priority: Int,
    )

    /**
     * Scrubs [input] deterministically, replacing matched PII/PHI spans with typed placeholders
     * (`<PII_SSN_1>`, `<PII_PAYMENT_CARD_1>`, etc.). If [vault] is provided, original values
     * are stored locally for optional UI rehydration after the cloud call completes.
     */
    public fun redact(
        input: String,
        vault: RedactionVault? = null,
    ): RedactionResult {
        if (input.isEmpty() || enabledCategories.isEmpty()) {
            return RedactionResult(sanitizedText = input, spans = emptyList())
        }

        val candidates = ArrayList<CandidateMatch>()

        if (PiiCategory.SSN in enabledCategories) {
            for (m in SSN_REGEX.findAll(input)) {
                if (isValidSsnPrefix(m.value)) {
                    candidates.add(CandidateMatch(PiiCategory.SSN, m.range.first, m.range.last + 1, m.value, 1))
                }
            }
        }

        if (PiiCategory.PAYMENT_CARD in enabledCategories) {
            for (m in CARD_CANDIDATE_REGEX.findAll(input)) {
                val digits = m.value.filter { it.isDigit() }
                if (digits.length in 13..19 && isValidLuhn(digits)) {
                    candidates.add(
                        CandidateMatch(PiiCategory.PAYMENT_CARD, m.range.first, m.range.last + 1, m.value, 2),
                    )
                }
            }
        }

        if (PiiCategory.DATE_OF_BIRTH in enabledCategories) {
            for (m in DOB_CONTEXT_REGEX.findAll(input)) {
                val grp = m.groups[1] ?: continue
                candidates.add(
                    CandidateMatch(PiiCategory.DATE_OF_BIRTH, grp.range.first, grp.range.last + 1, grp.value, 3),
                )
            }
        }

        if (PiiCategory.RX_NUMBER in enabledCategories) {
            for (m in RX_CONTEXT_REGEX.findAll(input)) {
                val grp = m.groups[1] ?: continue
                candidates.add(
                    CandidateMatch(PiiCategory.RX_NUMBER, grp.range.first, grp.range.last + 1, grp.value, 4),
                )
            }
        }

        if (PiiCategory.MEMBER_ID in enabledCategories) {
            for (m in MEMBER_ID_CONTEXT_REGEX.findAll(input)) {
                val grp = m.groups[1] ?: continue
                candidates.add(
                    CandidateMatch(PiiCategory.MEMBER_ID, grp.range.first, grp.range.last + 1, grp.value, 5),
                )
            }
        }

        if (PiiCategory.EMAIL in enabledCategories) {
            for (m in EMAIL_REGEX.findAll(input)) {
                candidates.add(CandidateMatch(PiiCategory.EMAIL, m.range.first, m.range.last + 1, m.value, 6))
            }
        }

        if (PiiCategory.PHONE_NUMBER in enabledCategories) {
            for (m in PHONE_REGEX.findAll(input)) {
                candidates.add(CandidateMatch(PiiCategory.PHONE_NUMBER, m.range.first, m.range.last + 1, m.value, 7))
            }
        }

        if (candidates.isEmpty()) {
            return RedactionResult(sanitizedText = input, spans = emptyList())
        }

        // Resolve overlapping spans deterministically: earliest start, then longest span, then highest priority.
        candidates.sortWith(
            compareBy<CandidateMatch> { it.start }
                .thenByDescending { it.endExclusive - it.start }
                .thenBy { it.priority },
        )

        val accepted = ArrayList<CandidateMatch>(candidates.size)
        var cursor = 0
        for (c in candidates) {
            if (c.start >= cursor) {
                accepted.add(c)
                cursor = c.endExclusive
            }
        }

        val activeVault = vault ?: RedactionVault()
        val out = StringBuilder(input.length)
        val spans = ArrayList<RedactionSpan>(accepted.size)
        var lastIdx = 0

        for (match in accepted) {
            out.append(input, lastIdx, match.start)
            val token = activeVault.tokenFor(match.category, match.rawValue)
            val newStart = out.length
            out.append(token)
            spans.add(
                RedactionSpan(
                    category = match.category,
                    token = token,
                    startIndex = newStart,
                    endIndex = out.length,
                ),
            )
            lastIdx = match.endExclusive
        }
        out.append(input, lastIdx, input.length)

        return RedactionResult(
            sanitizedText = out.toString(),
            spans = spans,
        )
    }

    public companion object {
        private val SSN_REGEX = Regex("""\b\d{3}-\d{2}-\d{4}\b""")
        private val CARD_CANDIDATE_REGEX = Regex("""(?<!\d)(?:\d[ -]?){12,18}\d(?!\d)""")
        private val DOB_CONTEXT_REGEX = Regex(
            """(?i)\b(?:DOB|Date\s+of\s+Birth|Birthdate|Born)\s*[:#-]?\s*(\d{1,2}[/-]\d{1,2}[/-]\d{2,4}|\d{4}-\d{2}-\d{2})\b""",
        )
        private val RX_CONTEXT_REGEX = Regex(
            """(?i)\b(?:Rx|Prescription)\s*(?:No\.?|Number|#)?\s*[:#-]?\s*([A-Z0-9-]{6,12})\b""",
        )
        private val MEMBER_ID_CONTEXT_REGEX = Regex(
            """(?i)\b(?:Member\s*ID|Policy\s*ID|MRN)\s*[:#-]?\s*([A-Z0-9-]{6,14})\b""",
        )
        private val EMAIL_REGEX = Regex(
            """\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""",
        )
        private val PHONE_REGEX = Regex(
            """(?<!\d)(?:\+?1[-.\s]?)?(?:\(\d{3}\)|\d{3})[-.\s]\d{3}[-.\s]\d{4}(?!\d)""",
        )

        /** Rejects invalid SSA area/group/serial zeros and 666 / 9xx ranges. */
        internal fun isValidSsnPrefix(ssn: String): Boolean {
            val area = ssn.substring(0, 3).toIntOrNull() ?: return false
            val group = ssn.substring(4, 6).toIntOrNull() ?: return false
            val serial = ssn.substring(7, 11).toIntOrNull() ?: return false
            return area != 0 && area != 666 && area < 900 && group != 0 && serial != 0
        }

        /**
         * Standard Luhn mod-10 checksum validation for payment card PANs.
         * Normalizes Unicode decimal digits via [Character.digit] rather than subtracting `'0'`.
         */
        public fun isValidLuhn(digitsOnly: String): Boolean {
            if (digitsOnly.length !in 13..19) return false
            var sum = 0
            var doubleNext = false
            for (i in digitsOnly.length - 1 downTo 0) {
                var d = Character.digit(digitsOnly[i], 10)
                if (d !in 0..9) return false
                if (doubleNext) {
                    d *= 2
                    if (d > 9) d -= 9
                }
                sum += d
                doubleNext = !doubleNext
            }
            return sum % 10 == 0
        }
    }
}
