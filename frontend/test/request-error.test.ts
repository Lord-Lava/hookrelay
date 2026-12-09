import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { createLogger } from '#server/log.ts';
import { reportRequestError } from '#server/request-error.ts';

// instrumentation.ts's onRequestError (design D.19, FRONTEND_PLAN section 6): one line per captured
// server error with the request ID and the digest error.tsx shows, and nothing of the error itself.

const NOW = Date.UTC(2026, 11, 9, 8, 0, 0);
const ROUTE = { routeType: 'render', routePath: '/(dashboard)/organizations/[organizationId]/members' };

function capture(): { lines: string[]; log: ReturnType<typeof createLogger> } {
  const lines: string[] = [];
  return { lines, log: createLogger((line) => lines.push(line), () => NOW) };
}

function serverError(digest: unknown): Error {
  const error = new Error('The console API answered 503 for chen@acme.example with Bearer eyJhbGciOi.eyJzdWIi.x');
  Object.assign(error, { digest });
  return error;
}

// ==================== CORRELATION TESTS ====================

describe('reportRequestError', () => {
  test('givenRenderErrorWithDigest_whenReported_thenRequestIdAndDigestLoggedWithoutTheError', () => {
    // Given
    const { lines, log } = capture();

    // When
    reportRequestError(log, serverError('2873642471'), { headers: { 'x-request-id': 'req-render-1', cookie: '__Host-hr_session=abc' } }, ROUTE);

    // Then
    assert.equal(lines.length, 1);
    assert.deepEqual(JSON.parse(lines[0] ?? ''), {
      time: '2026-12-09T08:00:00.000Z',
      level: 'error',
      event: 'bff_request_error',
      requestId: 'req-render-1',
      digest: '2873642471',
      routeType: 'render',
      routePath: '/(dashboard)/organizations/[organizationId]/members',
    });
    assert.doesNotMatch(lines[0] ?? '', /503|chen@|Bearer|eyJ|__Host-|abc/);
  });

  const untrusted: ReadonlyArray<readonly [name: string, headers: Record<string, string | string[]>, digest: unknown, context: typeof ROUTE, expected: Record<string, string>]> = [
    [
      'givenNoRequestIdAndNoDigest_whenReported_thenNoneLogged',
      {},
      undefined,
      ROUTE,
      { requestId: 'none', digest: 'none', routeType: 'render' },
    ],
    [
      'givenRepeatedRequestIdHeader_whenReported_thenFirstValueLogged',
      { 'x-request-id': ['req-first', 'req-second'] },
      '1',
      ROUTE,
      { requestId: 'req-first', digest: '1', routeType: 'render' },
    ],
    [
      'givenRedirectDigestAndForgedRequestId_whenReported_thenBothReplaced',
      { 'x-request-id': 'id with spaces; token=abc' },
      'NEXT_REDIRECT;replace;/auth/login?returnTo=%2Fx;307;',
      { routeType: 'middleware', routePath: 'https://evil.example/x?y' },
      { requestId: 'invalid', digest: 'invalid', routeType: 'other', routePath: 'invalid' },
    ],
    ['givenNumericDigest_whenReported_thenNoneLogged', { 'x-request-id': 'req-2' }, 42, ROUTE, { requestId: 'req-2', digest: 'none' }],
  ];
  for (const [name, headers, digest, context, expected] of untrusted) {
    test(name, () => {
      // Given
      const { lines, log } = capture();

      // When
      reportRequestError(log, serverError(digest), { headers }, context);

      // Then
      const entry = JSON.parse(lines[0] ?? '') as Record<string, unknown>;
      for (const [key, value] of Object.entries(expected)) {
        assert.equal(entry[key], value, key);
      }
      assert.deepEqual(Object.keys(entry).sort(), ['digest', 'event', 'level', 'requestId', 'routePath', 'routeType', 'time']);
    });
  }

  test('givenThrownString_whenReported_thenDigestNone', () => {
    // Given
    const { lines, log } = capture();

    // When
    reportRequestError(log, 'a thrown string', { headers: { 'x-request-id': 'req-3' } }, ROUTE);

    // Then
    assert.equal((JSON.parse(lines[0] ?? '') as Record<string, unknown>)['digest'], 'none');
  });
});
