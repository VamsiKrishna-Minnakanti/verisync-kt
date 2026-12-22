package io.github.vamsikrishna.verisync.provenance

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ExportSafetyGateTest {

    @Test
    fun `clinical health store quarantines record when user confirmed grams but nutrition density is still AI-estimated`() {
        val record = EpistemicRecord(
            id = "meal-42",
            payload = "Paneer Curry",
            axes = mapOf(
                ProvenanceAxis.QUANTITY to VerificationState.UserAdjusted(1_700_000_000L),
                ProvenanceAxis.REFERENCE_DENSITY to VerificationState.AiEstimated("llm-v1", 0.72, 0.20),
            ),
        )
        val interval = UncertaintyInterval.fromNonNegativeMargin(450.0, 0.20)

        val decision = ExportSafetyGate.evaluate(record, interval, ExportPolicy.CLINICAL_HEALTH_STORE)

        assertTrue(decision is ExportDecision.Quarantine)
        val quarantined = decision as ExportDecision.Quarantine
        assertTrue(QuarantineReason.BLOCKED_UNVERIFIED_AI_AXIS in quarantined.reasons)
        assertTrue(QuarantineReason.UNCERTAINTY_THRESHOLD_EXCEEDED in quarantined.reasons)
        assertEquals(setOf(ProvenanceAxis.REFERENCE_DENSITY), quarantined.unverifiedAxes)
    }

    @Test
    fun `clinical health store allows fully verified low-uncertainty record`() {
        val record = EpistemicRecord(
            id = "meal-43",
            payload = "Greek Yogurt Barcode",
            axes = mapOf(
                ProvenanceAxis.QUANTITY to VerificationState.UserAdjusted(1_700_000_000L),
                ProvenanceAxis.REFERENCE_DENSITY to VerificationState.ReferenceVerified("OPEN_FOOD_FACTS", "0036632026965"),
            ),
        )
        val interval = UncertaintyInterval.exact(150.0)

        val decision = ExportSafetyGate.evaluate(record, interval, ExportPolicy.CLINICAL_HEALTH_STORE)

        assertEquals(ExportDecision.AllowVerified, decision)
    }

    @Test
    fun `AI coach policy allows metadata-tagged non-clinical estimate within 15 percent uncertainty`() {
        val record = EpistemicRecord(
            id = "meal-44",
            payload = "Oatmeal",
            axes = mapOf(
                ProvenanceAxis.QUANTITY to VerificationState.UserAdjusted(1_700_000_000L),
                ProvenanceAxis.LATENT_MODIFIER to VerificationState.AiEstimated("vision-v1", 0.88, 0.10),
            ),
        )
        val interval = UncertaintyInterval.fromNonNegativeMargin(300.0, 0.10)

        val decision = ExportSafetyGate.evaluate(record, interval, ExportPolicy.AI_COACH_RECOMMENDATION)

        assertTrue(decision is ExportDecision.AllowWithUncertaintyTag)
        val tagged = decision as ExportDecision.AllowWithUncertaintyTag
        assertEquals(setOf(ProvenanceAxis.LATENT_MODIFIER), tagged.unverifiedAxes)
    }
}
