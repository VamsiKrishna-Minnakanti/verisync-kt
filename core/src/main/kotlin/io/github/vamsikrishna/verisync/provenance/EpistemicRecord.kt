package io.github.vamsikrishna.verisync.provenance

import kotlinx.serialization.Serializable

/**
 * Generic domain record paired with orthogonal per-axis [VerificationState] metadata.
 *
 * Mutating or confirming one [ProvenanceAxis] via [updateAxis] strictly preserves the
 * verification states of all other axes, eliminating silent confirmation conflation.
 */
@Serializable
public data class EpistemicRecord<T>(
    public val id: String,
    public val payload: T,
    public val axes: Map<ProvenanceAxis, VerificationState>,
) {
    init {
        require(id.isNotBlank()) { "Record id must not be blank" }
        require(axes.isNotEmpty()) { "EpistemicRecord must track at least one ProvenanceAxis" }
    }

    /** Set of all axes that remain unconfirmed AI estimates. */
    public val unverifiedAiAxes: Set<ProvenanceAxis>
        get() = axes.filterValues { it.isUnverifiedAi }.keys

    /** True only when every tracked axis is either user-adjusted or reference-verified. */
    public val isFullyVerified: Boolean
        get() = unverifiedAiAxes.isEmpty()

    /** Conservative worst-case verification state across all tracked axes. */
    public val worstCaseState: VerificationState
        get() = EpistemicLattice.joinAll(axes.values)
            ?: error("EpistemicRecord axes cannot be empty")

    /**
     * Returns a copy of this record with ONLY [axis] updated to [newState] (and optionally
     * an updated [newPayload]). All other provenance axes remain untouched.
     */
    public fun updateAxis(
        axis: ProvenanceAxis,
        newState: VerificationState,
        newPayload: T = payload,
    ): EpistemicRecord<T> {
        val updated = LinkedHashMap(axes)
        updated[axis] = newState
        return copy(payload = newPayload, axes = updated)
    }

    /**
     * Convenience helper for recording an explicit user confirmation on a single [axis].
     * Other AI-estimated axes remain flagged as [VerificationState.AiEstimated].
     */
    public fun confirmAxisByUser(
        axis: ProvenanceAxis,
        confirmedAtEpochMs: Long,
        newPayload: T = payload,
    ): EpistemicRecord<T> = updateAxis(
        axis = axis,
        newState = VerificationState.UserAdjusted(confirmedAtEpochMs),
        newPayload = newPayload,
    )
}
