import assert from 'node:assert/strict';
import { after, before, describe, test } from 'node:test';

import { handleLogin } from '#server/oidc/handlers.ts';
import { LoginTransactions } from '#server/oidc/transactions.ts';
import { clientAddress, TokenBucketLimiter } from '#server/security/rate-limit.ts';

import { browserRequest, CookieJar, location, TestClock, testBff } from './support/bff.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// The bounds around sign-in starts: login transactions (F.2 H.2) and the per-address token
// bucket of docs/FRONTEND_PLAN.md section 7.

let oidc: FakeOidc;

before(async () => {
  oidc = await startFakeOidc();
});

after(async () => {
  await oidc.close();
});

// ==================== LOGIN TRANSACTION TESTS ====================

describe('login transactions', () => {
  test('givenTransaction_whenTakenTwice_thenSecondTakeEmpty', () => {
    // Given
    const transactions = new LoginTransactions({ clock: new TestClock().now });
    const { id, transaction } = transactions.create('/organizations');

    // When
    const first = transactions.take(id);
    const second = transactions.take(id);

    // Then
    assert.deepEqual(first, transaction);
    assert.equal(second, null);
    for (const value of [transaction.state, transaction.nonce, transaction.codeVerifier, id]) {
      assert.match(value, /^[A-Za-z0-9_-]{43}$/);
    }
  });

  test('givenTenMinutesPassed_whenTaken_thenExpired', () => {
    // Given
    const clock = new TestClock();
    const transactions = new LoginTransactions({ clock: clock.now });
    const { id } = transactions.create('/organizations');
    clock.advance(600_000);

    // When / Then
    assert.equal(transactions.take(id), null);
  });

  test('givenMaxEntriesReached_whenTransactionCreated_thenOldestEvicted', () => {
    // Given
    const transactions = new LoginTransactions({ clock: new TestClock().now, maxEntries: 2 });
    const first = transactions.create('/a');
    const second = transactions.create('/b');

    // When
    const third = transactions.create('/c');

    // Then
    assert.equal(transactions.size, 2);
    assert.equal(transactions.take(first.id), null);
    assert.equal(transactions.take(second.id)?.returnTo, '/b');
    assert.equal(transactions.take(third.id)?.returnTo, '/c');
  });
});

// ==================== RATE LIMIT TESTS ====================

describe('sign-in rate limit', () => {
  test('givenThirtyStartsFromOneAddress_whenThirtyFirstStarted_then429WithRetryAfter', async () => {
    // Given
    const clock = new TestClock();
    const bff = testBff(oidc, { clock: clock.now });
    const start = (address: string): Promise<Response> =>
      handleLogin(browserRequest('/auth/login', new CookieJar(), { headers: { 'x-forwarded-for': address } }), bff);
    for (let attempt = 0; attempt < 30; attempt += 1) {
      assert.equal((await start('203.0.113.7')).status, 303);
    }

    // When
    const limited = await start('203.0.113.7');
    const otherAddress = await start('198.51.100.2');

    // Then
    assert.equal(limited.status, 429);
    assert.equal(limited.headers.get('retry-after'), '2');
    assert.equal(limited.headers.get('location'), null);
    assert.equal(otherAddress.status, 303);
    assert.equal(bff.transactions.size, 31);
    clock.advance(2_000);
    assert.equal(location(await start('203.0.113.7')).pathname.endsWith('/protocol/openid-connect/auth'), true);
  });

  test('givenManyAddresses_whenTracked_thenLeastRecentlyUsedForgotten', () => {
    // Given
    const limiter = new TokenBucketLimiter({ clock: new TestClock().now, perMinute: 1, maxKeys: 2 });
    limiter.take('a');
    limiter.take('b');

    // When: a third address pushes out the first
    limiter.take('c');

    // Then
    assert.equal(limiter.take('a'), 0);
    assert.ok(limiter.take('c') > 0);
  });

  test('givenForwardedHeaders_whenAddressRead_thenCaddysLastEntryOrUnknown', () => {
    // Given / When / Then
    assert.equal(clientAddress(new Headers({ 'x-forwarded-for': '198.51.100.2' })), '198.51.100.2');
    assert.equal(clientAddress(new Headers({ 'x-forwarded-for': '10.0.0.1, 2001:db8::1' })), '2001:db8::1');
    assert.equal(clientAddress(new Headers({ 'x-forwarded-for': 'not an address' })), 'unknown');
    assert.equal(clientAddress(new Headers()), 'unknown');
  });
});
