package io.github.vamsikrishna.verisync.provenance

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EpistemicAuditChainTest {

    @Test
    fun `valid SHA-256 causal audit chain verifies cleanly offline`() {
        val chain = EpistemicAuditChain()
        val ai = VerificationState.AiEstimated("vision-v1", 0.78, 0.20)
        val user = VerificationState.UserAdjusted(1_700_000_100L)
        val usda = VerificationState.ReferenceVerified("USDA_FDC", "171705")

        chain.appendTransition("meal-1", ProvenanceAxis.QUANTITY, null, ai, 1_700_000_000L)
        chain.appendTransition("meal-1", ProvenanceAxis.QUANTITY, ai, user, 1_700_000_100L)
        chain.appendTransition("meal-1", ProvenanceAxis.REFERENCE_DENSITY, ai, usda, 1_700_000_200L)
        chain.appendExportEvaluation(
            recordId = "meal-1",
            decision = ExportDecision.AllowVerified,
            interval = UncertaintyInterval.exact(420.0),
            timestampEpochMs = 1_700_000_300L,
        )

        val result = chain.verifyIntegrity()
        assertTrue(result is AuditVerificationResult.Valid)
        val valid = result as AuditVerificationResult.Valid
        assertEquals(4, valid.verifiedEntries)
        assertEquals(chain.headHash, valid.headHash)
    }

    @Test
    fun `detects retroactive tampering of any audit entry field`() {
        val chain = EpistemicAuditChain()
        val ai = VerificationState.AiEstimated("vision-v1", 0.70, 0.25)
        chain.appendTransition("meal-1", ProvenanceAxis.QUANTITY, null, ai, 1_700_000_000L)
        chain.appendExportEvaluation(
            recordId = "meal-1",
            decision = ExportDecision.Quarantine(
                reasons = listOf(QuarantineReason.BLOCKED_UNVERIFIED_AI_AXIS),
                unverifiedAxes = setOf(ProvenanceAxis.QUANTITY),
                relativeUncertainty = 0.25,
            ),
            interval = UncertaintyInterval.fromNonNegativeMargin(500.0, 0.25),
            timestampEpochMs = 1_700_000_050L,
        )

        // Attacker attempts to rewrite Quarantine -> AllowVerified retroactively.
        val tampered = chain.entries.toMutableList()
        tampered[1] = tampered[1].copy(exportDecision = ExportDecision.AllowVerified)

        val check = EpistemicAuditChain.verifyEntries(tampered)
        assertTrue(check is AuditVerificationResult.Tampered)
        assertEquals(2L, (check as AuditVerificationResult.Tampered).failedAtSequence)
    }
}
