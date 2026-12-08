import assert from 'node:assert/strict';
import { test } from 'node:test';

import { GET } from '../src/app/healthz/route.ts';

// ==================== HEALTH ROUTE TESTS ====================

test('givenRunningServer_whenHealthRequested_then200Ok', async () => {
  // Given: the route handler that the standalone server mounts at /healthz

  // When
  const response = GET();

  // Then
  assert.equal(response.status, 200);
  assert.equal(await response.text(), 'ok');
  assert.equal(response.headers.get('cache-control'), 'no-store');
  assert.equal(response.headers.get('content-type'), 'text/plain; charset=utf-8');
});
