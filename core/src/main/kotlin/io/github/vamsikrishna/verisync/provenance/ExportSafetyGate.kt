package io.github.vamsikrishna.verisync.provenance

import kotlinx.serialization.Serializable

/**
 * Policy governing whether an [EpistemicRecord] and its propagated [UncertaintyInterval]
 * may be written to a downstream sink (such as Android Health Connect, Apple HealthKit,
 * clinical FHIR exports, or an autonomous AI coaching engine).
 */
@Serializable
public data class ExportPolicy(
    public val maxAllowedRelativeUncertainty: Double,
    public val blockedAiAxes: Set<ProvenanceAxis>,
    public val allowUnverifiedWithMetadataTag: Boolean = false,
) {
    init {
        require(maxAllowedRelativeUncertainty.isFinite() && maxAllowedRelativeUncertainty >= 0.0) {
            "maxAllowedRelativeUncertainty must be finite and >= 0.0"
        }
    }

    public companion object {
        /**
         * Strict clinical/OS health-store policy (Android Health Connect / Apple HealthKit):
         * blocks unconfirmed AI estimates on quantity, reference density, or clinical metrics,
         * and caps aggregate relative uncertainty at 10%.
         */
        public val CLINICAL_HEALTH_STORE: ExportPolicy = ExportPolicy(
            maxAllowedRelativeUncertainty = 0.10,
            blockedAiAxes = setOf(
                ProvenanceAxis.QUANTITY,
                ProvenanceAxis.REFERENCE_DENSITY,
                ProvenanceAxis.CLINICAL_METRIC,
            ),
            allowUnverifiedWithMetadataTag = false,
        )

        /**
         * Policy for AI coaching nudges: permits explicitly tagged uncertain records up to 15%
         * relative uncertainty on non-blocked axes, while quarantining high-uncertainty guesses.
         */
        public val AI_COACH_RECOMMENDATION: ExportPolicy = ExportPolicy(
            maxAllowedRelativeUncertainty = 0.15,
            blockedAiAxes = setOf(ProvenanceAxis.CLINICAL_METRIC),
            allowUnverifiedWithMetadataTag = true,
        )
    }
}

@Serializable
public enum class QuarantineReason {
    BLOCKED_UNVERIFIED_AI_AXIS,
    UNCERTAINTY_THRESHOLD_EXCEEDED,
    UNVERIFIED_TAGGING_DISALLOWED,
}

@Serializable
public sealed interface ExportDecision {
    /** Record satisfies all verification and uncertainty constraints for direct export. */
    @Serializable
    public data object AllowVerified : ExportDecision

    /** Record may be exported only if downstream sink attaches explicit uncertainty metadata. */
    @Serializable
    public data class AllowWithUncertaintyTag(
        public val unverifiedAxes: Set<ProvenanceAxis>,
        public val relativeUncertainty: Double,
    ) : ExportDecision

    /** Export must be blocked until the user or an authoritative reference resolves the flagged axes. */
    @Serializable
    public data class Quarantine(
        public val reasons: List<QuarantineReason>,
        public val unverifiedAxes: Set<ProvenanceAxis>,
        public val relativeUncertainty: Double,
    ) : ExportDecision
}

/**
 * Deterministic safety gate preventing unverified AI hallucinations from contaminating
 * downstream health stores or automated decision engines.
 */
public object ExportSafetyGate {

    public fun <T> evaluate(
        record: EpistemicRecord<T>,
        aggregateInterval: UncertaintyInterval,
        policy: ExportPolicy,
    ): ExportDecision {
        val unverified = record.unverifiedAiAxes
        val relativeUncertainty = aggregateInterval.relativeHalfWidth
        val reasons = mutableListOf<QuarantineReason>()

        val violatingAxes = unverified.intersect(policy.blockedAiAxes)
        if (violatingAxes.isNotEmpty()) {
            reasons += QuarantineReason.BLOCKED_UNVERIFIED_AI_AXIS
        }
        if (relativeUncertainty > policy.maxAllowedRelativeUncertainty) {
            reasons += QuarantineReason.UNCERTAINTY_THRESHOLD_EXCEEDED
        }
        if (unverified.isNotEmpty() && !policy.allowUnverifiedWithMetadataTag && violatingAxes.isEmpty()) {
            reasons += QuarantineReason.UNVERIFIED_TAGGING_DISALLOWED
        }

        if (reasons.isNotEmpty()) {
            return ExportDecision.Quarantine(
                reasons = reasons,
                unverifiedAxes = unverified,
                relativeUncertainty = relativeUncertainty,
            )
        }

        return if (unverified.isEmpty()) {
            ExportDecision.AllowVerified
        } else {
            ExportDecision.AllowWithUncertaintyTag(
                unverifiedAxes = unverified,
                relativeUncertainty = relativeUncertainty,
            )
        }
    }
}
