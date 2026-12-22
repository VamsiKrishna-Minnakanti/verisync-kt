# Changelog

All notable changes to `verisync-kt` are documented in this file.

## [0.1.0] - 2026-12-21

### Added
- **`:core` (`io.github.vamsikrishna.verisync:verisync-core:0.1.0`)**
  - Multi-axis epistemic provenance lattice (`ProvenanceAxis`, `VerificationState`, `UncertaintyInterval`, `EpistemicLattice`, `EpistemicRecord`) preventing confirmation conflation across orthogonal AI-estimated dimensions.
  - Deterministic clinical & AI-coaching safety gate (`ExportSafetyGate`, `ExportPolicy.CLINICAL_HEALTH_STORE`, `ExportPolicy.AI_COACH_RECOMMENDATION`).
  - Revision-fenced, owner-isolated offline synchronization engine (`OwnerScope`, `OutboxMutation`, `PartitionStore`, `InMemoryPartitionStore`, `AtomicFilePartitionStore`, `SyncTransport`, `VeriSyncEngine`) with stale-ACK fencing, tombstone-safe pending-overlay merges, mid-flight account-switch / `401` epoch fencing, and atomic guest-to-account claim ceremony.
  - Zero-PII aggregate telemetry recorder (`VeriSyncTelemetry`, `TelemetrySnapshot`).
- **`:health-adapter` (`io.github.vamsikrishna.verisync:verisync-health-adapter:0.1.0`)**
  - Nutrition & Health Connect / HealthKit export adapter (`MealRecord`, `MealPlateItem`, `MealEpistemicAdapter`) compounding portion × density × oil uncertainty intervals and tracking exact user calorie-correction deltas.
- **`:benchmarks`**
  - Reproducible 10,000-cycle deterministic chaos & latency benchmark harness (`BenchmarkRunnerKt`, `NaiveClientBaseline`) with published JSON and Markdown reports.
- **Packaging & CI**
  - Apache 2.0 `LICENSE`, `maven-publish` configuration for `:core` and `:health-adapter`, and GitHub Actions CI (`.github/workflows/ci.yml`).
