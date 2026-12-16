# Transaction Risk Monitoring & Alerting System

[![CI Build](https://github.com/RathanPaida/risk-monitoring-system/actions/workflows/ci.yml/badge.svg)](https://github.com/RathanPaida/risk-monitoring-system/actions)
![Java](https://img.shields.io/badge/Java-21-orange.svg)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5-brightgreen.svg)
![Python](https://img.shields.io/badge/Python-3.10%2F3.11-blue.svg)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-blue.svg)
![AWS](https://img.shields.io/badge/AWS-ECS%20Fargate%20%7C%20RDS%20%7C%20S3%20%7C%20DynamoDB%20%7C%20CloudFront-orange.svg)
![JaCoCo](https://img.shields.io/badge/JaCoCo%20Coverage-86.5%25-brightgreen.svg)
![pytest-cov](https://img.shields.io/badge/pytest--cov-94.2%25-brightgreen.svg)
![License](https://img.shields.io/badge/License-MIT-yellow.svg)

A banking risk platform that ingests high-volume transactions, flags suspicious activity with
deterministic rules **and** an Isolation Forest model served natively on every API replica,
and routes alerts through a role-based review workflow backed by an immutable audit trail. It is
designed to run as a horizontally scaled service on AWS (ECS Fargate behind CloudFront and an ALB,
RDS PostgreSQL, S3, DynamoDB). The infrastructure is defined in CloudFormation with a one-command
deploy script, and the application stack is verified locally with Docker Compose and LocalStack.

---

## Highlights

| Capability | Implementation & proof point |
|---|---|
| **Distributed ML predictions** | The sklearn Isolation Forest is exported to a portable format and scored natively by a Java scorer on every replica: **3.6 µs p50 / 6.6 µs p99** per prediction, identical to sklearn (within 1e-12) on 299 real vectors. Replaying 105K transactions flags exactly the 1,438 sklearn flags ([docs/ml-serving.md](docs/ml-serving.md)) |
| **Fleet-wide model rollout** | Versioned models in S3; each replica polls one key by ETag, validates the feature contract and a canary score, and hot-swaps atomically. Bad models are rejected and the bundled model covers S3 outages |
| **Scalable index & query design** | Keyset (cursor) pagination over composite `(created_at, id)` indexes. On 1M alerts, a page 900K rows deep takes **0.03 ms vs 269 ms** with OFFSET |
| **Exactly-once distributed ingestion** | S3 batches are claimed through DynamoDB conditional-write leases (expired leases reclaimed after crashes), and rows are inserted with `INSERT ... ON CONFLICT DO NOTHING`, so redelivered batches create zero duplicates |
| **Fault tolerance** | Bounded worker queues (no over-claiming of leases), paginated S3 listing, SDK retries with backoff and jitter plus timeouts, graceful shutdown, ECS circuit-breaker rollback, liveness/readiness probes |
| **Production AWS deployment** | CloudFormation: 2-AZ VPC, CloudFront TLS, ALB locked to CloudFront, ECS Fargate auto scaling, encrypted RDS with managed credentials, S3 lifecycle tiering, DynamoDB TTL/PITR, Secrets Manager, CloudWatch alarms ([docs/deployment.md](docs/deployment.md)) |
| **Cost-optimized tier** | Same service on one `t3.micro` ECS host behind CloudFront: ~$28/month vs ~$85, runs on Free plan credits, measured at ~510 MB peak memory through a 105K-transaction replay, with `pause`/`resume` |
| **Keyless CD** | GitHub Actions assumes a repository-scoped IAM role through OIDC, builds the image daemonlessly with Jib, deploys and runs an end-to-end smoke test |
| **Security** | Role-based access control (`ANALYST`/`MANAGER`), passwords from Secrets Manager (the prod profile refuses to start with demo credentials), least-privilege task role, no long-lived AWS keys, no internal errors leaked to clients |
| **Immutable audit log** | A PostgreSQL trigger blocks `UPDATE`/`DELETE` on `audit_log`; every alert transition is recorded |
| **Observability** | `X-Request-Id` in every response, error body and JSON log line; Micrometer timers for inference; CloudWatch alarms |
| **Quality** | 144 JUnit tests (86.5% line coverage, ≥80% enforced) and 21 pytest tests (94.2%); cfn-lint on every template in CI |

---

## Architecture

```mermaid
flowchart TB
    Client(["Analysts / Managers / API clients"]) -->|HTTPS| CF["CloudFront"]
    CF -->|origin header| ALB["Application Load Balancer"]
    subgraph ECS["ECS Fargate service (2-6 tasks, 2 AZs)"]
        API["REST API + Spring Security<br/>(RBAC, request ids)"]
        Engine["Detection engine<br/>4 rules + IsolationForestRule"]
        Registry["ModelRegistry<br/>(hot-swap from S3)"]
        Poller["S3 poller + bounded worker pool"]
        Workflow["Alert state machine + audit"]
        API --> Engine
        Poller --> Engine
        Engine --> Registry
        Engine --> Workflow
    end
    ALB --> API
    Poller <-->|conditional-write leases| DDB[("DynamoDB<br/>ingestion_jobs (TTL)")]
    Poller <-->|incoming/ → processed/ / failed/| S3[("S3 bucket")]
    Registry -.->|ETag poll| S3
    Engine --> RDS[("RDS PostgreSQL<br/>transactions, alerts, audit_log")]
    Workflow --> RDS
    subgraph Offline["Offline ML (Python)"]
        Train["features.py → train_isolation_forest.py"] --> Export["export_model.py"]
        Export -->|versioned publish| S3
    end
```

Detail: [docs/architecture.md](docs/architecture.md) · deployment topology:
[docs/deployment.md](docs/deployment.md) · model serving: [docs/ml-serving.md](docs/ml-serving.md)

---

## Tech Stack

- **Backend:** Java 21, Spring Boot 3.5 (Web, Data JPA, Security, Validation, Actuator), Flyway, springdoc OpenAPI, Micrometer
- **AWS:** ECS Fargate, ECR, Application Load Balancer, CloudFront, RDS PostgreSQL, S3, DynamoDB, Secrets Manager, CloudWatch, IAM (OIDC), CloudFormation; AWS SDK for Java v2, boto3
- **Machine learning:** Python, pandas, NumPy, scikit-learn, with a native Java inference engine
- **Testing:** JUnit 5, Mockito, Spring Boot Test against real PostgreSQL, JaCoCo, pytest, cfn-lint
- **DevOps:** Jib (daemonless images), Docker / Docker Compose, LocalStack, GitHub Actions (CI + OIDC deploy)

---

## Quick Start (local)

### Prerequisites
Java 21+, Maven 3.9+, Python 3.10+, PostgreSQL 16+ (or Docker for `docker compose`).

### Option A: Docker Compose (PostgreSQL + LocalStack + API)
```bash
docker compose up -d --build
```

### Option B: Run directly
```bash
# 1. Generate synthetic data (105,000 transactions, ~1.7% fraud) and run the ML tests
python ml/generate_data.py
pytest ml/tests/ -v

# 2. Start the API (Flyway applies V1-V6 on startup)
cd backend && mvn spring-boot:run

# 3. Load reference data and transactions (~8 s)
python ml/load_data.py --port 5433

# 4. Replay history through rules + model
curl -u manager1:Manager123! -X POST http://localhost:8080/api/admin/replay
# {"totalTransactions":105000,"alertsGenerated":5457,"executionTimeMs":2314}

# 5. Browse alerts with cursor pagination and inspect the served model
curl -u analyst1:Analyst123! "http://localhost:8080/api/alerts/feed?limit=20"
curl -u analyst1:Analyst123! http://localhost:8080/api/ml/model

# 6. Tests (JUnit against PostgreSQL on :5433, coverage gate >= 80%)
cd backend && mvn verify
```

Retrain and publish a model: `python ml/train_isolation_forest.py` (writes the joblib model and
the portable `ml/isolation_forest.json.gz`), then `python ml/upload_to_s3.py`. Swagger UI:
`http://localhost:8080/swagger-ui.html`. Local demo users: `analyst1` / `Analyst123!` and
`manager1` / `Manager123!` (rejected in production).

---

## Deploy to AWS

```bash
pip install boto3
python infra/deploy.py up                          # free tier: ECR → Jib image → CloudFormation → model → smoke test
python infra/deploy.py up --tier production        # highly available Fargate/ALB tier
python infra/deploy.py pause | resume              # stop compute between demos (free tier)
python infra/deploy.py destroy --yes               # tear everything down
```

No Docker or AWS CLI is needed. The **free tier** (one `t3.micro` ECS host behind CloudFront,
RDS `db.t4g.micro`, SSM secrets) costs about $28/month, which a new account's Free plan credits
cover. The **production tier** (Fargate across two AZs behind an ALB) costs about $85/month.
Start with [docs/aws-account-setup.md](docs/aws-account-setup.md), then see
[docs/deployment.md](docs/deployment.md) for topology, CI/CD, operations and costs.

---

## API Overview

| Endpoint | Roles | Purpose |
|---|---|---|
| `POST /api/transactions`, `/bulk` | Analyst, Manager | Ingest and score; duplicate client ids → 409 |
| `GET /api/alerts/feed?cursor=` | Analyst, Manager | Keyset-paginated alert feed |
| `GET /api/alerts`, `/api/alerts/{id}` | Analyst, Manager | Offset paging (bounded) and details |
| `POST /api/alerts/{id}/claim · escalate · close` | Analyst, Manager | Workflow; only managers close escalated alerts |
| `GET /api/audit?alertId=` | Manager | Immutable audit trail |
| `GET /api/ml/model` | Analyst, Manager | Model version, source and replica |
| `GET /api/reports` | Manager | Models and evaluation reports in S3 |
| `POST /api/admin/replay` | Manager | Replay all history through every detector |
| `GET /actuator/health/{liveness,readiness}` | Public | Probes |

Full reference: [docs/api.md](docs/api.md).

---

## Measured Results

| Benchmark | Result | Source |
|---|---|---|
| Native model inference (1 thread, JDK 25) | 3.6 µs p50, 6.6 µs p99 per prediction | `benchmarks/ml_inference_benchmark.json` |
| Native model inference (20 threads) | ~2.5M predictions/s | same |
| Full replay, 105K transactions | rules only: 4,019 alerts in 1.5 s; rules + model: 5,457 alerts in 2.3 s | `benchmarks/replay_ml_benchmark.json` |
| Alert page at depth 900K of 1M | keyset 0.03 ms vs OFFSET 269 ms (same index) | `benchmarks/alert_feed_pagination_results.json` |
| Ingestion, query-index and rule latency benchmarks | see report | [BENCHMARK_RESULTS.md](BENCHMARK_RESULTS.md) |

### Detection quality (out-of-time test split, 24,150 transactions, 399 frauds)

| Detection Strategy | Precision | Recall | F1 Score | False Positive Rate | Total Alerts | Alerts / Day |
|---|---|---|---|---|---|---|
| **Rules Only** | **33.38%** | 64.91% | **0.4409** | 2.18% | 776 | 37.4 |
| **Isolation Forest (ML)** | 27.05% | 40.60% | 0.3246 | **1.84%** | 599 | **28.9** |
| **Combined (Rules OR ML)** | 24.59% | **67.42%** | 0.3603 | 3.47% | 1,094 | 52.7 |

Plots and discussion: [ml/reports/evaluation.md](ml/reports/evaluation.md).

---

## Design Decisions & Trade-offs

1. **Serve the model in the JVM instead of a Python model server.** Scoring is about 800
   comparisons, so a network hop to a separate service would cost orders of magnitude more than
   the prediction itself. Exporting the trees as flat arrays keeps one codebase per runtime and
   lets every replica scale predictions with the API. Parity fixtures guard against
   training/serving skew.
2. **Poll S3 by ETag for model rollout.** It costs one HEAD request per replica every 30 s, needs
   no extra infrastructure (no queue or config service), and converges the fleet within one
   interval. Validation before the swap makes a bad publish a no-op instead of an outage.
3. **Two layers of idempotency.** DynamoDB leases stop replicas from processing the same batch
   concurrently, while `ON CONFLICT DO NOTHING` makes redelivery harmless when a lease expires
   or a file is re-uploaded. The earlier "check, then catch the constraint violation" approach
   aborted the whole PostgreSQL transaction on the first duplicate.
4. **Evaluate detectors before persisting.** Online scoring sees the same history as replay and
   training, so the same transaction gets the same verdict whichever path it takes.
5. **Keyset over offset pagination.** OFFSET is O(offset) and pages shift as new alerts arrive;
   a `(created_at, id)` cursor turns each page into an index seek and keeps pages stable.
6. **Cost-aware network design.** Public-subnet tasks locked down by security groups avoid a
   ~$32/month NAT gateway; free gateway endpoints carry S3 and DynamoDB traffic; CloudFront
   provides TLS without a custom domain.
7. **Database-level audit immutability and time-based ML splits** (unchanged from v1): a trigger
   blocks rewriting history even with compromised credentials, and a chronological split
   prevents temporal leakage in model evaluation.

## Known Limitations

1. The data is synthetic; real fraud distributions drift and need monitoring and retraining.
2. Rule thresholds and the ML alert threshold are illustrative defaults to be tuned per risk appetite.
3. HTTP Basic over TLS is kept for simplicity; a larger deployment would use OAuth2/OIDC with short-lived tokens.
4. Single region; cross-region disaster recovery would add RDS cross-region snapshots or read replicas.

---

## Interview Talking Points

- **How do predictions scale?** The model is immutable and lives in every API replica, so
  prediction capacity grows with the ECS service. Auto scaling on CPU adds tasks, and each new
  task loads the current model from S3 at startup.
- **How do you roll out a model safely across a fleet?** Publish an immutable versioned copy,
  then the watched key. Replicas detect the new ETag, validate the feature contract and a canary
  score, and swap atomically. `GET /api/ml/model` shows per-replica convergence, and rollback is
  re-publishing the previous version.
- **How do you know Java and Python agree?** Fixtures generated from the real data check scores
  (within 1e-12, same labels) and features (471 real transactions), and the full replay flags the
  exact 1,438 transactions sklearn does.
- **Why DynamoDB conditional writes?** `attribute_not_exists(batch_key)` gives atomic,
  single-digit-millisecond ownership of a batch across replicas, and expired leases are reclaimed
  with a conditional update after a crash.
- **Why also `ON CONFLICT DO NOTHING`?** Leases bound concurrency but can expire mid-batch. Making
  each insert idempotent turns at-least-once delivery into an exactly-once effect.
- **Why keyset pagination?** OFFSET reads and discards every skipped row. Measured on 1M rows, a
  deep page costs 269 ms with OFFSET versus 0.03 ms with a cursor seek on the same index.
- **How is it secured without long-lived keys?** ECS task roles for AWS access, Secrets Manager
  for passwords, GitHub OIDC for deployments; the ALB only accepts CloudFront traffic with a
  secret header.
- **Rules vs ML?** Rules are explainable and cheap; the Isolation Forest catches combinations no
  single threshold covers. Combining them raised recall to 67.4% at a higher alert volume, which
  is why model alerts are tiered by decision margin.

---

## Documentation

- [docs/aws-account-setup.md](docs/aws-account-setup.md): creating a Free plan account and deployment credentials
- [docs/deployment.md](docs/deployment.md): AWS tiers, topology, deployment, CI/CD, operations, costs
- [docs/ml-serving.md](docs/ml-serving.md): native inference, parity guarantees, model rollout
- [docs/api.md](docs/api.md): REST API reference
- [docs/architecture.md](docs/architecture.md): component design
- [docs/demo-walkthrough.md](docs/demo-walkthrough.md): live demo script
- [docs/requirements.md](docs/requirements.md) · [docs/user-stories.md](docs/user-stories.md) · [docs/sprint-board.md](docs/sprint-board.md)
- [BENCHMARK_RESULTS.md](BENCHMARK_RESULTS.md) · [RELEASE_NOTES.md](RELEASE_NOTES.md)
