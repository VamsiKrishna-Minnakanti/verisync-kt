# Changelog

All notable changes to `verisync-kt` are documented in this file.

## [0.2.0] - 2026-12-22

### Added
- **SQLite WAL `O(1)` Storage (`SqliteWalPartitionStore`)**: Row-level ACID `BEGIN IMMEDIATE ... COMMIT` transactions pairing records, outbox mutations, and dead-letter entries in SQLite WAL mode — **4.87× faster p50 (`181 µs`) and 4.33× faster p99 (`406 µs`)** than `O(N)` full-file JSON snapshots at 500 records.
- **Poison-Pill Dead-Letter Quarantine & Exponential Backoff (`DeadLetterMutation`, `PushResult.PermanentRejection`, `RetryBackoffPolicy`)**: Quarantines non-retryable `4xx` server rejections into `deadLetterOutbox` to prevent head-of-line queue blocking, with `requeueDeadLetter()` and bounded jittered backoff for transient failures.
- **Tamper-Evident SHA-256 Causal Audit Chain (`EpistemicAuditChain`)**: Zero-dependency hash-chained lineage tracking every `AiEstimated -> UserAdjusted -> ReferenceVerified -> ExportEvaluated` transition with `O(N)` offline `verifyIntegrity()`.
- **4-Macro Uncertainty & Health Connect DTO (`:health-adapter`)**: Compounded `[lower, expected, upper]` interval propagation across `kcal`, `protein`, `carbs`, and `fat`, dynamic AI confidence-margin calibration, and gated `HealthConnectNutritionPayload` (`clientRecordId` + monotonic `clientRecordVersion`).
- **Library Quality & Academic Citation Gates**: Compiler-enforced `kotlin { explicitApi() }`, `sourcesJar` + `javadocJar` publications, a **1,000-step randomized stateful SQLite WAL property fuzzer (`VeriSyncPropertyFuzzTest`)**, `docs/ARCHITECTURE.md`, and `CITATION.cff` (ORCID-linked).

## [0.1.0] - 2026-12-21

### Added
- Initial release of `:core` (`ProvenanceAxis`, `VerificationState`, `UncertaintyInterval`, `EpistemicLattice`, `EpistemicRecord`, `ExportSafetyGate`, `VeriSyncEngine`, `AtomicFilePartitionStore`, `VeriSyncTelemetry`), `:health-adapter`, and `:benchmarks`.
