"""
Exports a trained scikit-learn IsolationForest into a portable, versioned JSON document
("isolation-forest/v1") that the Java service scores natively, so no Python runtime sits on
the request path and every service replica can serve predictions independently.

Each tree is flattened into parallel arrays (feature, threshold, left, right, leaf_value).
For a leaf, leaf_value is the path-length contribution sklearn adds for a sample that lands
there: depth(leaf) + c(n_samples_in_leaf). Scoring then reduces to summing one leaf value per
tree, which keeps the Java implementation small and bit-for-bit comparable with sklearn.

Usage:
    python ml/export_model.py                       # export ml/isolation_forest.joblib
    python ml/export_model.py --parity-out backend/src/test/resources/ml/parity_samples.json
"""

import argparse
import gzip
import hashlib
import json
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Dict, List, Optional

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import numpy as np

from ml.features import FEATURE_COLUMNS

FORMAT = "isolation-forest/v1"
DEFAULT_MODEL_PATH = "ml/isolation_forest.joblib"
DEFAULT_EXPORT_PATH = "ml/isolation_forest.json.gz"
BUNDLED_EXPORT_PATH = "backend/src/main/resources/ml/isolation_forest.json.gz"


def average_path_length(n: float) -> float:
    """Expected path length of an unsuccessful BST search over n points (Liu et al., 2008).

    Mirrors sklearn.ensemble._iforest._average_path_length so leaf values match exactly.
    """
    n = float(n)
    if n <= 1.0:
        return 0.0
    if n <= 2.0:
        return 1.0
    return 2.0 * (np.log(n - 1.0) + np.euler_gamma) - 2.0 * (n - 1.0) / n


def _node_depths(left: np.ndarray, right: np.ndarray) -> np.ndarray:
    """Depth of every node (root = 0). sklearn always numbers children after their parent."""
    depths = np.zeros(len(left), dtype=np.int64)
    for node in range(len(left)):
        if left[node] != -1:
            depths[left[node]] = depths[node] + 1
            depths[right[node]] = depths[node] + 1
    return depths


def _export_tree(estimator, feature_subset) -> Dict[str, list]:
    tree = estimator.tree_
    left = tree.children_left.astype(np.int64)
    right = tree.children_right.astype(np.int64)
    depths = _node_depths(left, right)
    subset = np.asarray(feature_subset, dtype=np.int64)

    feature, threshold, leaf_value = [], [], []
    for node in range(tree.node_count):
        if left[node] == -1:
            feature.append(-1)
            threshold.append(0.0)
            # Same float64 arithmetic order as sklearn: (path_nodes + c(n)) - 1.0
            path_nodes = float(depths[node] + 1)
            leaf_value.append(float(path_nodes + average_path_length(tree.n_node_samples[node]) - 1.0))
        else:
            # Map the tree's (possibly subsampled) feature index back to the full feature vector
            feature.append(int(subset[tree.feature[node]]))
            threshold.append(float(tree.threshold[node]))
            leaf_value.append(0.0)

    return {
        "feature": feature,
        "threshold": threshold,
        "left": left.tolist(),
        "right": right.tolist(),
        "leaf_value": leaf_value,
    }


def export_model(model, feature_names: Optional[List[str]] = None, model_version: Optional[str] = None) -> dict:
    """Converts a fitted IsolationForest into the isolation-forest/v1 document."""
    feature_names = list(feature_names or FEATURE_COLUMNS)
    if model.n_features_in_ != len(feature_names):
        raise ValueError(f"Model expects {model.n_features_in_} features but {len(feature_names)} names were given")

    trees = [_export_tree(est, feats) for est, feats in zip(model.estimators_, model.estimators_features_)]
    max_samples = int(model.max_samples_)

    doc = {
        "format": FORMAT,
        "feature_names": feature_names,
        "n_estimators": len(trees),
        "max_samples": max_samples,
        "average_path_length_max_samples": float(average_path_length(max_samples)),
        "offset": float(model.offset_),
        "contamination": model.contamination if isinstance(model.contamination, str) else float(model.contamination),
        "trees": trees,
    }
    digest = hashlib.sha256(json.dumps(doc, sort_keys=True).encode("utf-8")).hexdigest()[:12]
    created_at = datetime.now(timezone.utc)
    doc["model_version"] = model_version or f"iforest-{created_at.strftime('%Y%m%d')}-{digest}"
    doc["created_at"] = created_at.isoformat()
    try:
        import sklearn
        doc["sklearn_version"] = sklearn.__version__
    except ImportError:  # pragma: no cover
        pass
    return doc


def score_samples(doc: dict, X: np.ndarray) -> np.ndarray:
    """Reference scorer over an exported document; returns sklearn-compatible score_samples."""
    X = np.asarray(X, dtype=np.float32).astype(np.float64)
    depths = np.zeros(X.shape[0], dtype=np.float64)
    for tree in doc["trees"]:
        feature = tree["feature"]
        threshold = tree["threshold"]
        left = tree["left"]
        right = tree["right"]
        leaf_value = tree["leaf_value"]
        for i in range(X.shape[0]):
            node = 0
            while left[node] != -1:
                node = left[node] if X[i, feature[node]] <= threshold[node] else right[node]
            depths[i] += leaf_value[node]
    denominator = doc["n_estimators"] * doc["average_path_length_max_samples"]
    if denominator == 0:
        return -np.ones_like(depths)
    return -(2.0 ** (-depths / denominator))


def decision_function(doc: dict, X: np.ndarray) -> np.ndarray:
    return score_samples(doc, X) - doc["offset"]


def write_document(doc: dict, path: str) -> Path:
    out = Path(path)
    out.parent.mkdir(parents=True, exist_ok=True)
    payload = json.dumps(doc, separators=(",", ":")).encode("utf-8")
    if out.suffix == ".gz":
        # mtime=0 keeps the gzip header free of timestamps, so re-uploading the same document
        # produces the same S3 ETag and replicas do not reload needlessly
        with open(out, "wb") as raw, gzip.GzipFile(filename="", fileobj=raw, mode="wb", mtime=0) as gz:
            gz.write(payload)
    else:
        out.write_bytes(payload)
    return out


def read_document(path: str) -> dict:
    p = Path(path)
    data = p.read_bytes()
    if data[:2] == b"\x1f\x8b":
        data = gzip.decompress(data)
    return json.loads(data.decode("utf-8"))


def build_parity_fixture(model, doc: dict, X: np.ndarray, sample_size: int = 300, random_state: int = 7) -> dict:
    """Samples feature vectors (biased towards anomalies) with sklearn's own scores, so the
    Java scorer can be verified against the reference implementation in its unit tests."""
    X = np.asarray(X, dtype=np.float64)
    rng = np.random.default_rng(random_state)
    decisions = model.decision_function(X)
    most_anomalous = np.argsort(decisions)[: sample_size // 3]
    random_rows = rng.choice(len(X), size=min(len(X), sample_size - len(most_anomalous)), replace=False)
    idx = np.unique(np.concatenate([most_anomalous, random_rows]))
    rows = X[idx]
    return {
        "model_version": doc["model_version"],
        "feature_names": doc["feature_names"],
        "samples": [
            {
                "features": [float(v) for v in row],
                "score_samples": float(s),
                "decision_function": float(d),
                "predict": int(p),
            }
            for row, s, d, p in zip(rows, model.score_samples(rows), model.decision_function(rows), model.predict(rows))
        ],
    }


def build_feature_parity_fixture(df_txns, df_customers, df_accounts, n_accounts: int = 8,
                                 max_rows_per_account: int = 120) -> dict:
    """Raw transaction sequences for a handful of accounts plus the features the training
    pipeline derives from them, so the Java extractor can be checked for training/serving skew.
    Accounts with velocity bursts and foreign activity are preferred so every feature is
    exercised. Features are per-account, so a subset of accounts keeps identical values."""
    from ml.features import extract_features

    features, cols = extract_features(df_txns, df_customers, df_accounts)
    merged = features.merge(df_txns[["id", "account_id"]], on="id")
    stats = merged.groupby("account_id").agg(
        n=("id", "size"),
        burst=("txns_last_10m", "max"),
        foreign=("country_differs_from_home", "max"),
    )
    candidates = stats[(stats["n"] >= 20) & (stats["n"] <= max_rows_per_account)]
    chosen = candidates.sort_values(["burst", "foreign", "n"], ascending=False).head(n_accounts).index

    subset = df_txns[df_txns["account_id"].isin(chosen)].copy()
    subset["txn_time"] = pd_to_iso(subset["txn_time"])
    subset = subset.sort_values("txn_time", kind="stable")
    account_customer = df_accounts.set_index("id")["customer_id"].to_dict()
    customer_country = df_customers.set_index("id")["home_country"].to_dict()
    expected = features.set_index("id")

    return {
        "feature_names": list(cols),
        "transactions": [
            {
                "id": int(row.id),
                "account_id": int(row.account_id),
                "customer_id": int(account_customer[row.account_id]),
                "home_country": str(customer_country[account_customer[row.account_id]]),
                "device_id": int(row.device_id),
                "amount": float(row.amount),
                "country": str(row.country),
                "channel": str(row.channel),
                "txn_time": row.txn_time,
                "expected_features": [float(v) for v in expected.loc[row.id, cols]],
            }
            for row in subset.itertuples()
        ],
    }


def pd_to_iso(series):
    import pandas as pd
    return pd.to_datetime(series, utc=True).dt.strftime("%Y-%m-%dT%H:%M:%S.%fZ")


def main(argv: Optional[List[str]] = None) -> dict:
    parser = argparse.ArgumentParser(description="Export an IsolationForest model for the Java service")
    parser.add_argument("--model", default=DEFAULT_MODEL_PATH, help="Path to the trained joblib model")
    parser.add_argument("--out", action="append", help="Output path(s); .gz is gzip-compressed")
    parser.add_argument("--data-dir", default="data", help="Directory with transactions/customers/accounts CSVs")
    parser.add_argument("--parity-out", help="Write a sklearn parity fixture for the Java unit tests")
    parser.add_argument("--feature-parity-out", help="Write a feature-engineering parity fixture for the Java unit tests")
    parser.add_argument("--version", help="Explicit model version label")
    args = parser.parse_args(argv)

    import joblib
    model = joblib.load(args.model)
    doc = export_model(model, model_version=args.version)

    outputs = args.out or [DEFAULT_EXPORT_PATH]
    for out in outputs:
        written = write_document(doc, out)
        print(f"Exported {doc['model_version']} ({doc['n_estimators']} trees) to {written} "
              f"({written.stat().st_size / 1024:.0f} KiB)")

    if args.parity_out or args.feature_parity_out:
        import pandas as pd
        from ml.features import extract_features

        data = Path(args.data_dir)
        df_txns = pd.read_csv(data / "transactions.csv")
        df_customers = pd.read_csv(data / "customers.csv")
        df_accounts = pd.read_csv(data / "accounts.csv")

        if args.parity_out:
            df_features, cols = extract_features(df_txns, df_customers, df_accounts)
            fixture = build_parity_fixture(model, doc, df_features[cols].to_numpy())
            Path(args.parity_out).parent.mkdir(parents=True, exist_ok=True)
            Path(args.parity_out).write_text(json.dumps(fixture, indent=1))
            print(f"Wrote {len(fixture['samples'])} parity samples to {args.parity_out}")

        if args.feature_parity_out:
            fixture = build_feature_parity_fixture(df_txns, df_customers, df_accounts)
            Path(args.feature_parity_out).parent.mkdir(parents=True, exist_ok=True)
            Path(args.feature_parity_out).write_text(json.dumps(fixture, indent=1))
            print(f"Wrote {len(fixture['transactions'])} feature parity rows to {args.feature_parity_out}")

    return doc


if __name__ == "__main__":
    main()
