// Migrations from empty and the schema snapshot (MW.4 criterion 3): applying worker/migrations to an
// empty database gives exactly worker/schema.snapshot.sql, the reviewed schema. The integration suite
// compares the same snapshot with D1's own schema under wrangler dev --local.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { dumpSchema } from './schema.ts';
import { SqliteD1 } from './d1-sqlite.ts';

test('givenMigrationsFromEmpty_whenApplied_thenSchemaMatchesSnapshot', () => {
  const snapshot = readFileSync(path.resolve(import.meta.dirname, '..', 'schema.snapshot.sql'), 'utf8');
  assert.equal(dumpSchema(), snapshot, 'a migration changed the schema: review it and update worker/schema.snapshot.sql (node worker/test/schema.ts)');
});

test('givenEveryTable_whenInspected_thenStrictWithNoFreeTextColumn', () => {
  const db = new SqliteD1();
  db.migrate();
  const tables = db.sqlite.prepare("SELECT name, sql FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'").all() as { name: string; sql: string }[];
  assert.ok(tables.length >= 11);
  for (const table of tables) {
    assert.match(table.sql, /\)\s*STRICT(?:, WITHOUT ROWID)?$/, `${table.name} is STRICT`);
    // Every TEXT column is an identifier, a version, an enumeration or a provider's message id.
    for (const column of db.sqlite.prepare(`SELECT name, type FROM pragma_table_info(?)`).all(table.name) as { name: string; type: string }[]) {
      if (column.type !== 'TEXT') continue;
      assert.ok(/^(?:id|entry_id|outbox_id|status|locale|kind|scope|step|day|channel|purposes|notice_version|form_version|template_version|provider_message_id|last_error_code|use_case|monthly_volume|receiver_region)$/.test(column.name),
        `${table.name}.${column.name} is not free text`);
    }
  }
});

test('givenSchemaVersionRow_whenMigrated_thenVersionTwoCompatibleFromLevelOne', () => {
  const db = new SqliteD1();
  db.migrate({ preview: false });
  assert.deepEqual(JSON.parse(JSON.stringify(db.rows('schema_version'))), [{ id: 1, version: 2, min_code_level: 1 }]);
  assert.equal(db.count('sqlite_master', "name = 'captured_mail'"), 0, 'the capture sink is a preview-only migration');
});
