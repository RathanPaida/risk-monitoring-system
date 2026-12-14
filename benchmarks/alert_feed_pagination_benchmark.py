"""
Offset vs keyset (cursor) pagination on the alert feed.

Clones the development database, grows the alerts table to ALERT_ROWS rows, then measures
server-side execution time (EXPLAIN ANALYZE) for fetching a 50-row page at increasing depths
with both strategies, using the same composite index (V6 idx_alerts_feed / idx_alerts_status_feed).

Usage:
    python benchmarks/alert_feed_pagination_benchmark.py --port 5433
The source database is never modified; the clone is dropped afterwards unless --keep is given.
"""

import argparse
import json
import statistics
from pathlib import Path

import psycopg2

PAGE = 50
ALERT_ROWS = 1_000_000
DEPTHS = [0, 1_000, 10_000, 100_000, 500_000, 900_000]
RUNS = 7


def explain_ms(cur, sql, params):
    """Median execution time and the plan's top scan node over RUNS runs (after one warm-up)."""
    cur.execute("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + sql, params)
    times, nodes, buffers = [], set(), []
    for _ in range(RUNS):
        cur.execute("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + sql, params)
        plan = cur.fetchone()[0][0]
        times.append(plan["Execution Time"])
        node = plan["Plan"]
        while node.get("Plans") and node["Node Type"] in ("Limit",):
            node = node["Plans"][0]
        nodes.add(f'{node["Node Type"]} on {node.get("Index Name", node.get("Relation Name", "?"))}')
        buffers.append(plan["Plan"].get("Shared Hit Blocks", 0) + plan["Plan"].get("Shared Read Blocks", 0))
    return round(statistics.median(times), 3), sorted(nodes), int(statistics.median(buffers))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="localhost")
    parser.add_argument("--port", type=int, default=5433)
    parser.add_argument("--user", default="postgres")
    parser.add_argument("--password", default="postgres")
    parser.add_argument("--source-db", default="riskmonitor")
    parser.add_argument("--bench-db", default="rm_bench_pagination")
    parser.add_argument("--keep", action="store_true")
    parser.add_argument("--out", default="benchmarks/alert_feed_pagination_results.json")
    args = parser.parse_args()

    admin = psycopg2.connect(host=args.host, port=args.port, user=args.user, password=args.password, dbname="postgres")
    admin.autocommit = True
    with admin.cursor() as cur:
        cur.execute(f"DROP DATABASE IF EXISTS {args.bench_db}")
        cur.execute(f"CREATE DATABASE {args.bench_db} TEMPLATE {args.source_db}")

    conn = psycopg2.connect(host=args.host, port=args.port, user=args.user, password=args.password, dbname=args.bench_db)
    conn.autocommit = True
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT count(*) FROM alerts")
            existing = cur.fetchone()[0]
            to_add = max(0, ALERT_ROWS - existing)
            print(f"Growing alerts from {existing:,} to {ALERT_ROWS:,} rows...")
            # Synthetic alerts spread over 90 days, attached to real transactions; 10% stay OPEN
            cur.execute("""
                INSERT INTO alerts (txn_id, rule_name, severity, status, reason, created_at, updated_at)
                SELECT t.id,
                       (ARRAY['VelocityRule','UnusualAmountRule','GeoMismatchRule','NewDeviceRule','IsolationForestRule'])[1 + mod(g, 5)],
                       (ARRAY['LOW','MEDIUM','HIGH'])[1 + mod(g, 3)],
                       CASE WHEN mod(g, 10) = 0 THEN 'OPEN' ELSE 'CLOSED_FALSE_POSITIVE' END,
                       'pagination benchmark',
                       now() - mod(g, 7776000) * interval '1 second',
                       now()
                FROM generate_series(1, %s) g
                JOIN transactions t ON t.id = 1 + mod(g, 105000)
            """, (to_add,))
            cur.execute("VACUUM ANALYZE alerts")

            results = {"page_size": PAGE, "alert_rows": ALERT_ROWS, "runs_per_point": RUNS, "feed": [], "open_queue": []}
            for label, where in (("feed", ""), ("open_queue", "WHERE status = 'OPEN'")):
                cur.execute(f"SELECT count(*) FROM alerts {where}")
                total = cur.fetchone()[0]
                for depth in DEPTHS:
                    if depth >= total:
                        continue
                    # Cursor = the last row of the previous page, as a client would hold it
                    cur.execute(f"SELECT created_at, id FROM alerts {where} ORDER BY created_at DESC, id DESC "
                                f"OFFSET %s LIMIT 1", (max(depth - 1, 0),))
                    cursor_time, cursor_id = cur.fetchone()

                    offset_sql = f"SELECT * FROM alerts {where} ORDER BY created_at DESC, id DESC LIMIT {PAGE} OFFSET %s"
                    keyset_where = (where + " AND" if where else "WHERE") + " (created_at, id) < (%s, %s)"
                    keyset_sql = f"SELECT * FROM alerts {keyset_where} ORDER BY created_at DESC, id DESC LIMIT {PAGE}"

                    off_ms, off_plan, off_buf = explain_ms(cur, offset_sql, (depth,))
                    if depth == 0:
                        key_ms, key_plan, key_buf = explain_ms(cur, offset_sql, (0,))
                    else:
                        key_ms, key_plan, key_buf = explain_ms(cur, keyset_sql, (cursor_time, cursor_id))
                    row = {
                        "depth_rows": depth,
                        "offset_ms": off_ms,
                        "keyset_ms": key_ms,
                        "speedup": round(off_ms / key_ms, 1) if key_ms else None,
                        "offset_buffers": off_buf,
                        "keyset_buffers": key_buf,
                        "offset_plan": off_plan,
                        "keyset_plan": key_plan,
                    }
                    results[label].append(row)
                    print(f"{label:10s} depth {depth:>7,}: offset {off_ms:8.3f} ms ({off_buf} buffers) | "
                          f"keyset {key_ms:6.3f} ms ({key_buf} buffers)")

        Path(args.out).write_text(json.dumps(results, indent=2))
        print(f"Wrote {args.out}")
    finally:
        conn.close()
        if not args.keep:
            with admin.cursor() as cur:
                cur.execute(f"DROP DATABASE IF EXISTS {args.bench_db}")
        admin.close()


if __name__ == "__main__":
    main()
