package io.github.vamsikrishna.verisync.sync

import kotlinx.serialization.Serializable

/**
 * Durable, revision-fenced offline mutation queued for a specific [OwnerScope.Authenticated].
 *
 * A `null` [payload] represents an explicit deletion tombstone so background snapshot refreshes
 * cannot resurrect locally deleted records before the server acknowledges the delete.
 */
@Serializable
data class OutboxMutation<T>(
    val recordId: String,
    val revision: String,
    val owner: OwnerScope.Authenticated,
    val payload: T?,
    val createdAtEpochMs: Long,
) {
    init {
        require(recordId.isNotBlank()) { "recordId must not be blank" }
        require(revision.isNotBlank()) { "revision must not be blank" }
        require(createdAtEpochMs >= 0L) { "createdAtEpochMs must be >= 0" }
    }

    /** True when this mutation deletes [recordId] on the server. */
    val isTombstone: Boolean
        get() = payload == null
}

@Serializable
enum class SyncStatus {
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
data class PartitionSnapshot<T>(
    val owner: OwnerScope,
    val records: Map<String, T> = emptyMap(),
    val pendingOutbox: Map<String, OutboxMutation<T>> = emptyMap(),
    val syncStatus: SyncStatus = if (owner is OwnerScope.Guest) SyncStatus.LOCAL_ONLY else SyncStatus.SYNCED,
) {
    companion object {
        fun <T> empty(owner: OwnerScope): PartitionSnapshot<T> = PartitionSnapshot(
            owner = owner,
            records = emptyMap(),
            pendingOutbox = emptyMap(),
            syncStatus = if (owner is OwnerScope.Guest) SyncStatus.LOCAL_ONLY else SyncStatus.SYNCED,
        )
    }
}
