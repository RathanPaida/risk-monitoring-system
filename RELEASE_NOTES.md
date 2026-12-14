# Release Notes - v1.1.0

**Release Date:** December 14, 2026

### Overview
v1.1.0 makes the platform deployable to AWS as a horizontally scaled service and moves anomaly
detection from offline evaluation into online, per-transaction predictions on every replica.

### Highlights
- **Native distributed inference:** the Isolation Forest is exported to `isolation-forest/v1` and
  scored in the JVM (3.6 µs p50 per prediction), identical to scikit-learn within 1e-12. It runs
  as `IsolationForestRule` in both online ingestion and bulk replay.
- **Model registry:** versioned models in S3; every replica hot-swaps validated models by ETag,
  and rejected models leave the previous one serving. `GET /api/ml/model` reports
  per-replica state.
- **Keyset alert feed:** `GET /api/alerts/feed` with opaque cursors over new composite indexes
  (V6, built concurrently).
- **Exactly-once ingestion:** caller transaction ids are preserved and duplicates skipped with
  `INSERT ... ON CONFLICT DO NOTHING`; duplicate ids on the single endpoint return `409`.
- **Production hardening:** default AWS credential chain (ECS task role), retries and timeouts,
  bounded worker queues, paginated S3 listing, DynamoDB TTL, Secrets Manager passwords
  (enforced in the `prod` profile), request ids, JSON logs, health probes, graceful shutdown.
- **AWS infrastructure:** CloudFormation for VPC, CloudFront, ALB, ECS Fargate with auto
  scaling, RDS, S3, DynamoDB, Secrets Manager and CloudWatch alarms; `infra/deploy.py` for
  build, deploy, smoke test and teardown; a GitHub OIDC deploy workflow.
- **Free-tier deployment:** `app-free.yaml` runs the same service on one `t3.micro` ECS host
  behind CloudFront with SSM secrets (~USD 28/month, within Free plan credits) and adds
  `pause`/`resume`; the Fargate/ALB stack remains available as `--tier production`.
- **Fix:** alert endpoints failed with `LazyInitializationException` for assigned alerts when
  open-in-view was disabled (the production setting); DTOs are now built inside the transaction.
- **Platform:** Spring Boot 3.5.16, Java 21, AWS SDK 2.60, Flyway 11.

### Upgrade notes
- Migration `V6` drops two V5 indexes it supersedes.
- `aws.access-key-id`/`secret-access-key` no longer default to `test`. Set
  `AWS_ACCESS_KEY_ID`/`AWS_SECRET_ACCESS_KEY` or `AWS_ENDPOINT` for LocalStack.
- Detectors now evaluate history excluding the incoming transaction, matching replay and training.
- 500 responses no longer include exception messages; quote the returned `requestId` instead.

---

# Release Notes - v1.0.0

## Transaction Risk Monitoring & Alerting System

**Release Date:** November 6, 2026  
**Git Tag:** `v1.0.0`

### 1. Overview
Version 1.0.0 is the initial production release of the Transaction Risk Monitoring & Alerting System, a high-performance banking risk platform designed to ingest high-volume transactions (100K+ records), detect fraud through deterministic rules and unsupervised anomaly detection, and route alerts through a role-based review workflow backed by an immutable audit trail.

---

### 2. Key Features Included

- **High-Volume Transaction Ingestion & Storage:**
  - Ingestion of 105,000 realistic synthetic financial transactions across 90 days.
  - Realistic fraud injection across 5 fraud patterns (velocity burst, amount spike, foreign country hop, new device large transaction, subtle anomaly).
  - PostgreSQL schema with Flyway migrations (`V1`-`V3`) and composite indexes (`(account_id, txn_time)`).

- **Deterministic Rule Engine:**
  - 4 configurable rules: `VelocityRule`, `UnusualAmountRule`, `GeoMismatchRule`, `NewDeviceRule`.
  - In-memory `FastReplayContext` executing historical stream replays in **973 ms** for 105,000 transactions, generating 4,019 alerts.

- **Role-Based Alert Workflow & Security:**
  - Finite State Machine: `OPEN` $\rightarrow$ `IN_REVIEW` $\rightarrow$ `ESCALATED` $\rightarrow$ `CLOSED_CONFIRMED` / `CLOSED_FALSE_POSITIVE`.
  - Spring Security with role separation between `ROLE_ANALYST` and `ROLE_MANAGER`.
  - PostgreSQL engine-level trigger (`V2__audit_immutable.sql`) blocking `UPDATE` and `DELETE` operations on `audit_log`.

- **Unsupervised Machine Learning & Evaluation:**
  - 10-feature extraction pipeline (`ml/features.py`) strictly avoiding target leakage.
  - Scikit-learn `IsolationForest` trained on a strict 70-day time-split.
  - Out-of-time evaluation (`ml/evaluate.py`) benchmarking Rules (33.4% precision, 64.9% recall) vs ML (27.1% precision, 40.6% recall) vs Combined (67.4% recall).
  - Generated visual trade-off analysis charts and technical documentation.

- **Quality, DevOps & Testing:**
  - 83.9% JaCoCo line test coverage on Java backend (71 passing tests).
  - 93.1% Python test coverage on ML pipeline (9 passing tests).
  - Multi-stage Docker container build and Docker Compose configuration.
  - Automated GitHub Actions CI workflow with JDK 17, Python 3.11, and Docker build jobs.

---

### 3. Verification & Acceptance
All 12 items in Section 10 of `PLAN.md` have been verified.
