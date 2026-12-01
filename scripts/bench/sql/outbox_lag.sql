-- Outbox lag after an ingest run (remediation step R5.4, benchmark B3): for the outbox rows
-- created since :'since' (an ISO-8601 instant), how long each waited from commit to publisher
-- confirm, in milliseconds (published_at - created_at), with nearest-rank percentiles.
--
--   docker compose -p hookrelay-bench exec -T postgres psql -U hookrelay -d hookrelay \
--     -v ON_ERROR_STOP=1 -v since=2026-12-01T10:00:00Z -f - < scripts/bench/sql/outbox_lag.sql

SELECT count(*) AS rows_created,
    count(*) FILTER (WHERE status = 'PUBLISHED') AS rows_published,
    percentile_disc(0.50) WITHIN GROUP (ORDER BY lag_ms) AS lag_p50_ms,
    percentile_disc(0.95) WITHIN GROUP (ORDER BY lag_ms) AS lag_p95_ms,
    percentile_disc(0.99) WITHIN GROUP (ORDER BY lag_ms) AS lag_p99_ms,
    max(lag_ms) AS lag_max_ms
FROM (
    SELECT status, round(extract(epoch FROM published_at - created_at) * 1000) AS lag_ms
    FROM outbox_messages
    WHERE created_at >= (:'since')::timestamptz
) lag;
