import gzip
import json

import joblib
import numpy as np
import pandas as pd
import pytest
from sklearn.ensemble import IsolationForest

from ml.export_model import (
    FORMAT,
    average_path_length,
    build_feature_parity_fixture,
    build_parity_fixture,
    decision_function,
    export_model,
    main,
    read_document,
    score_samples,
    write_document,
)
from ml.features import FEATURE_COLUMNS


def _training_matrix(n=600, seed=0):
    rng = np.random.default_rng(seed)
    X = rng.normal(size=(n, len(FEATURE_COLUMNS)))
    X[:10] += 6  # a few obvious outliers
    return X


@pytest.mark.parametrize("max_features", [1.0, 0.6])
def test_exported_scores_match_sklearn(max_features):
    X = _training_matrix()
    model = IsolationForest(n_estimators=25, max_features=max_features, contamination=0.02, random_state=3).fit(X)
    doc = export_model(model)

    assert doc["format"] == FORMAT
    assert doc["feature_names"] == FEATURE_COLUMNS
    assert doc["n_estimators"] == 25 == len(doc["trees"])
    np.testing.assert_allclose(score_samples(doc, X), model.score_samples(X), rtol=0, atol=1e-12)
    assert np.array_equal(decision_function(doc, X) < 0, model.predict(X) == -1)


def test_average_path_length_matches_sklearn():
    from sklearn.ensemble._iforest import _average_path_length

    for n in [1, 2, 3, 10, 256, 1000]:
        assert average_path_length(n) == pytest.approx(float(_average_path_length([n])[0]), abs=1e-15)


def test_tree_arrays_are_consistent():
    model = IsolationForest(n_estimators=5, random_state=1).fit(_training_matrix())
    doc = export_model(model, model_version="test-v1")
    assert doc["model_version"] == "test-v1"
    for tree in doc["trees"]:
        n = len(tree["feature"])
        assert all(len(tree[k]) == n for k in ("threshold", "left", "right", "leaf_value"))
        for i in range(n):
            if tree["left"][i] == -1:
                assert tree["right"][i] == -1 and tree["leaf_value"][i] > 0
            else:
                assert tree["left"][i] > i and tree["right"][i] > i
                assert 0 <= tree["feature"][i] < len(FEATURE_COLUMNS)


def test_export_rejects_feature_count_mismatch():
    model = IsolationForest(n_estimators=3, random_state=0).fit(np.random.default_rng(0).normal(size=(50, 3)))
    with pytest.raises(ValueError):
        export_model(model)


def test_version_changes_with_model_content():
    X = _training_matrix()
    a = export_model(IsolationForest(n_estimators=5, random_state=1).fit(X))
    b = export_model(IsolationForest(n_estimators=5, random_state=1).fit(X))
    c = export_model(IsolationForest(n_estimators=5, random_state=2).fit(X))
    assert a["model_version"] == b["model_version"]
    assert a["model_version"] != c["model_version"]


def test_write_and_read_roundtrip(tmp_path):
    doc = export_model(IsolationForest(n_estimators=4, random_state=0).fit(_training_matrix()))

    gz_path = write_document(doc, str(tmp_path / "model.json.gz"))
    raw = gz_path.read_bytes()
    assert raw[:2] == b"\x1f\x8b"
    assert json.loads(gzip.decompress(raw)) == doc
    assert read_document(str(gz_path)) == doc
    # Identical documents produce identical bytes (stable S3 ETag)
    assert write_document(doc, str(tmp_path / "again.json.gz")).read_bytes() == raw

    plain = write_document(doc, str(tmp_path / "model.json"))
    assert read_document(str(plain)) == doc


def test_parity_fixture_contains_both_classes():
    X = _training_matrix()
    model = IsolationForest(n_estimators=10, contamination=0.05, random_state=0).fit(X)
    doc = export_model(model)
    fixture = build_parity_fixture(model, doc, X, sample_size=90)

    predictions = {s["predict"] for s in fixture["samples"]}
    assert predictions == {-1, 1}
    sample = fixture["samples"][0]
    assert len(sample["features"]) == len(FEATURE_COLUMNS)
    assert sample["decision_function"] == pytest.approx(sample["score_samples"] - doc["offset"])


def _tiny_dataset():
    customers = pd.DataFrame({"id": [1, 2], "home_country": ["US", "GB"]})
    accounts = pd.DataFrame({"id": [10, 20], "customer_id": [1, 2]})
    base = pd.Timestamp("2026-08-01T10:00:00Z")
    rows = []
    for i in range(25):
        rows.append({"id": i + 1, "account_id": 10, "device_id": 100 + (i % 2), "amount": 20.0 + i,
                     "country": "US" if i % 5 else "FR", "channel": ["ONLINE", "POS", "ATM"][i % 3],
                     "txn_time": (base + pd.Timedelta(minutes=3 * i)).isoformat()})
        rows.append({"id": 100 + i, "account_id": 20, "device_id": 200, "amount": 5.0,
                     "country": "GB", "channel": "POS",
                     "txn_time": (base + pd.Timedelta(hours=5 * i)).isoformat()})
    return pd.DataFrame(rows), customers, accounts


def test_feature_parity_fixture():
    txns, customers, accounts = _tiny_dataset()
    fixture = build_feature_parity_fixture(txns, customers, accounts, n_accounts=2)

    assert fixture["feature_names"] == FEATURE_COLUMNS
    assert len(fixture["transactions"]) == 50
    times = [row["txn_time"] for row in fixture["transactions"]]
    assert times == sorted(times)
    first = next(r for r in fixture["transactions"] if r["account_id"] == 10)
    assert first["home_country"] == "US"
    assert first["expected_features"][3] == 720.0  # no previous transaction
    assert max(r["expected_features"][2] for r in fixture["transactions"]) >= 3  # velocity burst present


def test_cli_exports_model_and_fixtures(tmp_path):
    txns, customers, accounts = _tiny_dataset()
    data_dir = tmp_path / "data"
    data_dir.mkdir()
    txns.to_csv(data_dir / "transactions.csv", index=False)
    customers.to_csv(data_dir / "customers.csv", index=False)
    accounts.to_csv(data_dir / "accounts.csv", index=False)

    model_path = tmp_path / "model.joblib"
    joblib.dump(IsolationForest(n_estimators=5, random_state=0).fit(_training_matrix()), model_path)

    out = tmp_path / "out" / "model.json.gz"
    parity = tmp_path / "parity.json"
    feature_parity = tmp_path / "features.json"
    doc = main(["--model", str(model_path), "--out", str(out), "--data-dir", str(data_dir),
                "--parity-out", str(parity), "--feature-parity-out", str(feature_parity), "--version", "cli-v1"])

    assert doc["model_version"] == "cli-v1"
    assert read_document(str(out))["model_version"] == "cli-v1"
    assert json.loads(parity.read_text())["samples"]
    assert json.loads(feature_parity.read_text())["transactions"]
