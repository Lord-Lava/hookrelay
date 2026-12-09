import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import type { Bff } from '#server/bff.ts';
import { handleInvitationStash, InvitationStash, STASH_TTL_MS } from '#server/invitations/stash.ts';
import { handleLogout } from '#server/oidc/handlers.ts';
import { INVITE_COOKIE } from '#server/session/cookies.ts';

import { browserRequest, CookieJar, DASHBOARD_ORIGIN, signIn, TestClock, testBff } from './support/bff.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// The invitation stash of docs/FRONTEND_PLAN.md F.4 H.2: shape and size checked before anything is
// stored, the sign-in bucket applies, at most 10,000 entries, 15 minutes, single use.

const TOKEN = `hri_${'A'.repeat(21)}_${'b'.repeat(21)}`;
const OTHER_TOKEN = `hri_${'C'.repeat(21)}-${'d'.repeat(21)}`;

let oidc: FakeOidc;
let clock: TestClock;
let bff: Bff;

before(async () => {
  oidc = await startFakeOidc();
});

after(async () => {
  await oidc.close();
});

beforeEach(() => {
  oidc.reset();
  clock = new TestClock();
  bff = testBff(oidc, { clock: clock.now });
});

function stashRequest(jar: CookieJar, body: BodyInit, headers: Record<string, string> = {}): Request {
  return browserRequest('/invitations/stash', jar, {
    method: 'POST',
    headers: { origin: DASHBOARD_ORIGIN, 'content-type': 'application/json', ...headers },
    body,
  });
}

async function stash(jar: CookieJar, token: string): Promise<Response> {
  const response = await handleInvitationStash(stashRequest(jar, JSON.stringify({ token })), bff);
  jar.apply(response);
  return response;
}

// ==================== VALIDATION TESTS ====================

describe('POST /invitations/stash', () => {
  test('givenWellFormedToken_whenStashed_then204AndHostCookieForFifteenMinutes', async () => {
    // Given
    const jar = new CookieJar();

    // When
    const response = await stash(jar, TOKEN);

    // Then
    assert.equal(response.status, 204);
    const cookie = response.headers.getSetCookie().find((line) => line.startsWith(`${INVITE_COOKIE}=`)) ?? '';
    assert.match(cookie, /^__Host-hr_invite=[A-Za-z0-9_-]{43}; Path=\/; Secure; HttpOnly; SameSite=Lax; Max-Age=900$/);
    assert.equal(response.headers.get('cache-control'), 'no-store');
    assert.equal(bff.invitations.size, 1);
    assert.ok(!cookie.includes(TOKEN), 'the cookie names the entry; it never carries the token');
  });

  const malformed: ReadonlyArray<readonly [name: string, body: string]> = [
    ['givenMalformedToken_whenStashed_then400AndNothingStored', JSON.stringify({ token: 'hri_short' })],
    ['givenTokenWithForeignPrefix_whenStashed_then400AndNothingStored', JSON.stringify({ token: `hrx_${'A'.repeat(43)}` })],
    ['givenTokenWithPadding_whenStashed_then400AndNothingStored', JSON.stringify({ token: `hri_${'A'.repeat(42)}=` })],
    ['givenExtraProperty_whenStashed_then400AndNothingStored', JSON.stringify({ token: TOKEN, organizationId: 'x' })],
    ['givenNonJsonBody_whenStashed_then400AndNothingStored', `token=${TOKEN}`],
    ['givenTokenAsNumber_whenStashed_then400AndNothingStored', JSON.stringify({ token: 42 })],
  ];
  for (const [name, body] of malformed) {
    test(name, async () => {
      // Given
      const jar = new CookieJar();

      // When
      const response = await handleInvitationStash(stashRequest(jar, body), bff);

      // Then
      assert.equal(response.status, 400);
      assert.deepEqual(response.headers.getSetCookie(), []);
      assert.equal(bff.invitations.size, 0);
    });
  }

  test('givenBodyOver1KiB_whenStashed_then400AndNothingStored', async () => {
    // Given: a valid token padded with white space beyond 1 KiB, declared in Content-Length
    const body = JSON.stringify({ token: TOKEN }) + ' '.repeat(1024);

    // When
    const response = await handleInvitationStash(
      stashRequest(new CookieJar(), body, { 'content-length': String(Buffer.byteLength(body)) }),
      bff,
    );

    // Then
    assert.equal(response.status, 400);
    assert.equal(bff.invitations.size, 0);
  });

  test('givenStreamedBodyOver1KiBWithoutContentLength_whenStashed_then400AndNothingStored', async () => {
    // Given: Content-Length is not trusted alone; a chunked stream is counted while it is read
    const chunks = [new TextEncoder().encode(`{"token":"${TOKEN}"`), new TextEncoder().encode(' '.repeat(1100) + '}')];
    const stream = new ReadableStream<Uint8Array>({
      pull(controller) {
        const next = chunks.shift();
        if (next === undefined) {
          controller.close();
        } else {
          controller.enqueue(next);
        }
      },
    });
    const request = new Request(new URL('/invitations/stash', DASHBOARD_ORIGIN), {
      method: 'POST',
      headers: { origin: DASHBOARD_ORIGIN, 'content-type': 'application/json' },
      body: stream,
      duplex: 'half',
    } as RequestInit & { duplex: 'half' });

    // When
    const response = await handleInvitationStash(request, bff);

    // Then
    assert.equal(request.headers.get('content-length'), null);
    assert.equal(response.status, 400);
    assert.equal(bff.invitations.size, 0);
  });

  test('givenContentLengthOver1KiBWithSmallValidBody_whenStashed_then400AndNothingStored', async () => {
    // Given: the declared length alone exceeds 1 KiB; the body itself is small and valid
    const body = JSON.stringify({ token: TOKEN });

    // When
    const response = await handleInvitationStash(stashRequest(new CookieJar(), body, { 'content-length': '2000' }), bff);

    // Then
    assert.equal(response.status, 400);
    assert.deepEqual(response.headers.getSetCookie(), []);
    assert.equal(bff.invitations.size, 0);
  });

  test('givenContentLengthUnderstatingTheBody_whenStashed_then400AndNothingStored', async () => {
    // Given: a small declared length, but the body read from the stream is larger than 1 KiB
    const body = JSON.stringify({ token: TOKEN }) + ' '.repeat(1100);

    // When
    const response = await handleInvitationStash(stashRequest(new CookieJar(), body, { 'content-length': '60' }), bff);

    // Then
    assert.equal(response.status, 400);
    assert.equal(bff.invitations.size, 0);
  });

  test('givenTextPlainBody_whenStashed_then400AndNothingStored', async () => {
    // Given / When
    const response = await handleInvitationStash(
      stashRequest(new CookieJar(), JSON.stringify({ token: TOKEN }), { 'content-type': 'text/plain' }),
      bff,
    );

    // Then
    assert.equal(response.status, 400);
    assert.equal(bff.invitations.size, 0);
  });

  test('givenNullOrigin_whenStashed_then403AndNothingStored', async () => {
    // Given / When
    const response = await handleInvitationStash(
      stashRequest(new CookieJar(), JSON.stringify({ token: TOKEN }), { origin: 'null' }),
      bff,
    );

    // Then
    assert.equal(response.status, 403);
    assert.equal(bff.invitations.size, 0);
  });

  test('givenBucketEmpty_whenStashed_then429', async () => {
    // Given: the sign-in starts of this address used the whole bucket (one bucket for both routes)
    for (let index = 0; index < 30; index += 1) {
      assert.equal(bff.loginLimiter.take('unknown'), 0);
    }

    // When
    const response = await handleInvitationStash(stashRequest(new CookieJar(), JSON.stringify({ token: TOKEN })), bff);

    // Then
    assert.equal(response.status, 429);
    assert.match(response.headers.get('retry-after') ?? '', /^[1-9][0-9]*$/);
    assert.equal(bff.invitations.size, 0);
  });
});

// ==================== STORE TESTS ====================

describe('InvitationStash', () => {
  test('givenMaxEntries_whenStashed_thenOldestEvicted', () => {
    // Given
    const store = new InvitationStash({ clock: clock.now, maxEntries: 3 });
    const ids = [store.put(TOKEN), store.put(TOKEN), store.put(TOKEN)];

    // When
    const newest = store.put(OTHER_TOKEN);

    // Then
    assert.equal(store.size, 3);
    assert.equal(store.has(ids[0]), false);
    assert.equal(store.has(ids[1]), true);
    assert.equal(store.take(newest), OTHER_TOKEN);
  });

  test('givenDefaultBound_whenTenThousandAndOneStashed_thenTenThousandKept', () => {
    // Given
    const store = new InvitationStash({ clock: clock.now });
    const first = store.put(TOKEN);

    // When
    for (let index = 0; index < 10_000; index += 1) {
      store.put(TOKEN);
    }

    // Then
    assert.equal(store.size, 10_000);
    assert.equal(store.has(first), false);
  });

  test('givenStashUsed_whenAcceptedTwice_thenSecondHasNoToken', () => {
    // Given
    const store = new InvitationStash({ clock: clock.now });
    const id = store.put(TOKEN);

    // When
    const first = store.take(id);
    const second = store.take(id);

    // Then
    assert.equal(first, TOKEN);
    assert.equal(second, null);
    assert.equal(store.size, 0);
  });

  test('givenExpiredEntry_whenRead_thenAbsent', () => {
    // Given
    const store = new InvitationStash({ clock: clock.now });
    const id = store.put(TOKEN);

    // When
    clock.advance(STASH_TTL_MS);

    // Then
    assert.equal(store.has(id), false);
    assert.equal(store.take(id), null);
    assert.equal(store.size, 0);
  });

  test('givenEntryJustBeforeExpiry_whenSwept_thenKept', () => {
    // Given
    const store = new InvitationStash({ clock: clock.now });
    const id = store.put(TOKEN);
    clock.advance(STASH_TTL_MS - 1);

    // When
    const removed = store.sweep();

    // Then
    assert.equal(removed, 0);
    assert.equal(store.has(id), true);
  });

  test('givenEarlierStashOfTheSameBrowser_whenStashedAgain_thenPreviousEntryReplaced', async () => {
    // Given
    const jar = new CookieJar();
    await stash(jar, TOKEN);
    const previous = jar.get(INVITE_COOKIE);

    // When
    await stash(jar, OTHER_TOKEN);

    // Then
    assert.equal(bff.invitations.size, 1);
    assert.equal(bff.invitations.has(previous), false);
    assert.equal(bff.invitations.take(jar.get(INVITE_COOKIE)), OTHER_TOKEN);
  });

  test('givenStashedInvitation_whenSignedOut_thenEntryDeletedAndCookieCleared', async () => {
    // Given
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    await stash(jar, TOKEN);
    assert.equal(bff.invitations.size, 1);

    // When
    const response = handleLogout(browserRequest('/auth/logout', jar, { method: 'POST', headers: { origin: DASHBOARD_ORIGIN } }), bff);

    // Then
    assert.equal(response.status, 303);
    assert.equal(bff.invitations.size, 0);
    assert.ok(response.headers.getSetCookie().includes(`${INVITE_COOKIE}=; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=0`));
  });

  test('givenMalformedToken_whenPutDirectly_thenRefused', () => {
    // Given
    const store = new InvitationStash({ clock: clock.now });

    // When / Then
    assert.throws(() => store.put('hri_short'), TypeError);
    assert.equal(store.size, 0);
  });
});
