-- Capacity benchmark seeder (remediation step R5.4, docs/capacity/README.md): :rows due PENDING
-- outbox rows of project :'project_id', each with a JSON payload of exactly :payload_bytes bytes
-- (as payload::text), due one hour ago and later, in sequence order. Disposable databases only.
--
--   psql "$DATABASE_URL" -v ON_ERROR_STOP=1 -v rows=300000 -v payload_bytes=1024 \
--     -v project_id=8b0c7a5e-5d6f-4c41-9a43-3f6f2f7f0b01 -f scripts/bench/sql/seed_outbox.sql
--
-- The JUnit benchmarks run these statements unchanged, binding each psql variable as a parameter.
-- The organisation and the project share the synthetic id. The payload is the thin v2 envelope
-- (ADR-021) plus a padding field that only brings it to the fixed dataset size; production
-- envelopes are about 150 bytes, so 1 KiB is conservative.

INSERT INTO organizations (id, name)
VALUES ((:'project_id')::uuid, 'Capacity benchmark')
ON CONFLICT (id) DO NOTHING;

INSERT INTO projects (id, organization_id, name, environment)
VALUES ((:'project_id')::uuid, (:'project_id')::uuid, 'Capacity benchmark', 'development')
ON CONFLICT (id) DO NOTHING;

INSERT INTO outbox_messages (id, project_id, aggregate_id, message_type, payload, status,
    available_at, created_at)
SELECT s.id, s.project_id, s.event_id, 'EVENT_INGESTED',
    b.envelope || jsonb_build_object('padding', repeat('x', greatest(0,
        (:payload_bytes)::integer
        - octet_length((b.envelope || jsonb_build_object('padding', ''))::text)))),
    'PENDING', s.due, s.due
FROM (
    SELECT gen_random_uuid() AS id, (:'project_id')::uuid AS project_id,
        gen_random_uuid() AS event_id, g AS sequence,
        now() - interval '1 hour' + g * (interval '1 hour' / (:rows)::integer) AS due
    FROM generate_series(1, (:rows)::integer) AS g
) s
CROSS JOIN LATERAL (
    SELECT jsonb_build_object('schemaVersion', 2, 'eventId', s.event_id,
        'projectId', s.project_id, 'outboxId', s.id, 'sequence', s.sequence) AS envelope
) b;
