-- R__demo_reference_data.sql
-- Demo reference data for a fresh environment, so transactions can be ingested through the API
-- or S3 without first loading the synthetic CSVs. Only applied when FLYWAY_LOCATIONS includes
-- classpath:db/demo. Deterministic and idempotent: existing rows are never modified.

-- 500 customers, mostly US-based
INSERT INTO customers (id, name, home_country, created_at)
SELECT g,
       'Demo Customer ' || g,
       (ARRAY['US','US','US','US','US','US','GB','IN','DE','CA'])[1 + mod(g, 10)],
       TIMESTAMPTZ '2025-01-01 00:00:00+00' + (g || ' hours')::interval
FROM generate_series(1, 500) AS g
ON CONFLICT (id) DO NOTHING;

-- 600 accounts: every customer has one, the first 100 customers have a second
INSERT INTO accounts (id, customer_id, account_type, opened_at, status)
SELECT g,
       1 + mod(g - 1, 500),
       (ARRAY['CHECKING','SAVINGS','CREDIT'])[1 + mod(g, 3)],
       TIMESTAMPTZ '2025-02-01 00:00:00+00' + (g || ' hours')::interval,
       'ACTIVE'
FROM generate_series(1, 600) AS g
ON CONFLICT (id) DO NOTHING;

-- 120 merchants across categories and countries
INSERT INTO merchants (id, name, category, country)
SELECT g,
       'Demo Merchant ' || g,
       (ARRAY['GROCERY','ELECTRONICS','TRAVEL','GAS_STATION','RESTAURANT','ONLINE_RETAIL'])[1 + mod(g, 6)],
       (ARRAY['US','US','US','US','GB','DE','FR','MX','NG','SG'])[1 + mod(g, 10)]
FROM generate_series(1, 120) AS g
ON CONFLICT (id) DO NOTHING;

-- 700 devices: every customer has one, the first 200 customers have a second
INSERT INTO devices (id, customer_id, device_hash, first_seen_at)
SELECT g,
       1 + mod(g - 1, 500),
       substr(md5('demo-device-' || g), 1, 16),
       TIMESTAMPTZ '2025-03-01 00:00:00+00' + (g || ' hours')::interval
FROM generate_series(1, 700) AS g
ON CONFLICT (id) DO NOTHING;
