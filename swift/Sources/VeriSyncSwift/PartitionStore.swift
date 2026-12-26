import Foundation

/// Pluggable durable persistence contract for isolated OwnerScope partitions.
public protocol PartitionStore<Payload>: Sendable {
    associatedtype Payload: Codable & Sendable & Equatable

    func load(owner: OwnerScope) async throws -> PartitionSnapshot<Payload>
    func save(snapshot: PartitionSnapshot<Payload>) async throws
    func clear(owner: OwnerScope) async throws

    func upsertRecord(
        updatedSnapshot: PartitionSnapshot<Payload>,
        recordId: String,
        record: Payload,
        mutation: OutboxMutation<Payload>?
    ) async throws

    func deleteRecord(
        updatedSnapshot: PartitionSnapshot<Payload>,
        recordId: String,
        tombstone: OutboxMutation<Payload>?
    ) async throws

    func acknowledgeMutation(
        updatedSnapshot: PartitionSnapshot<Payload>,
        recordId: String
    ) async throws

    func quarantineDeadLetter(
        updatedSnapshot: PartitionSnapshot<Payload>,
        deadLetter: DeadLetterMutation<Payload>
    ) async throws

    func updateSyncStatus(
        updatedSnapshot: PartitionSnapshot<Payload>,
        status: SyncStatus
    ) async throws
}

public extension PartitionStore {
    func upsertRecord(
        updatedSnapshot: PartitionSnapshot<Payload>,
        recordId: String,
        record: Payload,
        mutation: OutboxMutation<Payload>?
    ) async throws {
        try await save(snapshot: updatedSnapshot)
    }

    func deleteRecord(
        updatedSnapshot: PartitionSnapshot<Payload>,
        recordId: String,
        tombstone: OutboxMutation<Payload>?
    ) async throws {
        try await save(snapshot: updatedSnapshot)
    }

    func acknowledgeMutation(
        updatedSnapshot: PartitionSnapshot<Payload>,
        recordId: String
    ) async throws {
        try await save(snapshot: updatedSnapshot)
    }

    func quarantineDeadLetter(
        updatedSnapshot: PartitionSnapshot<Payload>,
        deadLetter: DeadLetterMutation<Payload>
    ) async throws {
        try await save(snapshot: updatedSnapshot)
    }

    func updateSyncStatus(
        updatedSnapshot: PartitionSnapshot<Payload>,
        status: SyncStatus
    ) async throws {
        try await save(snapshot: updatedSnapshot)
    }
}

/// Actor-isolated in-memory PartitionStore for deterministic unit and concurrency tests.
public actor InMemoryPartitionStore<Payload: Codable & Sendable & Equatable>: PartitionStore {
    private var partitions: [String: PartitionSnapshot<Payload>] = [:]

    public init() {}

    public func load(owner: OwnerScope) async throws -> PartitionSnapshot<Payload> {
        partitions[owner.partitionKey] ?? .empty(owner: owner)
    }

    public func save(snapshot: PartitionSnapshot<Payload>) async throws {
        partitions[snapshot.owner.partitionKey] = snapshot
    }

    public func clear(owner: OwnerScope) async throws {
        partitions.removeValue(forKey: owner.partitionKey)
    }
}

/// Per-owner JSON snapshot PartitionStore using Foundation atomic file replacement.
/// Rewrites the entire partition on every write (O(N) serialization).
public actor AtomicJsonPartitionStore<Payload: Codable & Sendable & Equatable>: PartitionStore {
    private let directory: URL
    private let encoder = JSONEncoder()
    private let decoder = JSONDecoder()

    public init(directory: URL) throws {
        self.directory = directory
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    }

    public func load(owner: OwnerScope) async throws -> PartitionSnapshot<Payload> {
        let url = partitionURL(for: owner)
        guard FileManager.default.fileExists(atPath: url.path) else {
            return .empty(owner: owner)
        }
        let data = try Data(contentsOf: url)
        return try decoder.decode(PartitionSnapshot<Payload>.self, from: data)
    }

    public func save(snapshot: PartitionSnapshot<Payload>) async throws {
        let url = partitionURL(for: snapshot.owner)
        let data = try encoder.encode(snapshot)
        try data.write(to: url, options: .atomic)
    }

    public func clear(owner: OwnerScope) async throws {
        let url = partitionURL(for: owner)
        if FileManager.default.fileExists(atPath: url.path) {
            try FileManager.default.removeItem(at: url)
        }
    }

    private func partitionURL(for owner: OwnerScope) -> URL {
        directory.appendingPathComponent("\(owner.partitionKey).json")
    }
}
