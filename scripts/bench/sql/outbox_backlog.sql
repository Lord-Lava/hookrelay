-- One sample of the outbox backlog for the broker-outage drill (remediation step R5.4, B5): the
-- rows not yet published and the age of the oldest of them since it was created (the age the
-- hookrelay.outbox.oldest_unpublished_age_seconds gauge reports since remediation step R5.4b; an age
-- from available_at falls back to the retry backoff during an outage, finding F4). Repeat it every
-- few seconds while the broker is stopped and after it is started again; the drain ends when
-- not_published returns to its steady-state value (0 to a few batches). hookrelay.outbox.backlog
-- replaces this once R6.1 exposes the metric.
--
--   docker compose -p hookrelay-bench exec -T postgres psql -U hookrelay -d hookrelay -At \
--     -v ON_ERROR_STOP=1 -f - < scripts/bench/sql/outbox_backlog.sql

SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS sampled_at,
    count(*) AS not_published,
    count(*) FILTER (WHERE status = 'PENDING') AS pending,
    count(*) FILTER (WHERE status = 'IN_FLIGHT') AS in_flight,
    coalesce(round(extract(epoch FROM clock_timestamp() - min(created_at))), 0)
        AS oldest_unpublished_age_seconds
FROM outbox_messages
WHERE status IN ('PENDING', 'IN_FLIGHT');
