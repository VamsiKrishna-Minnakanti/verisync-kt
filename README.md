> **PRIVATE PRE-RELEASE REPOSITORY** — Keep private until patentability / IP review is complete.

# VeriSync (`io.github.vamsikrishna.verisync`)

**Multi-Axis Epistemic Provenance & Revision-Fenced Offline Sync Engine for AI-Assisted Mobile Health and Regulated Systems**

VeriSync is a pure-Kotlin mobile platform SDK designed to eliminate two silent failure modes in AI-assisted mobile applications:

1. **Confirmation Conflation (Silent Hallucination Laundering):** When an LLM estimates multiple dimensions of a health or transaction record (e.g., portion mass, nutritional density per 100g, and latent modifiers such as cooking oil), confirming one dimension (portion weight) must **never** silently mark AI-estimated reference values as verified truth or allow unverified estimates into clinical/health stores (Android Health Connect / Apple HealthKit).
2. **Stale-State Rollbacks & Cross-Account Leakage:** Under flaky mobile connectivity, background refreshes, out-of-order network ACKs, mid-flight `401` token expiry, and shared-device account switches routinely clobber unacknowledged offline edits or leak records across user partitions.

## Modules

- **`:core` (`verisync-core`)** — Domain-agnostic Kotlin core (`kotlinx.coroutines`, `kotlinx.serialization`):
  - `provenance`: Orthogonal `ProvenanceAxis`, `VerificationState`, `UncertaintyInterval`, formal `EpistemicLattice`, `EpistemicRecord`, and deterministic `ExportSafetyGate`.
  - `sync`: `OwnerScope`, revision-fenced `OutboxMutation` with deletion tombstones, pluggable `PartitionStore` (`InMemoryPartitionStore` + crash-safe `AtomicFilePartitionStore`), `SyncTransport`, and `VeriSyncEngine`.
  - `telemetry`: Zero-PII `VeriSyncTelemetry` & `TelemetrySnapshot` measuring quarantined clinical exports, mean AI correction delta, and sync-fence events.
- **`:health-adapter` (`verisync-health-adapter`)** — Reference nutrition & Health Connect / HealthKit export adapter aligned with `/api/mobile/v1` (`MealRecord`, `MealPlateItem`, `MealEpistemicAdapter`).
- **`:benchmarks`** — Reproducible 10,000-cycle deterministic fault-injection chaos harness comparing VeriSync against a conventional naive baseline.

## Reproducible Benchmark Results

Run locally with `./gradlew :benchmarks:run` (`seed = 20261221`, Java `17.0.12`, `Mac OS X aarch64`). Full artifacts: [`benchmarks/results/chaos-benchmark-report.md`](benchmarks/results/chaos-benchmark-report.md) and [`benchmarks/results/chaos-benchmark-results.json`](benchmarks/results/chaos-benchmark-results.json).

### Fault-Injection Safety Comparison (10,000 Deterministic Cycles)

| Scenario | Cycles | Naive Baseline Failures | VeriSync Failures |
| :--- | ---: | ---: | ---: |
| Stale-ACK Mid-Flight Edit Loss | 2,500 | 2,500 (100.00%) | **0 (0.00%)** |
| Background Refresh Rollback / Tombstone Resurrection | 2,500 | 2,500 (100.00%) | **0 (0.00%)** |
| Mid-Flight Account Switch Cross-Account Leak | 2,000 | 2,000 (100.00%) | **0 (0.00%)** |
| AI Confirmation Conflation (Unverified Clinical Export) | 3,000 | 3,000 (100.00%) | **0 (0.00%)** |

### Hot-Path Latency

| Operation | Samples | p50 (µs) | p99 (µs) |
| :--- | ---: | ---: | ---: |
| Epistemic `confirmAxis` + `UncertaintyInterval` + `ExportSafetyGate` | 10,000 | 1.21 µs | 3.25 µs |
| `VeriSyncEngine.upsert` (`InMemoryPartitionStore`) | 10,000 | 25.92 µs | 94.04 µs |
| `VeriSyncEngine.upsert` (`AtomicFilePartitionStore` durable disk) | 500 | 272.75 µs | 907.88 µs |

## Quick Verification & Local Maven Publish

```bash
./gradlew :core:test :health-adapter:test
./gradlew :benchmarks:run
./gradlew :core:publishToMavenLocal :health-adapter:publishToMavenLocal
```
