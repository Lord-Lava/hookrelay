import assert from 'node:assert/strict';
import { after, before, describe, test } from 'node:test';

import { handleLogin, handleLoginHead, handleLoginOptions } from '#server/oidc/handlers.ts';
import { LOGIN_TRANSACTIONS_PER_ADDRESS, LoginTransactions } from '#server/oidc/transactions.ts';
import { clientAddress, TokenBucketLimiter } from '#server/security/rate-limit.ts';
import { LOGIN_COOKIE } from '#server/session/cookies.ts';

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
    const { id, transaction } = transactions.create('/organizations', '203.0.113.7');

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
    const { id } = transactions.create('/organizations', '203.0.113.7');
    clock.advance(600_000);

    // When / Then
    assert.equal(transactions.take(id), null);
  });

  test('givenMaxEntriesReached_whenTransactionCreated_thenOldestEvicted', () => {
    // Given: three addresses below their own cap
    const transactions = new LoginTransactions({ clock: new TestClock().now, maxEntries: 2 });
    const first = transactions.create('/a', '203.0.113.1');
    const second = transactions.create('/b', '203.0.113.2');

    // When
    const third = transactions.create('/c', '203.0.113.3');

    // Then: the global bound still holds
    assert.equal(transactions.size, 2);
    assert.equal(transactions.take(first.id), null);
    assert.equal(transactions.take(second.id)?.returnTo, '/b');
    assert.equal(transactions.take(third.id)?.returnTo, '/c');
  });

  test('givenAddressAtItsCap_whenTransactionCreated_thenThatAddressesOldestEvictedAndOthersKept', () => {
    // Given: a pending sign-in of another address, then one address at its cap
    const transactions = new LoginTransactions({ clock: new TestClock().now });
    const other = transactions.create('/other', '198.51.100.2');
    const own = Array.from({ length: LOGIN_TRANSACTIONS_PER_ADDRESS }, (_, index) =>
      transactions.create(`/own-${index}`, '203.0.113.7'),
    );

    // When
    const added = transactions.create('/added', '203.0.113.7');

    // Then
    assert.equal(transactions.size, LOGIN_TRANSACTIONS_PER_ADDRESS + 1);
    assert.equal(transactions.take(own[0]?.id ?? ''), null);
    assert.equal(transactions.take(other.id)?.returnTo, '/other');
    assert.equal(transactions.take(added.id)?.returnTo, '/added');
    for (const [index, kept] of own.slice(1).entries()) {
      assert.equal(transactions.take(kept.id)?.returnTo, `/own-${index + 1}`);
    }
  });

  test('givenAddressesTransactionsTakenOrExpired_whenTransactionsCreated_thenCapCountsOnlyPendingOnes', () => {
    // Given: an address at its cap whose sign-ins then complete or expire
    const clock = new TestClock();
    const transactions = new LoginTransactions({ clock: clock.now });
    const own = Array.from({ length: LOGIN_TRANSACTIONS_PER_ADDRESS }, () => transactions.create('/a', '203.0.113.7'));
    assert.ok(transactions.take(own[0]?.id ?? ''));
    clock.advance(600_000);
    assert.equal(transactions.sweep(), LOGIN_TRANSACTIONS_PER_ADDRESS - 1);

    // When
    const fresh = Array.from({ length: LOGIN_TRANSACTIONS_PER_ADDRESS }, () => transactions.create('/b', '203.0.113.7'));

    // Then: a full cap of new sign-ins, none evicting another
    assert.equal(transactions.size, LOGIN_TRANSACTIONS_PER_ADDRESS);
    for (const pending of fresh) {
      assert.equal(transactions.take(pending.id)?.returnTo, '/b');
    }
  });
});

// ==================== METHOD TESTS ====================

describe('sign-in methods', () => {
  test('givenHeadRequest_whenSignInRouteAsked_then405WithoutLoginTransactionOrCookie', () => {
    // Given: Next.js 16.5 answers HEAD with the GET handler unless the route exports HEAD
    const bff = testBff(oidc, { clock: new TestClock().now });

    // When
    const response = handleLoginHead(browserRequest('/auth/login?returnTo=%2Forganizations', new CookieJar(), { method: 'HEAD' }), bff);

    // Then
    assert.equal(response.status, 405);
    assert.equal(response.headers.get('allow'), 'GET, OPTIONS');
    assert.equal(response.headers.get('cache-control'), 'no-store');
    assert.deepEqual(response.headers.getSetCookie(), []);
    assert.equal(bff.transactions.size, 0);
  });

  test('givenOptionsRequest_whenSignInRouteAsked_thenAllowNamesGetAndOptionsOnly', () => {
    // Given / When
    const response = handleLoginOptions();

    // Then
    assert.equal(response.status, 204);
    assert.equal(response.headers.get('allow'), 'GET, OPTIONS');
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
    assert.equal(bff.transactions.size, LOGIN_TRANSACTIONS_PER_ADDRESS + 1, 'each address holds at most its own cap');
    clock.advance(2_000);
    assert.equal(location(await start('203.0.113.7')).pathname.endsWith('/protocol/openid-connect/auth'), true);
  });

  test('givenOneAddressStartingManySignIns_whenStarted_thenItHoldsOnlyItsCapAndOtherSignInKept', async () => {
    // Given: a slow sign-in (registration with email verification) from one address
    const bff = testBff(oidc, { clock: new TestClock().now });
    const start = (address: string, jar: CookieJar): Promise<Response> =>
      handleLogin(browserRequest('/auth/login', jar, { headers: { 'x-forwarded-for': address } }), bff);
    const slow = new CookieJar();
    slow.apply(await start('198.51.100.2', slow));

    // When: another address uses its whole rate-limit allowance
    for (let attempt = 0; attempt < 30; attempt += 1) {
      assert.equal((await start('203.0.113.7', new CookieJar())).status, 303);
    }

    // Then: the slow sign-in is still pending, and the busy address holds only its cap
    assert.equal(bff.transactions.size, 1 + LOGIN_TRANSACTIONS_PER_ADDRESS);
    assert.ok(bff.transactions.take(slow.get(LOGIN_COOKIE) ?? ''));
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
