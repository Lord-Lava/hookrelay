import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { applySecurityHeaders, buildContentSecurityPolicy, createNonce } from '#server/security/csp.ts';

// The nonce Content-Security-Policy and the security headers of docs/FRONTEND_PLAN.md F.2 H.8.

const NONCE = 'r4nd0mN0nceBase64Value==';
const AUTH_ORIGIN = 'https://auth.example.in';

function directives(policy: string): Map<string, string> {
  return new Map(
    policy.split('; ').map((directive) => {
      const [name = '', ...values] = directive.split(' ');
      return [name, values.join(' ')] as const;
    }),
  );
}

// ==================== PRODUCTION POLICY TESTS ====================

describe('production policy', () => {
  test('givenNonce_whenProductionPolicyBuilt_thenScriptSrcHasNonceAndNoUnsafeInlineOrUnsafeEval', () => {
    // Given
    const options = { nonce: NONCE, authOrigin: AUTH_ORIGIN, dashboardOrigin: 'https://app.example.in', development: false };

    // When
    const policy = buildContentSecurityPolicy(options);

    // Then
    assert.equal(
      policy,
      `default-src 'self'; script-src 'self' 'nonce-${NONCE}' 'strict-dynamic'; style-src 'self' 'nonce-${NONCE}'; ` +
        "img-src 'self' data:; font-src 'self'; connect-src 'self'; frame-src 'none'; object-src 'none'; " +
        `base-uri 'none'; form-action 'self' ${AUTH_ORIGIN}; frame-ancestors 'none'; upgrade-insecure-requests`,
    );
    assert.doesNotMatch(policy, /unsafe-inline|unsafe-eval|unsafe-hashes|\*/);
    assert.equal(directives(policy).get('frame-ancestors'), "'none'");
  });
});

// ==================== DEVELOPMENT POLICY TESTS ====================

describe('development policy', () => {
  test('givenDevelopment_whenPolicyBuilt_thenUnsafeEvalOnlyInDevelopment', () => {
    // Given
    const base = { nonce: NONCE, authOrigin: 'http://localhost:8180', dashboardOrigin: 'http://localhost:3001' };

    // When
    const development = directives(buildContentSecurityPolicy({ ...base, development: true }));
    const production = directives(buildContentSecurityPolicy({ ...base, development: false }));

    // Then
    assert.equal(development.get('script-src'), `'self' 'nonce-${NONCE}' 'strict-dynamic' 'unsafe-eval'`);
    assert.equal(development.get('style-src'), "'self' 'unsafe-inline'");
    assert.equal(production.get('script-src'), `'self' 'nonce-${NONCE}' 'strict-dynamic'`);
    assert.equal(production.get('style-src'), `'self' 'nonce-${NONCE}'`);
    // http://localhost: upgrading would break the page's own requests in either mode
    assert.equal(development.has('upgrade-insecure-requests'), false);
    assert.equal(production.has('upgrade-insecure-requests'), false);
    assert.equal(development.get('form-action'), "'self' http://localhost:8180");
  });
});

// ==================== HEADER AND NONCE TESTS ====================

describe('headers and nonce', () => {
  test('givenResponseHeaders_whenSecured_thenEveryHeaderOfH8Set', () => {
    // Given
    const headers = new Headers({ 'Cache-Control': 'public, max-age=3600' });

    // When
    applySecurityHeaders(headers, 'policy');

    // Then
    assert.deepEqual(Object.fromEntries(headers), {
      'cache-control': 'no-store',
      'content-security-policy': 'policy',
      'cross-origin-opener-policy': 'same-origin',
      'cross-origin-resource-policy': 'same-origin',
      'permissions-policy': 'camera=(), microphone=(), geolocation=(), payment=()',
      'referrer-policy': 'same-origin',
      'x-content-type-options': 'nosniff',
    });
  });

  test('givenNonces_whenCreated_thenSixteenRandomBytesInBase64AndUnique', () => {
    // Given / When
    const nonces = Array.from({ length: 50 }, createNonce);

    // Then
    for (const nonce of nonces) {
      assert.match(nonce, /^[A-Za-z0-9+/]{22}==$/);
      assert.equal(Buffer.from(nonce, 'base64').byteLength, 16);
    }
    assert.equal(new Set(nonces).size, nonces.length);
  });
});
