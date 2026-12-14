"""
Uploads trained models and evaluation reports to AWS S3 or LocalStack S3.
Supports versioned keys and custom endpoint overrides for local testing.
"""

import os
import sys
from pathlib import Path
from datetime import datetime
from typing import List, Dict, Optional

# Ensure root directory is in sys.path
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

SERVING_MODEL_KEY = "models/isolation_forest.json.gz"


def upload_artifacts_to_s3(
    bucket_name: Optional[str] = None,
    model_path: str = "ml/isolation_forest.joblib",
    reports_dir: str = "ml/reports",
    endpoint_url: Optional[str] = None,
    region_name: str = "us-east-1",
    serving_model_path: str = "ml/isolation_forest.json.gz",
    create_bucket: bool = True
) -> Dict[str, List[str]]:
    """Publishes the model and evaluation reports.

    The exported serving model is written to an immutable, versioned key first and then to
    SERVING_MODEL_KEY, which every API replica polls; replicas hot-swap to it within one
    refresh interval. Rolling back is re-running this with an older export.
    """
    import boto3
    from botocore.exceptions import ClientError

    bucket = bucket_name or os.environ.get("AWS_S3_BUCKET", "risk-monitoring-bucket")
    endpoint = endpoint_url or os.environ.get("AWS_ENDPOINT_URL", None)
    region = os.environ.get("AWS_REGION", region_name)

    client_kwargs = {"region_name": region}
    if endpoint:
        client_kwargs["endpoint_url"] = endpoint

    s3 = boto3.client("s3", **client_kwargs)

    # Ensure bucket exists (local LocalStack workflow; in AWS the bucket is owned by CloudFormation)
    if create_bucket:
        try:
            s3.head_bucket(Bucket=bucket)
        except ClientError:
            try:
                s3.create_bucket(Bucket=bucket)
                print(f"Created S3 bucket '{bucket}'")
            except Exception as e:
                print(f"Warning: Could not create bucket '{bucket}': {e}")

    uploaded_models = []
    uploaded_reports = []
    timestamp = datetime.utcnow().strftime("%Y%m%d_%H%M%S")

    # Upload model
    model_file = Path(model_path)
    if model_file.exists():
        versioned_key = f"models/{timestamp}_{model_file.name}"
        latest_key = f"models/{model_file.name}"

        s3.upload_file(str(model_file), bucket, versioned_key)
        s3.upload_file(str(model_file), bucket, latest_key)
        uploaded_models.extend([versioned_key, latest_key])
        print(f"Uploaded model to s3://{bucket}/{latest_key} (and {versioned_key})")

    # Upload the serving model: immutable versioned copy first, then the key replicas watch
    serving_file = Path(serving_model_path) if serving_model_path else None
    if serving_file and serving_file.exists():
        from ml.export_model import read_document
        version = read_document(str(serving_file)).get("model_version", timestamp)
        versioned_key = f"models/isolation_forest/{version}.json.gz"
        extra = {"ContentType": "application/json", "Metadata": {"model-version": version}}

        s3.upload_file(str(serving_file), bucket, versioned_key, ExtraArgs=extra)
        s3.upload_file(str(serving_file), bucket, SERVING_MODEL_KEY, ExtraArgs=extra)
        uploaded_models.extend([versioned_key, SERVING_MODEL_KEY])
        print(f"Published serving model {version} to s3://{bucket}/{SERVING_MODEL_KEY}")

    # Upload reports
    rep_dir = Path(reports_dir)
    if rep_dir.exists():
        for f in rep_dir.iterdir():
            if f.is_file() and not f.name.startswith("."):
                versioned_key = f"reports/{timestamp}_{f.name}"
                latest_key = f"reports/{f.name}"

                s3.upload_file(str(f), bucket, versioned_key)
                s3.upload_file(str(f), bucket, latest_key)
                uploaded_reports.extend([versioned_key, latest_key])
                print(f"Uploaded report to s3://{bucket}/{latest_key}")

    return {
        "models": uploaded_models,
        "reports": uploaded_reports
    }

if __name__ == "__main__":
    import argparse

    parser = argparse.ArgumentParser(description="Publish model artifacts and reports to S3")
    parser.add_argument("--bucket", help="Target bucket (default: $AWS_S3_BUCKET)")
    parser.add_argument("--serving-model", default="ml/isolation_forest.json.gz")
    parser.add_argument("--no-create-bucket", action="store_true", help="Fail instead of creating a missing bucket")
    cli = parser.parse_args()
    upload_artifacts_to_s3(bucket_name=cli.bucket, serving_model_path=cli.serving_model,
                           create_bucket=not cli.no_create_bucket)

