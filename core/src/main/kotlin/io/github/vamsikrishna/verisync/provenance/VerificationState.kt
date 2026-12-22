package io.github.vamsikrishna.verisync.provenance

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Epistemic verification state of a single [ProvenanceAxis].
 *
 * Ordered in an uncertainty join-semilattice from lowest uncertainty ([ReferenceVerified])
 * to highest uncertainty ([AiEstimated]).
 */
@Serializable
public sealed interface VerificationState {

    /**
     * Uncertainty rank used by [EpistemicLattice.join]: higher rank indicates greater
     * epistemic uncertainty and dominates during conservative aggregation.
     */
    public val uncertaintyRank: Int

    /** True when the axis is still backed only by an unconfirmed AI/ML inference. */
    public val isUnverifiedAi: Boolean
        get() = this is AiEstimated

    /**
     * Axis value was inferred by an AI/ML model and has not yet been confirmed by a human
     * or grounded against an authoritative reference database.
     */
    @Serializable
    @SerialName("ai_estimated")
    public data class AiEstimated(
        public val modelId: String,
        public val confidence: Double,
        public val relativeErrorMargin: Double,
    ) : VerificationState {
        init {
            require(modelId.isNotBlank()) { "modelId must not be blank" }
            require(confidence.isFinite() && confidence in 0.0..1.0) {
                "confidence must be finite and within [0.0, 1.0], got $confidence"
            }
            require(relativeErrorMargin.isFinite() && relativeErrorMargin >= 0.0) {
                "relativeErrorMargin must be finite and >= 0.0, got $relativeErrorMargin"
            }
        }

        override val uncertaintyRank: Int = RANK_AI_ESTIMATED
    }

    /**
     * Axis value was explicitly reviewed, edited, or attested by the end user.
     */
    @Serializable
    @SerialName("user_adjusted")
    public data class UserAdjusted(
        public val confirmedAtEpochMs: Long,
    ) : VerificationState {
        init {
            require(confirmedAtEpochMs >= 0L) { "confirmedAtEpochMs must be >= 0" }
        }

        override val uncertaintyRank: Int = RANK_USER_ADJUSTED
    }

    /**
     * Axis value was grounded against an authoritative external source (e.g., barcode lookup,
     * USDA FoodData Central, Open Food Facts, or a calibrated medical sensor).
     */
    @Serializable
    @SerialName("reference_verified")
    public data class ReferenceVerified(
        public val sourceAuthority: String,
        public val referenceId: String,
    ) : VerificationState {
        init {
            require(sourceAuthority.isNotBlank()) { "sourceAuthority must not be blank" }
            require(referenceId.isNotBlank()) { "referenceId must not be blank" }
        }

        override val uncertaintyRank: Int = RANK_REFERENCE_VERIFIED
    }

    public companion object {
        public const val RANK_REFERENCE_VERIFIED: Int = 0
        public const val RANK_USER_ADJUSTED: Int = 1
        public const val RANK_AI_ESTIMATED: Int = 2
    }
}
