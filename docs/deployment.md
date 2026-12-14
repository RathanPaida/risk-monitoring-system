# Deploying to AWS

The whole environment is defined in CloudFormation (`infra/cloudformation/`) and driven by
`infra/deploy.py`, which needs only Python with boto3 plus Maven and JDK 21. Images are built
with Jib, so Docker and the AWS CLI are not required. New to AWS? Start with
[aws-account-setup.md](aws-account-setup.md).

## 0. Choose a tier

| | `free` (default) | `production` |
|---|---|---|
| Template | `app-free.yaml` | `app.yaml` |
| Compute | 1 × EC2 `t3.micro` ECS container instance (standard CPU credits) | 2-6 Fargate tasks across two AZs, CPU auto scaling |
| Entry point | CloudFront → instance (Elastic IP); the app enforces CloudFront's secret header | CloudFront → Application Load Balancer, which enforces the header (and so does the app) |
| Database | RDS `db.t4g.micro`, 1-day backups | RDS `db.t4g.micro` (Multi-AZ optional), 7-day backups |
| Secrets | SSM Parameter Store (free) | Secrets Manager with RDS-managed credentials |
| Deployments | Stop-then-start (a minute or two of downtime) | Rolling, zero downtime, circuit-breaker rollback |
| Approx. cost | ~USD 28/month of Free plan credits (~USD 8 paused) | ~USD 85/month |

```bash
python infra/deploy.py up                     # free tier
python infra/deploy.py up --tier production   # highly available tier
```

A stack never switches tiers in place: `destroy` it first. The rest of this document describes
the production tier; the free tier keeps the same building blocks (ECS, RDS, S3, DynamoDB,
CloudFront, alarms) on a single instance and adds `pause`/`resume` (section 6).

## 1. Topology (production tier)

```mermaid
flowchart TB
    User(["Analyst / Manager / API client"]) -->|HTTPS| CF["CloudFront<br/>TLS, HSTS & security headers"]
    CF -->|"HTTP + secret X-Origin-Verify header"| ALB["Application Load Balancer<br/>SG: CloudFront prefix list only<br/>default action 403"]
    subgraph VPC["VPC 10.40.0.0/16 (2 AZs)"]
        subgraph Public["Public subnets"]
            ALB
            T1["Fargate task (AZ a)<br/>Spring Boot API + model"]
            T2["Fargate task (AZ b)<br/>Spring Boot API + model"]
        end
        subgraph Isolated["Isolated subnets (no internet route)"]
            RDS[("RDS PostgreSQL 16<br/>encrypted, TLS enforced,<br/>7-day backups")]
        end
        GW["S3 + DynamoDB<br/>gateway endpoints"]
    end
    ALB --> T1
    ALB --> T2
    T1 --> RDS
    T2 --> RDS
    T1 --> GW
    T2 --> GW
    GW --> S3[("S3 data bucket<br/>incoming/ processed/ failed/<br/>models/ reports/")]
    GW --> DDB[("DynamoDB<br/>ingestion leases + TTL")]
    SM["Secrets Manager<br/>DB + login passwords"] -.->|injected at start| T1
    SM -.-> T2
    T1 -.->|JSON logs| CW["CloudWatch Logs & Alarms"]
    T2 -.-> CW
```

| Concern | Choice |
|---|---|
| Availability | Two tasks spread over two AZs behind an ALB; ECS replaces failed tasks; the deployment circuit breaker rolls back revisions that never become healthy |
| Scaling | Target tracking on 60% average CPU, 2 to 6 tasks. The API is stateless; S3 batch work is shared through DynamoDB leases, and model updates reach every task through S3 |
| Security | TLS at CloudFront; the ALB only admits CloudFront's origin-facing ranges carrying a secret header; tasks accept traffic only from the ALB; the database only from tasks and has no internet route; IAM task role scoped to the bucket prefixes and table; no long-lived keys anywhere; secrets injected by ECS |
| Cost | No NAT gateway (tasks get public IPs but admit only ALB traffic); gateway endpoints for S3/DynamoDB are free; DynamoDB on-demand with TTL; S3 lifecycle moves processed batches to Infrequent Access and expires old ones |
| Data protection | RDS and S3 encrypted at rest, TLS enforced in transit, RDS backups and a final snapshot on deletion, DynamoDB point-in-time recovery, versioned bucket |
| Observability | ECS (Elastic Common Schema) JSON logs carrying a `requestId` per request; alarms on 5xx responses, unhealthy targets, service CPU, database CPU and storage |

## 2. Prerequisites

- An AWS account and credentials with administrator access for the first deployment (an IAM user
  or role, `aws configure`, SSO or environment variables; any standard boto3 credential source).
- Python 3.10+ with `pip install boto3`, Maven 3.9+ and JDK 21+.

## 3. Deploy

```bash
python infra/deploy.py up --region us-east-1
```

`up` runs these steps, each of which can also be run on its own:

| Step | Command | What happens |
|---|---|---|
| Bootstrap | `deploy.py bootstrap` | Creates the ECS service-linked role if missing, and the ECR repository stack |
| Build | `deploy.py build` | `mvn -Pjib package jib:build` pushes `<repo>:<git-sha>-<timestamp>` (tags are immutable) |
| Deploy | `deploy.py deploy --image-uri <uri>` | Creates or updates the `<env>-app` stack. The first run picks the latest PostgreSQL 16 minor version and takes about 15-20 minutes (RDS and CloudFront); image-only updates take a few minutes |
| Publish model | `deploy.py publish-model [--model file]` | Uploads the model to its versioned key, then to the watched key; replicas switch within 30 s |
| Verify | `deploy.py smoke` | End-to-end checks against the live stack (below), written to `infra/smoke-results.json` |

Useful options: `--env <name>` for a second environment, `--desired-count 1` for a cheaper
single-task environment, `--no-demo-data` for an empty database, `--deletion-protection` for
long-lived environments, `--alarm-email you@example.com` for alarm notifications.

### What the smoke test checks
1. HTTPS liveness through CloudFront, the HSTS header, and that the ALB rejects direct access.
2. Anonymous calls get 401, the public demo password gets 401, and analysts can't read metrics (403).
3. A model published to S3 is served by **every** replica (sampled through the load balancer).
4. A CSV batch uploaded to `incoming/` is claimed via a DynamoDB lease, scored by the rules and
   the model, moved to `processed/`, and recorded as `DONE`. A redelivery of the same content
   inserts **zero** new rows.
5. The injected velocity bursts and account-takeover transactions raise `VelocityRule` and
   `IsolationForestRule` alerts, read back through the keyset feed.
6. Online ingest-and-score latency through CloudFront (p50/p95).
7. Alert workflow: analyst claims and escalates, the analyst's close attempt gets 403, the
   manager closes, and the audit trail records every transition.
8. Validation errors echo the caller's `X-Request-Id`, and the OpenAPI document is served.

### Signing in
Passwords are generated per environment:

```bash
# Free tier: SSM Parameter Store
python -c "import boto3; s=boto3.client('ssm'); [print(u, s.get_parameter(Name=f'/riskmonitor/{u}-password', WithDecryption=True)['Parameter']['Value']) for u in ('analyst','manager')]"
# Production tier: Secrets Manager
python -c "import boto3; s=boto3.client('secretsmanager'); [print(u, s.get_secret_value(SecretId=f'riskmonitor/app/{u}-password')['SecretString']) for u in ('analyst','manager')]"
```

Use them in Swagger UI at the `SwaggerUrl` output (`deploy.py outputs`). To rotate a password,
change the secret value and force a new deployment; the service re-hashes it at startup.

## 4. Continuous deployment from GitHub (keyless)

1. Deploy `infra/cloudformation/github-oidc.yaml` once (it creates a deploy role trusted only for
   `repo:<owner>/<repo>:ref:refs/heads/main` and a CloudFormation execution role):
   ```bash
   # In the AWS console (CloudFormation > Create stack) or with boto3, using parameter
   # GitHubRepository=<owner>/<repo>; set CreateOidcProvider=false if the account already
   # has the token.actions.githubusercontent.com provider.
   ```
2. In the repository settings, add the variables `AWS_REGION`, `AWS_DEPLOY_ROLE_ARN` and
   `CFN_EXECUTION_ROLE_ARN` from the stack outputs, and create a `production` environment
   (optionally with required reviewers).
3. Run **Actions → Deploy to AWS**. It assumes the role through OIDC, builds and pushes with Jib,
   updates the stack through the execution role, runs the smoke test and uploads the results.

## 5. Operating the service

- **Logs:** CloudWatch Logs Insights on `/ecs/<env>/api`:
  ```
  fields @timestamp, log.level, message, requestId
  | filter log.level = "ERROR" or requestId = "<id from an error response>"
  | sort @timestamp desc
  ```
- **Batch ingestion:** drop CSV or JSON files in `s3://<bucket>/incoming/`. Each file is
  processed once across all replicas and moved to `processed/` or `failed/`; its job record (status,
  counts, worker) stays in DynamoDB for 30 days.
- **Model rollout / rollback:** `deploy.py publish-model --model <file>`; check
  `GET /api/ml/model` (it reports the replica, version and source).
- **Scaling:** adjust `DesiredCount`/`MaxCount` on the stack. Database connections per task are
  capped at 10 (`DB_POOL_SIZE`), so 6 tasks stay within the connection limit of a `db.t4g.micro`.
- **Releases and rollbacks:** each image tag is immutable; redeploying an older tag
  (`deploy.py deploy --image-uri <older>`) is a rollback.

## 6. Approximate monthly cost (us-east-1, on-demand)

| Item | Free tier | Production tier |
|---|---|---|
| Compute | t3.micro ~$7.6 + 30 GB gp3 ~$2.4 | 2 Fargate tasks (0.5 vCPU, 1 GB) ~$36 |
| Load balancer | none | ~$17 |
| RDS db.t4g.micro + 20 GB storage | ~$14 | ~$14 |
| Public IPv4 addresses | 1 Elastic IP ~$3.7 | ALB + tasks ~$15 |
| Secrets | SSM Parameter Store, free | Secrets Manager ~$1.6 |
| S3 polling, ECR, DynamoDB, logs, alarms, CloudFront | < $0.5 (60 s polling, free allowances) | ~$2 |
| **Total** | **~$28** | **~$85** |

These are estimates from public on-demand prices; confirm them with the AWS Pricing Calculator
or the Free plan widget in the console.

**Pausing the free tier:** `python infra/deploy.py pause` scales the service to zero and stops
the instance and database, leaving only storage and the Elastic IP billed (about $8/month).
`python infra/deploy.py resume` brings everything back in 5-10 minutes. RDS restarts a stopped
database by itself after 7 days, so pause again if needed.

Deleting the environment stops all charges. For the free tier, `destroy` also deletes the final
database snapshot unless you pass `--keep-snapshots`.

## 7. Tear down

```bash
python infra/deploy.py destroy --yes                     # keeps the final RDS snapshot
python infra/deploy.py destroy --yes --delete-snapshots  # removes it too
```

`destroy` empties the versioned bucket, deletes both stacks, and force-deletes the generated
secrets so the same environment name can be redeployed immediately.

## 8. Known trade-offs

- The free tier has no redundancy: one instance in one AZ, with EC2 auto-recovery on hardware
  failure and ECS restarts on container failure. Deployments stop the old task before starting
  the new one. Use the production tier when availability matters.

- Tasks run in public subnets to avoid NAT gateway cost; they are not reachable except from the
  ALB. Moving them to private subnets means adding a NAT gateway or interface endpoints (ECR,
  Logs, Secrets Manager).
- CloudFront's default certificate is used; a custom domain needs an ACM certificate in
  us-east-1 and an alias record.
- HTTP Basic authentication over TLS is kept for simplicity. A larger deployment would use
  OAuth2/OIDC (for example Amazon Cognito) with short-lived JWTs.
- Very large batches can outlive their 5-minute lease and be picked up by a second replica. The
  per-transaction `ON CONFLICT DO NOTHING` insert keeps the result correct, but the work is
  repeated; lease heartbeats would avoid that.
