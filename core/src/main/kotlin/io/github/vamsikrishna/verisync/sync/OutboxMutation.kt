package io.github.vamsikrishna.verisync.sync

import kotlinx.serialization.Serializable

/**
 * Durable, revision-fenced offline mutation queued for a specific [OwnerScope.Authenticated].
 *
 * A `null` [payload] represents an explicit deletion tombstone so background snapshot refreshes
 * cannot resurrect locally deleted records before the server acknowledges the delete.
 */
@Serializable
public data class OutboxMutation<T>(
    public val recordId: String,
    public val revision: String,
    public val owner: OwnerScope.Authenticated,
    public val payload: T?,
    public val createdAtEpochMs: Long,
    public val attemptCount: Int = 0,
    public val nextRetryAtEpochMs: Long = 0L,
) {
    init {
        require(recordId.isNotBlank()) { "recordId must not be blank" }
        require(revision.isNotBlank()) { "revision must not be blank" }
        require(createdAtEpochMs >= 0L) { "createdAtEpochMs must be >= 0" }
        require(attemptCount >= 0) { "attemptCount must be >= 0" }
        require(nextRetryAtEpochMs >= 0L) { "nextRetryAtEpochMs must be >= 0" }
    }

    /** True when this mutation deletes [recordId] on the server. */
    public val isTombstone: Boolean
        get() = payload == null
}

/**
 * Quarantined poison-pill mutation rejected permanently by the server (e.g., HTTP 400/422
 * schema validation error) so it never causes head-of-line blocking for other queued edits.
 */
@Serializable
public data class DeadLetterMutation<T>(
    public val mutation: OutboxMutation<T>,
    public val httpStatus: Int,
    public val reason: String,
    public val quarantinedAtEpochMs: Long,
) {
    init {
        require(reason.isNotBlank()) { "Dead-letter reason must not be blank" }
        require(quarantinedAtEpochMs >= 0L) { "quarantinedAtEpochMs must be >= 0" }
    }
}

@Serializable
public enum class SyncStatus {
    /** Active owner is [OwnerScope.Guest]; data remains strictly local. */
    LOCAL_ONLY,

    /** Network push or remote snapshot fetch is currently in progress. */
    SYNCING,

    /** Outbox is empty and latest sync completed cleanly. */
    SYNCED,

    /** Last sync encountered a transient network/server failure; mutations remain queued. */
    ERROR,

    /** Server returned HTTP 401 Unauthorized; outbox is preserved until re-authentication. */
    AUTH_EXPIRED,
}

/**
 * Immutable point-in-time state of a single [OwnerScope] partition.
 */
@Serializable
public data class PartitionSnapshot<T>(
    public val owner: OwnerScope,
    public val records: Map<String, T> = emptyMap(),
    public val pendingOutbox: Map<String, OutboxMutation<T>> = emptyMap(),
    public val deadLetterOutbox: Map<String, DeadLetterMutation<T>> = emptyMap(),
    public val syncStatus: SyncStatus = if (owner is OwnerScope.Guest) SyncStatus.LOCAL_ONLY else SyncStatus.SYNCED,
) {
    public companion object {
        public fun <T> empty(owner: OwnerScope): PartitionSnapshot<T> = PartitionSnapshot(
            owner = owner,
            records = emptyMap(),
            pendingOutbox = emptyMap(),
            deadLetterOutbox = emptyMap(),
            syncStatus = if (owner is OwnerScope.Guest) SyncStatus.LOCAL_ONLY else SyncStatus.SYNCED,
        )
    }
}
