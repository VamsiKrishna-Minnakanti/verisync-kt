package io.github.vamsikrishna.verisync.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Conflict resolution policy during the explicit guest-to-authenticated claim ceremony.
 */
enum class GuestClaimConflictPolicy {
    /** Keep the authenticated account's existing record when both partitions contain the same ID. */
    KEEP_ACCOUNT_EXISTING,

    /** Overwrite the authenticated account's record with the newly claimed guest record. */
    OVERWRITE_WITH_GUEST,
}

/**
 * Summary returned after executing [VeriSyncEngine.claimGuestRecordsIntoActiveAccount].
 */
data class GuestClaimResult(
    val importedCount: Int,
    val skippedConflictCount: Int,
)

/**
 * Revision-fenced, owner-isolated offline synchronization engine.
 *
 * Guarantees four deterministic safety invariants:
 * 1. **Stale-ACK Revision Fencing:** An in-flight network acknowledgment for revision `R1`
 *    never dequeues a newer offline edit `R2` written while `R1` was in transit.
 * 2. **Tombstone-Safe Pending-Overlay Merge:** Remote snapshot refreshes never roll back
 *    unacknowledged offline edits or resurrect locally deleted tombstones.
 * 3. **Session-Epoch Account & 401 Fencing:** Switching accounts increments a monotonic
 *    session epoch so late network responses from a prior account are silently discarded;
 *    HTTP 401 responses transition to [SyncStatus.AUTH_EXPIRED] without losing queued mutations.
 * 4. **Explicit Guest-to-Owner Claim Ceremony:** Guest records remain isolated in [OwnerScope.Guest]
 *    until explicitly claimed into an authenticated account, persisting the target account
 *    durably before clearing guest storage.
 */
class VeriSyncEngine<T>(
    private val store: PartitionStore<T>,
    private val transport: SyncTransport<T>,
    private val clockEpochMs: () -> Long = { System.currentTimeMillis() },
    private val revisionGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    private val stateMutex = Mutex()
    private var sessionEpoch: Long = 0L

    private val _state = MutableStateFlow<PartitionSnapshot<T>>(PartitionSnapshot.empty(OwnerScope.Guest))
    val state: StateFlow<PartitionSnapshot<T>> = _state.asStateFlow()

    /**
     * Switches the active partition to [owner], incrementing the session epoch so any
     * in-flight network responses from the previous owner are fenced off and discarded.
     */
    suspend fun switchOwner(owner: OwnerScope): PartitionSnapshot<T> = stateMutex.withLock {
        sessionEpoch += 1L
        val loaded = store.load(owner)
        val normalized = if (owner is OwnerScope.Guest) {
            loaded.copy(syncStatus = SyncStatus.LOCAL_ONLY)
        } else {
            loaded
        }
        _state.value = normalized
        normalized
    }

    /**
     * Writes or updates [record] under [recordId] in the active owner's partition and,
     * if authenticated, queues a fresh revision-fenced [OutboxMutation].
     */
    suspend fun upsert(recordId: String, record: T): PartitionSnapshot<T> = stateMutex.withLock {
        require(recordId.isNotBlank()) { "recordId must not be blank" }
        val current = _state.value
        val nextRecords = LinkedHashMap(current.records).apply { put(recordId, record) }
        val nextOutbox = LinkedHashMap(current.pendingOutbox)

        val owner = current.owner
        if (owner is OwnerScope.Authenticated) {
            nextOutbox[recordId] = OutboxMutation(
                recordId = recordId,
                revision = revisionGenerator(),
                owner = owner,
                payload = record,
                createdAtEpochMs = clockEpochMs(),
            )
        }

        val updated = current.copy(records = nextRecords, pendingOutbox = nextOutbox)
        store.save(updated)
        _state.value = updated
        updated
    }

    /**
     * Deletes [recordId] from the active owner's partition and, if authenticated, queues
     * a tombstone (`payload = null`) [OutboxMutation] so remote refreshes cannot resurrect it.
     */
    suspend fun delete(recordId: String): PartitionSnapshot<T> = stateMutex.withLock {
        require(recordId.isNotBlank()) { "recordId must not be blank" }
        val current = _state.value
        val nextRecords = LinkedHashMap(current.records).apply { remove(recordId) }
        val nextOutbox = LinkedHashMap(current.pendingOutbox)

        val owner = current.owner
        if (owner is OwnerScope.Authenticated) {
            nextOutbox[recordId] = OutboxMutation(
                recordId = recordId,
                revision = revisionGenerator(),
                owner = owner,
                payload = null,
                createdAtEpochMs = clockEpochMs(),
            )
        }

        val updated = current.copy(records = nextRecords, pendingOutbox = nextOutbox)
        store.save(updated)
        _state.value = updated
        updated
    }

    /**
     * Flushes all currently queued [OutboxMutation] entries for the active authenticated owner.
     *
     * Network I/O executes **outside** [stateMutex] so offline edits remain non-blocking;
     * acknowledgments are applied only when both `(owner, sessionEpoch)` and the exact
     * mutation `revision` still match.
     */
    suspend fun flushOutbox(): PartitionSnapshot<T> {
        val (owner, epoch, mutationsToPush) = stateMutex.withLock {
            val current = _state.value
            val authOwner = current.owner as? OwnerScope.Authenticated ?: return current
            if (current.pendingOutbox.isEmpty()) {
                val synced = current.copy(syncStatus = SyncStatus.SYNCED)
                if (synced != current) {
                    store.save(synced)
                    _state.value = synced
                }
                return synced
            }
            val syncing = current.copy(syncStatus = SyncStatus.SYNCING)
            _state.value = syncing
            Triple(authOwner, sessionEpoch, current.pendingOutbox.values.toList())
        }

        var authExpired = false
        var hadTransientError = false

        for (mutation in mutationsToPush) {
            // Short-circuit if the active owner or session epoch already changed mid-flush.
            val stillValidEpoch = stateMutex.withLock {
                sessionEpoch == epoch && _state.value.owner == owner
            }
            if (!stillValidEpoch) {
                return _state.value
            }

            when (val result = transport.pushMutation(owner, mutation)) {
                is PushResult.Acknowledged -> {
                    stateMutex.withLock {
                        if (sessionEpoch != epoch || _state.value.owner != owner) return@withLock
                        val current = _state.value
                        val latestQueued = current.pendingOutbox[mutation.recordId]
                        // Stale-ACK fence: only dequeue if the exact revision is still current.
                        if (latestQueued != null &&
                            latestQueued.revision == mutation.revision &&
                            result.revision == mutation.revision
                        ) {
                            val nextOutbox = LinkedHashMap(current.pendingOutbox).apply {
                                remove(mutation.recordId)
                            }
                            val updated = current.copy(pendingOutbox = nextOutbox)
                            store.save(updated)
                            _state.value = updated
                        }
                    }
                }
                is PushResult.Unauthorized -> {
                    authExpired = true
                    break
                }
                is PushResult.TransientFailure -> {
                    hadTransientError = true
                }
            }
        }

        return stateMutex.withLock {
            if (sessionEpoch != epoch || _state.value.owner != owner) {
                return@withLock _state.value
            }
            val current = _state.value
            val finalStatus = when {
                authExpired -> SyncStatus.AUTH_EXPIRED
                hadTransientError -> SyncStatus.ERROR
                current.pendingOutbox.isEmpty() -> SyncStatus.SYNCED
                else -> SyncStatus.SYNCING // Newer mutations arrived while earlier ones flushed.
            }
            val updated = current.copy(syncStatus = finalStatus)
            store.save(updated)
            _state.value = updated
            updated
        }
    }

    /**
     * Fetches the authoritative remote snapshot for the active authenticated owner and merges it
     * using a **tombstone-safe pending overlay**: unacknowledged local edits and deletes always
     * take precedence over older server state.
     */
    suspend fun refreshFromRemote(): PartitionSnapshot<T> {
        val (owner, epoch) = stateMutex.withLock {
            val current = _state.value
            val authOwner = current.owner as? OwnerScope.Authenticated ?: return current
            _state.value = current.copy(syncStatus = SyncStatus.SYNCING)
            authOwner to sessionEpoch
        }

        val fetchResult = transport.fetchRemoteSnapshot(owner)

        return stateMutex.withLock {
            // Session-epoch fence: discard late responses if user switched accounts mid-flight.
            if (sessionEpoch != epoch || _state.value.owner != owner) {
                return@withLock _state.value
            }

            val current = _state.value
            val updated = when (fetchResult) {
                is FetchResult.Success -> {
                    val merged = LinkedHashMap<String, T>(fetchResult.records)
                    for ((recordId, mutation) in current.pendingOutbox) {
                        if (mutation.payload != null) {
                            merged[recordId] = mutation.payload
                        } else {
                            merged.remove(recordId)
                        }
                    }
                    val status = if (current.pendingOutbox.isEmpty()) SyncStatus.SYNCED else SyncStatus.SYNCING
                    current.copy(records = merged, syncStatus = status)
                }
                is FetchResult.Unauthorized -> current.copy(syncStatus = SyncStatus.AUTH_EXPIRED)
                is FetchResult.TransientFailure -> current.copy(syncStatus = SyncStatus.ERROR)
            }

            store.save(updated)
            _state.value = updated
            updated
        }
    }

    /**
     * Explicitly imports records stored in [OwnerScope.Guest] into the currently active
     * [OwnerScope.Authenticated] partition, queuing each imported record in the outbox.
     *
     * Persists the authenticated partition **before** clearing guest storage so a crash
     * mid-claim can never lose user records.
     */
    suspend fun claimGuestRecordsIntoActiveAccount(
        conflictPolicy: GuestClaimConflictPolicy = GuestClaimConflictPolicy.KEEP_ACCOUNT_EXISTING,
    ): GuestClaimResult = stateMutex.withLock {
        val current = _state.value
        val authOwner = current.owner as? OwnerScope.Authenticated
            ?: error("Cannot claim guest records while active owner is Guest")

        val guestSnapshot = store.load(OwnerScope.Guest)
        if (guestSnapshot.records.isEmpty()) {
            return@withLock GuestClaimResult(importedCount = 0, skippedConflictCount = 0)
        }

        val nextRecords = LinkedHashMap(current.records)
        val nextOutbox = LinkedHashMap(current.pendingOutbox)
        var imported = 0
        var skipped = 0

        for ((recordId, guestRecord) in guestSnapshot.records) {
            val hasExisting = nextRecords.containsKey(recordId)
            if (hasExisting && conflictPolicy == GuestClaimConflictPolicy.KEEP_ACCOUNT_EXISTING) {
                skipped += 1
                continue
            }
            nextRecords[recordId] = guestRecord
            nextOutbox[recordId] = OutboxMutation(
                recordId = recordId,
                revision = revisionGenerator(),
                owner = authOwner,
                payload = guestRecord,
                createdAtEpochMs = clockEpochMs(),
            )
            imported += 1
        }

        val updatedAccount = current.copy(records = nextRecords, pendingOutbox = nextOutbox)
        // Durable commit order: persist authenticated account FIRST, clear Guest SECOND.
        store.save(updatedAccount)
        store.clear(OwnerScope.Guest)
        _state.value = updatedAccount

        GuestClaimResult(importedCount = imported, skippedConflictCount = skipped)
    }
}
