import './support/next-runtime.ts';

import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { before, describe, test } from 'node:test';

import { NextRequest } from 'next/server.js';

import { proxy } from '../src/proxy.ts';

// proxy.ts (docs/FRONTEND_PLAN.md section 5.3, F.2 H.8), called directly with NextRequest objects
// and the production-shaped configuration of section 8.

const ORIGIN = 'https://app.example.in';
const PROJECT = '0b6f1c8e-6a52-4c39-9a1e-3d0f6c2b7a41';
const SESSION = `__Host-hr_session=${'S'.repeat(43)}`;

before(() => {
  const directory = mkdtempSync(path.join(tmpdir(), 'hookrelay-proxy-'));
  const secretFile = path.join(directory, 'keycloak-dashboard-client-secret');
  writeFileSync(secretFile, 'proxy-test-client-secret\n');
  Object.assign(process.env, {
    HOOKRELAY_DASHBOARD_ORIGIN: ORIGIN,
    HOOKRELAY_BACKEND_INTERNAL_URL: 'http://backend:8080',
    HOOKRELAY_OIDC_ISSUER: 'https://auth.example.in/realms/hookrelay',
    HOOKRELAY_OIDC_INTERNAL_BASE_URL: 'http://keycloak-edge:8080',
    HOOKRELAY_OIDC_CLIENT_ID: 'hookrelay-dashboard',
    HOOKRELAY_KEYCLOAK_ACCOUNT_URL: 'https://auth.example.in/realms/hookrelay/account',
    HOOKRELAY_OIDC_CLIENT_SECRET_FILE: secretFile,
  });
});

function request(pathAndQuery: string, init: { method?: string; headers?: Record<string, string> } = {}): NextRequest {
  return new NextRequest(new URL(pathAndQuery, ORIGIN), {
    method: init.method ?? 'GET',
    headers: init.headers ?? {},
  });
}

/** The forwarded request headers that NextResponse.next({ request }) encodes for the server. */
function forwardedHeader(response: Response, name: string): string | null {
  return response.headers.get(`x-middleware-request-${name}`);
}

function assertSecurityHeaders(response: Response): void {
  assert.equal(response.headers.get('referrer-policy'), 'same-origin');
  assert.equal(response.headers.get('cache-control'), 'no-store');
  assert.equal(response.headers.get('x-content-type-options'), 'nosniff');
  assert.equal(response.headers.get('cross-origin-opener-policy'), 'same-origin');
  assert.equal(response.headers.get('cross-origin-resource-policy'), 'same-origin');
  assert.equal(response.headers.get('permissions-policy'), 'camera=(), microphone=(), geolocation=(), payment=()');
  assert.match(response.headers.get('content-security-policy') ?? '', /frame-ancestors 'none'/);
}

// ==================== ORIGIN CHECK TESTS ====================

describe('origin check', () => {
  test('givenPostWithNullOrigin_whenProxied_then403', async () => {
    // Given: a signed-in browser's cookie on a POST whose Origin is null
    const incoming = request('/auth/logout', { method: 'POST', headers: { origin: 'null', cookie: SESSION } });

    // When
    const response = proxy(incoming);

    // Then
    assert.equal(response.status, 403);
    assert.equal(await response.text(), 'Forbidden');
    assert.equal(response.headers.get('x-middleware-next'), null, 'not forwarded');
    assertSecurityHeaders(response);
  });

  test('givenServerActionPostFromSiblingOrigin_whenProxied_then403', () => {
    // Given: a Server Action POST to a page route from the same-site API host
    const incoming = request('/organizations', {
      method: 'POST',
      headers: {
        origin: 'https://api.example.in',
        'sec-fetch-site': 'same-site',
        'next-action': '7f3a9c',
        cookie: SESSION,
      },
    });

    // When
    const response = proxy(incoming);

    // Then
    assert.equal(response.status, 403);
  });

  const unsafeMethods = ['POST', 'PUT', 'PATCH', 'DELETE'];
  for (const method of unsafeMethods) {
    test(`givenUnsafeMethodWithoutOrigin_whenProxied_then403 (${method})`, () => {
      // Given
      const incoming = request('/organizations', { method, headers: { cookie: SESSION } });

      // When
      const response = proxy(incoming);

      // Then
      assert.equal(response.status, 403);
    });
  }

  test('givenSameOriginPost_whenProxied_thenForwarded', () => {
    // Given
    const incoming = request('/auth/logout', {
      method: 'POST',
      headers: { origin: ORIGIN, 'sec-fetch-site': 'same-origin', cookie: SESSION },
    });

    // When
    const response = proxy(incoming);

    // Then
    assert.equal(response.headers.get('x-middleware-next'), '1');
  });
});

// ==================== ALLOWLIST TESTS ====================

describe('public-path allowlist', () => {
  test('givenProtectedPathWithoutCookie_whenProxied_then303ToLoginWithReturnTo', () => {
    // Given
    const incoming = request(`/projects/${PROJECT}/deliveries?status=DEAD_LETTERED`);

    // When
    const response = proxy(incoming);

    // Then
    assert.equal(response.status, 303);
    const target = new URL(response.headers.get('location') ?? '');
    assert.equal(`${target.origin}${target.pathname}`, `${ORIGIN}/auth/login`);
    assert.equal(target.searchParams.get('returnTo'), `/projects/${PROJECT}/deliveries?status=DEAD_LETTERED`);
    assertSecurityHeaders(response);
  });

  test('givenRscRequestWithoutCookie_whenProxied_thenReturnToWithoutNextParameters', () => {
    // Given: a client-side navigation carries Next.js's _rsc cache-busting parameter
    const incoming = request('/organizations?tab=all&_rsc=1x2y3', { headers: { rsc: '1' } });

    // When
    const response = proxy(incoming);

    // Then
    assert.equal(new URL(response.headers.get('location') ?? '').searchParams.get('returnTo'), '/organizations?tab=all');
  });

  test('givenPublicPathWithoutCookie_whenProxied_thenForwarded', () => {
    // Given
    const incoming = request('/signed-out');

    // When
    const response = proxy(incoming);

    // Then
    assert.equal(response.headers.get('x-middleware-next'), '1');
  });

  test('givenProtectedPathWithCookie_whenProxied_thenForwardedWithoutStoreLookup', () => {
    // Given: an optimistic check only; the cookie value is not looked up here
    const incoming = request('/organizations', { headers: { cookie: SESSION } });

    // When
    const response = proxy(incoming);

    // Then
    assert.equal(response.headers.get('x-middleware-next'), '1');
    assert.equal(forwardedHeader(response, 'x-hookrelay-path'), '/organizations');
    const rsc = proxy(request('/organizations?_rsc=abc', { headers: { cookie: SESSION, rsc: '1' } }));
    assert.equal(forwardedHeader(rsc, 'x-hookrelay-path'), '/organizations');
  });
});

// ==================== HEADER TESTS ====================

describe('headers', () => {
  test('givenAnyResponse_whenProxied_thenReferrerPolicySameOriginAndNoStore', () => {
    // Given: a forwarded request, a redirect to sign-in and an Origin refusal
    const responses = [
      proxy(request('/signed-out')),
      proxy(request('/organizations')),
      proxy(request('/auth/logout', { method: 'POST' })),
    ];

    // When / Then
    assert.deepEqual(
      responses.map((response) => response.status),
      [200, 303, 403],
    );
    responses.forEach(assertSecurityHeaders);
  });

  test('givenRequest_whenProxied_thenRequestHeadersCarryNonceAndCsp', () => {
    // Given: a client that tries to choose the nonce, the request ID and the render path
    const incoming = request('/signed-out', {
      headers: { 'x-nonce': 'attacker', 'x-request-id': 'bad id with spaces', 'x-hookrelay-path': '//evil' },
    });

    // When
    const response = proxy(incoming);

    // Then
    const policy = response.headers.get('content-security-policy') ?? '';
    const nonce = forwardedHeader(response, 'x-nonce') ?? '';
    assert.match(nonce, /^[A-Za-z0-9+/]{22}==$/);
    assert.ok(policy.includes(`script-src 'self' 'nonce-${nonce}' 'strict-dynamic'`));
    assert.equal(forwardedHeader(response, 'content-security-policy'), policy);
    assert.match(forwardedHeader(response, 'x-request-id') ?? '', /^[0-9a-f-]{36}$/);
    assert.equal(forwardedHeader(response, 'x-hookrelay-path'), '/signed-out');
    assert.match(policy, /upgrade-insecure-requests$/);
    assert.doesNotMatch(policy, /unsafe-inline|unsafe-eval/);
  });

  test('givenTwoRequests_whenProxied_thenEachHasItsOwnNonce', () => {
    // Given / When
    const first = forwardedHeader(proxy(request('/signed-out')), 'x-nonce');
    const second = forwardedHeader(proxy(request('/signed-out')), 'x-nonce');

    // Then
    assert.notEqual(first, second);
  });
});
