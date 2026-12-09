import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { test } from 'node:test';

import { healthResponse } from '#server/health.ts';

const frontendRoot = fileURLToPath(new URL('..', import.meta.url));

// ==================== SUBPATH IMPORT TESTS ====================

test('givenSubpathImport_whenServerModuleImported_thenResolves', async () => {
  // Given: #server/health.ts imports 'server-only' and #lib/plain-text.ts through package.json "imports"

  // When
  const response = healthResponse();

  // Then
  assert.equal(response.status, 200);
  assert.equal(await response.text(), 'ok');
});

test('givenNoReactServerCondition_whenServerModuleImported_thenServerOnlyGuardThrows', () => {
  // Given: a Node process without --conditions=react-server, as a client bundle would resolve it
  const program = "await import('#server/health.ts');";

  // When
  const result = spawnSync(process.execPath, ['--input-type=module', '--eval', program], {
    cwd: frontendRoot,
    encoding: 'utf8',
  });

  // Then
  assert.notEqual(result.status, 0);
  assert.match(result.stderr, /cannot be imported from a Client Component module/);
});
