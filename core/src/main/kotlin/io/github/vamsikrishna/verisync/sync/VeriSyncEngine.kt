package io.github.vamsikrishna.verisync.sync

import io.github.vamsikrishna.verisync.telemetry.VeriSyncTelemetry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import kotlin.random.Random

/**
 * Conflict resolution policy during the explicit guest-to-authenticated claim ceremony.
 */
public enum class GuestClaimConflictPolicy {
    KEEP_ACCOUNT_EXISTING,
    OVERWRITE_WITH_GUEST,
}

/**
 * Summary returned after executing [VeriSyncEngine.claimGuestRecordsIntoActiveAccount].
 */
public data class GuestClaimResult(
    public val importedCount: Int,
    public val skippedConflictCount: Int,
)

/**
 * Revision-fenced, owner-isolated offline synchronization engine with exponential backoff
 * and poison-pill dead-letter quarantine.
 */
public class VeriSyncEngine<T>(
    private val store: PartitionStore<T>,
    private val transport: SyncTransport<T>,
    private val retryPolicy: RetryBackoffPolicy = RetryBackoffPolicy.IMMEDIATE,
    private val telemetry: VeriSyncTelemetry? = null,
    private val clockEpochMs: () -> Long = { System.currentTimeMillis() },
    private val revisionGenerator: () -> String = { UUID.randomUUID().toString() },
    private val jitterRandom: Random = Random.Default,
) {
    private val stateMutex = Mutex()
    private var sessionEpoch: Long = 0L

    private val _state = MutableStateFlow<PartitionSnapshot<T>>(PartitionSnapshot.empty(OwnerScope.Guest))
    public val state: StateFlow<PartitionSnapshot<T>> = _state.asStateFlow()

    /**
     * Switches the active partition to [owner], incrementing the session epoch so any
     * in-flight network responses from the previous owner are fenced off and discarded.
     */
    public suspend fun switchOwner(owner: OwnerScope): PartitionSnapshot<T> = stateMutex.withLock {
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
     * if authenticated, queues a fresh revision-fenced [OutboxMutation] (clearing any prior
     * dead-letter quarantine for [recordId]).
     */
    public suspend fun upsert(recordId: String, record: T): PartitionSnapshot<T> = stateMutex.withLock {
        require(recordId.isNotBlank()) { "recordId must not be blank" }
        val current = _state.value
        val nextRecords = LinkedHashMap(current.records).apply { put(recordId, record) }
        val nextOutbox = LinkedHashMap(current.pendingOutbox)
        val nextDeadLetters = LinkedHashMap(current.deadLetterOutbox)

        val owner = current.owner
        var queuedMutation: OutboxMutation<T>? = null
        if (owner is OwnerScope.Authenticated) {
            queuedMutation = OutboxMutation(
                recordId = recordId,
                revision = revisionGenerator(),
                owner = owner,
                payload = record,
                createdAtEpochMs = clockEpochMs(),
            )
            nextOutbox[recordId] = queuedMutation
            nextDeadLetters.remove(recordId)
        }

        val updated = current.copy(
            records = nextRecords,
            pendingOutbox = nextOutbox,
            deadLetterOutbox = nextDeadLetters,
        )
        store.upsertRecord(updated, recordId, record, queuedMutation)
        _state.value = updated
        if (queuedMutation != null) {
            telemetry?.recordOfflineMutationQueued()
        }
        updated
    }

    /**
     * Deletes [recordId] from the active owner's partition and, if authenticated, queues
     * a tombstone (`payload = null`) [OutboxMutation] so remote refreshes cannot resurrect it.
     */
    public suspend fun delete(recordId: String): PartitionSnapshot<T> = stateMutex.withLock {
        require(recordId.isNotBlank()) { "recordId must not be blank" }
        val current = _state.value
        val nextRecords = LinkedHashMap(current.records).apply { remove(recordId) }
        val nextOutbox = LinkedHashMap(current.pendingOutbox)
        val nextDeadLetters = LinkedHashMap(current.deadLetterOutbox)

        val owner = current.owner
        var tombstone: OutboxMutation<T>? = null
        if (owner is OwnerScope.Authenticated) {
            tombstone = OutboxMutation(
                recordId = recordId,
                revision = revisionGenerator(),
                owner = owner,
                payload = null,
                createdAtEpochMs = clockEpochMs(),
            )
            nextOutbox[recordId] = tombstone
            nextDeadLetters.remove(recordId)
        }

        val updated = current.copy(
            records = nextRecords,
            pendingOutbox = nextOutbox,
            deadLetterOutbox = nextDeadLetters,
        )
        store.deleteRecord(updated, recordId, tombstone)
        _state.value = updated
        if (tombstone != null) {
            telemetry?.recordOfflineMutationQueued()
        }
        updated
    }

    /**
     * Flushes eligible [OutboxMutation] entries for the active authenticated owner.
     *
     * @param ignoreBackoff When `false`, skips mutations whose `nextRetryAtEpochMs` is in the future.
     */
    public suspend fun flushOutbox(ignoreBackoff: Boolean = false): PartitionSnapshot<T> {
        val now = clockEpochMs()
        val (owner, epoch, mutationsToPush) = stateMutex.withLock {
            val current = _state.value
            val authOwner = current.owner as? OwnerScope.Authenticated ?: return current
            if (current.pendingOutbox.isEmpty()) {
                val synced = current.copy(syncStatus = SyncStatus.SYNCED)
                if (synced != current) {
                    store.updateSyncStatus(synced, SyncStatus.SYNCED)
                    _state.value = synced
                }
                return synced
            }
            val eligible = current.pendingOutbox.values.filter {
                ignoreBackoff || it.nextRetryAtEpochMs <= now
            }
            if (eligible.isEmpty()) {
                return current
            }
            val syncing = current.copy(syncStatus = SyncStatus.SYNCING)
            _state.value = syncing
            Triple(authOwner, sessionEpoch, eligible)
        }

        var authExpired = false
        var hadTransientError = false

        for (mutation in mutationsToPush) {
            val stillValidEpoch = stateMutex.withLock {
                sessionEpoch == epoch && _state.value.owner == owner
            }
            if (!stillValidEpoch) {
                telemetry?.recordCrossAccountResponseDiscarded()
                return _state.value
            }

            when (val result = transport.pushMutation(owner, mutation)) {
                is PushResult.Acknowledged -> {
                    var staleFenced = false
                    var syncedOk = false
                    var crossAccountDropped = false
                    stateMutex.withLock {
                        if (sessionEpoch != epoch || _state.value.owner != owner) {
                            crossAccountDropped = true
                            return@withLock
                        }
                        val current = _state.value
                        val latestQueued = current.pendingOutbox[mutation.recordId]
                        if (latestQueued != null &&
                            latestQueued.revision == mutation.revision &&
                            result.revision == mutation.revision
                        ) {
                            val nextOutbox = LinkedHashMap(current.pendingOutbox).apply {
                                remove(mutation.recordId)
                            }
                            val updated = current.copy(pendingOutbox = nextOutbox)
                            store.acknowledgeMutation(updated, mutation.recordId)
                            _state.value = updated
                            syncedOk = true
                        } else {
                            staleFenced = true
                        }
                    }
                    if (crossAccountDropped) telemetry?.recordCrossAccountResponseDiscarded()
                    if (staleFenced) telemetry?.recordStaleAckFenced()
                    if (syncedOk) telemetry?.recordOfflineMutationSynced()
                }
                is PushResult.PermanentRejection -> {
                    var quarantined = false
                    stateMutex.withLock {
                        if (sessionEpoch != epoch || _state.value.owner != owner) return@withLock
                        val current = _state.value
                        val latestQueued = current.pendingOutbox[mutation.recordId]
                        if (latestQueued != null && latestQueued.revision == mutation.revision) {
                            val deadLetter = DeadLetterMutation(
                                mutation = latestQueued,
                                httpStatus = result.httpStatus,
                                reason = result.reason,
                                quarantinedAtEpochMs = clockEpochMs(),
                            )
                            val nextOutbox = LinkedHashMap(current.pendingOutbox).apply {
                                remove(mutation.recordId)
                            }
                            val nextDeadLetters = LinkedHashMap(current.deadLetterOutbox).apply {
                                put(mutation.recordId, deadLetter)
                            }
                            val updated = current.copy(
                                pendingOutbox = nextOutbox,
                                deadLetterOutbox = nextDeadLetters,
                            )
                            store.quarantineDeadLetter(updated, deadLetter)
                            _state.value = updated
                            quarantined = true
                        }
                    }
                    if (quarantined) telemetry?.recordDeadLetterQuarantined()
                }
                is PushResult.Unauthorized -> {
                    authExpired = true
                    telemetry?.recordAuthExpiredPreserved()
                    break
                }
                is PushResult.TransientFailure -> {
                    hadTransientError = true
                    var quarantinedByAttempts = false
                    stateMutex.withLock {
                        if (sessionEpoch != epoch || _state.value.owner != owner) return@withLock
                        val current = _state.value
                        val latestQueued = current.pendingOutbox[mutation.recordId]
                        if (latestQueued != null && latestQueued.revision == mutation.revision) {
                            val nextAttempt = latestQueued.attemptCount + 1
                            val ts = clockEpochMs()
                            if (nextAttempt >= retryPolicy.maxTransientAttempts) {
                                val deadLetter = DeadLetterMutation(
                                    mutation = latestQueued.copy(attemptCount = nextAttempt),
                                    httpStatus = 503,
                                    reason = "Exceeded maxTransientAttempts (${retryPolicy.maxTransientAttempts}): ${result.reason}",
                                    quarantinedAtEpochMs = ts,
                                )
                                val nextOutbox = LinkedHashMap(current.pendingOutbox).apply {
                                    remove(mutation.recordId)
                                }
                                val nextDeadLetters = LinkedHashMap(current.deadLetterOutbox).apply {
                                    put(mutation.recordId, deadLetter)
                                }
                                val updated = current.copy(
                                    pendingOutbox = nextOutbox,
                                    deadLetterOutbox = nextDeadLetters,
                                )
                                store.quarantineDeadLetter(updated, deadLetter)
                                _state.value = updated
                                quarantinedByAttempts = true
                            } else {
                                val delayMs = retryPolicy.computeDelayMs(nextAttempt, jitterRandom)
                                val backedOff = latestQueued.copy(
                                    attemptCount = nextAttempt,
                                    nextRetryAtEpochMs = ts + delayMs,
                                )
                                val nextOutbox = LinkedHashMap(current.pendingOutbox).apply {
                                    put(mutation.recordId, backedOff)
                                }
                                val updated = current.copy(pendingOutbox = nextOutbox)
                                store.updateOutboxMutation(updated, backedOff)
                                _state.value = updated
                            }
                        }
                    }
                    if (quarantinedByAttempts) telemetry?.recordDeadLetterQuarantined()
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
                else -> SyncStatus.SYNCING
            }
            val updated = current.copy(syncStatus = finalStatus)
            store.updateSyncStatus(updated, finalStatus)
            _state.value = updated
            updated
        }
    }

    /**
     * Requeues a previously quarantined [DeadLetterMutation] with a fresh revision token
     * (e.g., after a user fixes a validation error or a backend schema rolls out).
     */
    public suspend fun requeueDeadLetter(recordId: String): Boolean = stateMutex.withLock {
        val current = _state.value
        val authOwner = current.owner as? OwnerScope.Authenticated ?: return@withLock false
        val deadLetter = current.deadLetterOutbox[recordId] ?: return@withLock false
        val refreshed = deadLetter.mutation.copy(
            revision = revisionGenerator(),
            owner = authOwner,
            attemptCount = 0,
            nextRetryAtEpochMs = 0L,
            createdAtEpochMs = clockEpochMs(),
        )
        val nextRecords = LinkedHashMap(current.records).apply {
            if (refreshed.payload != null) put(recordId, refreshed.payload) else remove(recordId)
        }
        val nextOutbox = LinkedHashMap(current.pendingOutbox).apply { put(recordId, refreshed) }
        val nextDeadLetters = LinkedHashMap(current.deadLetterOutbox).apply { remove(recordId) }
        val updated = current.copy(
            records = nextRecords,
            pendingOutbox = nextOutbox,
            deadLetterOutbox = nextDeadLetters,
        )
        store.save(updated)
        _state.value = updated
        true
    }

    /**
     * Fetches the authoritative remote snapshot for the active authenticated owner and merges it
     * using a **tombstone-safe pending overlay**.
     */
    public suspend fun refreshFromRemote(): PartitionSnapshot<T> {
        val (owner, epoch) = stateMutex.withLock {
            val current = _state.value
            val authOwner = current.owner as? OwnerScope.Authenticated ?: return current
            _state.value = current.copy(syncStatus = SyncStatus.SYNCING)
            authOwner to sessionEpoch
        }

        val fetchResult = transport.fetchRemoteSnapshot(owner)

        var crossAccountDropped = false
        var authExpired = false
        val resultSnapshot = stateMutex.withLock {
            if (sessionEpoch != epoch || _state.value.owner != owner) {
                crossAccountDropped = true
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
                is FetchResult.Unauthorized -> {
                    authExpired = true
                    current.copy(syncStatus = SyncStatus.AUTH_EXPIRED)
                }
                is FetchResult.TransientFailure -> current.copy(syncStatus = SyncStatus.ERROR)
            }

            store.save(updated)
            _state.value = updated
            updated
        }
        if (crossAccountDropped) telemetry?.recordCrossAccountResponseDiscarded()
        if (authExpired) telemetry?.recordAuthExpiredPreserved()
        return resultSnapshot
    }

    /**
     * Explicitly imports records stored in [OwnerScope.Guest] into the currently active
     * [OwnerScope.Authenticated] partition, persisting the authenticated account BEFORE
     * clearing guest storage.
     */
    public suspend fun claimGuestRecordsIntoActiveAccount(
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
        val nextDeadLetters = LinkedHashMap(current.deadLetterOutbox)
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
            nextDeadLetters.remove(recordId)
            imported += 1
        }

        val updatedAccount = current.copy(
            records = nextRecords,
            pendingOutbox = nextOutbox,
            deadLetterOutbox = nextDeadLetters,
        )
        store.save(updatedAccount)
        store.clear(OwnerScope.Guest)
        _state.value = updatedAccount

        GuestClaimResult(importedCount = imported, skippedConflictCount = skipped)
    }
}
