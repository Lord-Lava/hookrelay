-- Drop the deprecated project_dispatch_controls table (remediation step R5.2; ruling X-12;
-- ADR-017).
--
-- V9 created the table for fleet-wide dispatch admission. Remediation step R3.2 removed its last
-- reader and writer (DeliveryStore.lock()) and V12 recorded the deprecation as a table comment:
-- "Dropped by step R5.2 after one release". No statement of any later build reads or writes it.
--
-- Rollback targets. The builds that still used the table are older than remediation step R3.2,
-- and therefore older than step R5.1a, which every supported rollback target must include
-- (ADR-021, "Release B": a build older than R5.1a cannot consume the version 2 outbox envelope).
-- Dropping the table removes no supported rollback target.
--
-- Locks taken. DROP TABLE takes ACCESS EXCLUSIVE on project_dispatch_controls (no reader) and,
-- because it removes the foreign key's triggers, ACCESS EXCLUSIVE on projects for the rest of this
-- short transaction (measured on scratch PostgreSQL 18.7: dropping the foreign key first takes the
-- same lock). Every authenticated request reads projects, so a transaction that holds a lock on
-- projects would make this statement wait, and every new reader would queue behind it. The
-- lock_timeout below bounds that wait: if the lock is not granted within 5 s the migration fails
-- and rolls back without effect, startup stops, and the deployment can simply be retried. This
-- migration therefore stands alone, apart from the index builds of V19.
--
-- Rollback. Forward-only. No supported build uses the table; never recreate it in place.

SET LOCAL lock_timeout = '5s';

DROP TABLE IF EXISTS project_dispatch_controls;
