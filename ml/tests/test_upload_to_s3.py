from unittest.mock import MagicMock, patch
from ml.upload_to_s3 import upload_artifacts_to_s3
from pathlib import Path

def test_upload_artifacts_to_s3(tmp_path):
    mock_s3 = MagicMock()

    # Create dummy model and report files
    model_file = tmp_path / "model.joblib"
    model_file.write_text("dummy model binary")

    reports_dir = tmp_path / "reports"
    reports_dir.mkdir()
    (reports_dir / "report1.json").write_text("{\"metric\": 0.95}")

    with patch("boto3.client", return_value=mock_s3):
        result = upload_artifacts_to_s3(
            bucket_name="test-bucket",
            model_path=str(model_file),
            reports_dir=str(reports_dir),
            endpoint_url="http://localhost:4566",
            region_name="us-east-1",
            serving_model_path=str(tmp_path / "missing.json.gz")
        )

        assert len(result["models"]) == 2 # versioned and latest
        assert len(result["reports"]) == 2 # versioned and latest
        assert any(k.endswith("model.joblib") for k in result["models"])
        assert any(k.endswith("report1.json") for k in result["reports"])

        # Verify S3 upload calls
        assert mock_s3.upload_file.call_count == 4



def test_upload_publishes_versioned_serving_model(tmp_path):
    from sklearn.ensemble import IsolationForest
    import numpy as np
    from ml.export_model import export_model, write_document
    from ml.upload_to_s3 import SERVING_MODEL_KEY

    model = IsolationForest(n_estimators=3, random_state=0).fit(np.random.default_rng(0).normal(size=(40, 10)))
    serving = write_document(export_model(model, model_version="iforest-test-1"), str(tmp_path / "m.json.gz"))

    mock_s3 = MagicMock()
    with patch("boto3.client", return_value=mock_s3):
        result = upload_artifacts_to_s3(
            bucket_name="prod-bucket",
            model_path=str(tmp_path / "absent.joblib"),
            reports_dir=str(tmp_path / "no-reports"),
            serving_model_path=str(serving),
            create_bucket=False
        )

    assert result["models"] == ["models/isolation_forest/iforest-test-1.json.gz", SERVING_MODEL_KEY]
    mock_s3.head_bucket.assert_not_called()
    keys = [c.args[2] for c in mock_s3.upload_file.call_args_list]
    # The immutable versioned copy lands before the key replicas watch
    assert keys == ["models/isolation_forest/iforest-test-1.json.gz", SERVING_MODEL_KEY]
    assert mock_s3.upload_file.call_args_list[1].kwargs["ExtraArgs"]["Metadata"]["model-version"] == "iforest-test-1"
