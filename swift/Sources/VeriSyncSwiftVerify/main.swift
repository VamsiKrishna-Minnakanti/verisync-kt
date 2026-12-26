import Foundation
import VeriSyncSwift

private struct TestRecord: Codable, Equatable, Sendable {
    let title: String
    let value: Int
}

private actor ControlledTransport: SyncTransport {
    typealias Payload = TestRecord

    var pushHandler: (@Sendable (OutboxMutation<TestRecord>) async -> PushResult)?
    var fetchHandler: (@Sendable (OwnerScope) async -> FetchResult<TestRecord>)?

    func setPushHandler(_ handler: @escaping @Sendable (OutboxMutation<TestRecord>) async -> PushResult) {
        self.pushHandler = handler
    }

    func setFetchHandler(_ handler: @escaping @Sendable (OwnerScope) async -> FetchResult<TestRecord>) {
        self.fetchHandler = handler
    }

    func push(mutation: OutboxMutation<TestRecord>) async -> PushResult {
        if let pushHandler {
            return await pushHandler(mutation)
        }
        return .acknowledged(revision: mutation.revision)
    }

    func fetchAll(owner: OwnerScope) async -> FetchResult<TestRecord> {
        if let fetchHandler {
            return await fetchHandler(owner)
        }
        return .success(records: [:])
    }
}

private actor AsyncGate {
    private var continuation: CheckedContinuation<Void, Never>?
    private var opened = false

    func wait() async {
        if opened { return }
        await withCheckedContinuation { cont in
            if opened {
                cont.resume()
            } else {
                continuation = cont
            }
        }
    }

    func open() {
        opened = true
        continuation?.resume()
        continuation = nil
    }
}

private func check(_ condition: Bool, _ message: String) {
    if !condition {
        fputs("FAIL: \(message)\n", stderr)
        exit(1)
    }
}

@main
struct VeriSyncSwiftVerify {
    static func main() async throws {
        // 1. Stale ACK revision-token fencing
        do {
            let store = InMemoryPartitionStore<TestRecord>()
            let transport = ControlledTransport()
            let r1Started = AsyncGate()
            let releaseR1 = AsyncGate()

            await transport.setPushHandler { mutation in
                await r1Started.open()
                await releaseR1.wait()
                return .acknowledged(revision: mutation.revision)
            }

            let engine = VeriSyncEngine(store: store, transport: transport)
            try await engine.switchOwner(.authenticated(accountId: "user-a"))
            try await engine.upsertLocal(recordId: "meal-42", payload: TestRecord(title: "Curry R1", value: 540))

            let syncTask = Task { try await engine.syncPending() }
            await r1Started.wait()

            try await engine.upsertLocal(recordId: "meal-42", payload: TestRecord(title: "Curry R2", value: 396))
            await releaseR1.open()
            _ = try await syncTask.value

            let finalState = await engine.state()
            check(finalState.records["meal-42"]?.value == 396, "R2 record should remain")
            check(finalState.pendingOutbox["meal-42"]?.payload?.value == 396, "R2 outbox should remain")
            check(await engine.staleAcksFenced == 1, "Stale ACK should be fenced")
            print("[PASS] Swift 6 stale-ACK revision fencing")
        }

        // 2. Tombstone overlay prevents zombie resurrection
        do {
            let store = InMemoryPartitionStore<TestRecord>()
            let transport = ControlledTransport()
            await transport.setFetchHandler { _ in
                .success(records: [
                    "meal-1": TestRecord(title: "Old Server Meal", value: 400),
                    "meal-2": TestRecord(title: "Kept Server Meal", value: 250),
                ])
            }

            let engine = VeriSyncEngine(store: store, transport: transport)
            try await engine.switchOwner(.authenticated(accountId: "user-a"))
            try await engine.deleteLocal(recordId: "meal-1")

            let refreshed = try await engine.refreshFromRemote()
            check(refreshed.records["meal-1"] == nil, "Deleted record must not resurrect")
            check(refreshed.records["meal-2"]?.value == 250, "Server record kept")
            check(refreshed.pendingOutbox["meal-1"]?.isTombstone == true, "Tombstone preserved")
            print("[PASS] Swift 6 tombstone overlay merge")
        }

        // 3. Shared-device account switch sessionEpoch isolation
        do {
            let store = InMemoryPartitionStore<TestRecord>()
            let transport = ControlledTransport()
            let fetchStarted = AsyncGate()
            let releaseFetch = AsyncGate()

            await transport.setFetchHandler { _ in
                await fetchStarted.open()
                await releaseFetch.wait()
                return .success(records: ["secret-a": TestRecord(title: "User A Private", value: 999)])
            }

            let engine = VeriSyncEngine(store: store, transport: transport)
            try await engine.switchOwner(.authenticated(accountId: "user-a"))

            let refreshTask = Task { try await engine.refreshFromRemote() }
            await fetchStarted.wait()

            try await engine.switchOwner(.authenticated(accountId: "user-b"))
            await releaseFetch.open()
            _ = try await refreshTask.value

            let stateB = await engine.state()
            check(stateB.owner == .authenticated(accountId: "user-b"), "Active owner is User B")
            check(stateB.records["secret-a"] == nil, "User A data must not leak into User B")
            check(await engine.staleSessionResponsesDropped == 1, "Stale session response dropped")
            print("[PASS] Swift 6 sessionEpoch cross-account isolation")
        }

        // 4. HTTP 422 dead-letter quarantine & SQLite WAL restart persistence
        do {
            let tmpDir = FileManager.default.temporaryDirectory
                .appendingPathComponent("verisync-swift-test-\(UUID().uuidString)")
            let dbURL = tmpDir.appendingPathComponent("verisync.sqlite")
            defer { try? FileManager.default.removeItem(at: tmpDir) }

            let store = try SqliteWalPartitionStore<TestRecord>(dbURL: dbURL)
            let transport = ControlledTransport()
            await transport.setPushHandler { mutation in
                if mutation.recordId == "bad-item" {
                    return .permanentFailure(httpStatus: 422, reason: "Schema mismatch")
                }
                return .acknowledged(revision: mutation.revision)
            }

            let engine = VeriSyncEngine(store: store, transport: transport)
            try await engine.switchOwner(.authenticated(accountId: "user-a"))
            try await engine.upsertLocal(recordId: "bad-item", payload: TestRecord(title: "Invalid", value: -1))
            try await engine.upsertLocal(recordId: "good-item", payload: TestRecord(title: "Valid", value: 300))

            let synced = try await engine.syncPending()
            check(synced.pendingOutbox.isEmpty, "Outbox empty after sync + DLQ")
            check(synced.deadLetterOutbox["bad-item"]?.httpStatus == 422, "422 quarantined")

            await store.close()
            let reopened = try SqliteWalPartitionStore<TestRecord>(dbURL: dbURL)
            let loaded = try await reopened.load(owner: .authenticated(accountId: "user-a"))
            check(loaded.records["good-item"]?.value == 300, "Good record survived restart")
            check(loaded.deadLetterOutbox["bad-item"]?.httpStatus == 422, "DLQ survived restart")
            await reopened.close()
            print("[PASS] Swift 6 HTTP 422 dead-letter & SQLite3 WAL restart persistence")
        }

        // 5. Warmed-up 500-record storage benchmark: Atomic JSON vs Apple SQLite3 WAL
        do {
            let tmpDir = FileManager.default.temporaryDirectory
                .appendingPathComponent("verisync-swift-bench-\(UUID().uuidString)")
            defer { try? FileManager.default.removeItem(at: tmpDir) }

            let owner = OwnerScope.authenticated(accountId: "bench-user")
            var seedRecords: [String: TestRecord] = [:]
            for i in 0..<500 {
                seedRecords["rec-\(i)"] = TestRecord(title: "Item \(i)", value: i * 10)
            }
            let initialSnapshot = PartitionSnapshot(owner: owner, records: seedRecords, syncStatus: .synced)

            let jsonStore = try AtomicJsonPartitionStore<TestRecord>(directory: tmpDir.appendingPathComponent("json"))
            let walStore = try SqliteWalPartitionStore<TestRecord>(dbURL: tmpDir.appendingPathComponent("wal/verisync.sqlite"))
            try await jsonStore.save(snapshot: initialSnapshot)
            try await walStore.save(snapshot: initialSnapshot)

            func measureStore<S: PartitionStore>(_ store: S) async throws -> (p50Us: Double, p99Us: Double)
            where S.Payload == TestRecord {
                var snap = initialSnapshot
                for i in 0..<20 {
                    let id = "rec-\(i % 500)"
                    let rec = TestRecord(title: "Warmup \(i)", value: i)
                    var nextRecs = snap.records
                    nextRecs[id] = rec
                    let mut = OutboxMutation(recordId: id, revision: "warm-\(i)", owner: owner, payload: rec, createdAtEpochMs: Int64(i))
                    var nextOut = snap.pendingOutbox
                    nextOut[id] = mut
                    snap = PartitionSnapshot(owner: owner, records: nextRecs, pendingOutbox: nextOut, syncStatus: .syncing)
                    try await store.upsertRecord(updatedSnapshot: snap, recordId: id, record: rec, mutation: mut)
                }

                var timingsUs: [Double] = []
                timingsUs.reserveCapacity(100)
                let clock = ContinuousClock()
                for i in 0..<100 {
                    let id = "rec-\((i + 50) % 500)"
                    let rec = TestRecord(title: "Timed \(i)", value: i + 1000)
                    var nextRecs = snap.records
                    nextRecs[id] = rec
                    let mut = OutboxMutation(recordId: id, revision: "timed-\(i)", owner: owner, payload: rec, createdAtEpochMs: Int64(i))
                    var nextOut = snap.pendingOutbox
                    nextOut[id] = mut
                    snap = PartitionSnapshot(owner: owner, records: nextRecs, pendingOutbox: nextOut, syncStatus: .syncing)

                    let elapsed = try await clock.measure {
                        try await store.upsertRecord(updatedSnapshot: snap, recordId: id, record: rec, mutation: mut)
                    }
                    let comps = elapsed.components
                    let us = Double(comps.seconds) * 1_000_000.0 + Double(comps.attoseconds) / 1_000_000_000_000.0
                    timingsUs.append(us)
                }
                timingsUs.sort()
                return (timingsUs[50], timingsUs[99])
            }

            let jsonRes = try await measureStore(jsonStore)
            let walRes = try await measureStore(walStore)
            await walStore.close()

            let speedup = jsonRes.p50Us / walRes.p50Us
            print(
                String(
                    format: "SWIFT_BENCHMARK_RESULT json_p50=%.2f us json_p99=%.2f us wal_p50=%.2f us wal_p99=%.2f us speedup=%.2fx",
                    jsonRes.p50Us, jsonRes.p99Us, walRes.p50Us, walRes.p99Us, speedup
                )
            )
            check(walRes.p50Us < jsonRes.p50Us, "Expected SQLite WAL p50 < JSON p50")
            print("[PASS] Swift 6 SQLite3 WAL benchmark verified")
        }
    }
}
