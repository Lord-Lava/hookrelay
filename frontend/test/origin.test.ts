import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { assertSameOrigin, isUnsafeMethod } from '#server/security/origin.ts';

// The exact Origin check of docs/FRONTEND_PLAN.md section 7 (assertSameOrigin).

const ORIGIN = 'https://app.example.in';

function post(headers: Record<string, string>): Request {
  return new Request(`${ORIGIN}/auth/logout`, { method: 'POST', headers });
}

async function assertForbidden(response: Response | undefined): Promise<void> {
  assert.ok(response, 'expected a refusal');
  assert.equal(response.status, 403);
  assert.equal(await response.text(), 'Forbidden');
  assert.equal(response.headers.get('content-type'), 'text/plain; charset=utf-8');
  assert.equal(response.headers.get('cache-control'), 'no-store');
}

// ==================== REFUSAL TESTS ====================

describe('refused', () => {
  test('givenMissingOrigin_whenAsserted_thenForbidden', async () => {
    // Given
    const request = post({});

    // When
    const response = assertSameOrigin(request, ORIGIN);

    // Then
    await assertForbidden(response);
  });

  test('givenNullOrigin_whenAsserted_thenForbidden', async () => {
    // Given: what a sandboxed frame, a privacy extension or Referrer-Policy no-referrer sends
    const request = post({ origin: 'null', 'sec-fetch-site': 'same-origin' });

    // When
    const response = assertSameOrigin(request, ORIGIN);

    // Then
    await assertForbidden(response);
  });

  test('givenForeignOrigin_whenAsserted_thenForbidden', async () => {
    // Given
    const request = post({ origin: 'https://evil.example', 'sec-fetch-site': 'cross-site' });

    // When
    const response = assertSameOrigin(request, ORIGIN);

    // Then
    await assertForbidden(response);
  });

  test('givenSameSiteSiblingOrigin_whenAsserted_thenForbidden', async () => {
    // Given: the API host is the same site, so SameSite=Lax would let its form carry the cookie
    const request = post({ origin: 'https://api.example.in', 'sec-fetch-site': 'same-site' });

    // When
    const response = assertSameOrigin(request, ORIGIN);

    // Then
    await assertForbidden(response);
  });

  test('givenSameOriginButCrossSiteFetchMetadata_whenAsserted_thenForbidden', async () => {
    // Given
    const request = post({ origin: ORIGIN, 'sec-fetch-site': 'cross-site' });

    // When
    const response = assertSameOrigin(request, ORIGIN);

    // Then
    await assertForbidden(response);
  });

  const nearMisses: ReadonlyArray<readonly [label: string, origin: string]> = [
    ['trailing slash', `${ORIGIN}/`],
    ['upper-case host', 'https://APP.example.in'],
    ['explicit default port', 'https://app.example.in:443'],
    ['other scheme', 'http://app.example.in'],
    ['suffix host', 'https://app.example.in.evil.example'],
  ];
  for (const [label, origin] of nearMisses) {
    test(`givenOriginThatIsNotExactlyTheDashboard_whenAsserted_thenForbidden (${label})`, async () => {
      // Given
      const request = post({ origin });

      // When
      const response = assertSameOrigin(request, ORIGIN);

      // Then
      await assertForbidden(response);
    });
  }
});

// ==================== ACCEPTANCE TESTS ====================

describe('accepted', () => {
  test('givenSameOrigin_whenAsserted_thenAllowed', () => {
    // Given
    const request = post({ origin: ORIGIN, 'sec-fetch-site': 'same-origin' });

    // When
    const response = assertSameOrigin(request, ORIGIN);

    // Then
    assert.equal(response, undefined);
  });

  test('givenSameOriginWithoutFetchMetadata_whenAsserted_thenAllowed', () => {
    // Given: an older browser that sends Origin but no Sec-Fetch-Site
    const request = post({ origin: ORIGIN });

    // When
    const response = assertSameOrigin(request, ORIGIN);

    // Then
    assert.equal(response, undefined);
  });

  test('givenMethods_whenClassified_thenOnlyGetHeadAndOptionsSafe', () => {
    // Given
    const methods = ['GET', 'HEAD', 'OPTIONS', 'get', 'POST', 'PUT', 'PATCH', 'DELETE', 'PROPFIND'];

    // When
    const unsafe = methods.filter(isUnsafeMethod);

    // Then
    assert.deepEqual(unsafe, ['POST', 'PUT', 'PATCH', 'DELETE', 'PROPFIND']);
  });
});
