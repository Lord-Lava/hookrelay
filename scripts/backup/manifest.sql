-- Manifest of the application database (remediation step R8.5): per-table row counts, the Flyway
-- history head, the database size and the server clock, as one JSON document. Counts only; no row
-- content is ever selected. Run with: psql -U <superuser> -d hookrelay -At -f manifest.sql
-- Every base table of the public schema is counted by a generated count(*) (query_to_xml), so a
-- table added by a future migration is covered without editing this file.
SELECT json_build_object(
    'generated_at', to_char(now() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
    'database_bytes', pg_database_size(current_database()),
    'flyway', (SELECT json_build_object('installed_rank', max(installed_rank), 'version', max(version::int)::text)
               FROM public.flyway_schema_history WHERE success),
    'tables', (SELECT COALESCE(json_object_agg(table_name, row_count ORDER BY table_name), '{}'::json)
               FROM (SELECT t.table_name::text AS table_name,
                            (xpath('/row/c/text()',
                                   query_to_xml(format('SELECT count(*) AS c FROM %I.%I', t.table_schema, t.table_name),
                                                false, true, '')))[1]::text::bigint AS row_count
                     FROM information_schema.tables t
                     WHERE t.table_schema = 'public' AND t.table_type = 'BASE TABLE') counted)
);
