package io.github.vamsikrishna.verisync.provenance

import kotlin.math.max
import kotlin.math.min

/**
 * Deterministic join-semilattice (`⊔`) over [VerificationState].
 *
 * Guarantees conservative uncertainty propagation when aggregating multiple records:
 * commutative, associative, idempotent, and monotonic (an AI-estimated input can never
 * be laundered into [VerificationState.ReferenceVerified]).
 */
public object EpistemicLattice {

    /** Computes the conservative least upper bound (`a ⊔ b`) in the uncertainty semilattice. */
    public fun join(a: VerificationState, b: VerificationState): VerificationState {
        if (a.uncertaintyRank != b.uncertaintyRank) {
            return if (a.uncertaintyRank > b.uncertaintyRank) a else b
        }
        return when {
            a is VerificationState.AiEstimated && b is VerificationState.AiEstimated -> {
                VerificationState.AiEstimated(
                    modelId = if (a.modelId == b.modelId) a.modelId else listOf(a.modelId, b.modelId).sorted().joinToString("+"),
                    confidence = min(a.confidence, b.confidence),
                    relativeErrorMargin = max(a.relativeErrorMargin, b.relativeErrorMargin),
                )
            }
            a is VerificationState.UserAdjusted && b is VerificationState.UserAdjusted -> {
                VerificationState.UserAdjusted(
                    confirmedAtEpochMs = min(a.confirmedAtEpochMs, b.confirmedAtEpochMs),
                )
            }
            a is VerificationState.ReferenceVerified && b is VerificationState.ReferenceVerified -> {
                if (a.sourceAuthority <= b.sourceAuthority) a else b
            }
            else -> a
        }
    }

    /** Joins all states in [states], returning `null` if empty. */
    public fun joinAll(states: Iterable<VerificationState>): VerificationState? =
        states.reduceOrNull { acc, next -> join(acc, next) }

    /**
     * Conservatively merges two provenance axis maps. Axes present in both maps are joined
     * via [join]; axes present in only one map are preserved as-is.
     */
    public fun mergeAxes(
        left: Map<ProvenanceAxis, VerificationState>,
        right: Map<ProvenanceAxis, VerificationState>,
    ): Map<ProvenanceAxis, VerificationState> {
        val merged = LinkedHashMap<ProvenanceAxis, VerificationState>(left.size + right.size)
        merged.putAll(left)
        for ((axis, state) in right) {
            val existing = merged[axis]
            merged[axis] = if (existing == null) state else join(existing, state)
        }
        return merged
    }
}
