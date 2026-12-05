-- Structural checks of a restored database (remediation step R8.5); one JSON line, counts only.
-- The restore drill fails when in_recovery is true or failed_migrations is not 0. The two
-- informational counts are NOT errors: IN_PROGRESS deliveries and IN_FLIGHT outbox rows of the
-- backup are recovered by lease expiry after the application starts (docs/operations/backup-restore.md).
-- Run with: psql -U <superuser> -d hookrelay -At -f verify-restore.sql
SELECT json_build_object(
    'in_recovery', pg_is_in_recovery(),
    'failed_migrations', (SELECT count(*) FROM public.flyway_schema_history WHERE NOT success),
    'flyway_max_rank', (SELECT max(installed_rank) FROM public.flyway_schema_history),
    'flyway_max_version', (SELECT max(version::int)::text FROM public.flyway_schema_history WHERE success),
    'in_progress_deliveries', (SELECT count(*) FROM public.deliveries WHERE status = 'IN_PROGRESS'),
    'in_flight_outbox_rows', (SELECT count(*) FROM public.outbox_messages WHERE status = 'IN_FLIGHT')
);
