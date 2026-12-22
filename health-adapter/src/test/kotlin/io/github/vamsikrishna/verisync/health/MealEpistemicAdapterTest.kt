package io.github.vamsikrishna.verisync.health

import io.github.vamsikrishna.verisync.provenance.AuditVerificationResult
import io.github.vamsikrishna.verisync.provenance.EpistemicAuditChain
import io.github.vamsikrishna.verisync.provenance.ExportDecision
import io.github.vamsikrishna.verisync.provenance.ProvenanceAxis
import io.github.vamsikrishna.verisync.telemetry.VeriSyncTelemetry
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MealEpistemicAdapterTest {

    @Test
    fun `quarantines unverified meals, computes 4-macro intervals, emits HealthConnect DTO on verification, and seals SHA-256 audit chain`() =
        runBlocking {
            val telemetry = VeriSyncTelemetry()
            val auditChain = EpistemicAuditChain()
            val adapter = MealEpistemicAdapter(
                telemetry = telemetry,
                auditChain = auditChain,
                clockEpochMs = { 1_700_000_000L },
            )

            val rawAiMeal = MealRecord(
                id = "meal-101",
                date = "2026-12-21",
                mealType = "Lunch",
                title = "Chicken Biryani",
                items = listOf(
                    MealPlateItem(
                        name = "Chicken Biryani",
                        grams = 300.0,
                        gramsEstimated = true,
                        nutritionEstimated = true,
                        kcalPer100 = 180.0,
                        proteinPer100 = 9.0,
                        carbsPer100 = 22.0,
                        fatPer100 = 6.0,
                    ),
                ),
                oilTsp = 2.0,
                oilEstimated = true,
                loggedAtEpochMs = 1_700_000_000L,
            )

            // 1. Raw AI estimate must be quarantined and produce NO Health Connect payload.
            val rawEval = adapter.evaluateForHealthExport(rawAiMeal)
            assertTrue(rawEval.decision is ExportDecision.Quarantine)
            assertNull(rawEval.healthConnectPayload)
            assertEquals(620.0, rawEval.macroIntervals.kcal.expected, 1e-6)
            assertEquals(27.0, rawEval.macroIntervals.proteinGrams.expected, 1e-6)
            assertEquals(66.0, rawEval.macroIntervals.carbsGrams.expected, 1e-6)
            assertEquals(27.0, rawEval.macroIntervals.fatGrams.expected, 1e-6) // 18g food fat + 9g oil fat

            // 2. User corrects grams (300g -> 220g) and oil (2 tsp -> 1 tsp), nutrition density still AI-estimated.
            val portionConfirmed = rawAiMeal.copy(
                items = listOf(rawAiMeal.items.first().copy(grams = 220.0, gramsEstimated = false)),
                oilTsp = 1.0,
                oilEstimated = false,
            )
            adapter.recordUserCorrection(rawAiMeal, portionConfirmed)

            val partialEval = adapter.evaluateForHealthExport(portionConfirmed)
            assertTrue(partialEval.decision is ExportDecision.Quarantine)
            assertNull(partialEval.healthConnectPayload)
            assertEquals(setOf(ProvenanceAxis.REFERENCE_DENSITY), partialEval.epistemicRecord.unverifiedAiAxes)

            // 3. User grounds nutrition density against USDA -> allowed + Health Connect payload emitted!
            val fullyVerified = portionConfirmed.copy(
                items = listOf(
                    portionConfirmed.items.first().copy(
                        nutritionEstimated = false,
                        referenceSource = "USDA_FDC",
                        referenceId = "2341298",
                    ),
                ),
            )
            val verifiedEval = adapter.evaluateForHealthExport(fullyVerified, clientRecordVersion = 3L)
            assertEquals(ExportDecision.AllowVerified, verifiedEval.decision)
            assertEquals(0.0, verifiedEval.kcalInterval.relativeHalfWidth, 1e-9)

            val hc = verifiedEval.healthConnectPayload
            assertNotNull(hc)
            assertEquals("verisync:meal:meal-101", hc!!.clientRecordId)
            assertEquals(3L, hc.clientRecordVersion)
            assertEquals(436.0, hc.energyKcal, 1e-6)
            assertEquals(19.8, hc.proteinGrams, 1e-6)
            assertEquals(48.4, hc.totalCarbohydrateGrams, 1e-6)
            assertEquals(17.7, hc.totalFatGrams, 1e-6) // 13.2g + 4.5g oil
            assertTrue(hc.isReferenceVerified)
            assertEquals(auditChain.headHash, hc.provenanceAuditHeadHash)

            // Verify SHA-256 causal audit chain integrity offline.
            val auditCheck = auditChain.verifyIntegrity()
            assertTrue(auditCheck is AuditVerificationResult.Valid)
            assertEquals(5, (auditCheck as AuditVerificationResult.Valid).verifiedEntries)

            // Verify zero-PII aggregate telemetry.
            val stats = telemetry.snapshot.value
            assertEquals(2L, stats.clinicalExportsQuarantined)
            assertEquals(1L, stats.clinicalExportsAllowed)
            assertEquals(1L, stats.aiCorrectionEvents)
            assertEquals(184.0, stats.meanAbsoluteCorrectionDelta, 1e-6)
            assertEquals(5L, stats.auditChainEntriesAppended)
        }
}
