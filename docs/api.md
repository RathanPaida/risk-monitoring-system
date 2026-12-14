# REST API Specification

Base URL: `http://localhost:8080` (or as configured in `application.yml`)  
Interactive Documentation: `http://localhost:8080/swagger-ui.html`  
OpenAPI Specification: `http://localhost:8080/v3/api-docs`

Authentication: **HTTP Basic Auth** (`Authorization: Basic <base64(username:password)>`)
- Demo Analyst: `analyst1` / `Analyst123!` (local only)
- Demo Manager: `manager1` / `Manager123!` (local only)

In AWS the `prod` profile replaces these with passwords generated in Secrets Manager
(`<env>/app/analyst-password`, `<env>/app/manager-password`) and refuses to start without them;
the demo passwords return `401`. See [deployment.md](deployment.md).

### Error format
Every error uses the same body. `requestId` matches the `X-Request-Id` response header (echoed
from the request when supplied) and the `requestId` field of the service's JSON logs.
```json
{
  "timestamp": "2026-12-14T13:28:00.114Z",
  "status": 400,
  "error": "Bad Request",
  "message": "Invalid value for parameter 'status'",
  "path": "/api/alerts",
  "details": null,
  "requestId": "2627e820-9b3e-4a9a-b2b9-9979eb3c41a2"
}
```
Unexpected failures return `500` with a generic message and the request id; internal exception
details are logged, never returned. Malformed JSON, bad enum values and missing parameters are
`400`, unknown paths `404`, unsupported methods `405`, constraint violations `409`.

---

## 1. Transactions Endpoints

### 1.1 Ingest Single Transaction
- **Method / Path:** `POST /api/transactions`
- **Roles:** `ANALYST`, `MANAGER`
- **Request Headers:** `Content-Type: application/json`
- **Request Body:**
  ```json
  {
    "accountId": 101,
    "merchantId": 12,
    "deviceId": 55,
    "amount": 250.75,
    "currency": "USD",
    "country": "US",
    "channel": "ONLINE",
    "txnTime": "2026-10-15T14:30:00Z"
  }
  ```
- **Response `201 Created`:**
  ```json
  {
    "id": 1,
    "accountId": 101,
    "merchantId": 12,
    "deviceId": 55,
    "amount": 250.75,
    "currency": "USD",
    "country": "US",
    "channel": "ONLINE",
    "txnTime": "2026-10-15T14:30:00Z",
    "createdAt": "2026-10-15T14:30:01Z",
    "alertsGenerated": 1,
    "triggeredRules": ["IsolationForestRule"]
  }
  ```
- **Detectors:** the four deterministic rules and the Isolation Forest model (`IsolationForestRule`)
  are evaluated against the account's history *before* the transaction is stored, the same view
  used by bulk replay and by model training.
- **Idempotency:** an optional client-supplied `id` is preserved. Re-sending an existing `id`
  returns `409 Conflict` instead of creating a duplicate, so clients can retry safely.
- **Errors:** `400 Bad Request` (validation failures), `404 Not Found` (unknown account, merchant
  or device), `409 Conflict` (duplicate `id`).

---

### 1.2 Bulk Ingest Transactions
- **Method / Path:** `POST /api/transactions/bulk`
- **Roles:** `ANALYST`, `MANAGER`
- **Request Body:** Array of transaction objects.
- **Response `200 OK`:**
  ```json
  {
    "ingestedCount": 500,
    "alertsGenerated": 8,
    "duplicatesSkipped": 0
  }
  ```
- S3 batch ingestion uses the same path with exactly-once semantics per transaction id: an
  `INSERT ... ON CONFLICT DO NOTHING` skips ids that already exist and reports them in
  `duplicatesSkipped`.

---

### 1.3 Get Transaction by ID
- **Method / Path:** `GET /api/transactions/{id}`
- **Roles:** `ANALYST`, `MANAGER`
- **Response `200 OK`:** Full transaction object.
- **Errors:** `404 Not Found`.

---

## 2. Alerts & Workflow Endpoints

### 2.1 List / Filter Alerts
- **Method / Path:** `GET /api/alerts?status={OPEN|IN_REVIEW|ESCALATED|CLOSED_CONFIRMED|CLOSED_FALSE_POSITIVE}&severity={LOW|MEDIUM|HIGH}&page=0&size=20`
- **Roles:** `ANALYST` (sees own assigned + open unassigned alerts), `MANAGER` (sees all alerts).
- **Response `200 OK`:** Paginated list of alerts (newest first).
- **Limits:** `page >= 0`, `1 <= size <= 200`; otherwise `400`. For deep or continuously growing
  lists prefer the cursor feed below.

---

### 2.1b Alert Feed (cursor / keyset pagination)
- **Method / Path:** `GET /api/alerts/feed?status=&severity=&limit=50&cursor=<nextCursor>`
- **Roles:** `ANALYST` (same visibility as 2.1), `MANAGER`
- **Response `200 OK`:**
  ```json
  {
    "items": [ { "id": 4211, "txnId": 17657061000412, "ruleName": "VelocityRule", "severity": "HIGH", "status": "OPEN", "...": "..." } ],
    "nextCursor": "MTc2NTcxOTAwNi40MTIwMDAwMDA6NDIxMQ",
    "hasMore": true
  }
  ```
- Pass `nextCursor` back to fetch the next page; it is `null` on the last page. The cursor
  encodes the last row's `(createdAt, id)`, and each page is a single range scan on the
  `(created_at DESC, id DESC)` index, so page 10,000 costs the same as page 1 and alerts created
  while paging never shift or duplicate results. On 1M alerts a page at depth 900K takes
  0.03 ms versus 269 ms with `OFFSET` (see `benchmarks/alert_feed_pagination_results.json`).
- **Errors:** `400` for `limit` outside `1..200` or a tampered cursor.

---

### 2.2 Get Alert Details
- **Method / Path:** `GET /api/alerts/{id}`
- **Roles:** `ANALYST`, `MANAGER`
- **Response `200 OK`:** Alert object including transaction summary and current assignment.

---

### 2.3 Claim Alert
- **Method / Path:** `POST /api/alerts/{id}/claim`
- **Roles:** `ANALYST`, `MANAGER`
- **State Transition:** `OPEN` $\rightarrow$ `IN_REVIEW` (assigns to caller).
- **Response `200 OK`:** Updated alert.
- **Errors:** `409 Conflict` if alert is not in `OPEN` status.

---

### 2.4 Escalate Alert
- **Method / Path:** `POST /api/alerts/{id}/escalate`
- **Roles:** `ANALYST`, `MANAGER`
- **State Transition:** `IN_REVIEW` $\rightarrow$ `ESCALATED`.
- **Request Body:**
  ```json
  {
    "reason": "Suspicious transaction frequency and high amount"
  }
  ```
- **Response `200 OK`:** Updated alert.
- **Errors:** `409 Conflict` if alert is not `IN_REVIEW`.

---

### 2.5 Close Alert
- **Method / Path:** `POST /api/alerts/{id}/close`
- **Roles:**
  - `ANALYST`: Allowed if alert is in `IN_REVIEW` status. Returns `403 Forbidden` if alert is `ESCALATED`.
  - `MANAGER`: Allowed for both `IN_REVIEW` and `ESCALATED` statuses.
- **Request Body:**
  ```json
  {
    "outcome": "CONFIRMED", // or "FALSE_POSITIVE"
    "comment": "Verified unauthorized card usage with customer."
  }
  ```
- **State Transition:** `IN_REVIEW` or `ESCALATED` $\rightarrow$ `CLOSED_CONFIRMED` or `CLOSED_FALSE_POSITIVE`.
- **Response `200 OK`:** Updated alert.
- **Errors:** `409 Conflict` if alert is already closed or not in a valid state.

---

## 3. Audit Log Endpoints

### 3.1 Query Audit Trail
- **Method / Path:** `GET /api/audit?alertId={alertId}`
- **Roles:** `MANAGER` only.
- **Response `200 OK`:**
  ```json
  [
    {
      "id": 1001,
      "alertId": 45,
      "action": "CREATED",
      "actor": "system",
      "oldStatus": null,
      "newStatus": "OPEN",
      "details": "Triggered by VelocityRule (count=6 in 10m)",
      "createdAt": "2026-10-15T14:30:02Z"
    },
    {
      "id": 1002,
      "alertId": 45,
      "action": "CLAIMED",
      "actor": "analyst1",
      "oldStatus": "OPEN",
      "newStatus": "IN_REVIEW",
      "details": "Claimed by analyst1",
      "createdAt": "2026-10-15T14:35:10Z"
    }
  ]
  ```
- **Errors:** `403 Forbidden` for analysts and non-managers.

---

## 4. Administrative / Operational Endpoints

### 4.1 Replay Rule Engine over Historical Data
- **Method / Path:** `POST /api/admin/replay`
- **Roles:** `MANAGER`
- **Response `200 OK`:**
  ```json
  {
    "totalTransactions": 105000,
    "alertsGenerated": 1820,
    "executionTimeMs": 14250
  }
  ```

### 4.2 Health & Metrics
- **Public probes:** `GET /actuator/health`, `/actuator/health/liveness` (used by the load
  balancer and ECS), `/actuator/health/readiness`, `/actuator/info` → `{"status": "UP"}`
- **Metrics:** `GET /actuator/metrics[/{name}]` - `MANAGER` only. Custom meters include
  `riskmonitor.ml.inference` (feature extraction + scoring timer) and `riskmonitor.ml.anomalies`.

---

## 5. Reports & Model Artifacts Endpoints

### 5.1 List Machine Learning Reports & Models
- **Method / Path:** `GET /api/reports`
- **Roles:** `MANAGER` only (`ROLE_MANAGER`).
- **Response `200 OK`:** List of model binaries and evaluation reports stored in AWS S3 (or local fallbacks).
  ```json
  [
    {
      "name": "isolation_forest.joblib",
      "key": "models/isolation_forest.joblib",
      "category": "MODEL",
      "sizeBytes": 938009,
      "lastModified": "2026-11-06T15:17:00Z",
      "storageType": "S3"
    },
    {
      "name": "evaluation_summary.json",
      "key": "reports/evaluation_summary.json",
      "category": "REPORT",
      "sizeBytes": 1420,
      "lastModified": "2026-11-06T15:21:00Z",
      "storageType": "S3"
    }
  ]
  ```
- **Errors:** `401 Unauthorized` for unauthenticated requests, `403 Forbidden` for analysts.

---

## 6. Machine Learning Serving

### 6.1 Active Model on This Replica
- **Method / Path:** `GET /api/ml/model`
- **Roles:** `ANALYST`, `MANAGER`
- **Response `200 OK`:**
  ```json
  {
    "replica": "1@ip-10-40-17-203",
    "enabled": true,
    "loaded": true,
    "version": "iforest-20261214-62bcd14c8f3b",
    "source": "s3://riskmonitor-data-123456789012-us-east-1/models/isolation_forest.json.gz",
    "revision": "\"5d41402abc4b2a76b9719d911017c592\"",
    "activatedAt": "2026-12-14T15:02:11Z",
    "trees": 100,
    "maxSamples": 256,
    "features": ["amount", "amount_to_30d_mean", "txns_last_10m", "hours_since_prev_txn", "country_differs_from_home", "is_new_device", "hour_of_day", "channel_ONLINE", "channel_POS", "channel_ATM"],
    "decisionThreshold": 0.0,
    "highSeverityDecision": -0.04
  }
  ```
- Each replica polls the S3 model key and hot-swaps new versions; calling this endpoint
  repeatedly through the load balancer shows whether every replica converged after a rollout.
  See [ml-serving.md](ml-serving.md).
