import Foundation

/// Actor-isolated, offline-first synchronization engine for iOS and macOS.
///
/// Enforces the four single-device concurrency invariants:
/// 1. Revision-token fencing (stale 200 OK ACKs cannot remove a newer local edit).
/// 2. Tombstone-safe refresh overlay + write-generation fencing against overlapping GET rollbacks.
/// 3. Monotonic sessionEpoch isolation across shared-device account switches.
/// 4. HTTP-aware dead-letter quarantine (401 preserves outbox; 400/422 quarantines without HOL blocking).
public actor VeriSyncEngine<Store: PartitionStore, Transport: SyncTransport>
where Store.Payload == Transport.Payload {
    public typealias Payload = Store.Payload

    private let store: Store
    private let transport: Transport
    private let clockMs: @Sendable () -> Int64
    private let revisionFactory: @Sendable () -> String

    private var currentState: PartitionSnapshot<Payload>
    private var sessionEpoch: Int64 = 0
    private var writeGeneration: Int64 = 0
    public private(set) var staleAcksFenced: Int = 0
    public private(set) var staleSessionResponsesDropped: Int = 0
    public private(set) var staleRefreshesDropped: Int = 0

    public init(
        store: Store,
        transport: Transport,
        initialOwner: OwnerScope = .guest,
        clockMs: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) },
        revisionFactory: @escaping @Sendable () -> String = { UUID().uuidString }
    ) {
        self.store = store
        self.transport = transport
        self.clockMs = clockMs
        self.revisionFactory = revisionFactory
        self.currentState = .empty(owner: initialOwner)
    }

    public func state() -> PartitionSnapshot<Payload> {
        currentState
    }

    @discardableResult
    public func switchOwner(_ owner: OwnerScope) async throws -> PartitionSnapshot<Payload> {
        sessionEpoch += 1
        writeGeneration += 1
        let loaded = try await store.load(owner: owner)
        let normalized: PartitionSnapshot<Payload>
        if owner == .guest {
            normalized = PartitionSnapshot(
                owner: loaded.owner,
                records: loaded.records,
                pendingOutbox: loaded.pendingOutbox,
                deadLetterOutbox: loaded.deadLetterOutbox,
                syncStatus: .localOnly
            )
        } else {
            normalized = loaded
        }
        currentState = normalized
        return normalized
    }

    @discardableResult
    public func upsertLocal(recordId: String, payload: Payload) async throws -> PartitionSnapshot<Payload> {
        writeGeneration += 1
        var nextRecords = currentState.records
        nextRecords[recordId] = payload

        var nextOutbox = currentState.pendingOutbox
        var nextDeadLetters = currentState.deadLetterOutbox
        var createdMutation: OutboxMutation<Payload>? = nil

        if case .authenticated = currentState.owner {
            let mut = OutboxMutation(
                recordId: recordId,
                revision: revisionFactory(),
                owner: currentState.owner,
                payload: payload,
                createdAtEpochMs: clockMs()
            )
            nextOutbox[recordId] = mut
            nextDeadLetters.removeValue(forKey: recordId)
            createdMutation = mut
        }

        let updated = PartitionSnapshot(
            owner: currentState.owner,
            records: nextRecords,
            pendingOutbox: nextOutbox,
            deadLetterOutbox: nextDeadLetters,
            syncStatus: currentState.syncStatus
        )
        try await store.upsertRecord(
            updatedSnapshot: updated,
            recordId: recordId,
            record: payload,
            mutation: createdMutation
        )
        currentState = updated
        return updated
    }

    @discardableResult
    public func deleteLocal(recordId: String) async throws -> PartitionSnapshot<Payload> {
        writeGeneration += 1
        var nextRecords = currentState.records
        nextRecords.removeValue(forKey: recordId)

        var nextOutbox = currentState.pendingOutbox
        var nextDeadLetters = currentState.deadLetterOutbox
        var tombstone: OutboxMutation<Payload>? = nil

        if case .authenticated = currentState.owner {
            let mut = OutboxMutation<Payload>(
                recordId: recordId,
                revision: revisionFactory(),
                owner: currentState.owner,
                payload: nil,
                createdAtEpochMs: clockMs()
            )
            nextOutbox[recordId] = mut
            nextDeadLetters.removeValue(forKey: recordId)
            tombstone = mut
        }

        let updated = PartitionSnapshot(
            owner: currentState.owner,
            records: nextRecords,
            pendingOutbox: nextOutbox,
            deadLetterOutbox: nextDeadLetters,
            syncStatus: currentState.syncStatus
        )
        try await store.deleteRecord(
            updatedSnapshot: updated,
            recordId: recordId,
            tombstone: tombstone
        )
        currentState = updated
        return updated
    }

    @discardableResult
    public func syncPending() async throws -> PartitionSnapshot<Payload> {
        let capturedOwner = currentState.owner
        guard case .authenticated = capturedOwner else {
            return currentState
        }
        let capturedEpoch = sessionEpoch
        let snapshotMutations = Array(currentState.pendingOutbox.values)
        if snapshotMutations.isEmpty {
            return currentState
        }

        for mutation in snapshotMutations {
            // Re-check owner & epoch before launching network call.
            guard currentState.owner == capturedOwner && sessionEpoch == capturedEpoch else {
                staleSessionResponsesDropped += 1
                return currentState
            }

            // Network call suspends outside actor isolation; actor remains reentrant for local edits/account switches.
            let result = await transport.push(mutation: mutation)

            // Re-verify owner & epoch after suspension point.
            guard currentState.owner == capturedOwner && sessionEpoch == capturedEpoch else {
                staleSessionResponsesDropped += 1
                return currentState
            }

            switch result {
            case .acknowledged(let ackRevision):
                if let latestQueued = currentState.pendingOutbox[mutation.recordId],
                   latestQueued.revision == mutation.revision,
                   ackRevision == mutation.revision {
                    writeGeneration += 1
                    var nextOutbox = currentState.pendingOutbox
                    nextOutbox.removeValue(forKey: mutation.recordId)
                    let nextStatus: SyncStatus = nextOutbox.isEmpty ? .synced : .syncing
                    let updated = PartitionSnapshot(
                        owner: currentState.owner,
                        records: currentState.records,
                        pendingOutbox: nextOutbox,
                        deadLetterOutbox: currentState.deadLetterOutbox,
                        syncStatus: nextStatus
                    )
                    try await store.acknowledgeMutation(updatedSnapshot: updated, recordId: mutation.recordId)
                    currentState = updated
                } else {
                    staleAcksFenced += 1
                }

            case .authExpired:
                let updated = PartitionSnapshot(
                    owner: currentState.owner,
                    records: currentState.records,
                    pendingOutbox: currentState.pendingOutbox,
                    deadLetterOutbox: currentState.deadLetterOutbox,
                    syncStatus: .authExpired
                )
                try await store.updateSyncStatus(updatedSnapshot: updated, status: .authExpired)
                currentState = updated
                return updated

            case .permanentFailure(let httpStatus, let reason):
                if let latestQueued = currentState.pendingOutbox[mutation.recordId],
                   latestQueued.revision == mutation.revision {
                    writeGeneration += 1
                    var nextOutbox = currentState.pendingOutbox
                    nextOutbox.removeValue(forKey: mutation.recordId)
                    var nextDead = currentState.deadLetterOutbox
                    let dl = DeadLetterMutation(
                        mutation: mutation,
                        httpStatus: httpStatus,
                        reason: reason,
                        quarantinedAtEpochMs: clockMs()
                    )
                    nextDead[mutation.recordId] = dl
                    let nextStatus: SyncStatus = nextOutbox.isEmpty ? .synced : .syncing
                    let updated = PartitionSnapshot(
                        owner: currentState.owner,
                        records: currentState.records,
                        pendingOutbox: nextOutbox,
                        deadLetterOutbox: nextDead,
                        syncStatus: nextStatus
                    )
                    try await store.quarantineDeadLetter(updatedSnapshot: updated, deadLetter: dl)
                    currentState = updated
                } else {
                    staleAcksFenced += 1
                }

            case .transientFailure:
                let updated = PartitionSnapshot(
                    owner: currentState.owner,
                    records: currentState.records,
                    pendingOutbox: currentState.pendingOutbox,
                    deadLetterOutbox: currentState.deadLetterOutbox,
                    syncStatus: .error
                )
                try await store.updateSyncStatus(updatedSnapshot: updated, status: .error)
                currentState = updated
            }
        }
        return currentState
    }

    @discardableResult
    public func refreshFromRemote() async throws -> PartitionSnapshot<Payload> {
        let capturedOwner = currentState.owner
        guard case .authenticated = capturedOwner else {
            return currentState
        }
        let capturedEpoch = sessionEpoch
        let capturedGeneration = writeGeneration

        let result = await transport.fetchAll(owner: capturedOwner)

        guard currentState.owner == capturedOwner && sessionEpoch == capturedEpoch else {
            staleSessionResponsesDropped += 1
            return currentState
        }

        // Discard overlapping GET if a local write or ACK advanced writeGeneration while GET was in flight.
        guard writeGeneration == capturedGeneration else {
            staleRefreshesDropped += 1
            return currentState
        }

        switch result {
        case .success(let remoteRecords):
            var merged = remoteRecords
            for (recordId, mutation) in currentState.pendingOutbox {
                if let payload = mutation.payload {
                    merged[recordId] = payload
                } else {
                    merged.removeValue(forKey: recordId)
                }
            }
            let updated = PartitionSnapshot(
                owner: currentState.owner,
                records: merged,
                pendingOutbox: currentState.pendingOutbox,
                deadLetterOutbox: currentState.deadLetterOutbox,
                syncStatus: currentState.pendingOutbox.isEmpty ? .synced : currentState.syncStatus
            )
            try await store.save(snapshot: updated)
            currentState = updated
            return updated

        case .authExpired:
            let updated = PartitionSnapshot(
                owner: currentState.owner,
                records: currentState.records,
                pendingOutbox: currentState.pendingOutbox,
                deadLetterOutbox: currentState.deadLetterOutbox,
                syncStatus: .authExpired
            )
            try await store.updateSyncStatus(updatedSnapshot: updated, status: .authExpired)
            currentState = updated
            return updated

        case .transientFailure:
            return currentState
        }
    }

    @discardableResult
    public func requeueDeadLetter(recordId: String) async throws -> PartitionSnapshot<Payload> {
        guard let dl = currentState.deadLetterOutbox[recordId] else {
            return currentState
        }
        writeGeneration += 1
        var nextDead = currentState.deadLetterOutbox
        nextDead.removeValue(forKey: recordId)
        var nextOutbox = currentState.pendingOutbox
        let restored = OutboxMutation(
            recordId: dl.mutation.recordId,
            revision: revisionFactory(),
            owner: dl.mutation.owner,
            payload: dl.mutation.payload,
            createdAtEpochMs: clockMs()
        )
        nextOutbox[recordId] = restored

        var nextRecords = currentState.records
        if let payload = restored.payload {
            nextRecords[recordId] = payload
        } else {
            nextRecords.removeValue(forKey: recordId)
        }

        let updated = PartitionSnapshot(
            owner: currentState.owner,
            records: nextRecords,
            pendingOutbox: nextOutbox,
            deadLetterOutbox: nextDead,
            syncStatus: .syncing
        )
        try await store.save(snapshot: updated)
        currentState = updated
        return updated
    }
}
