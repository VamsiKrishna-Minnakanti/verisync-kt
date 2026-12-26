# VeriSync v0.2.0 Deterministic Chaos, Scaling & Latency Benchmark Report

- **Generated (UTC):** `2026-12-26T01:41:19.671933Z`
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

## 2. Hot-Path Latency & Storage Scaling (500-Record Partition)

| Operation | Samples | p50 (µs) | p99 (µs) |
| :--- | ---: | ---: | ---: |
| Epistemic confirmAxis + Interval + ExportSafetyGate | 10,000 | 1.17 µs | 2.46 µs |
| EpistemicAuditChain.appendTransition (SHA-256) | 1,000 | 59.12 µs | 453.42 µs |
| EpistemicAuditChain.verifyIntegrity (1,000 SHA-256 entries) | 20 | 19256.17 µs | 28869.75 µs |
| Upsert @ 500 records — AtomicFilePartitionStore O(N) JSON | 100 | 768.71 µs | 1522.92 µs |
| Upsert @ 500 records — SqliteWalPartitionStore WAL | 100 | 119.17 µs | 192.75 µs |
