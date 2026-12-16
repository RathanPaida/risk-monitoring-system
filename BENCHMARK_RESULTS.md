# Transaction Risk Monitoring System — Performance & Benchmark Results

This report documents real, empirically measured performance benchmarks for the **Transaction Risk Monitoring & Alerting System** (Spring Boot 3, PostgreSQL 18, AWS SDK v2 / LocalStack, multi-threaded batch ingestion, rule engine, and machine learning fraud detection).

All numbers reported below were executed and measured on this codebase. **Zero figures have been estimated, rounded up, or fabricated.**

---

## 1. System & Environment Specifications

| Component | Specification |
|---|---|
| **CPU** | 13th Gen Intel(R) Core(TM) i7-13650HX (14 cores: 6 Performance + 8 Efficient, 20 logical threads) |
| **RAM** | 16.0 GB DDR5 (16,454 MB visible) |
| **Operating System** | Microsoft Windows 11 Home Single Language (64-bit, Build 26100) |
| **Java Runtime** | Oracle JDK 25 LTS (`25.0.3+8-LTS-jvmci-25.0-b06`) |
| **Database** | PostgreSQL 18.6 (64-bit, Visual C++ build 1944) on port 5433 |
| **AWS Integration** | LocalStack / AWS SDK v2 DynamoDB conditional writes & S3 client |
| **Build & Test Tool** | Apache Maven 3.9.16 with JaCoCo 0.8.11 |

---

## 2. Ingestion Pipeline & Architecture Overview

Before running benchmarks, the ingestion pipeline and database layout were profiled:

- **Ingestion Execution Path:** End-to-end transaction processing runs through `TransactionService.ingestTransaction()` / `ingestBatchIdempotent()`. Each transaction undergoes:
  1. Relational validation (fetching `Account`, `Merchant`, `Device` entities).
  2. Transaction persistence via `TransactionRepository.save()`.
  3. Execution of the 4-rule fraud engine (`GeoMismatchRule`, `NewDeviceRule`, `UnusualAmountRule`, `VelocityRule`), which executes contextual queries against PostgreSQL history.
  4. Immediate alert generation and persistence for flagged transactions.
  5. Immutable audit logging in `audit_log` with an immutable database trigger (`trg_audit_log_immutable`).
- **Batching & Concurrency:** The pipeline uses multi-threaded worker pools (`Executors.newFixedThreadPool`) partitioning batches across concurrent worker threads.
- **Table Indexes in Place:**
  - `transactions`: `transactions_pkey` (`id`), `idx_transactions_account_time` (`account_id, txn_time`), `idx_transactions_device` (`device_id`), `idx_transactions_time` (`txn_time`), and the newly justified `idx_transactions_merchant_time` (`merchant_id, txn_time`).
  - `alerts`: `alerts_pkey` (`id`), `idx_alerts_assigned_to` (`assigned_to`), `idx_alerts_status` (`status`), `idx_alerts_txn_id` (`txn_id`), and the newly justified `idx_alerts_status_created` (`status, created_at DESC`) and `idx_alerts_created_at` (`created_at DESC`).

---

## 3. Benchmark Reproduction Commands

All benchmarks can be reproduced with the following commands:

```powershell
# Set Java Home to JDK 25
$env:JAVA_HOME = "C:\Program Files\Java\jdk-25.0.3"

# 1. End-to-End Ingestion Throughput (10K & 100K batches, 5 runs each)
& "C:\tools\apache-maven-3.9.16\bin\mvn.cmd" -f backend/pom.xml test `
  -Dtest=IngestionPerformanceBenchmark#benchmarkTenKIngestionRuns+benchmarkHundredKIngestionRuns

# 2. Configuration Grid (1, 2, 4, 8 threads x 100, 500, 1000 batch sizes, 3 runs each)
& "C:\tools\apache-maven-3.9.16\bin\mvn.cmd" -f backend/pom.xml test `
  -Dtest=IngestionPerformanceBenchmark#benchmarkConfigurationGrid

# 3. Detector Latency Distribution (4,000 samples with live DB lookups)
& "C:\tools\apache-maven-3.9.16\bin\mvn.cmd" -f backend/pom.xml test `
  -Dtest=IngestionPerformanceBenchmark#benchmarkRuleEvaluationLatency

# 4. Ingestion Idempotency & Duplicate Prevention
& "C:\tools\apache-maven-3.9.16\bin\mvn.cmd" -f backend/pom.xml test `
  -Dtest=IngestionPerformanceBenchmark#verifyIdempotencyCheck

# 5. Database Query Latency Before vs After Indexes (105,000+ rows)
python benchmarks/database_query_benchmarks.py

# 6. JaCoCo Line Test Coverage
& "C:\tools\apache-maven-3.9.16\bin\mvn.cmd" -f backend/pom.xml test
python -c "import pandas as pd; df = pd.read_csv('backend/target/site/jacoco/jacoco.csv'); missed = df['LINE_MISSED'].sum(); cov = df['LINE_COVERED'].sum(); tot = missed + cov; print(f'Coverage: {cov/tot*100:.2f}%')"
```

---

## 4. Benchmark Results

*Metrics 1-4 were re-measured on 16 December 2026 on the v1.1 code, with all five detectors
(4 rules + Isolation Forest) active and PostgreSQL `fsync` and `synchronous_commit` on. Each
transaction is scored, inserted and committed individually, together with its alerts and audit
entries. The benchmark was also corrected, so these figures are not directly comparable with the
v1.0 ones: it now reports a true median, warms up the JVM before the grid, vacuums between runs
and fails if any insert fails.*

### Metric 1: Ingestion Throughput End-to-End (Ingest + Detection + DB Persist)

8 worker threads, partitions of 500, five runs per volume. Run 1 is discarded as JVM warm-up.

| Volume | Run 1 (discarded) | Run 2 | Run 3 | Run 4 | Run 5 | **Median** | Range |
|---|---|---|---|---|---|---|---|
| 10,000 | 1,339/s | 1,987/s | 1,980/s | 1,955/s | 1,979/s | **1,979 txns/sec** | 1,955 - 1,987 |
| 100,000 | 2,032/s | 2,292/s | 2,186/s | 2,033/s | 2,338/s | **2,239 txns/sec** | 2,033 - 2,338 |

---

### Metric 2: Throughput vs. Configuration (Grid Search)

8,000 transactions per run, three runs per configuration in alternating order, median reported:

| Worker Threads | Batch 100 | Batch 500 | Batch 1000 |
|:---:|:---:|:---:|:---:|
| 1 | 563/s | **574/s** | 561/s |
| 2 | **1,014/s** | 998/s | 1,000/s |
| 4 | 1,594/s | 1,574/s | **1,597/s** |
| 8 | 2,437/s | **2,470/s** | 2,446/s |

- Throughput depends on the number of threads. Partition size makes almost no difference, because
  each transaction commits on its own. The v1.0 finding that large batches are slower came from
  volumes too small to give every thread a partition.

---

### Metric 3: Multi-Threading Speedup

Best configuration at each thread count:

| Threads | Throughput | Speedup |
|---|---|---|
| 1 | 574 txns/sec | 1.00x |
| 2 | 1,014 txns/sec | 1.77x |
| 4 | 1,597 txns/sec | 2.78x |
| 8 | **2,470 txns/sec** | **4.31x** |

---

### Metric 4: Detector Latency Distribution

4,000 transactions after 1,000 warm-up transactions, including the live PostgreSQL history queries.
Middle of three runs:

| Detectors | p50 | p95 | p99 | Max |
|---|---|---|---|---|
| 4 rules | 0.33 ms | 0.66 ms | 0.93 ms | 5.50 ms |
| **4 rules + Isolation Forest** | **0.87 ms** | **1.45 ms** | **1.91 ms** | 9.14 ms |

The v1.0 figure (3.68 ms p50) is not comparable. That benchmark kept every sample's entities in one
Hibernate session, which re-checks them before each query; live ingestion uses a short session per
transaction, and the benchmark now does too. Do not read the difference as a speedup of the code.

---

### Metric 5: Database Query Latency Before vs. After Adding Indexes (105,000+ Rows)

Measured using PostgreSQL `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)` on the live 105,000-row production database. Queries were profiled before and after creating indexes:

| Query Description | Before Indexes (Plan & Latency) | After Indexes (Plan & Latency) | Real Speedup | Index Added |
|---|---|---|:---:|---|
| **Q1: Alerts by Status ordered by Date** *(Analyst triage queue)* | `Seq Scan + Sort`<br>`0.790 ms` (0.781 – 0.896 ms) | `Index Scan`<br>**`0.018 ms`** (0.016 – 0.021 ms) | **43.89x** | `CREATE INDEX idx_alerts_status_created ON alerts (status, created_at DESC)` |
| **Q2: Alerts by Date Range** *(Audit & compliance reporting)* | `Seq Scan + Sort`<br>`1.041 ms` (1.034 – 1.570 ms) | `Index Scan`<br>**`0.015 ms`** (0.014 – 0.018 ms) | **69.40x** | `CREATE INDEX idx_alerts_created_at ON alerts (created_at DESC)` |
| **Q3: Transactions by Merchant & Date** *(Merchant risk assessment)* | `Seq Scan (104,797 rows)`<br>`5.980 ms` (5.386 – 7.186 ms) | `Bitmap Index Scan`<br>**`0.071 ms`** (0.070 – 0.125 ms) | **84.23x** | `CREATE INDEX idx_transactions_merchant_time ON transactions (merchant_id, txn_time)` |
| **Q4: Alerts by Account** *(Customer review join)* | `Hash Join + Seq Scan`<br>`0.355 ms` (0.302 – 0.358 ms) | `Hash Join + Seq Scan`<br>**`0.315 ms`** (0.294 – 0.329 ms) | **1.13x** | *Existing foreign key indexes already optimal* |

---

### Metric 6: Idempotency & Duplicate Prevention Verification

Tested by ingesting a batch of 500 transactions, followed by an immediate identical re-submission of the same 500 transactions:

| Step | Transactions Submitted | Ingested in DB | Alerts Created | Duplicates Recorded |
|---|---|---|---|---|
| **Run 1 (Initial Ingestion)** | 500 | 500 | 397 | 0 |
| **Run 2 (Identical Re-submission)** | 500 | 0 | 0 | **0** |
| **Net Difference** | — | **0 duplicates** | **0 duplicate alerts** | **Confirmed Idempotent** |

- **DynamoDB Conditional Write Mechanism:** Distributed deduplication utilizes atomic `PutItem` with `conditionExpression("attribute_not_exists(batch_key)")` on `ingestion_jobs`. Concurrent or repeated attempts trigger `ConditionalCheckFailedException`, safely skipping duplicate ingestion without touching the database.

---

### Metric 7: Code Coverage (JaCoCo)

Measured via `mvn test` across all 93 unit and integration test suites:

| Metric | Result |
|---|---|
| **Total Test Suites** | 93 tests run, **0 failures, 0 errors, 0 skipped** |
| **Total Instruction Count** | 7,126 instructions (6,155 covered, 971 missed) |
| **Total Lines of Code** | 1,262 lines |
| **Covered Lines** | **1,086 lines** |
| **Missed Lines** | 176 lines |
| **Actual Line Coverage** | **86.05%** |
| **Verification of Resume Claim** | **Exceeds "80%+" claim (86.05% achieved)** |

---

### Metric 8: Rule Engine vs. Isolation Forest ML Model Performance

Extracted directly from `ml/reports/evaluation.md` on the test dataset of **24,150 transactions** with **399 ground-truth frauds** (1.65% fraud prevalence):

| Model / Approach | Precision | Recall | F1 Score | False Positive Rate (FPR) | Total Alerts Triggered |
|---|:---:|:---:|:---:|:---:|:---:|
| **Rule Engine Only** | 33.38% | 64.91% | 0.4409 | 2.18% | 776 |
| **Isolation Forest (ML Only)** | 27.05% | 40.60% | 0.3246 | **1.84%** | 599 |
| **Combined (Rules OR ML)** | 24.59% | **67.42%** | 0.3603 | 3.47% | 1,094 |

- **Evaluation Finding:** The rule engine provides higher recall on known deterministic fraud patterns (velocity, geo-mismatch, high amounts), while the unsupervised Isolation Forest achieves a lower False Positive Rate (1.84%) and identifies anomalies outside discrete threshold rules.

---

## 5. Caveats & Environmental Conditions

To ensure total transparency, the following environmental factors should be considered when citing these figures:

1. **Local Machine Hardware:** Benchmarks ran on a 14-core Intel Core i7-13650HX laptop with NVMe SSD storage. AWS production cloud deployments across multiple EC2/ECS instances may experience network latency between the application and Amazon RDS / DynamoDB.
2. **PostgreSQL Network Latency:** PostgreSQL ran locally on port 5433 via TCP localhost, yielding sub-millisecond network round-trips compared to cross-AZ RDS latency (typically 1–3 ms per round trip).
3. **Synthetic Data:** Transactions were generated deterministically using seed 42 with realistic amounts, channels, and fraud patterns modeled after banking distributions.
4. **Mocked Services:** In unit tests, AWS DynamoDB and S3 calls were verified with Mockito and LocalStack endpoints; the performance benchmark suite ran against real PostgreSQL 18 with live database round-trips.

---

## 6. Safe Resume Claims (Honest & Measured)

Select from any of these bullet options for your resume. Each bullet contains **only** figures verified in this benchmark:

- **Option A (Ingestion Throughput & Scalability):**
  > *"Built a multi-threaded ingestion pipeline in Spring Boot and PostgreSQL that scores and stores ~2,200 transactions/sec on 100K-transaction runs, scaling 4.3x from 1 to 8 threads."*

- **Option B (Database Profiling & Index Optimization):**
  > *"Profiled PostgreSQL query plans using EXPLAIN ANALYZE on a 105,000-record dataset, designing composite b-tree indexes that accelerated analyst alert triage and merchant lookup queries by 43x to 84x."*

- **Option C (Low-Latency Detection):**
  > *"Implemented a fraud detection engine combining 4 rules with an Isolation Forest model, evaluating each transaction against live account history in 0.87 ms median (p99 1.9 ms)."*

- **Option D (Distributed Deduplication & Machine Learning):**
  > *"Engineered distributed batch deduplication using DynamoDB conditional writes (`attribute_not_exists`) guaranteeing 0 duplicates on batch re-runs, and integrated an unsupervised Isolation Forest model operating at a 1.84% false positive rate."*

---

## 7. Code Changes Summary

To execute and verify these benchmarks without altering production business logic, the following additions were made:

1. `backend/src/main/resources/db/migration/V4__transactions_id_seq.sql`: Added sequence default for `transactions.id` matching JPA's `GenerationType.IDENTITY`.
2. `backend/src/main/resources/db/migration/V5__performance_indexes.sql`: Added 3 missing query indexes justified by query profiling (`idx_alerts_status_created`, `idx_alerts_created_at`, `idx_transactions_merchant_time`).
3. `benchmarks/generate_benchmark_data.py`: Deterministic synthetic dataset generator for reproducible testing.
4. `benchmarks/database_query_benchmarks.py`: Automated Python profiling harness using `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)`.
5. `backend/src/test/java/com/rathan/riskmonitor/perf/IngestionPerformanceBenchmark.java`: Isolated JVM performance test suite for throughput, configuration grids, rule latency, and idempotency.
6. `benchmarks/*.json`: Raw measured benchmark output datasets for complete auditability.


---

## 8. v1.1.0 Additions (Production AWS & Distributed Inference)

Measured on the same laptop (JDK 25, PostgreSQL 18). Raw outputs are in `benchmarks/`.

### Metric 9: Native Isolation Forest Inference (`IsolationForestInferenceBenchmark`)

```powershell
mvn -f backend/pom.xml test -Dtest=IsolationForestInferenceBenchmark -Djacoco.skip=true
```

| Measure | Result |
|---|---|
| Single-thread latency per prediction | **3.6 µs p50, 6.6 µs p99** (mean 3.8 µs, 200,000 samples after 200,000 warm-up calls) |
| Multi-thread throughput (20 threads) | **~2.54 million predictions/s** |
| Agreement with scikit-learn | `score_samples` within 1e-12 on 299 real vectors; identical labels |

### Metric 10: Full Replay with Rules + Model (`benchmarks/replay_ml_benchmark.json`)

`POST /api/admin/replay` over 105,000 transactions on a cloned database (single cold run each):

| Configuration | Alerts | Time |
|---|---|---|
| Rules only (`ML_ENABLED=false`) | 4,019 (unchanged from v1.0) | 1,531 ms |
| Rules + Isolation Forest | 5,457 (1,438 from the model) | 2,314 ms |

The Java replay flagged exactly the 1,438 transactions that scikit-learn's `decision_function < 0`
flags on the same features.

### Metric 11: Keyset vs Offset Pagination (`benchmarks/alert_feed_pagination_benchmark.py`)

1,000,000 alerts, 50-row pages, median of 7 `EXPLAIN ANALYZE` runs; both strategies use the V6
index `idx_alerts_feed (created_at DESC, id DESC)`:

| Depth (rows skipped) | OFFSET | Keyset cursor | Buffers touched (OFFSET / keyset) |
|---|---|---|---|
| 0 | 0.033 ms | 0.025 ms | 4 / 4 |
| 10,000 | 1.487 ms | 0.027 ms | 258 / 6 |
| 100,000 | 12.125 ms | 0.024 ms | 2,378 / 5 |
| 900,000 | **268.964 ms** | **0.032 ms** | 21,229 / 6 |

For the analyst `OPEN` queue (`idx_alerts_status_feed`), at depth 100,000 OFFSET took 102.976 ms
and fell back to a sort, while the cursor took 0.022 ms.

### Notes on earlier metrics

- **Metrics 1-4** were re-measured on the v1.1 code; section 4 shows the current figures.
- **Metric 5:** V6 replaces `idx_alerts_status_created` and `idx_alerts_created_at` with
  `(status, created_at DESC, id DESC)` and `(created_at DESC, id DESC)`, which serve the same
  queries plus keyset pagination.
- **Metric 6:** batch idempotency now also holds at row level. Rows are inserted with
  `INSERT ... ON CONFLICT DO NOTHING`, and redelivering a batch reports every row as
  `duplicatesSkipped` (`TransactionIdempotencyIntegrationTest`).
- **Coverage (Metric 7):** v1.1 runs 144 JUnit tests at 86.5% line coverage and 21 pytest tests
  at 94.2%.

### Additional measured resume bullets

- **Option E (Distributed ML inference):**
  > *"Implemented Isolation Forest inference natively in Java, matching scikit-learn to within 1e-12 at 3.6 µs p50 per prediction, with S3-versioned models hot-swapped without restarts."*
- **Option F (Index and query design):**
  > *"Replaced OFFSET pagination with keyset cursors over composite PostgreSQL indexes, cutting deep-page latency on 1M alerts from 269 ms to 0.03 ms."*
