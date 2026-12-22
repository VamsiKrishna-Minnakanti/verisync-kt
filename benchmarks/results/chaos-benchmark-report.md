# VeriSync Deterministic Chaos & Latency Benchmark Report

- **Generated (UTC):** `2026-12-22T02:55:49.352406Z`
- **Deterministic Seed:** `20261221`
- **Environment:** Java `17.0.12` on `Mac OS X` (`aarch64`)
- **Total Fault-Injection Cycles:** `10000`

## 1. Fault-Injection Safety Comparison (Naive Baseline vs. VeriSync)

| Scenario | Cycles | Naive Baseline Failures | VeriSync Failures |
| :--- | ---: | ---: | ---: |
| Stale-ACK Mid-Flight Edit Loss | 2,500 | 2,500 (100.00%) | 0 (0.00%) |
| Background Refresh Rollback / Tombstone Resurrection | 2,500 | 2,500 (100.00%) | 0 (0.00%) |
| Mid-Flight Account Switch Cross-Account Leak | 2,000 | 2,000 (100.00%) | 0 (0.00%) |
| AI Confirmation Conflation (Unverified Clinical Export) | 3,000 | 3,000 (100.00%) | 0 (0.00%) |

## 2. Hot-Path Latency

| Operation | Samples | p50 (µs) | p99 (µs) |
| :--- | ---: | ---: | ---: |
| Epistemic confirmAxis + Interval + ExportSafetyGate | 10,000 | 1.21 µs | 3.25 µs |
| VeriSyncEngine.upsert (InMemoryPartitionStore) | 10,000 | 25.92 µs | 94.04 µs |
| VeriSyncEngine.upsert (AtomicFilePartitionStore durable disk) | 500 | 272.75 µs | 907.88 µs |
