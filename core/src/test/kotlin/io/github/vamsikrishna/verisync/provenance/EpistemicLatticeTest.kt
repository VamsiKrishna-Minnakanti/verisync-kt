package io.github.vamsikrishna.verisync.provenance

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EpistemicLatticeTest {

    private val refVerified = VerificationState.ReferenceVerified("USDA_FDC", "171705")
    private val userAdjusted = VerificationState.UserAdjusted(confirmedAtEpochMs = 1_700_000_000L)
    private val aiHighConf = VerificationState.AiEstimated("vision-v1", confidence = 0.85, relativeErrorMargin = 0.15)
    private val aiLowConf = VerificationState.AiEstimated("text-v1", confidence = 0.60, relativeErrorMargin = 0.30)

    @Test
    fun `confirming quantity axis never clears AI-estimated reference density or latent modifier`() {
        val initial = EpistemicRecord(
            id = "meal-1",
            payload = "Grilled Chicken Bowl",
            axes = mapOf(
                ProvenanceAxis.QUANTITY to aiHighConf,
                ProvenanceAxis.REFERENCE_DENSITY to aiLowConf,
                ProvenanceAxis.LATENT_MODIFIER to aiLowConf,
            ),
        )

        val afterPortionConfirm = initial.confirmAxisByUser(
            axis = ProvenanceAxis.QUANTITY,
            confirmedAtEpochMs = 1_700_000_123L,
        )

        assertFalse(afterPortionConfirm.isFullyVerified)
        assertEquals(
            setOf(ProvenanceAxis.REFERENCE_DENSITY, ProvenanceAxis.LATENT_MODIFIER),
            afterPortionConfirm.unverifiedAiAxes,
        )
        assertTrue(afterPortionConfirm.axes[ProvenanceAxis.QUANTITY] is VerificationState.UserAdjusted)
        assertEquals(aiLowConf, afterPortionConfirm.axes[ProvenanceAxis.REFERENCE_DENSITY])
    }

    @Test
    fun `lattice join is monotonic and never launders AI uncertainty into verified state`() {
        assertEquals(aiHighConf, EpistemicLattice.join(refVerified, aiHighConf))
        assertEquals(aiHighConf, EpistemicLattice.join(aiHighConf, refVerified))
        assertEquals(aiHighConf, EpistemicLattice.join(userAdjusted, aiHighConf))
        assertEquals(userAdjusted, EpistemicLattice.join(refVerified, userAdjusted))
    }

    @Test
    fun `joining two AI estimates preserves minimum confidence and maximum error margin`() {
        val joined = EpistemicLattice.join(aiHighConf, aiLowConf) as VerificationState.AiEstimated

        assertEquals(0.60, joined.confidence, 1e-9)
        assertEquals(0.30, joined.relativeErrorMargin, 1e-9)
        assertEquals("text-v1+vision-v1", joined.modelId)
    }

    @Test
    fun `mergeAxes combines per-axis states conservatively across records`() {
        val barcodeItem = mapOf(
            ProvenanceAxis.QUANTITY to userAdjusted,
            ProvenanceAxis.REFERENCE_DENSITY to refVerified,
        )
        val photoItem = mapOf(
            ProvenanceAxis.QUANTITY to aiHighConf,
            ProvenanceAxis.REFERENCE_DENSITY to aiLowConf,
            ProvenanceAxis.LATENT_MODIFIER to aiLowConf,
        )

        val merged = EpistemicLattice.mergeAxes(barcodeItem, photoItem)

        assertEquals(aiHighConf, merged[ProvenanceAxis.QUANTITY])
        assertEquals(aiLowConf, merged[ProvenanceAxis.REFERENCE_DENSITY])
        assertEquals(aiLowConf, merged[ProvenanceAxis.LATENT_MODIFIER])
    }
}
