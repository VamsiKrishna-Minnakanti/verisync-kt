import Foundation
import SQLite3

public enum SqliteStoreError: Error, LocalizedError {
    case openFailed(String)
    case execFailed(String)
    case prepareFailed(String)
    case stepFailed(String)

    public var errorDescription: String? {
        switch self {
        case .openFailed(let m): return "SQLite open failed: \(m)"
        case .execFailed(let m): return "SQLite exec failed: \(m)"
        case .prepareFailed(let m): return "SQLite prepare failed: \(m)"
        case .stepFailed(let m): return "SQLite step failed: \(m)"
        }
    }
}

private let SQLITE_TRANSIENT_DESTRUCTOR = unsafeBitCast(-1, to: sqlite3_destructor_type.self)

/// Actor-isolated, indexed row-level SQLite PartitionStore running in Write-Ahead Logging (WAL) mode
/// using Apple's system libsqlite3 on iOS 15+ and macOS 13+.
///
/// Every record write, deletion tombstone, acknowledgment, and dead-letter transition executes in a
/// single `BEGIN IMMEDIATE ... COMMIT` transaction pairing local record state with outbox metadata.
public actor SqliteWalPartitionStore<Payload: Codable & Sendable & Equatable>: PartitionStore {
    nonisolated(unsafe) private var db: OpaquePointer?
    private let encoder = JSONEncoder()
    private let decoder = JSONDecoder()

    public init(dbURL: URL) throws {
        let parent = dbURL.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: parent, withIntermediateDirectories: true)

        var handle: OpaquePointer?
        let flags = SQLITE_OPEN_CREATE | SQLITE_OPEN_READWRITE | SQLITE_OPEN_FULLMUTEX
        let rc = sqlite3_open_v2(dbURL.path, &handle, flags, nil)
        guard rc == SQLITE_OK, let opened = handle else {
            let msg = handle.flatMap { String(cString: sqlite3_errmsg($0)) } ?? "code \(rc)"
            if let handle { sqlite3_close(handle) }
            throw SqliteStoreError.openFailed(msg)
        }
        self.db = opened

        try Self.execSql(opened, "PRAGMA journal_mode=WAL;")
        try Self.execSql(opened, "PRAGMA synchronous=NORMAL;")
        try Self.execSql(opened, "PRAGMA foreign_keys=ON;")
        try Self.execSql(opened, "PRAGMA busy_timeout=5000;")
        try Self.execSql(
            opened,
            """
            CREATE TABLE IF NOT EXISTS partition_meta (
                partition_key TEXT PRIMARY KEY NOT NULL,
                sync_status TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS records (
                partition_key TEXT NOT NULL,
                record_id TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                PRIMARY KEY (partition_key, record_id)
            );
            CREATE TABLE IF NOT EXISTS outbox_mutations (
                partition_key TEXT NOT NULL,
                record_id TEXT NOT NULL,
                mutation_json TEXT NOT NULL,
                PRIMARY KEY (partition_key, record_id)
            );
            CREATE TABLE IF NOT EXISTS dead_letter_outbox (
                partition_key TEXT NOT NULL,
                record_id TEXT NOT NULL,
                dead_letter_json TEXT NOT NULL,
                PRIMARY KEY (partition_key, record_id)
            );
            """
        )
    }

    deinit {
        if let db {
            sqlite3_close(db)
        }
    }

    public func close() {
        if let db {
            sqlite3_close(db)
            self.db = nil
        }
    }

    public func load(owner: OwnerScope) async throws -> PartitionSnapshot<Payload> {
        let db = try requireDb()
        let pk = owner.partitionKey

        var status: SyncStatus = (owner == .guest) ? .localOnly : .synced
        try query(db, "SELECT sync_status FROM partition_meta WHERE partition_key = ?", bindings: [pk]) { stmt in
            if let raw = Self.columnText(stmt, 0), let parsed = SyncStatus(rawValue: raw) {
                status = parsed
            }
        }

        var records: [String: Payload] = [:]
        try query(db, "SELECT record_id, payload_json FROM records WHERE partition_key = ?", bindings: [pk]) { stmt in
            if let id = Self.columnText(stmt, 0), let raw = Self.columnText(stmt, 1) {
                records[id] = try decoder.decode(Payload.self, from: Data(raw.utf8))
            }
        }

        var outbox: [String: OutboxMutation<Payload>] = [:]
        try query(db, "SELECT record_id, mutation_json FROM outbox_mutations WHERE partition_key = ?", bindings: [pk]) { stmt in
            if let id = Self.columnText(stmt, 0), let raw = Self.columnText(stmt, 1) {
                outbox[id] = try decoder.decode(OutboxMutation<Payload>.self, from: Data(raw.utf8))
            }
        }

        var deadLetters: [String: DeadLetterMutation<Payload>] = [:]
        try query(db, "SELECT record_id, dead_letter_json FROM dead_letter_outbox WHERE partition_key = ?", bindings: [pk]) { stmt in
            if let id = Self.columnText(stmt, 0), let raw = Self.columnText(stmt, 1) {
                deadLetters[id] = try decoder.decode(DeadLetterMutation<Payload>.self, from: Data(raw.utf8))
            }
        }

        return PartitionSnapshot(
            owner: owner,
            records: records,
            pendingOutbox: outbox,
            deadLetterOutbox: deadLetters,
            syncStatus: status
        )
    }

    public func save(snapshot: PartitionSnapshot<Payload>) async throws {
        let db = try requireDb()
        let pk = snapshot.owner.partitionKey
        try inImmediateTransaction(db) {
            try upsertStatus(db, pk: pk, status: snapshot.syncStatus)
            try runUpdate(db, "DELETE FROM records WHERE partition_key = ?", bindings: [pk])
            for (id, record) in snapshot.records {
                let encoded = try encodeString(record)
                try runUpdate(
                    db,
                    "INSERT INTO records(partition_key, record_id, payload_json) VALUES (?, ?, ?)",
                    bindings: [pk, id, encoded]
                )
            }
            try runUpdate(db, "DELETE FROM outbox_mutations WHERE partition_key = ?", bindings: [pk])
            for (id, mut) in snapshot.pendingOutbox {
                let encoded = try encodeString(mut)
                try runUpdate(
                    db,
                    "INSERT INTO outbox_mutations(partition_key, record_id, mutation_json) VALUES (?, ?, ?)",
                    bindings: [pk, id, encoded]
                )
            }
            try runUpdate(db, "DELETE FROM dead_letter_outbox WHERE partition_key = ?", bindings: [pk])
            for (id, dl) in snapshot.deadLetterOutbox {
                let encoded = try encodeString(dl)
                try runUpdate(
                    db,
                    "INSERT INTO dead_letter_outbox(partition_key, record_id, dead_letter_json) VALUES (?, ?, ?)",
                    bindings: [pk, id, encoded]
                )
            }
        }
    }

    public func upsertRecord(
        updatedSnapshot: PartitionSnapshot<Payload>,
        recordId: String,
        record: Payload,
        mutation: OutboxMutation<Payload>?
    ) async throws {
        let db = try requireDb()
        let pk = updatedSnapshot.owner.partitionKey
        let encodedRecord = try encodeString(record)
        let encodedMutation = try mutation.map { try encodeString($0) }

        try inImmediateTransaction(db) {
            try runUpdate(
                db,
                """
                INSERT INTO records(partition_key, record_id, payload_json) VALUES (?, ?, ?)
                ON CONFLICT(partition_key, record_id) DO UPDATE SET payload_json = excluded.payload_json
                """,
                bindings: [pk, recordId, encodedRecord]
            )
            if let encodedMutation {
                try runUpdate(
                    db,
                    """
                    INSERT INTO outbox_mutations(partition_key, record_id, mutation_json) VALUES (?, ?, ?)
                    ON CONFLICT(partition_key, record_id) DO UPDATE SET mutation_json = excluded.mutation_json
                    """,
                    bindings: [pk, recordId, encodedMutation]
                )
                try runUpdate(
                    db,
                    "DELETE FROM dead_letter_outbox WHERE partition_key = ? AND record_id = ?",
                    bindings: [pk, recordId]
                )
            }
            try upsertStatus(db, pk: pk, status: updatedSnapshot.syncStatus)
        }
    }

    public func deleteRecord(
        updatedSnapshot: PartitionSnapshot<Payload>,
        recordId: String,
        tombstone: OutboxMutation<Payload>?
    ) async throws {
        let db = try requireDb()
        let pk = updatedSnapshot.owner.partitionKey
        let encodedTombstone = try tombstone.map { try encodeString($0) }

        try inImmediateTransaction(db) {
            try runUpdate(
                db,
                "DELETE FROM records WHERE partition_key = ? AND record_id = ?",
                bindings: [pk, recordId]
            )
            if let encodedTombstone {
                try runUpdate(
                    db,
                    """
                    INSERT INTO outbox_mutations(partition_key, record_id, mutation_json) VALUES (?, ?, ?)
                    ON CONFLICT(partition_key, record_id) DO UPDATE SET mutation_json = excluded.mutation_json
                    """,
                    bindings: [pk, recordId, encodedTombstone]
                )
                try runUpdate(
                    db,
                    "DELETE FROM dead_letter_outbox WHERE partition_key = ? AND record_id = ?",
                    bindings: [pk, recordId]
                )
            }
            try upsertStatus(db, pk: pk, status: updatedSnapshot.syncStatus)
        }
    }

    public func acknowledgeMutation(
        updatedSnapshot: PartitionSnapshot<Payload>,
        recordId: String
    ) async throws {
        let db = try requireDb()
        let pk = updatedSnapshot.owner.partitionKey
        try inImmediateTransaction(db) {
            try runUpdate(
                db,
                "DELETE FROM outbox_mutations WHERE partition_key = ? AND record_id = ?",
                bindings: [pk, recordId]
            )
            try upsertStatus(db, pk: pk, status: updatedSnapshot.syncStatus)
        }
    }

    public func quarantineDeadLetter(
        updatedSnapshot: PartitionSnapshot<Payload>,
        deadLetter: DeadLetterMutation<Payload>
    ) async throws {
        let db = try requireDb()
        let pk = updatedSnapshot.owner.partitionKey
        let recordId = deadLetter.mutation.recordId
        let encoded = try encodeString(deadLetter)
        try inImmediateTransaction(db) {
            try runUpdate(
                db,
                "DELETE FROM outbox_mutations WHERE partition_key = ? AND record_id = ?",
                bindings: [pk, recordId]
            )
            try runUpdate(
                db,
                """
                INSERT INTO dead_letter_outbox(partition_key, record_id, dead_letter_json) VALUES (?, ?, ?)
                ON CONFLICT(partition_key, record_id) DO UPDATE SET dead_letter_json = excluded.dead_letter_json
                """,
                bindings: [pk, recordId, encoded]
            )
            try upsertStatus(db, pk: pk, status: updatedSnapshot.syncStatus)
        }
    }

    public func updateSyncStatus(
        updatedSnapshot: PartitionSnapshot<Payload>,
        status: SyncStatus
    ) async throws {
        let db = try requireDb()
        let pk = updatedSnapshot.owner.partitionKey
        try inImmediateTransaction(db) {
            try upsertStatus(db, pk: pk, status: status)
        }
    }

    public func clear(owner: OwnerScope) async throws {
        let db = try requireDb()
        let pk = owner.partitionKey
        try inImmediateTransaction(db) {
            try runUpdate(db, "DELETE FROM records WHERE partition_key = ?", bindings: [pk])
            try runUpdate(db, "DELETE FROM outbox_mutations WHERE partition_key = ?", bindings: [pk])
            try runUpdate(db, "DELETE FROM dead_letter_outbox WHERE partition_key = ?", bindings: [pk])
            try runUpdate(db, "DELETE FROM partition_meta WHERE partition_key = ?", bindings: [pk])
        }
    }

    // MARK: - SQLite Helpers

    private func requireDb() throws -> OpaquePointer {
        guard let db else { throw SqliteStoreError.openFailed("Database handle is closed") }
        return db
    }

    private func encodeString<V: Encodable>(_ value: V) throws -> String {
        let data = try encoder.encode(value)
        return String(decoding: data, as: UTF8.self)
    }

    private func inImmediateTransaction(_ db: OpaquePointer, _ block: () throws -> Void) throws {
        try Self.execSql(db, "BEGIN IMMEDIATE;")
        do {
            try block()
            try Self.execSql(db, "COMMIT;")
        } catch {
            _ = try? Self.execSql(db, "ROLLBACK;")
            throw error
        }
    }

    private func upsertStatus(_ db: OpaquePointer, pk: String, status: SyncStatus) throws {
        try runUpdate(
            db,
            """
            INSERT INTO partition_meta(partition_key, sync_status) VALUES (?, ?)
            ON CONFLICT(partition_key) DO UPDATE SET sync_status = excluded.sync_status
            """,
            bindings: [pk, status.rawValue]
        )
    }

    private func runUpdate(_ db: OpaquePointer, _ sql: String, bindings: [String]) throws {
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK, let stmt else {
            throw SqliteStoreError.prepareFailed(String(cString: sqlite3_errmsg(db)))
        }
        defer { sqlite3_finalize(stmt) }

        for (idx, value) in bindings.enumerated() {
            sqlite3_bind_text(stmt, Int32(idx + 1), value, -1, SQLITE_TRANSIENT_DESTRUCTOR)
        }
        let rc = sqlite3_step(stmt)
        guard rc == SQLITE_DONE else {
            throw SqliteStoreError.stepFailed(String(cString: sqlite3_errmsg(db)))
        }
    }

    private func query(
        _ db: OpaquePointer,
        _ sql: String,
        bindings: [String],
        row: (OpaquePointer) throws -> Void
    ) throws {
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK, let stmt else {
            throw SqliteStoreError.prepareFailed(String(cString: sqlite3_errmsg(db)))
        }
        defer { sqlite3_finalize(stmt) }

        for (idx, value) in bindings.enumerated() {
            sqlite3_bind_text(stmt, Int32(idx + 1), value, -1, SQLITE_TRANSIENT_DESTRUCTOR)
        }
        while true {
            let rc = sqlite3_step(stmt)
            if rc == SQLITE_ROW {
                try row(stmt)
            } else if rc == SQLITE_DONE {
                break
            } else {
                throw SqliteStoreError.stepFailed(String(cString: sqlite3_errmsg(db)))
            }
        }
    }

    private static func execSql(_ db: OpaquePointer, _ sql: String) throws {
        var errMsg: UnsafeMutablePointer<CChar>?
        let rc = sqlite3_exec(db, sql, nil, nil, &errMsg)
        if rc != SQLITE_OK {
            let message = errMsg.map { String(cString: $0) } ?? "code \(rc)"
            sqlite3_free(errMsg)
            throw SqliteStoreError.execFailed(message)
        }
    }

    private static func columnText(_ stmt: OpaquePointer, _ col: Int32) -> String? {
        guard let ptr = sqlite3_column_text(stmt, col) else { return nil }
        return String(cString: ptr)
    }
}
