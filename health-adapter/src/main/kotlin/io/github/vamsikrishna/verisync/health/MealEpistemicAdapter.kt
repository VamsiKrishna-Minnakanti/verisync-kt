package io.github.vamsikrishna.verisync.health

import io.github.vamsikrishna.verisync.provenance.EpistemicAuditChain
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
public data class MealPlateItem(
    public val name: String,
    public val grams: Double,
    public val gramsEstimated: Boolean,
    public val nutritionEstimated: Boolean = false,
    public val kcalPer100: Double,
    public val proteinPer100: Double,
    public val carbsPer100: Double,
    public val fatPer100: Double,
    public val referenceSource: String? = null,
    public val referenceId: String? = null,
    public val aiPortionConfidence: Double? = null,
    public val aiDensityConfidence: Double? = null,
) {
    init {
        require(grams >= 0.0 && kcalPer100 >= 0.0 && proteinPer100 >= 0.0 && carbsPer100 >= 0.0 && fatPer100 >= 0.0) {
            "Nutrition quantities and densities must be non-negative"
        }
        aiPortionConfidence?.let { require(it.isFinite() && it in 0.0..1.0) { "aiPortionConfidence must be in [0, 1]" } }
        aiDensityConfidence?.let { require(it.isFinite() && it in 0.0..1.0) { "aiDensityConfidence must be in [0, 1]" } }
    }

    /** Point-estimate calories for this item. */
    public val expectedKcal: Double
        get() = (grams / 100.0) * kcalPer100
}

/**
 * Full meal record aligned with FoodRhythm `/api/mobile/v1` (`Meal`).
 */
@Serializable
public data class MealRecord(
    public val id: String,
    public val date: String,
    public val mealType: String,
    public val title: String,
    public val items: List<MealPlateItem>,
    public val oilTsp: Double = 0.0,
    public val oilEstimated: Boolean = false,
    public val source: String = "photo",
    public val loggedAtEpochMs: Long,
) {
    public val expectedTotalKcal: Double
        get() = items.sumOf { it.expectedKcal } + (oilTsp * OIL_KCAL_PER_TSP)

    public companion object {
        public const val OIL_KCAL_PER_TSP: Double = 40.0
        public const val OIL_FAT_GRAMS_PER_TSP: Double = 4.5
    }
}

/**
 * Compounded `[lower, expected, upper]` uncertainty intervals across all four clinical macros.
 */
@Serializable
public data class MacroUncertaintySummary(
    public val kcal: UncertaintyInterval,
    public val proteinGrams: UncertaintyInterval,
    public val carbsGrams: UncertaintyInterval,
    public val fatGrams: UncertaintyInterval,
)

/**
 * Ready-to-bind Android Health Connect `NutritionRecord` / Apple HealthKit dietary payload.
 *
 * Emitted by [MealEpistemicAdapter.evaluateForHealthExport] **only** when [ExportSafetyGate]
 * approves the record (never emitted for quarantined unverified AI guesses).
 *
 * Uses deterministic [clientRecordId] + monotonic [clientRecordVersion] to guarantee
 * idempotent upserts in AndroidX Health Connect (`Metadata.manualEntry(...)`).
 */
@Serializable
public data class HealthConnectNutritionPayload(
    public val clientRecordId: String,
    public val clientRecordVersion: Long,
    public val startTimeEpochMs: Long,
    public val endTimeEpochMs: Long,
    public val mealName: String,
    public val mealType: String,
    public val energyKcal: Double,
    public val proteinGrams: Double,
    public val totalCarbohydrateGrams: Double,
    public val totalFatGrams: Double,
    public val isReferenceVerified: Boolean,
    public val provenanceAuditHeadHash: String?,
)

/**
 * Evaluated 4-macro nutrition uncertainty summary, clinical export decision, and optional
 * gated [HealthConnectNutritionPayload] for a [MealRecord].
 */
public data class MealExportEvaluation(
    public val epistemicRecord: EpistemicRecord<MealRecord>,
    public val kcalInterval: UncertaintyInterval,
    public val macroIntervals: MacroUncertaintySummary,
    public val decision: ExportDecision,
    public val healthConnectPayload: HealthConnectNutritionPayload?,
)

/**
 * Bridges AI-assisted mobile nutrition records into VeriSync's [EpistemicRecord] lattice,
 * 4-macro [UncertaintyInterval] propagation, [ExportSafetyGate], optional SHA-256
 * [EpistemicAuditChain], and zero-PII [VeriSyncTelemetry].
 */
public class MealEpistemicAdapter(
    private val modelId: String = "meal-vision-v1",
    private val defaultPortionErrorMargin: Double = 0.20,
    private val defaultDensityErrorMargin: Double = 0.22,
    private val defaultOilErrorMargin: Double = 0.30,
    private val telemetry: VeriSyncTelemetry? = null,
    private val auditChain: EpistemicAuditChain? = null,
    private val clockEpochMs: () -> Long = { System.currentTimeMillis() },
) {

    /**
     * Converts a model-reported confidence in `[0.0, 1.0]` into a conservative relative error
     * margin (`0.05` floor at 1.0 confidence up to `0.50` cap at 0.0 confidence), falling back
     * to [defaultMargin] when the model did not emit a confidence score.
     */
    public fun calibrateErrorMargin(confidence: Double?, defaultMargin: Double): Double {
        if (confidence == null) return defaultMargin
        return (0.05 + (1.0 - confidence) * 0.45).coerceIn(0.05, 0.50)
    }

    /**
     * Converts a [MealRecord] into an [EpistemicRecord] with conservative lattice-joined
     * provenance states across [ProvenanceAxis.QUANTITY], [ProvenanceAxis.REFERENCE_DENSITY],
     * and [ProvenanceAxis.LATENT_MODIFIER].
     */
    public fun toEpistemicRecord(meal: MealRecord): EpistemicRecord<MealRecord> {
        val quantityStates = meal.items.map { item ->
            if (item.gramsEstimated) {
                val conf = item.aiPortionConfidence ?: 0.80
                val margin = calibrateErrorMargin(item.aiPortionConfidence, defaultPortionErrorMargin)
                VerificationState.AiEstimated(modelId, confidence = conf, relativeErrorMargin = margin)
            } else {
                VerificationState.UserAdjusted(meal.loggedAtEpochMs)
            }
        }
        val densityStates = meal.items.map { item ->
            when {
                item.nutritionEstimated -> {
                    val conf = item.aiDensityConfidence ?: 0.72
                    val margin = calibrateErrorMargin(item.aiDensityConfidence, defaultDensityErrorMargin)
                    VerificationState.AiEstimated(modelId, confidence = conf, relativeErrorMargin = margin)
                }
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
     * Computes exact compounded `[lower, expected, upper]` uncertainty intervals across all
     * four clinical macros (`kcal`, `protein`, `carbs`, `fat`) including cooking oil fat/kcal.
     */
    public fun computeMacroIntervals(meal: MealRecord): MacroUncertaintySummary {
        var totalKcal = UncertaintyInterval.ZERO
        var totalProtein = UncertaintyInterval.ZERO
        var totalCarbs = UncertaintyInterval.ZERO
        var totalFat = UncertaintyInterval.ZERO

        for (item in meal.items) {
            val portionMargin = calibrateErrorMargin(item.aiPortionConfidence, defaultPortionErrorMargin)
            val densityMargin = calibrateErrorMargin(item.aiDensityConfidence, defaultDensityErrorMargin)

            val gramsIv = if (item.gramsEstimated) {
                UncertaintyInterval.fromNonNegativeMargin(item.grams, portionMargin)
            } else {
                UncertaintyInterval.exact(item.grams)
            }

            fun densityIv(per100: Double): UncertaintyInterval = if (item.nutritionEstimated) {
                UncertaintyInterval.fromNonNegativeMargin(per100, densityMargin)
            } else {
                UncertaintyInterval.exact(per100)
            }

            totalKcal += gramsIv.multiplyNonNegative(densityIv(item.kcalPer100)).scale(1.0 / 100.0)
            totalProtein += gramsIv.multiplyNonNegative(densityIv(item.proteinPer100)).scale(1.0 / 100.0)
            totalCarbs += gramsIv.multiplyNonNegative(densityIv(item.carbsPer100)).scale(1.0 / 100.0)
            totalFat += gramsIv.multiplyNonNegative(densityIv(item.fatPer100)).scale(1.0 / 100.0)
        }

        val oilKcal = meal.oilTsp * MealRecord.OIL_KCAL_PER_TSP
        val oilFat = meal.oilTsp * MealRecord.OIL_FAT_GRAMS_PER_TSP
        val oilKcalIv = if (meal.oilEstimated && oilKcal > 0.0) {
            UncertaintyInterval.fromNonNegativeMargin(oilKcal, defaultOilErrorMargin)
        } else {
            UncertaintyInterval.exact(oilKcal)
        }
        val oilFatIv = if (meal.oilEstimated && oilFat > 0.0) {
            UncertaintyInterval.fromNonNegativeMargin(oilFat, defaultOilErrorMargin)
        } else {
            UncertaintyInterval.exact(oilFat)
        }

        return MacroUncertaintySummary(
            kcal = totalKcal + oilKcalIv,
            proteinGrams = totalProtein,
            carbsGrams = totalCarbs,
            fatGrams = totalFat + oilFatIv,
        )
    }

    /** Convenience method returning caloric uncertainty interval. */
    public fun computeKcalInterval(meal: MealRecord): UncertaintyInterval = computeMacroIntervals(meal).kcal

    /**
     * Evaluates whether [meal] may be exported to Android Health Connect / Apple HealthKit
     * under [policy], appends the decision to [auditChain] (if attached), records zero-PII
     * [telemetry], and builds a gated [HealthConnectNutritionPayload] only if approved.
     */
    public suspend fun evaluateForHealthExport(
        meal: MealRecord,
        policy: ExportPolicy = ExportPolicy.CLINICAL_HEALTH_STORE,
        clientRecordVersion: Long = 1L,
    ): MealExportEvaluation {
        val epistemic = toEpistemicRecord(meal)
        val macros = computeMacroIntervals(meal)
        val decision = ExportSafetyGate.evaluate(epistemic, macros.kcal, policy)
        val ts = clockEpochMs()

        if (auditChain != null) {
            auditChain.appendExportEvaluation(
                recordId = meal.id,
                decision = decision,
                interval = macros.kcal,
                timestampEpochMs = ts,
            )
            telemetry?.recordAuditEntryAppended()
        }

        if (telemetry != null) {
            when (decision) {
                is ExportDecision.AllowVerified -> telemetry.recordClinicalExportAllowed()
                is ExportDecision.Quarantine -> telemetry.recordClinicalExportQuarantined()
                is ExportDecision.AllowWithUncertaintyTag -> telemetry.recordClinicalExportAllowed()
            }
        }

        val payload = when (decision) {
            is ExportDecision.Quarantine -> null
            is ExportDecision.AllowVerified,
            is ExportDecision.AllowWithUncertaintyTag,
            -> HealthConnectNutritionPayload(
                clientRecordId = "verisync:meal:${meal.id}",
                clientRecordVersion = clientRecordVersion,
                startTimeEpochMs = meal.loggedAtEpochMs,
                endTimeEpochMs = meal.loggedAtEpochMs + 1_800_000L, // 30-min default meal window
                mealName = meal.title,
                mealType = meal.mealType,
                energyKcal = macros.kcal.expected,
                proteinGrams = macros.proteinGrams.expected,
                totalCarbohydrateGrams = macros.carbsGrams.expected,
                totalFatGrams = macros.fatGrams.expected,
                isReferenceVerified = epistemic.axes[ProvenanceAxis.REFERENCE_DENSITY] is VerificationState.ReferenceVerified,
                provenanceAuditHeadHash = auditChain?.headHash,
            )
        }

        return MealExportEvaluation(
            epistemicRecord = epistemic,
            kcalInterval = macros.kcal,
            macroIntervals = macros,
            decision = decision,
            healthConnectPayload = payload,
        )
    }

    /**
     * Records the exact calorie correction delta caught when a user edits an AI-estimated meal
     * and logs any changed provenance axes into [auditChain].
     */
    public suspend fun recordUserCorrection(beforeAiMeal: MealRecord, afterConfirmedMeal: MealRecord) {
        telemetry?.recordAiCorrection(
            aiEstimatedValue = beforeAiMeal.expectedTotalKcal,
            confirmedValue = afterConfirmedMeal.expectedTotalKcal,
        )
        if (auditChain != null) {
            val beforeRec = toEpistemicRecord(beforeAiMeal)
            val afterRec = toEpistemicRecord(afterConfirmedMeal)
            val afterKcal = computeKcalInterval(afterConfirmedMeal)
            val ts = clockEpochMs()
            for ((axis, newState) in afterRec.axes) {
                val prevState = beforeRec.axes[axis]
                if (prevState != newState) {
                    auditChain.appendTransition(
                        recordId = afterConfirmedMeal.id,
                        axis = axis,
                        previousState = prevState,
                        newState = newState,
                        timestampEpochMs = ts,
                        interval = afterKcal,
                    )
                    telemetry?.recordAuditEntryAppended()
                }
            }
        }
    }
}
