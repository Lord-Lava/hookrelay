import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { describe, test } from 'node:test';

import { createLogger, normaliseRequestId } from '#server/log.ts';

// The structured logs of docs/FRONTEND_PLAN.md F.2 H.10: what may and may not appear on stdout.

const frontendRoot = fileURLToPath(new URL('..', import.meta.url));
const REQUEST_FIELDS = ['durationMs', 'event', 'level', 'method', 'outcome', 'requestId', 'route', 'status', 'time', 'userSubject'];
const STATS_FIELDS = ['event', 'invitationStashEntries', 'level', 'liveSessions', 'loginTransactions', 'refreshFailures', 'time'];

// ==================== REDACTION TESTS ====================

describe('stdout', () => {
  test('givenOidcFlow_whenStdoutCaptured_thenNoTokenCodeStateCookieOrSecretLogged', () => {
    // Given: a child process that runs sign-in, refresh, session end, sign-out and the proxy's
    // refusal with the production logger, and reports every sensitive value it handled on stderr
    const probe = spawnSync(process.execPath, ['--conditions=react-server', 'test/support/log-probe.ts'], {
      cwd: frontendRoot,
      encoding: 'utf8',
      timeout: 60_000,
    });
    assert.equal(probe.status, 0, probe.stderr);
    const sensitive = JSON.parse(probe.stderr) as string[];

    // When
    const lines = probe.stdout.trim().split('\n');
    const entries = lines.map((line) => JSON.parse(line) as Record<string, unknown>);

    // Then: every line is one JSON object of the fixed fields
    assert.ok(sensitive.length >= 20, `only ${sensitive.length} sensitive values captured`);
    const outcomes = new Set(entries.map((entry) => entry['outcome']));
    for (const outcome of ['login_started', 'login_completed', 'login_expired', 'state_mismatch', 'refresh_ok', 'session_ended', 'stashed', 'signed_out', 'origin_rejected']) {
      assert.ok(outcomes.has(outcome), `no ${outcome} line in:\n${probe.stdout}`);
    }
    for (const entry of entries) {
      const allowed = entry['event'] === 'bff_stats' ? STATS_FIELDS : REQUEST_FIELDS;
      assert.deepEqual(Object.keys(entry).filter((key) => !allowed.includes(key)), [], JSON.stringify(entry));
    }
    // and none of the tokens, codes, states, nonces, verifiers, cookies or the client secret
    for (const value of sensitive) {
      assert.ok(!probe.stdout.includes(value), `stdout contains a sensitive value: ${value.slice(0, 6)}…`);
    }
    assert.doesNotMatch(probe.stdout, /eyJ[A-Za-z0-9_-]+\.eyJ/, 'a JWT');
    assert.doesNotMatch(probe.stdout, /Basic |Bearer |__Host-|code=|state=|\?/);
  });

  test('givenUntrustedFields_whenLogged_thenBoundedOrReplaced', () => {
    // Given
    const lines: string[] = [];
    const logger = createLogger((line) => lines.push(line), () => Date.UTC(2026, 11, 7));

    // When
    logger.request({
      requestId: 'id with spaces and Bearer abc',
      route: '/auth/login',
      method: 'BREW',
      outcome: 'ok',
      status: 200.7,
      durationMs: -3,
      userSubject: 'not a subject; token=abc',
    });
    logger.configInvalid(['HOOKRELAY_DASHBOARD_ORIGIN', '/run/secrets/x']);

    // Then
    assert.deepEqual(JSON.parse(lines[0] ?? ''), {
      time: '2026-12-07T00:00:00.000Z',
      level: 'info',
      event: 'bff_request',
      requestId: 'invalid',
      route: '/auth/login',
      method: 'OTHER',
      outcome: 'ok',
      status: 200,
      durationMs: 0,
    });
    assert.deepEqual(JSON.parse(lines[1] ?? '')['variables'], ['HOOKRELAY_DASHBOARD_ORIGIN']);
  });

  test('givenRequestIds_whenNormalised_thenOnlyTheBackendsPatternKept', () => {
    // Given / When / Then
    assert.equal(normaliseRequestId('req-1.a_b:c'), 'req-1.a_b:c');
    assert.match(normaliseRequestId('x'.repeat(65)), /^[0-9a-f-]{36}$/);
    assert.match(normaliseRequestId('a b'), /^[0-9a-f-]{36}$/);
    assert.match(normaliseRequestId(null), /^[0-9a-f-]{36}$/);
  });
});
