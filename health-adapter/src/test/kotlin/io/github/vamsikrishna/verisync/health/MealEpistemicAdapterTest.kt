package io.github.vamsikrishna.verisync.health

import io.github.vamsikrishna.verisync.provenance.ExportDecision
import io.github.vamsikrishna.verisync.provenance.ProvenanceAxis
import io.github.vamsikrishna.verisync.telemetry.VeriSyncTelemetry
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MealEpistemicAdapterTest {

    @Test
    fun `quarantines AI photo meal before and after portion-only confirmation and tracks kcal correction delta`() =
        runBlocking {
            val telemetry = VeriSyncTelemetry()
            val adapter = MealEpistemicAdapter(telemetry = telemetry)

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

            // 1. Raw AI estimate must be quarantined from Health Connect.
            val rawEval = adapter.evaluateForHealthExport(rawAiMeal)
            assertTrue(rawEval.decision is ExportDecision.Quarantine)
            assertEquals(620.0, rawEval.kcalInterval.expected, 1e-6)
            assertTrue(rawEval.kcalInterval.lower < 450.0 && rawEval.kcalInterval.upper > 800.0)

            // 2. User corrects grams (300g -> 220g) and oil (2 tsp -> 1 tsp), but nutrition density is still AI-estimated.
            val portionConfirmed = rawAiMeal.copy(
                items = listOf(rawAiMeal.items.first().copy(grams = 220.0, gramsEstimated = false)),
                oilTsp = 1.0,
                oilEstimated = false,
            )
            adapter.recordUserCorrection(rawAiMeal, portionConfirmed)

            val partialEval = adapter.evaluateForHealthExport(portionConfirmed)
            assertTrue(partialEval.decision is ExportDecision.Quarantine)
            assertEquals(setOf(ProvenanceAxis.REFERENCE_DENSITY), partialEval.epistemicRecord.unverifiedAiAxes)

            // 3. User grounds nutrition density against USDA / barcode reference -> allowed for Health Connect!
            val fullyVerified = portionConfirmed.copy(
                items = listOf(
                    portionConfirmed.items.first().copy(
                        nutritionEstimated = false,
                        referenceSource = "USDA_FDC",
                        referenceId = "2341298",
                    ),
                ),
            )
            val verifiedEval = adapter.evaluateForHealthExport(fullyVerified)
            assertEquals(ExportDecision.AllowVerified, verifiedEval.decision)
            assertEquals(0.0, verifiedEval.kcalInterval.relativeHalfWidth, 1e-9)

            // Verify zero-PII aggregate telemetry captured exact impact metrics:
            // Raw = 300*1.8 + 80 = 620 kcal; Confirmed = 220*1.8 + 40 = 436 kcal -> 184 kcal error caught!
            val stats = telemetry.snapshot.value
            assertEquals(2L, stats.clinicalExportsQuarantined)
            assertEquals(1L, stats.clinicalExportsAllowed)
            assertEquals(1L, stats.aiCorrectionEvents)
            assertEquals(184.0, stats.meanAbsoluteCorrectionDelta, 1e-6)
        }
}
