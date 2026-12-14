-- V6__alert_feed_keyset_indexes.sql
-- Composite indexes for keyset (cursor) pagination over the alert feed.
-- Ordering by (created_at DESC, id DESC) gives every row a unique, stable position, and the
-- row-value predicate (created_at, id) < (:t, :id) becomes a single index range scan, so the
-- cost of fetching a page no longer grows with how deep the client has paged.
-- These supersede the V5 single-key indexes, which would only add write amplification.
-- CONCURRENTLY avoids blocking alert inserts while the indexes build on a live database;
-- Flyway runs these non-transactional statements outside a transaction.

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_alerts_feed ON alerts (created_at DESC, id DESC);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_alerts_status_feed ON alerts (status, created_at DESC, id DESC);
DROP INDEX CONCURRENTLY IF EXISTS idx_alerts_status_created;
DROP INDEX CONCURRENTLY IF EXISTS idx_alerts_created_at;
