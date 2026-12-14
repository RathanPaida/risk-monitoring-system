#!/usr/bin/env python3
"""
Deploys, verifies and tears down the Risk Monitoring System on AWS.

Requirements: Python 3.10+ with boto3, plus Maven and JDK 21+ for the image build. Images are built
with Jib, so neither Docker nor the AWS CLI is needed. Credentials come from the standard AWS chain
(environment, ~/.aws profile, SSO or a GitHub OIDC role).

    python infra/deploy.py up                 # bootstrap + build + deploy + publish-model + smoke
    python infra/deploy.py up --tier production   # highly available Fargate/ALB setup instead
    python infra/deploy.py pause | resume     # free tier: stop compute between demos to save credits
    python infra/deploy.py build              # build and push an image, print its URI
    python infra/deploy.py deploy --image-uri <uri>
    python infra/deploy.py publish-model      # roll a model out to every replica via S3
    python infra/deploy.py smoke              # end-to-end verification against the live stack
    python infra/deploy.py outputs
    python infra/deploy.py destroy --yes [--delete-snapshots]
"""

import argparse
import base64
import csv
import gzip
import io
import json
import os
import random
import secrets
import shutil
import ssl
import statistics
import subprocess
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path

import boto3
from botocore.exceptions import ClientError, WaiterError

ROOT = Path(__file__).resolve().parent.parent
TEMPLATES = ROOT / "infra" / "cloudformation"
TIER_TEMPLATES = {"free": TEMPLATES / "app-free.yaml", "production": TEMPLATES / "app.yaml"}
# Free tier keeps generated credentials in SSM Parameter Store (SecureString parameters are free)
FREE_TIER_PARAMETERS = ("db-password", "analyst-password", "manager-password", "origin-verify-token")
BUNDLED_MODEL = ROOT / "backend" / "src" / "main" / "resources" / "ml" / "isolation_forest.json.gz"
SERVING_MODEL_KEY = "models/isolation_forest.json.gz"
CLOUDFRONT_PREFIX_LIST = "com.amazonaws.global.cloudfront.origin-facing"
TERMINAL_OK = {"CREATE_COMPLETE", "UPDATE_COMPLETE", "DELETE_COMPLETE", "IMPORT_COMPLETE"}


def log(message: str) -> None:
    print(f"[{datetime.now().strftime('%H:%M:%S')}] {message}", flush=True)


class Environment:
    def __init__(self, name: str, region: str | None, profile: str | None, cfn_role_arn: str | None = None,
                 tier: str = "free"):
        self.name = name
        self.tier = tier
        self.session = boto3.Session(region_name=region, profile_name=profile)
        if not self.session.region_name:
            sys.exit("No AWS region configured: pass --region or set AWS_REGION")
        self.region = self.session.region_name
        self.cfn_role_arn = cfn_role_arn
        self.app_stack = f"{name}-app"
        self.ecr_stack = f"{name}-ecr"

    def client(self, service: str):
        return self.session.client(service)

    def account_id(self) -> str:
        return self.client("sts").get_caller_identity()["Account"]


# ------------------------------------------------------------------ CloudFormation helpers

def stack_status(cfn, stack: str) -> str | None:
    try:
        return cfn.describe_stacks(StackName=stack)["Stacks"][0]["StackStatus"]
    except ClientError as e:
        if "does not exist" in str(e):
            return None
        raise


def stack_outputs(env: Environment, stack: str) -> dict:
    desc = env.client("cloudformation").describe_stacks(StackName=stack)["Stacks"][0]
    return {o["OutputKey"]: o["OutputValue"] for o in desc.get("Outputs", [])}


def stack_parameters(env: Environment, stack: str) -> dict:
    desc = env.client("cloudformation").describe_stacks(StackName=stack)["Stacks"][0]
    return {p["ParameterKey"]: p.get("ParameterValue") for p in desc.get("Parameters", [])}


def wait_for_stack(cfn, stack: str, since: datetime) -> str:
    """Streams stack events until the stack reaches a terminal state; returns that state."""
    seen = set()
    while True:
        try:
            events = cfn.describe_stack_events(StackName=stack)["StackEvents"]
        except ClientError as e:
            if "does not exist" in str(e):
                return "DELETE_COMPLETE"
            raise
        for event in reversed(events):
            if event["EventId"] in seen or event["Timestamp"] < since:
                continue
            seen.add(event["EventId"])
            reason = f" - {event['ResourceStatusReason']}" if event.get("ResourceStatusReason") else ""
            log(f"  {event['LogicalResourceId']:<28} {event['ResourceStatus']}{reason}")
        status = stack_status(cfn, stack) or "DELETE_COMPLETE"
        if not status.endswith("_IN_PROGRESS"):
            return status
        time.sleep(15)


def print_service_diagnostics(env: Environment) -> None:
    """Why tasks stopped and their latest error logs, so a failed rollout is debuggable."""
    cluster, service = f"{env.name}-cluster", f"{env.name}-api"
    ecs, logs = env.client("ecs"), env.client("logs")
    try:
        arns = ecs.list_tasks(cluster=cluster, serviceName=service, desiredStatus="STOPPED")["taskArns"][:5]
        for task in ecs.describe_tasks(cluster=cluster, tasks=arns)["tasks"] if arns else []:
            reasons = [c.get("reason") for c in task.get("containers", []) if c.get("reason")]
            log(f"  stopped task {task['taskArn'].rsplit('/', 1)[-1]}: {task.get('stoppedReason')} {reasons}")
        events = logs.filter_log_events(logGroupName=f"/ecs/{env.name}/api", limit=200,
                                        startTime=int((time.time() - 1800) * 1000))["events"]
        for e in [e for e in events if '"ERROR"' in e["message"] or "Exception" in e["message"]][-15:]:
            log("  " + e["message"][:400])
    except ClientError as e:
        log(f"  (diagnostics unavailable: {e})")


def deploy_stack(env: Environment, stack: str, template: Path, parameters: dict,
                 keep_previous: tuple = (), use_role: bool = False) -> None:
    cfn = env.client("cloudformation")
    status = stack_status(cfn, stack)
    if status == "ROLLBACK_COMPLETE":
        log(f"{stack} is in ROLLBACK_COMPLETE after a failed create; deleting it first")
        since = datetime.now(timezone.utc)
        cfn.delete_stack(StackName=stack)
        wait_for_stack(cfn, stack, since)
        status = None

    params = [{"ParameterKey": k, "ParameterValue": str(v)} for k, v in parameters.items()]
    if status:
        params += [{"ParameterKey": k, "UsePreviousValue": True} for k in keep_previous if k not in parameters]
    kwargs = dict(
        StackName=stack,
        TemplateBody=template.read_text(encoding="utf-8"),
        Parameters=params,
        Capabilities=["CAPABILITY_IAM", "CAPABILITY_NAMED_IAM"],
        Tags=[{"Key": "Project", "Value": env.name}, {"Key": "Tier", "Value": env.tier}],
    )
    if use_role and env.cfn_role_arn:
        kwargs["RoleARN"] = env.cfn_role_arn

    since = datetime.now(timezone.utc)
    if status is None:
        log(f"Creating stack {stack}")
        cfn.create_stack(OnFailure="ROLLBACK", **kwargs)
    else:
        log(f"Updating stack {stack}")
        try:
            cfn.update_stack(**kwargs)
        except ClientError as e:
            if "No updates are to be performed" in str(e):
                log(f"{stack} is already up to date")
                return
            raise
    final = wait_for_stack(cfn, stack, since)
    if final not in TERMINAL_OK:
        if stack == env.app_stack:
            print_service_diagnostics(env)
        sys.exit(f"Stack {stack} ended in {final}; see the events above")
    log(f"{stack}: {final}")


# ------------------------------------------------------------------ Commands

def ensure_service_linked_role(env: Environment, service: str) -> None:
    try:
        env.client("iam").create_service_linked_role(AWSServiceName=service)
        log(f"Created service-linked role for {service}")
    except ClientError as e:
        if "has been taken" not in str(e) and "already exists" not in str(e).lower():
            raise


def cmd_bootstrap(env: Environment, args) -> None:
    ensure_service_linked_role(env, "ecs.amazonaws.com")
    deploy_stack(env, env.ecr_stack, TEMPLATES / "ecr.yaml", {"EnvironmentName": env.name})


def git_revision() -> str:
    try:
        sha = subprocess.run(["git", "rev-parse", "--short=8", "HEAD"], cwd=ROOT, capture_output=True,
                             text=True, check=True).stdout.strip()
        dirty = subprocess.run(["git", "status", "--porcelain", "--untracked-files=no"], cwd=ROOT,
                               capture_output=True, text=True, check=True).stdout.strip()
        return sha + ("-dirty" if dirty else "")
    except (subprocess.CalledProcessError, FileNotFoundError):
        return "nogit"


def cmd_build(env: Environment, args) -> str:
    repository = stack_outputs(env, env.ecr_stack)["RepositoryUri"]
    tag = f"{git_revision()}-{datetime.now(timezone.utc).strftime('%Y%m%d%H%M%S')}"
    image = f"{repository}:{tag}"

    auth = env.client("ecr").get_authorization_token()["authorizationData"][0]
    username, password = base64.b64decode(auth["authorizationToken"]).decode().split(":", 1)

    mvn = shutil.which("mvn") or shutil.which("mvn.cmd")
    if not mvn:
        sys.exit("Maven (mvn) is required to build the image")
    log(f"Building and pushing {image} with Jib")
    subprocess.run(
        [mvn, "-B", "-q", "-Pjib", "-DskipTests", "package", "jib:build", f"-Dimage={image}"],
        cwd=ROOT / "backend",
        env={**os.environ, "JIB_REGISTRY_USERNAME": username, "JIB_REGISTRY_PASSWORD": password},
        check=True,
    )
    log(f"Pushed {image}")
    return image


def resolve_prefix_list(env: Environment) -> str:
    lists = env.client("ec2").describe_managed_prefix_lists(
        Filters=[{"Name": "prefix-list-name", "Values": [CLOUDFRONT_PREFIX_LIST]}])["PrefixLists"]
    if not lists:
        sys.exit(f"Managed prefix list {CLOUDFRONT_PREFIX_LIST} not found in {env.region}")
    return lists[0]["PrefixListId"]


def resolve_postgres_version(env: Environment, major: str) -> str:
    """Latest available minor version of the requested PostgreSQL major version."""
    rds = env.client("rds")
    versions = []
    for page in rds.get_paginator("describe_db_engine_versions").paginate(Engine="postgres"):
        for v in page["DBEngineVersions"]:
            if v.get("MajorEngineVersion") == major and v.get("Status", "available") == "available":
                versions.append(v["EngineVersion"])
    if not versions:
        sys.exit(f"No PostgreSQL {major}.x versions available in {env.region}")
    return max(versions, key=lambda s: tuple(int(p) if p.isdigit() else 0 for p in s.split(".")))


def ensure_free_tier_parameters(env: Environment) -> dict:
    """Creates the generated passwords and origin token once; later deploys reuse them."""
    ssm = env.client("ssm")
    values = {}
    for name in FREE_TIER_PARAMETERS:
        path = f"/{env.name}/{name}"
        try:
            values[name] = ssm.get_parameter(Name=path, WithDecryption=True)["Parameter"]["Value"]
        except ClientError as e:
            if "ParameterNotFound" not in str(e):
                raise
            # Hex keeps the value valid for RDS (no '/', '@', '"' or spaces) and for HTTP headers
            values[name] = secrets.token_hex(20)
            ssm.put_parameter(Name=path, Value=values[name], Type="SecureString",
                              Description=f"Generated by infra/deploy.py for {env.name}")
            log(f"Created SecureString parameter {path}")
    return values


def deployed_tier(env: Environment) -> str | None:
    try:
        desc = env.client("cloudformation").describe_stacks(StackName=env.app_stack)["Stacks"][0]
    except ClientError:
        return None
    return {t["Key"]: t["Value"] for t in desc.get("Tags", [])}.get("Tier", "production")


def cmd_deploy(env: Environment, args, image: str | None = None) -> dict:
    image = image or args.image_uri
    cfn = env.client("cloudformation")
    status = stack_status(cfn, env.app_stack)
    exists = status not in (None, "ROLLBACK_COMPLETE")
    if exists and deployed_tier(env) != env.tier:
        sys.exit(f"{env.app_stack} runs the '{deployed_tier(env)}' tier; destroy it before switching to '{env.tier}'")

    desired = args.desired_count if args.desired_count is not None else (1 if env.tier == "free" else 2)
    params = {
        "EnvironmentName": env.name,
        "CloudFrontPrefixListId": resolve_prefix_list(env),
        "DesiredCount": desired,
        "SeedDemoData": "true" if args.seed_demo_data else "false",
        "AlarmEmail": args.alarm_email or "",
    }
    if env.tier == "free":
        params["OriginVerifyToken"] = ensure_free_tier_parameters(env)["origin-verify-token"]
        params["EnableCloudFront"] = "false" if args.no_cloudfront else "true"
    else:
        params["DeletionProtection"] = "true" if args.deletion_protection else "false"
    if image:
        params["ImageUri"] = image
    elif not exists:
        sys.exit("--image-uri is required for the first deployment (or run 'up')")

    template = TIER_TEMPLATES[env.tier]
    log(f"Deploying the '{env.tier}' tier ({template.name})")
    if not exists:
        params["DBEngineVersion"] = resolve_postgres_version(env, args.postgres_major)
        log(f"Using PostgreSQL {params['DBEngineVersion']}")
        # Create the infrastructure with no tasks first. If the first tasks then fail to start,
        # only the service update rolls back: the database and logs stay for diagnosis instead
        # of the whole stack being deleted.
        deploy_stack(env, env.app_stack, template, {**params, "DesiredCount": 0},
                     keep_previous=("ImageUri", "DBEngineVersion"), use_role=True)
    deploy_stack(env, env.app_stack, template, params,
                 keep_previous=("ImageUri", "DBEngineVersion"), use_role=True)
    outputs = stack_outputs(env, env.app_stack)
    for key in ("ApiUrl", "SwaggerUrl", "DataBucketName", "JobsTableName", "LogGroupName"):
        log(f"{key}: {outputs.get(key)}")
    return outputs


def cmd_pause(env: Environment, args) -> None:
    """Free tier: stop the task, the instance and the database between demos.

    Stopped compute is not billed; storage and the Elastic IP still are (about USD 7/month).
    RDS restarts a stopped database automatically after 7 days, so pause again if needed.
    """
    out = stack_outputs(env, env.app_stack)
    if "InstanceId" not in out:
        sys.exit("pause/resume applies to the free tier only")
    env.client("ecs").update_service(cluster=out["ClusterName"], service=out["ServiceName"], desiredCount=0)
    env.client("ec2").stop_instances(InstanceIds=[out["InstanceId"]])
    try:
        env.client("rds").stop_db_instance(DBInstanceIdentifier=out["DatabaseInstanceId"])
    except ClientError as e:
        log(f"Database not stopped: {e}")
    log("Paused: service scaled to 0, instance and database stopping")


def cmd_resume(env: Environment, args) -> None:
    out = stack_outputs(env, env.app_stack)
    if "InstanceId" not in out:
        sys.exit("pause/resume applies to the free tier only")
    rds, ec2 = env.client("rds"), env.client("ec2")
    try:
        rds.start_db_instance(DBInstanceIdentifier=out["DatabaseInstanceId"])
    except ClientError as e:
        log(f"Database start: {e}")
    ec2.start_instances(InstanceIds=[out["InstanceId"]])
    log("Waiting for the database and instance to be available (about 5-10 minutes)")
    rds.get_waiter("db_instance_available").wait(DBInstanceIdentifier=out["DatabaseInstanceId"])
    ec2.get_waiter("instance_running").wait(InstanceIds=[out["InstanceId"]])
    env.client("ecs").update_service(cluster=out["ClusterName"], service=out["ServiceName"], desiredCount=1)
    env.client("ecs").get_waiter("services_stable").wait(cluster=out["ClusterName"], services=[out["ServiceName"]])
    log(f"Resumed: {out['ApiUrl']}")


def cmd_publish_model(env: Environment, args) -> str:
    outputs = stack_outputs(env, env.app_stack)
    bucket = outputs["DataBucketName"]
    model_path = Path(args.model) if getattr(args, "model", None) else BUNDLED_MODEL
    data = model_path.read_bytes()
    version = json.loads(gzip.decompress(data) if data[:2] == b"\x1f\x8b" else data)["model_version"]
    s3 = env.client("s3")
    extra = {"ContentType": "application/json", "Metadata": {"model-version": version}}
    # Immutable versioned copy first, then the key every replica watches
    s3.put_object(Bucket=bucket, Key=f"models/isolation_forest/{version}.json.gz", Body=data, **extra)
    s3.put_object(Bucket=bucket, Key=SERVING_MODEL_KEY, Body=data, **extra)
    reports = ROOT / "ml" / "reports"
    if reports.is_dir():
        for f in reports.iterdir():
            if f.is_file():
                s3.upload_file(str(f), bucket, f"reports/{f.name}")
    log(f"Published model {version} to s3://{bucket}/{SERVING_MODEL_KEY}")
    return version


def cmd_outputs(env: Environment, args) -> None:
    print(json.dumps(stack_outputs(env, env.app_stack), indent=2))


def empty_bucket(env: Environment, bucket: str) -> None:
    s3 = env.client("s3")
    try:
        paginator = s3.get_paginator("list_object_versions")
        for page in paginator.paginate(Bucket=bucket):
            objects = [{"Key": v["Key"], "VersionId": v["VersionId"]}
                       for v in page.get("Versions", []) + page.get("DeleteMarkers", [])]
            for i in range(0, len(objects), 1000):
                s3.delete_objects(Bucket=bucket, Delete={"Objects": objects[i:i + 1000], "Quiet": True})
        log(f"Emptied s3://{bucket}")
    except ClientError as e:
        if "NoSuchBucket" not in str(e):
            raise


def cmd_destroy(env: Environment, args) -> None:
    if not args.yes:
        sys.exit("Refusing to destroy without --yes")
    cfn = env.client("cloudformation")
    # Act on the tier that is actually deployed, not the command-line default
    tier = deployed_tier(env) or env.tier
    if stack_status(cfn, env.app_stack):
        outputs = stack_outputs(env, env.app_stack)
        secret_arns = [outputs.get(k) for k in ("AnalystPasswordSecretArn", "ManagerPasswordSecretArn")]
        if outputs.get("DataBucketName"):
            empty_bucket(env, outputs["DataBucketName"])
        since = datetime.now(timezone.utc)
        log(f"Deleting stack {env.app_stack} (the database leaves a final snapshot)")
        cfn.delete_stack(StackName=env.app_stack)
        final = wait_for_stack(cfn, env.app_stack, since)
        if final != "DELETE_COMPLETE":
            sys.exit(f"{env.app_stack} ended in {final}")
        # Secrets otherwise sit in a recovery window and block redeploying with the same names
        sm = env.client("secretsmanager")
        for name in [a for a in secret_arns if a] + [f"{env.name}/app/origin-verify"]:
            try:
                sm.delete_secret(SecretId=name, ForceDeleteWithoutRecovery=True)
            except ClientError:
                pass
    ssm = env.client("ssm")
    for name in FREE_TIER_PARAMETERS:
        try:
            ssm.delete_parameter(Name=f"/{env.name}/{name}")
        except ClientError:
            pass
    # The free tier exists to cost nothing, so its final snapshot goes too unless asked to keep it
    if args.delete_snapshots or (tier == "free" and not args.keep_snapshots):
        rds = env.client("rds")
        for snap in rds.describe_db_snapshots(DBInstanceIdentifier=f"{env.name}-db", SnapshotType="manual")["DBSnapshots"]:
            rds.delete_db_snapshot(DBSnapshotIdentifier=snap["DBSnapshotIdentifier"])
            log(f"Deleted snapshot {snap['DBSnapshotIdentifier']}")
    if stack_status(cfn, env.ecr_stack):
        since = datetime.now(timezone.utc)
        cfn.delete_stack(StackName=env.ecr_stack)
        wait_for_stack(cfn, env.ecr_stack, since)
    log("Environment destroyed")


# ------------------------------------------------------------------ Smoke test

class Http:
    def __init__(self, base_url: str):
        self.base = base_url.rstrip("/")
        self.context = ssl.create_default_context()

    def call(self, method: str, path: str, auth: tuple | None = None, body=None, headers: dict | None = None,
             timeout: float = 30, base: str | None = None):
        url = (base or self.base) + path
        data = json.dumps(body).encode() if body is not None else None
        request = urllib.request.Request(url, data=data, method=method)
        request.add_header("Accept", "application/json")
        if data is not None:
            request.add_header("Content-Type", "application/json")
        if auth:
            token = base64.b64encode(f"{auth[0]}:{auth[1]}".encode()).decode()
            request.add_header("Authorization", f"Basic {token}")
        for k, v in (headers or {}).items():
            request.add_header(k, v)
        started = time.perf_counter()
        try:
            with urllib.request.urlopen(request, timeout=timeout, context=self.context) as resp:
                raw, status, resp_headers = resp.read(), resp.status, resp.headers
        except urllib.error.HTTPError as e:
            raw, status, resp_headers = e.read(), e.code, e.headers
        # Header names are case-insensitive and proxies may change their case
        resp_headers = {k.lower(): v for k, v in resp_headers.items()}
        elapsed_ms = (time.perf_counter() - started) * 1000
        try:
            payload = json.loads(raw) if raw else None
        except ValueError:
            payload = raw.decode(errors="replace")
        return status, resp_headers, payload, elapsed_ms


class SmokeReport:
    def __init__(self):
        self.checks = []
        self.metrics = {}

    def check(self, name: str, ok: bool, detail: str = "") -> bool:
        self.checks.append({"check": name, "passed": bool(ok), "detail": detail})
        log(f"{'PASS' if ok else 'FAIL'}  {name}{' - ' + detail if detail else ''}")
        return ok

    @property
    def passed(self) -> bool:
        return all(c["passed"] for c in self.checks)


def demo_home_country(customer_id: int) -> str:
    """Mirrors db/demo/R__demo_reference_data.sql."""
    return ["US", "US", "US", "US", "US", "US", "GB", "IN", "DE", "CA"][customer_id % 10]


def generate_batch(id_base: int, normal: int, seed: int = 7) -> tuple[list[dict], dict]:
    """Realistic history for demo accounts 1-200 plus injected fraud patterns."""
    rng = random.Random(seed)
    now = datetime.now(timezone.utc).replace(microsecond=0)
    rows, next_id = [], id_base
    injected = {"velocity_bursts": 0, "foreign_high_value": 0}

    def add(account, merchant, amount, country, channel, when):
        nonlocal next_id
        rows.append({"id": next_id, "account_id": account, "merchant_id": merchant, "device_id": account,
                     "amount": f"{amount:.2f}", "currency": "USD", "country": country,
                     "txn_time": when.strftime("%Y-%m-%dT%H:%M:%SZ"), "channel": channel})
        next_id += 1

    for _ in range(normal):
        account = rng.randint(1, 200)
        when = now - timedelta(days=rng.uniform(1, 20), seconds=rng.randint(0, 86_400))
        when = when.replace(hour=rng.choice(range(8, 22)))
        add(account, rng.randint(1, 120), rng.lognormvariate(3.6, 0.6), demo_home_country(account),
            rng.choice(["POS", "POS", "ONLINE", "ATM"]), when)

    # Velocity bursts: 12 card-testing transactions inside a few minutes
    for account in (11, 22, 33, 44):
        start = now - timedelta(hours=rng.randint(2, 20))
        for i in range(12):
            add(account, 5, rng.uniform(1, 9), demo_home_country(account), "ONLINE", start + timedelta(seconds=20 * i))
        injected["velocity_bursts"] += 1

    # Account takeover: large foreign online purchase at night
    for account in (55, 66, 77, 88, 99, 111):
        add(account, 9, rng.uniform(3500, 6000), "NG", "ONLINE",
            (now - timedelta(days=1)).replace(hour=3, minute=rng.randint(0, 59)))
        injected["foreign_high_value"] += 1

    rows.sort(key=lambda r: r["txn_time"])
    return rows, injected


def to_csv(rows: list[dict]) -> bytes:
    buf = io.StringIO()
    writer = csv.DictWriter(buf, fieldnames=list(rows[0].keys()), lineterminator="\n")
    writer.writeheader()
    writer.writerows(rows)
    return buf.getvalue().encode()


def wait_for_batch(env: Environment, bucket: str, table: str, key: str, etag: str, timeout_s: int = 600) -> dict | None:
    ddb, s3 = env.client("dynamodb"), env.client("s3")
    batch_key = f"{key}:{etag}"
    processed_key = "processed/" + key.rsplit("/", 1)[-1]
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        item = ddb.get_item(TableName=table, Key={"batch_key": {"S": batch_key}}).get("Item")
        if item and item["status"]["S"] in ("DONE", "FAILED"):
            moved = s3.list_objects_v2(Bucket=bucket, Prefix=processed_key).get("KeyCount", 0) > 0
            return {k: list(v.values())[0] for k, v in item.items()} | {"moved_to_processed": moved}
        time.sleep(10)
    return None


def cmd_smoke(env: Environment, args) -> bool:
    outputs = stack_outputs(env, env.app_stack)
    params = stack_parameters(env, env.app_stack)
    http = Http(outputs["ApiUrl"])
    bucket, table = outputs["DataBucketName"], outputs["JobsTableName"]
    report = SmokeReport()
    if "AnalystPasswordParameter" in outputs:
        ssm = env.client("ssm")
        read = lambda name: ssm.get_parameter(Name=name, WithDecryption=True)["Parameter"]["Value"]
        analyst = ("analyst1", read(outputs["AnalystPasswordParameter"]))
        manager = ("manager1", read(outputs["ManagerPasswordParameter"]))
    else:
        sm = env.client("secretsmanager")
        analyst = ("analyst1", sm.get_secret_value(SecretId=outputs["AnalystPasswordSecretArn"])["SecretString"])
        manager = ("manager1", sm.get_secret_value(SecretId=outputs["ManagerPasswordSecretArn"])["SecretString"])
    behind_cloudfront = outputs["ApiUrl"].startswith("https://")

    # 1. Edge, TLS and origin protection
    deadline = time.time() + 600
    status = None
    while time.time() < deadline:
        try:
            status, headers, body, _ = http.call("GET", "/actuator/health/liveness")
            if status == 200:
                break
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            pass
        time.sleep(15)
    report.check("Liveness through " + ("CloudFront (HTTPS)" if behind_cloudfront else "the instance (HTTP)"),
                 status == 200 and body.get("status") == "UP", f"HTTP {status}")
    if behind_cloudfront:
        report.check("HSTS header added at the edge", "strict-transport-security" in headers)
        origin = outputs.get("LoadBalancerDnsName") or outputs.get("OriginDnsName")
        try:
            s, _, _, _ = http.call("GET", "/api/ml/model", base=f"http://{origin}", timeout=8)
            report.check("Direct origin access blocked", s == 403, f"HTTP {s}")
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as e:
            report.check("Direct origin access blocked", True, f"connection refused/timed out ({type(e).__name__})")

    # 2. Authentication and secrets
    s, _, _, _ = http.call("GET", "/api/ml/model")
    report.check("Anonymous API call rejected", s == 401, f"HTTP {s}")
    s, _, _, _ = http.call("GET", "/api/ml/model", auth=("manager1", "Manager123!"))
    report.check("Public demo password rejected in production", s == 401, f"HTTP {s}")
    s, _, _, _ = http.call("GET", "/actuator/metrics", auth=analyst)
    report.check("Metrics restricted to managers", s == 403, f"HTTP {s}")

    # 3. Model rollout through S3 reaches every replica
    version = cmd_publish_model(env, args)
    expected = int(params.get("DesiredCount", 1))
    converged, seen, deadline = False, {}, time.time() + 240
    while time.time() < deadline and not converged:
        # One sampling round: enough requests through the ALB to reach every replica
        seen = {}
        for _ in range(expected * 6):
            s, _, body, _ = http.call("GET", "/api/ml/model", auth=manager)
            if s == 200:
                seen[body["replica"]] = (body["version"], body["source"])
        converged = len(seen) >= expected and all(
            v == version and src.startswith("s3://") for v, src in seen.values())
        if not converged:
            time.sleep(5)
    report.check("Model hot-swapped from S3 on every replica", converged,
                 f"{len(seen)} replica(s): " + ", ".join(f"{r} -> {v} ({src.split(':')[0]})" for r, (v, src) in seen.items()))

    # 4. Batch ingestion: S3 -> DynamoDB lease -> rules + ML -> PostgreSQL
    id_base = int(time.time()) * 10_000
    rows, injected = generate_batch(id_base, args.transactions)
    payload = to_csv(rows)
    key = f"incoming/smoke-{id_base}.csv"
    started = time.time()
    etag = env.client("s3").put_object(Bucket=bucket, Key=key, Body=payload)["ETag"].strip('"')
    log(f"Uploaded {len(rows)} transactions to s3://{bucket}/{key}")
    job = wait_for_batch(env, bucket, table, key, etag)
    ingest_seconds = time.time() - started
    report.check("S3 batch ingested exactly once", bool(job) and job.get("status") == "DONE"
                 and int(job.get("records_processed", -1)) == len(rows) and job.get("moved_to_processed"),
                 f"{job and job.get('records_processed')} records, {job and job.get('alerts_generated')} alerts, "
                 f"{ingest_seconds:.0f}s, worker {job and job.get('worker_id')}")
    report.metrics["batch"] = {"transactions": len(rows), "alerts": int(job["alerts_generated"]) if job else None,
                               "seconds_from_upload_to_done": round(ingest_seconds, 1), "injected": injected}

    replay_key = f"incoming/smoke-{id_base}-redelivery.csv"
    replay_etag = env.client("s3").put_object(Bucket=bucket, Key=replay_key, Body=payload)["ETag"].strip('"')
    replay = wait_for_batch(env, bucket, table, replay_key, replay_etag)
    report.check("Redelivered batch skipped every duplicate", bool(replay) and replay.get("status") == "DONE"
                 and int(replay.get("records_processed", -1)) == 0, f"{replay and replay.get('records_processed')} new rows")

    # 5. Alerts for the batch via the keyset feed
    rules, cursor, pages, batch_ids = {}, None, 0, range(id_base, id_base + len(rows))
    while pages < 40:
        q = "/api/alerts/feed?limit=200" + (f"&cursor={cursor}" if cursor else "")
        s, _, body, _ = http.call("GET", q, auth=manager)
        if s != 200:
            break
        pages += 1
        for alert in body["items"]:
            if alert["txnId"] in batch_ids:
                rules[alert["ruleName"]] = rules.get(alert["ruleName"], 0) + 1
        if not body["hasMore"]:
            break
        cursor = body["nextCursor"]
    report.check("Velocity bursts detected", rules.get("VelocityRule", 0) > 0, f"{rules.get('VelocityRule', 0)} alerts")
    report.check("Isolation Forest flagged anomalies", rules.get("IsolationForestRule", 0) > 0,
                 f"{rules.get('IsolationForestRule', 0)} alerts")
    report.check("Keyset feed paginated", pages >= 1, f"{pages} page(s) walked")
    report.metrics["alerts_by_detector"] = rules

    # 6. Online scoring latency (client-side, through CloudFront)
    latencies = []
    for i in range(args.latency_samples):
        account = 150 + (i % 40)
        s, _, body, ms = http.call("POST", "/api/transactions", auth=analyst, body={
            "accountId": account, "merchantId": 1 + i % 120, "deviceId": account, "amount": 25.0 + i,
            "currency": "USD", "country": demo_home_country(account), "channel": "POS",
            "txnTime": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")})
        if s == 201:
            latencies.append(ms)
    latencies.sort()
    if latencies:
        report.metrics["online_ingest_latency_ms"] = {
            "samples": len(latencies), "p50": round(statistics.median(latencies), 1),
            "p95": round(latencies[int(0.95 * (len(latencies) - 1))], 1)}
    report.check("Online ingestion and scoring", len(latencies) == args.latency_samples,
                 json.dumps(report.metrics.get("online_ingest_latency_ms")))

    # 7. Alert workflow and immutable audit trail
    s, _, body, _ = http.call("GET", "/api/alerts/feed?status=OPEN&limit=1", auth=analyst)
    alert_id = body["items"][0]["id"] if s == 200 and body["items"] else None
    steps = []
    if alert_id:
        steps.append(http.call("POST", f"/api/alerts/{alert_id}/claim", auth=analyst)[0])
        steps.append(http.call("POST", f"/api/alerts/{alert_id}/escalate", auth=analyst,
                               body={"reason": "Smoke test escalation"})[0])
        steps.append(http.call("POST", f"/api/alerts/{alert_id}/close", auth=analyst,
                               body={"outcome": "CONFIRMED", "comment": "analyst attempt"})[0])
        steps.append(http.call("POST", f"/api/alerts/{alert_id}/close", auth=manager,
                               body={"outcome": "CONFIRMED", "comment": "Smoke test confirmed"})[0])
        s, _, audit, _ = http.call("GET", f"/api/audit?alertId={alert_id}", auth=manager)
        audit_entries = len(audit) if isinstance(audit, list) else -1
    else:
        audit_entries = -1
    report.check("Alert workflow with role checks", steps == [200, 200, 403, 200], f"alert {alert_id}: {steps}")
    report.check("Audit trail recorded every transition", audit_entries >= 4, f"{audit_entries} entries")

    # 8. Error handling and API docs
    s, h, body, _ = http.call("GET", "/api/alerts/feed?limit=0", auth=manager, headers={"X-Request-Id": f"smoke-{id_base}"})
    report.check("Validation error carries the request id", s == 400 and h.get("x-request-id") == f"smoke-{id_base}"
                 and isinstance(body, dict) and body.get("requestId") == f"smoke-{id_base}", f"HTTP {s}")
    s, _, _, _ = http.call("GET", "/v3/api-docs")
    report.check("OpenAPI document served", s == 200, f"HTTP {s}")

    result = {"environment": env.name, "region": env.region, "api_url": outputs["ApiUrl"],
              "timestamp": datetime.now(timezone.utc).isoformat(), "model_version": version,
              "passed": report.passed, "checks": report.checks, "metrics": report.metrics}
    out = ROOT / "infra" / "smoke-results.json"
    out.write_text(json.dumps(result, indent=2))
    log(f"Smoke test {'PASSED' if report.passed else 'FAILED'}: "
        f"{sum(c['passed'] for c in report.checks)}/{len(report.checks)} checks; details in {out}")
    return report.passed


def cmd_up(env: Environment, args) -> None:
    cmd_bootstrap(env, args)
    image = cmd_build(env, args)
    cmd_deploy(env, args, image=image)
    if not cmd_smoke(env, args):
        sys.exit(1)


def main(argv=None) -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("command", choices=["up", "bootstrap", "build", "deploy", "publish-model", "smoke",
                                            "outputs", "pause", "resume", "destroy"])
    parser.add_argument("--tier", choices=["free", "production"], default=os.environ.get("RISKMONITOR_TIER", "free"),
                        help="free: one EC2 instance, no load balancer (~USD 28/month of credits); "
                             "production: Fargate across two AZs behind an ALB (~USD 85/month)")
    parser.add_argument("--env", default=os.environ.get("RISKMONITOR_ENV", "riskmonitor"), help="Environment name")
    parser.add_argument("--region", default=os.environ.get("AWS_REGION"))
    parser.add_argument("--profile", default=os.environ.get("AWS_PROFILE"))
    parser.add_argument("--cfn-role-arn", default=os.environ.get("CFN_EXECUTION_ROLE_ARN"),
                        help="CloudFormation service role used for the application stack (CI deploys)")
    parser.add_argument("--image-uri")
    parser.add_argument("--desired-count", type=int, help="Tasks to run (default: 1 free, 2 production)")
    parser.add_argument("--no-cloudfront", action="store_true",
                        help="Free tier: serve plain HTTP from the instance (for accounts not yet allowed to use CloudFront)")
    parser.add_argument("--postgres-major", default="16")
    parser.add_argument("--no-demo-data", dest="seed_demo_data", action="store_false")
    parser.add_argument("--deletion-protection", action="store_true")
    parser.add_argument("--alarm-email")
    parser.add_argument("--model", help="Model document to publish (default: the bundled model)")
    parser.add_argument("--transactions", type=int, default=1500, help="Normal transactions in the smoke batch")
    parser.add_argument("--latency-samples", type=int, default=30)
    parser.add_argument("--yes", action="store_true", help="Confirm destroy")
    parser.add_argument("--delete-snapshots", action="store_true")
    parser.add_argument("--keep-snapshots", action="store_true", help="Free tier: keep the final database snapshot")
    args = parser.parse_args(argv)

    env = Environment(args.env, args.region, args.profile, args.cfn_role_arn, args.tier)
    log(f"Environment '{env.name}' ({env.tier} tier) in {env.region} (account {env.account_id()})")
    commands = {
        "up": cmd_up, "bootstrap": cmd_bootstrap, "build": cmd_build, "deploy": cmd_deploy,
        "publish-model": cmd_publish_model, "smoke": lambda e, a: sys.exit(0 if cmd_smoke(e, a) else 1),
        "outputs": cmd_outputs, "pause": cmd_pause, "resume": cmd_resume, "destroy": cmd_destroy,
    }
    try:
        result = commands[args.command](env, args)
        if args.command == "build":
            print(result)
    except WaiterError as e:
        sys.exit(f"Timed out waiting: {e}")


if __name__ == "__main__":
    main()
