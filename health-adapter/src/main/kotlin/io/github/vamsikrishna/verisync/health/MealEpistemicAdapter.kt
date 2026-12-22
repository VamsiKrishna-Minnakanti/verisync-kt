package io.github.vamsikrishna.verisync.health

import io.github.vamsikrishna.verisync.provenance.EpistemicLattice
import io.github.vamsikrishna.verisync.provenance.EpistemicRecord
import io.github.vamsikrishna.verisync.provenance.ExportDecision
import io.github.vamsikrishna.verisync.provenance.ExportPolicy
import io.github.vamsikrishna.verisync.provenance.ExportSafetyGate
import io.github.vamsikrishna.verisync.provenance.ProvenanceAxis
import io.github.vamsikrishna.verisync.provenance.UncertaintyInterval
import io.github.vamsikrishna.verisync.provenance.VerificationState
import io.github.vamsikrishna.verisync.telemetry.VeriSyncTelemetry
import kotlinx.serialization.Serializable

/**
 * Single food item on a meal plate aligned with FoodRhythm `/api/mobile/v1` (`PlateItem`).
 *
 * Nutrition is normalized per 100 g so portion edits recompute deterministically while
 * keeping [gramsEstimated] and [nutritionEstimated] strictly orthogonal.
 */
@Serializable
data class MealPlateItem(
    val name: String,
    val grams: Double,
    val gramsEstimated: Boolean,
    val nutritionEstimated: Boolean = false,
    val kcalPer100: Double,
    val proteinPer100: Double,
    val carbsPer100: Double,
    val fatPer100: Double,
    val referenceSource: String? = null,
    val referenceId: String? = null,
) {
    init {
        require(grams >= 0.0 && kcalPer100 >= 0.0 && proteinPer100 >= 0.0 && carbsPer100 >= 0.0 && fatPer100 >= 0.0) {
            "Nutrition quantities and densities must be non-negative"
        }
    }

    /** Point-estimate calories for this item. */
    val expectedKcal: Double
        get() = (grams / 100.0) * kcalPer100
}

/**
 * Full meal record aligned with FoodRhythm `/api/mobile/v1` (`Meal`).
 */
@Serializable
data class MealRecord(
    val id: String,
    val date: String,
    val mealType: String,
    val title: String,
    val items: List<MealPlateItem>,
    val oilTsp: Double = 0.0,
    val oilEstimated: Boolean = false,
    val source: String = "photo",
    val loggedAtEpochMs: Long,
) {
    val expectedTotalKcal: Double
        get() = items.sumOf { it.expectedKcal } + (oilTsp * OIL_KCAL_PER_TSP)

    companion object {
        const val OIL_KCAL_PER_TSP: Double = 40.0
    }
}

/**
 * Evaluated nutrition uncertainty summary + clinical export decision for a [MealRecord].
 */
data class MealExportEvaluation(
    val epistemicRecord: EpistemicRecord<MealRecord>,
    val kcalInterval: UncertaintyInterval,
    val decision: ExportDecision,
)

/**
 * Bridges AI-assisted mobile nutrition records into VeriSync's [EpistemicRecord] lattice,
 * [UncertaintyInterval] propagation, [ExportSafetyGate], and zero-PII [VeriSyncTelemetry].
 */
class MealEpistemicAdapter(
    private val modelId: String = "meal-vision-v1",
    private val defaultPortionErrorMargin: Double = 0.20,
    private val defaultDensityErrorMargin: Double = 0.22,
    private val defaultOilErrorMargin: Double = 0.30,
    private val telemetry: VeriSyncTelemetry? = null,
) {

    /**
     * Converts a [MealRecord] into an [EpistemicRecord] with conservative lattice-joined
     * provenance states across [ProvenanceAxis.QUANTITY], [ProvenanceAxis.REFERENCE_DENSITY],
     * and [ProvenanceAxis.LATENT_MODIFIER].
     */
    fun toEpistemicRecord(meal: MealRecord): EpistemicRecord<MealRecord> {
        val quantityStates = meal.items.map { item ->
            if (item.gramsEstimated) {
                VerificationState.AiEstimated(modelId, confidence = 0.80, relativeErrorMargin = defaultPortionErrorMargin)
            } else {
                VerificationState.UserAdjusted(meal.loggedAtEpochMs)
            }
        }
        val densityStates = meal.items.map { item ->
            when {
                item.nutritionEstimated ->
                    VerificationState.AiEstimated(modelId, confidence = 0.72, relativeErrorMargin = defaultDensityErrorMargin)
                !item.referenceSource.isNullOrBlank() && !item.referenceId.isNullOrBlank() ->
                    VerificationState.ReferenceVerified(item.referenceSource, item.referenceId)
                else ->
                    VerificationState.UserAdjusted(meal.loggedAtEpochMs)
            }
        }
        val oilState: VerificationState = if (meal.oilEstimated && meal.oilTsp > 0.0) {
            VerificationState.AiEstimated(modelId, confidence = 0.65, relativeErrorMargin = defaultOilErrorMargin)
        } else {
            VerificationState.UserAdjusted(meal.loggedAtEpochMs)
        }

        val axes = linkedMapOf<ProvenanceAxis, VerificationState>(
            ProvenanceAxis.QUANTITY to (EpistemicLattice.joinAll(quantityStates) ?: VerificationState.UserAdjusted(meal.loggedAtEpochMs)),
            ProvenanceAxis.REFERENCE_DENSITY to (EpistemicLattice.joinAll(densityStates) ?: VerificationState.UserAdjusted(meal.loggedAtEpochMs)),
            ProvenanceAxis.LATENT_MODIFIER to oilState,
        )

        return EpistemicRecord(id = meal.id, payload = meal, axes = axes)
    }

    /**
     * Computes exact compounded caloric uncertainty `[lower, expected, upper]` across all
     * plate items (compounding portion mass × nutritional density) plus cooking oil.
     */
    fun computeKcalInterval(meal: MealRecord): UncertaintyInterval {
        var total = UncertaintyInterval.ZERO
        for (item in meal.items) {
            val gramsIv = if (item.gramsEstimated) {
                UncertaintyInterval.fromNonNegativeMargin(item.grams, defaultPortionErrorMargin)
            } else {
                UncertaintyInterval.exact(item.grams)
            }
            val densityIv = if (item.nutritionEstimated) {
                UncertaintyInterval.fromNonNegativeMargin(item.kcalPer100, defaultDensityErrorMargin)
            } else {
                UncertaintyInterval.exact(item.kcalPer100)
            }
            total += gramsIv.multiplyNonNegative(densityIv).scale(1.0 / 100.0)
        }

        val oilKcal = meal.oilTsp * MealRecord.OIL_KCAL_PER_TSP
        val oilIv = if (meal.oilEstimated && oilKcal > 0.0) {
            UncertaintyInterval.fromNonNegativeMargin(oilKcal, defaultOilErrorMargin)
        } else {
            UncertaintyInterval.exact(oilKcal)
        }
        return total + oilIv
    }

    /**
     * Evaluates whether [meal] may be exported to Android Health Connect / Apple HealthKit
     * under [policy] (defaults to [ExportPolicy.CLINICAL_HEALTH_STORE]) and records zero-PII
     * aggregate counters if [telemetry] is attached.
     */
    suspend fun evaluateForHealthExport(
        meal: MealRecord,
        policy: ExportPolicy = ExportPolicy.CLINICAL_HEALTH_STORE,
    ): MealExportEvaluation {
        val epistemic = toEpistemicRecord(meal)
        val kcalInterval = computeKcalInterval(meal)
        val decision = ExportSafetyGate.evaluate(epistemic, kcalInterval, policy)

        if (telemetry != null) {
            when (decision) {
                is ExportDecision.AllowVerified -> telemetry.recordClinicalExportAllowed()
                is ExportDecision.Quarantine -> telemetry.recordClinicalExportQuarantined()
                is ExportDecision.AllowWithUncertaintyTag -> telemetry.recordClinicalExportAllowed()
            }
        }

        return MealExportEvaluation(
            epistemicRecord = epistemic,
            kcalInterval = kcalInterval,
            decision = decision,
        )
    }

    /**
     * Records the exact calorie correction delta caught when a user edits an AI-estimated meal.
     */
    suspend fun recordUserCorrection(beforeAiMeal: MealRecord, afterConfirmedMeal: MealRecord) {
        telemetry?.recordAiCorrection(
            aiEstimatedValue = beforeAiMeal.expectedTotalKcal,
            confirmedValue = afterConfirmedMeal.expectedTotalKcal,
        )
    }
}
