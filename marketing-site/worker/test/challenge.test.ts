// The Turnstile verifier behind the ChallengeVerifier port (ADR-042 exception A; plan 11.5 step 5):
// a fixed siteverify URL, the site's hostname in the answer, and fail-closed answers.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { SITEVERIFY, stubVerifier, turnstileVerifier } from '../src/challenge.ts';

const INPUT = { token: 'token-from-the-widget', remoteIp: '203.0.113.9', idempotencyKey: '00000000-0000-8000-8000-000000000000' };

function answering(body: unknown, status = 200): { fetcher: typeof fetch; calls: { url: string; form: URLSearchParams; redirect: RequestRedirect | undefined }[] } {
  const calls: { url: string; form: URLSearchParams; redirect: RequestRedirect | undefined }[] = [];
  const fetcher = (async (url: string | URL | Request, init?: RequestInit) => {
    calls.push({ url: String(url), form: new URLSearchParams(String(init?.body)), redirect: init?.redirect });
    return new Response(typeof body === 'string' ? body : JSON.stringify(body), { status });
  }) as typeof fetch;
  return { fetcher, calls };
}

describe('turnstile siteverify', () => {
  test('givenSuccessForTheSiteHost_whenVerified_thenOkFromTheFixedUrlWithRemoteIpAndIdempotencyKey', async () => {
    const { fetcher, calls } = answering({ success: true, hostname: 'site.example' });
    assert.equal(await turnstileVerifier('placeholder-not-a-secret', 'site.example', fetcher).verify(INPUT), 'ok');
    assert.equal(calls.length, 1);
    assert.equal(calls[0]!.url, SITEVERIFY);
    assert.equal(calls[0]!.redirect, 'manual');
    assert.equal(calls[0]!.form.get('response'), INPUT.token);
    assert.equal(calls[0]!.form.get('remoteip'), INPUT.remoteIp);
    assert.equal(calls[0]!.form.get('idempotency_key'), INPUT.idempotencyKey);
    assert.ok(calls[0]!.form.has('secret'));
  });

  const refusals: [string, unknown, number, 'failed' | 'unavailable'][] = [
    ['another hostname', { success: true, hostname: 'attacker.example' }, 200, 'failed'],
    ['no hostname on production', { success: true }, 200, 'failed'],
    ['an unsuccessful answer', { success: false, 'error-codes': ['timeout-or-duplicate'] }, 200, 'failed'],
    ['a redirect', '', 302, 'unavailable'],
    ['a server error', { success: true, hostname: 'site.example' }, 500, 'unavailable'],
    ['a body that is not JSON', 'not json', 200, 'unavailable'],
  ];
  for (const [name, body, status, expected] of refusals) {
    test(`givenSiteverifyAnswer_whenNotForThisSite_thenRefused (${name})`, async () => {
      assert.equal(await turnstileVerifier('placeholder-not-a-secret', 'site.example', answering(body, status).fetcher).verify(INPUT), expected);
    });
  }

  test('givenAnswerWithoutHostname_whenHostnameNotRequired_thenOkButAnotherHostStillFails', async () => {
    assert.equal(await turnstileVerifier('placeholder-not-a-secret', 'site.example', answering({ success: true }).fetcher, false).verify(INPUT), 'ok');
    assert.equal(await turnstileVerifier('placeholder-not-a-secret', 'site.example', answering({ success: true, hostname: 'other.example' }).fetcher, false).verify(INPUT), 'failed');
  });

  test('givenUnreachableVerifier_whenVerified_thenUnavailable', async () => {
    const fetcher = (async () => {
      throw new TypeError('network');
    }) as typeof fetch;
    assert.equal(await turnstileVerifier('placeholder-not-a-secret', 'site.example', fetcher).verify(INPUT), 'unavailable');
  });
});

describe('the local stub', () => {
  test('givenStubToken_whenReplayedWithAnotherKey_thenFailed', async () => {
    const stub = stubVerifier();
    const pass = { ...INPUT, token: 'stub-pass-1' };
    assert.equal(await stub.verify(pass), 'ok');
    assert.equal(await stub.verify(pass), 'ok', 'a retry of the same request re-verifies');
    assert.equal(await stub.verify({ ...pass, idempotencyKey: '00000000-0000-8000-8000-000000000001' }), 'failed');
    assert.equal(await stub.verify({ ...INPUT, token: 'stub-unavailable-1' }), 'unavailable');
    assert.equal(await stub.verify({ ...INPUT, token: 'anything-else' }), 'failed');
  });
});
