# Changelog

All notable changes to `verisync-kt` are documented in this file.

## [0.3.0] - 2026-12-25

### Added
- **Native Android SQLite WAL Module (`:android-sqlite` / `AndroidSqliteWalPartitionStore`)**: Implements `PartitionStore<T>` directly on `android.database.sqlite.SQLiteOpenHelper` / `SQLiteDatabase` in WAL mode (`synchronous=NORMAL`, `busy_timeout=5000`, atomic transactions on `Dispatchers.IO`), verified via instrumented tests on Android 13 (API 33, `Pixel_8_API_33` arm64-v8a emulator) — **16.23× faster median writes** (`0.85 ms` vs `13.72 ms` full-file JSON at 500 records).
- **Native Swift 6 Package (`VeriSyncSwift`, `Package.swift`)**: Zero-dependency Swift 6 strict-concurrency `actor VeriSyncEngine<Store, Transport>` + native Apple `libsqlite3` `SqliteWalPartitionStore` for iOS 15+ and macOS 13+, enforcing revision-token fencing, tombstone overlay + `writeGeneration` refresh fencing, monotonic `sessionEpoch` isolation, and HTTP-aware dead-letter quarantine — **23.02× faster median writes** (`51.88 µs` vs `1,193.92 µs` atomic JSON on Apple Silicon).
- **One-Line Cross-Platform Packaging**: Added `jitpack.yml` for Gradle consumers (`verisync-core`, `verisync-health-adapter`, `verisync-android-sqlite`) and root `Package.swift` for Swift Package Manager (`VeriSyncSwift`), plus a macOS Swift 6 CI job in GitHub Actions.

### Fixed
- **Android API 26–33 Compatibility (`AtomicFilePartitionStore`)**: Replaced Java 11 `Files.writeString` / `Files.readString` (API 34+ on Android ART) with `Files.write` / `Files.readAllBytes` so `:core` runs cleanly on Android API 26+.
- **Dead-Letter Recovery & Guest Claim Invariants (`VeriSyncEngine`)**: Fixed two state-consistency edge cases caught by adding randomized `requeueDeadLetter()` fuzzing to `VeriSyncPropertyFuzzTest` (`claimGuestRecordsIntoActiveAccount` clears stale dead-letter entries; `requeueDeadLetter` restores payload/tombstone into `records`).
- **Benchmark Warm-Up & Terminology**: Added symmetric 20-write warm-up loops to JVM storage benchmarks and replaced `O(1)` WAL descriptions with accurate indexed, row-level incremental persistence phrasing.

## [0.2.0] - 2026-12-22

### Added
- **SQLite WAL Storage (`SqliteWalPartitionStore`)**: Row-level ACID `BEGIN IMMEDIATE ... COMMIT` transactions pairing records, outbox mutations, and dead-letter entries in SQLite WAL mode.
- **Poison-Pill Dead-Letter Quarantine & Exponential Backoff (`DeadLetterMutation`, `PushResult.PermanentRejection`, `RetryBackoffPolicy`)**: Quarantines non-retryable `4xx` server rejections into `deadLetterOutbox` to prevent head-of-line queue blocking, with `requeueDeadLetter()` and bounded jittered backoff for transient failures.
- **Tamper-Evident SHA-256 Causal Audit Chain (`EpistemicAuditChain`)**: Zero-dependency hash-chained lineage tracking every `AiEstimated -> UserAdjusted -> ReferenceVerified -> ExportEvaluated` transition with `O(N)` offline `verifyIntegrity()`.
- **4-Macro Uncertainty & Health Connect DTO (`:health-adapter`)**: Compounded `[lower, expected, upper]` interval propagation across `kcal`, `protein`, `carbs`, and `fat`, dynamic AI confidence-margin calibration, and gated `HealthConnectNutritionPayload` (`clientRecordId` + monotonic `clientRecordVersion`).
- **Library Quality & Academic Citation Gates**: Compiler-enforced `kotlin { explicitApi() }`, `sourcesJar` + `javadocJar` publications, a **1,000-step randomized stateful SQLite WAL property fuzzer (`VeriSyncPropertyFuzzTest`)**, `docs/ARCHITECTURE.md`, and `CITATION.cff` (ORCID-linked).

## [0.1.0] - 2026-12-21

### Added
- Initial release of `:core` (`ProvenanceAxis`, `VerificationState`, `UncertaintyInterval`, `EpistemicLattice`, `EpistemicRecord`, `ExportSafetyGate`, `VeriSyncEngine`, `AtomicFilePartitionStore`, `VeriSyncTelemetry`), `:health-adapter`, and `:benchmarks`.
