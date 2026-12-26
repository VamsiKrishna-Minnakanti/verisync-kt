import Foundation

/// Strongly-typed storage and synchronization partition owner.
public enum OwnerScope: Codable, Hashable, Sendable {
    case guest
    case authenticated(accountId: String)

    /// Deterministic storage partition key safe for filenames and SQLite primary keys.
    public var partitionKey: String {
        switch self {
        case .guest:
            return "guest"
        case .authenticated(let accountId):
            return "account_\(accountId)"
        }
    }
}

/// Durable, revision-fenced offline mutation queued for an authenticated owner.
/// A `nil` payload represents an explicit deletion tombstone.
public struct OutboxMutation<T: Codable & Sendable & Equatable>: Codable, Equatable, Sendable {
    public let recordId: String
    public let revision: String
    public let owner: OwnerScope
    public let payload: T?
    public let createdAtEpochMs: Int64
    public let attemptCount: Int
    public let nextRetryAtEpochMs: Int64

    public var isTombstone: Bool { payload == nil }

    public init(
        recordId: String,
        revision: String,
        owner: OwnerScope,
        payload: T?,
        createdAtEpochMs: Int64,
        attemptCount: Int = 0,
        nextRetryAtEpochMs: Int64 = 0
    ) {
        self.recordId = recordId
        self.revision = revision
        self.owner = owner
        self.payload = payload
        self.createdAtEpochMs = createdAtEpochMs
        self.attemptCount = attemptCount
        self.nextRetryAtEpochMs = nextRetryAtEpochMs
    }
}

/// Quarantined mutation rejected permanently by the server (e.g., HTTP 400/422)
/// so it never causes head-of-line blocking for valid queued edits.
public struct DeadLetterMutation<T: Codable & Sendable & Equatable>: Codable, Equatable, Sendable {
    public let mutation: OutboxMutation<T>
    public let httpStatus: Int
    public let reason: String
    public let quarantinedAtEpochMs: Int64

    public init(
        mutation: OutboxMutation<T>,
        httpStatus: Int,
        reason: String,
        quarantinedAtEpochMs: Int64
    ) {
        self.mutation = mutation
        self.httpStatus = httpStatus
        self.reason = reason
        self.quarantinedAtEpochMs = quarantinedAtEpochMs
    }
}

public enum SyncStatus: String, Codable, Equatable, Sendable {
    case localOnly = "LOCAL_ONLY"
    case syncing = "SYNCING"
    case synced = "SYNCED"
    case error = "ERROR"
    case authExpired = "AUTH_EXPIRED"
}

/// Immutable point-in-time state of a single OwnerScope partition.
public struct PartitionSnapshot<T: Codable & Sendable & Equatable>: Codable, Equatable, Sendable {
    public let owner: OwnerScope
    public let records: [String: T]
    public let pendingOutbox: [String: OutboxMutation<T>]
    public let deadLetterOutbox: [String: DeadLetterMutation<T>]
    public let syncStatus: SyncStatus

    public init(
        owner: OwnerScope,
        records: [String: T] = [:],
        pendingOutbox: [String: OutboxMutation<T>] = [:],
        deadLetterOutbox: [String: DeadLetterMutation<T>] = [:],
        syncStatus: SyncStatus? = nil
    ) {
        self.owner = owner
        self.records = records
        self.pendingOutbox = pendingOutbox
        self.deadLetterOutbox = deadLetterOutbox
        if let syncStatus {
            self.syncStatus = syncStatus
        } else {
            self.syncStatus = (owner == .guest) ? .localOnly : .synced
        }
    }

    public static func empty(owner: OwnerScope) -> PartitionSnapshot<T> {
        PartitionSnapshot(owner: owner)
    }
}

public enum PushResult: Equatable, Sendable {
    case acknowledged(revision: String)
    case authExpired(httpStatus: Int = 401)
    case permanentFailure(httpStatus: Int, reason: String)
    case transientFailure(reason: String, retryAfterMs: Int64? = nil)
}

public enum FetchResult<T: Codable & Sendable & Equatable>: Equatable, Sendable {
    case success(records: [String: T])
    case authExpired(httpStatus: Int = 401)
    case transientFailure(reason: String)
}

public protocol SyncTransport<Payload>: Sendable {
    associatedtype Payload: Codable & Sendable & Equatable
    func push(mutation: OutboxMutation<Payload>) async -> PushResult
    func fetchAll(owner: OwnerScope) async -> FetchResult<Payload>
}
