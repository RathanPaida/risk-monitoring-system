# Serving the Isolation Forest at Scale

The anomaly model is trained offline in Python (scikit-learn) but scores every transaction
online inside the Java service. Every API replica runs predictions independently, with no Python
sidecar or model server on the request path, and all replicas pick up new model versions from S3
without a redeploy.

```mermaid
flowchart LR
    subgraph Offline["Offline (Python)"]
        Train["train_isolation_forest.py<br/>sklearn IsolationForest"] --> Export["export_model.py<br/>isolation-forest/v1 JSON (gz)"]
        Export --> Publish["upload_to_s3.py / deploy.py publish-model"]
    end
    Publish -->|1. immutable copy| Versioned[("s3://.../models/isolation_forest/&lt;version&gt;.json.gz")]
    Publish -->|2. watched key| Latest[("s3://.../models/isolation_forest.json.gz")]
    subgraph Fleet["ECS service (N replicas)"]
        R1["Replica 1<br/>ModelRegistry"]
        R2["Replica 2<br/>ModelRegistry"]
        RN["Replica N<br/>ModelRegistry"]
    end
    Latest -.->|HEAD every 30-60 s, GET on new ETag| R1
    Latest -.-> R2
    Latest -.-> RN
```

## 1. Export format (`isolation-forest/v1`)

`ml/export_model.py` flattens each fitted tree into parallel arrays:

| Array | Meaning |
|---|---|
| `feature[i]` | Feature index split on at node `i` (`-1` for leaves), already mapped back from the tree's feature subset |
| `threshold[i]` | Split threshold; a sample goes left when `x[feature] <= threshold` |
| `left[i]`, `right[i]` | Child node indices (`-1` for leaves); children always follow their parent |
| `leaf_value[i]` | For leaves: `depth(i) + c(n_samples_in_leaf)`, the path length sklearn credits a sample ending there |

The document also carries `offset` (the contamination threshold), `max_samples`,
`average_path_length_max_samples`, `feature_names` and a `model_version` derived from a hash of
the tree contents. Compressed with gzip it is about 78 KiB for 100 trees.

Precomputing `leaf_value` turns scoring into "find one leaf per tree and add its value", which
keeps the Java scorer to a few dozen lines and makes exact agreement with sklearn testable.

## 2. Scoring (`IsolationForestModel.java`)

```
depth_sum = Σ over trees: leaf_value[ walk(tree, x) ]
score_samples(x) = -2^( -depth_sum / (T · c(max_samples)) )
decision(x) = score_samples(x) - offset      # < 0  ⇒  anomaly
```

- **Complexity:** O(T · h) time per prediction with T trees of height h ≤ log2(max_samples), so
  100 × 8 = 800 comparisons for the default model. Extra space is O(1); the model takes
  O(total nodes) memory.
- **Data layout:** structure-of-arrays (`int[]`/`double[]` per tree) instead of node objects, so a
  tree occupies a few contiguous cache lines and the walk does no pointer chasing or allocation.
- **Thread safety:** the model is immutable, so any number of request threads share one
  instance without locks.
- **Numerics:** sklearn evaluates splits on float32 inputs, so the Java walk casts each feature to
  `float` before comparing with the float64 threshold. Without that cast, values that sit exactly
  on a threshold would occasionally take the other branch.
- **Validation on load:** array lengths, child ordering (which also guarantees the walk
  terminates), feature indices and finite leaf values are checked before a model can be used.

Measured on one laptop thread (JDK 25, `IsolationForestInferenceBenchmark`): **3.6 µs p50,
6.6 µs p99** per prediction; about **2.5 million predictions/s** across 20 threads.

## 3. Training/serving parity

Two fixtures generated from the real dataset guard against the classic production ML failure
where online features or scores silently drift from training:

| Test | What it proves |
|---|---|
| `IsolationForestModelTest` | Java `score_samples` and `decision_function` equal sklearn's within 1e-12 on 299 real feature vectors (one third the most anomalous), and every predicted label matches |
| `TransactionFeatureExtractorTest` | `TransactionFeatureExtractor` reproduces `ml/features.py` on 471 real transactions from 8 accounts chosen to include velocity bursts, foreign activity and new devices |

End to end, replaying all 105,000 transactions through the Java service flags **exactly the
1,438 transactions** that sklearn flags on the same data (`benchmarks/replay_ml_benchmark.json`).

Features are always computed from the account's history **before** the transaction is stored,
which is what training saw. Both the online path (indexed PostgreSQL lookups through
`DefaultRuleContext`) and bulk replay (in-memory sliding windows through `FastReplayContext`)
go through the same `RuleContext` interface, so one extractor serves both.

## 4. Model rollout across replicas (`ModelRegistry`)

1. Each replica starts with the model bundled in its image (`classpath:ml/isolation_forest.json.gz`),
   so it can score even if S3 is unreachable.
2. Every `ML_MODEL_REFRESH_MS`, it issues one `HeadObject` on the watched key. The ETag only
   changes when the content does: the exporter writes gzip without timestamps or file names.
3. When the ETag changes, the replica downloads and parses the document, then validates it: the
   feature names must equal the service's feature contract, and a canary vector must score inside
   [-1, 0].
4. A valid model is swapped in with a single `AtomicReference` write. In-flight requests finish
   on the instance they already hold, so no locks or pauses are needed.
5. An invalid model is rejected and logged, and the previous model keeps serving.

Publishing writes the immutable versioned copy **before** the watched key, so every version ever
served can be found again. Rolling back is publishing an older file. `GET /api/ml/model` reports
the replica id, version and source, which the deployment smoke test uses to confirm every
replica converged.

At one HEAD per replica per 30 s, polling costs about 86,000 requests per replica per month,
roughly $0.03.

## 5. Alerting policy

| Decision value | Alert |
|---|---|
| `>= 0` (`ML_DECISION_THRESHOLD`) | none |
| `[-0.04, 0)` | `MEDIUM` |
| `< -0.04` (`ML_HIGH_SEVERITY_DECISION`) | `HIGH` |

On the full synthetic dataset (train and test combined, so optimistic), decisions below -0.04
were fraud 79% of the time versus 45% for all model alerts, which is why that band is HIGH.
Each alert explains itself with the model version, decision value and the feature values behind
it (amount ratio, recent velocity, hours since previous transaction, foreign country, new device,
hour of day).
