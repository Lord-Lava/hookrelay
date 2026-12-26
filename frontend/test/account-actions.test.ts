import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import type { Bff } from '#server/bff.ts';
import { clearSignedInCookies, deleteAccountFromForm, endSessionAfterDeletion } from '#server/dal/account-actions.ts';
import type { AccountActionContext } from '#server/dal/account-actions.ts';
import { actionEntry } from '#server/log.ts';
import { SESSION_COOKIE, THEME_COOKIE } from '#server/session/cookies.ts';
import { hashId } from '#server/session/store.ts';
import type { Session } from '#server/session/store.ts';

import { CookieJar, DASHBOARD_ORIGIN, signIn, TestClock, testBff } from './support/bff.ts';
import { FAKE_ME, startFakeConsole } from './support/fake-console.ts';
import type { FakeConsole } from './support/fake-console.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';
import { brand } from '#lib/brand.ts';

// Account deletion (docs/FRONTEND_PLAN.md F.7 H and I; design E.20), run with the BFF's real
// logger, backend client and session store against a fake console API and a fake Keycloak: the
// typed confirmation is checked before any call, the confirmation header is sent, a 409 names the
// organizations from the memberships and keeps the session, and an accepted deletion ends the BFF
// session and chooses /signed-out (204) or Keycloak's end-session endpoint (202). The ID token is
// in no log line and in no result.

const ACME = '5f0c3b9e-8d7a-4c1b-9e2f-1a2b3c4d5e6f';
const LEDGER = '0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d';
const UNKNOWN = 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee';
const LAST_OWNER = 'urn:hookrelay:problem:last-owner';

let oidc: FakeOidc;
let consoleApi: FakeConsole;
let bff: Bff;
let lines: string[];
let session: Session;

before(async () => {
  oidc = await startFakeOidc();
  consoleApi = await startFakeConsole();
});

after(async () => {
  await consoleApi.close();
  await oidc.close();
});

beforeEach(async () => {
  oidc.reset();
  consoleApi.requests.length = 0;
  consoleApi.answer = () => undefined;
  consoleApi.me = FAKE_ME;
  lines = [];
  bff = testBff(oidc, { clock: new TestClock().now, write: (line) => lines.push(line) }, { HOOKRELAY_BACKEND_INTERNAL_URL: consoleApi.baseUrl });
  const jar = new CookieJar();
  await signIn(bff, oidc, jar);
  const found = bff.sessions.get(hashId(jar.get(SESSION_COOKIE) ?? ''));
  assert.ok(found);
  session = found;
  // The sign-in's own log lines are not the action's.
  lines.length = 0;
});

function context(): AccountActionContext {
  return {
    call: (request) => bff.backend.call({ ...request, accessToken: session.accessToken, requestId: 'req-account-7' }),
    requestId: 'req-account-7',
    log: (outcome, status) => bff.log.request(actionEntry(outcome, status, 'req-account-7', 0, session.subject)),
  };
}

function form(confirmation: string | null): FormData {
  const data = new FormData();
  if (confirmation !== null) {
    data.set('confirmation', confirmation);
  }
  return data;
}

function deletions(): typeof consoleApi.requests {
  return consoleApi.requests.filter((request) => request.method === 'DELETE');
}

function logged(): unknown[] {
  return lines.map((line) => {
    const entry = JSON.parse(line) as { route?: unknown; outcome?: unknown; status?: unknown };
    return [entry.route, entry.outcome, entry.status];
  });
}

// ==================== TYPED CONFIRMATION TESTS ====================

describe('account deletion confirmation', () => {
  const refused: ReadonlyArray<readonly [label: string, typed: string | null]> = [
    ['missing', null],
    ['empty', ''],
    ['another phrase', 'delete account'],
    ['other case', 'Delete my account'],
    ['the header value', 'delete-my-account'],
    ['over the field length', `delete my account${' '.repeat(300)}`],
    ['a negation around the phrase', 'do not delete my account'],
    ['words after the phrase', 'delete my account please'],
    ['words before the phrase', 'please delete my account'],
    ['the phrase twice', 'delete my account delete my account'],
    ['a no-break space before the phrase', '\u00A0delete my account'],
  ];
  for (const [label, typed] of refused) {
    test(`givenConfirmationNotTheExactPhrase_whenDeleting_thenFieldErrorAndNoBackendCall (${label})`, async () => {
      // When
      const attempt = await deleteAccountFromForm(context(), form(typed));

      // Then: design D.11's field error, no request to the console, the session kept
      assert.equal(attempt.kind, 'refused');
      assert.deepEqual(attempt.kind === 'refused' ? attempt.state.fieldErrors : null, { confirmation: 'Type the text exactly as shown.' });
      assert.deepEqual(deletions(), []);
      assert.ok(bff.sessions.get(session.idHash));
      assert.deepEqual(logged(), [['action', 'invalid_request', 400]]);
    });
  }

  test('givenPhraseWithSurroundingSpaces_whenDeleting_thenAcceptedAsTheBackendTrims', async () => {
    // Given
    consoleApi.answer = ({ method, url }) => (method === 'DELETE' && url === '/v1/console/me' ? { status: 204 } : undefined);

    // When
    const attempt = await deleteAccountFromForm(context(), form('  delete my account '));

    // Then
    assert.deepEqual(attempt, { kind: 'accepted', deletion: 'deleted' });
  });
});

// ==================== ACCEPTED DELETION TESTS ====================

describe('accepted account deletion', () => {
  test('givenMemberOnlyUser_whenDeleted_thenConfirmationHeaderSentAnd204EndsSessionToSignedOut', async () => {
    // Given
    consoleApi.answer = ({ method, url }) => (method === 'DELETE' && url === '/v1/console/me' ? { status: 204 } : undefined);

    // When
    const attempt = await deleteAccountFromForm(context(), form('delete my account'));
    const location = attempt.kind === 'accepted' ? endSessionAfterDeletion(bff, session, attempt.deletion, undefined) : null;

    // Then: X-Confirm-Delete exactly, the session removed, /signed-out (the Keycloak user is gone)
    assert.deepEqual(attempt, { kind: 'accepted', deletion: 'deleted' });
    assert.deepEqual(deletions().map((request) => [request.url, request.confirmDelete, request.cookie]), [['/v1/console/me', 'delete-my-account', undefined]]);
    assert.equal(location, '/signed-out');
    assert.equal(bff.sessions.get(session.idHash), null);
    assert.deepEqual(logged(), [['action', 'ok', 204]]);
  });

  test('givenKeycloakDeletionPending_whenDeleted_then202EndsSessionAtKeycloakWithIdTokenHint', async () => {
    // Given: A.7 could not reach Keycloak's admin API
    consoleApi.answer = ({ method }) => (method === 'DELETE' ? { status: 202, json: { status: 'DELETION_PENDING' } } : undefined);
    const idToken = session.idToken;

    // When
    const attempt = await deleteAccountFromForm(context(), form('delete my account'));
    const location = new URL(attempt.kind === 'accepted' ? endSessionAfterDeletion(bff, session, attempt.deletion, undefined) : '/');

    // Then: RP-initiated logout, so Keycloak's SSO session ends as well as the BFF's
    assert.deepEqual(attempt, { kind: 'accepted', deletion: 'pending' });
    assert.equal(`${location.origin}${location.pathname}`, `${oidc.issuer}/protocol/openid-connect/logout`);
    assert.equal(location.searchParams.get('id_token_hint'), idToken);
    assert.equal(location.searchParams.get('client_id'), 'hookrelay-dashboard');
    assert.equal(location.searchParams.get('post_logout_redirect_uri'), `${DASHBOARD_ORIGIN}/signed-out`);
    assert.equal(bff.sessions.get(session.idHash), null);
    assert.deepEqual(logged(), [['action', 'ok', 202]]);
    for (const line of lines) {
      assert.ok(!line.includes(idToken) && !line.includes(encodeURIComponent(idToken)), 'the ID token reached a log line');
    }
  });

  test('givenStashedInvitation_whenSessionEndedAfterDeletion_thenStashEntryRemoved', () => {
    // Given: this browser's invitation stash entry (F.4 H.2), as sign-out removes it
    const stashed = bff.invitations.put(`hri_${'a'.repeat(43)}`);

    // When
    endSessionAfterDeletion(bff, session, 'deleted', stashed);

    // Then
    assert.equal(bff.invitations.size, 0);
  });
});

// ==================== SLOW OR LOST ANSWER TESTS ====================

describe('account deletion without a timely answer', () => {
  /** A BFF whose console calls have the configuration's shortest deadline (500 ms), signed in. */
  async function slowBackendContext(baseUrl: string): Promise<{ readonly bff: Bff; readonly context: AccountActionContext; readonly session: Session }> {
    const slow = testBff(oidc, { clock: new TestClock().now, write: (line) => lines.push(line) }, { HOOKRELAY_BACKEND_INTERNAL_URL: baseUrl, HOOKRELAY_BACKEND_TIMEOUT_MS: '500' });
    const jar = new CookieJar();
    await signIn(slow, oidc, jar);
    const signedIn = slow.sessions.get(hashId(jar.get(SESSION_COOKIE) ?? ''));
    assert.ok(signedIn);
    lines.length = 0;
    return {
      bff: slow,
      session: signedIn,
      context: {
        call: (request) => slow.backend.call({ ...request, accessToken: signedIn.accessToken, requestId: 'req-account-8' }),
        requestId: 'req-account-8',
        log: (outcome, status) => slow.log.request(actionEntry(outcome, status, 'req-account-8', 0, signedIn.subject)),
      },
    };
  }

  test('givenAnswerSlowerThanTheDefaultDeadline_whenDeleting_thenAwaitedWithTheDeletionDeadline', async () => {
    // Given: the backend answers the deletion after 900 ms, beyond the 500 ms of every other call
    const slow = await slowBackendContext(consoleApi.baseUrl);
    consoleApi.answer = ({ method }) => (method === 'DELETE' ? { status: 204, delayMs: 900 } : undefined);

    // When
    const attempt = await deleteAccountFromForm(slow.context, form('delete my account'));

    // Then: the deletion's own deadline (30 s) waited for it
    assert.deepEqual(attempt, { kind: 'accepted', deletion: 'deleted' });
    assert.equal(endSessionAfterDeletion(slow.bff, slow.session, 'deleted', undefined), '/signed-out');
  });

  test('givenSlowKeycloakThen503AfterThePendingCommit_whenDeleting_then202AwaitedSessionEndedCookiesClearedAndKeycloakLogout', async () => {
    // Given: the backend's Keycloak lookup is slow and its Keycloak DELETE answers 503 after the
    // DELETION_PENDING commit, so it answers 202 only after 900 ms, beyond the 500 ms of every other
    // call (the stand-in for the previous 5 s default) and within the deletion's 30 s deadline
    // (CodeRabbit on #71)
    const slow = await slowBackendContext(consoleApi.baseUrl);
    consoleApi.answer = ({ method }) => (method === 'DELETE' ? { status: 202, json: { status: 'DELETION_PENDING' }, delayMs: 900 } : undefined);
    const idToken = slow.session.idToken;
    const cleared: [name: string, value: string, options: unknown][] = [];

    // When: the action's steps after an accepted deletion (app/(dashboard)/account/actions.ts)
    const attempt = await deleteAccountFromForm(slow.context, form('delete my account'));
    const location = new URL(attempt.kind === 'accepted' ? endSessionAfterDeletion(slow.bff, slow.session, attempt.deletion, undefined) : '/');
    clearSignedInCookies({ set: (name, value, options) => cleared.push([name, value, options]) });

    // Then: pending, the BFF session gone, the three __Host- cookies cleared, RP-initiated logout
    assert.deepEqual(attempt, { kind: 'accepted', deletion: 'pending' });
    assert.equal(slow.bff.sessions.get(slow.session.idHash), null);
    assert.deepEqual(
      cleared.map(([name, value]) => [name, value]),
      [
        ['__Host-hr_session', ''],
        ['__Host-hr_login', ''],
        ['__Host-hr_invite', ''],
      ],
    );
    assert.equal(`${location.origin}${location.pathname}`, `${oidc.issuer}/protocol/openid-connect/logout`);
    assert.equal(location.searchParams.get('id_token_hint'), idToken);
    assert.equal(location.searchParams.get('client_id'), 'hookrelay-dashboard');
    assert.equal(location.searchParams.get('post_logout_redirect_uri'), `${DASHBOARD_ORIGIN}/signed-out`);
    assert.equal(location.searchParams.get('state'), null);
    assert.deepEqual(logged(), [['action', 'ok', 202]]);
  });

  test('givenNoAnswerWithinTheDeletionDeadline_whenDeleting_thenUnconfirmedAndSessionEndedAtKeycloakWithState', async () => {
    // Given: the request reaches the backend, which may commit the deletion, but answers too late
    consoleApi.answer = ({ method }) => (method === 'DELETE' ? { status: 204, delayMs: 1_000 } : undefined);

    // When
    const attempt = await deleteAccountFromForm({ ...context(), deletionTimeoutMs: 200 }, form('delete my account'));
    const location = new URL(attempt.kind === 'accepted' ? endSessionAfterDeletion(bff, session, attempt.deletion, undefined) : '/');

    // Then: not a refusal: the session ends with RP-initiated logout, and /signed-out learns why
    assert.deepEqual(attempt, { kind: 'accepted', deletion: 'unconfirmed' });
    assert.equal(deletions().length, 1);
    assert.equal(`${location.origin}${location.pathname}`, `${oidc.issuer}/protocol/openid-connect/logout`);
    assert.equal(location.searchParams.get('state'), 'deletion-unconfirmed');
    assert.equal(location.searchParams.get('id_token_hint'), session.idToken);
    assert.equal(location.searchParams.get('post_logout_redirect_uri'), `${DASHBOARD_ORIGIN}/signed-out`);
    assert.equal(bff.sessions.get(session.idHash), null);
    assert.deepEqual(logged(), [['action', 'backend_error', 504]]);
  });

  test('givenBackendConnectionLost_whenDeleting_thenUnconfirmedNotRefused', async () => {
    // Given: nothing listens at the backend's address (a transport error)
    const lost = await slowBackendContext('http://localhost:9');

    // When
    const attempt = await deleteAccountFromForm(lost.context, form('delete my account'));

    // Then
    assert.deepEqual(attempt, { kind: 'accepted', deletion: 'unconfirmed' });
    assert.deepEqual(logged(), [['action', 'backend_error', 502]]);
  });

  test('givenPendingDeletion_whenSessionEnded_thenEndSessionUrlWithoutState', async () => {
    // Given / When: a 202 is a known outcome; only the unconfirmed one carries the state
    const location = new URL(endSessionAfterDeletion(bff, session, 'pending', undefined));

    // Then
    assert.equal(location.searchParams.get('state'), null);
  });
});

// ==================== COOKIE TESTS ====================

describe('cookies after an accepted deletion', () => {
  test('givenAcceptedDeletion_whenCookiesCleared_thenSessionLoginAndInvitationCookiesExpireWithTheirAttributes', () => {
    // Given: a cookie store that records what the action sets (F.7 tests review T7)
    const set: [name: string, value: string, options: unknown][] = [];

    // When
    clearSignedInCookies({ set: (name, value, options) => set.push([name, value, options]) });

    // Then: each __Host- cookie empty, Max-Age=0, with the attributes it was set with (a browser
    // keeps a __Host- cookie whose deletion names other attributes)
    const attributes = { path: '/', secure: true, httpOnly: true, sameSite: 'lax', maxAge: 0 };
    assert.deepEqual(set, [
      ['__Host-hr_session', '', attributes],
      ['__Host-hr_login', '', attributes],
      ['__Host-hr_invite', '', attributes],
    ]);
    // and the theme preference stays: a device setting, not identity (decision #103)
    assert.ok(!set.some(([name]) => name === THEME_COOKIE));
  });
});

// ==================== REFUSED DELETION TESTS ====================

describe('refused account deletion', () => {
  test('givenSoleOwner_whenDeleting_then409NamesOrganizationsFromMembershipsAndSessionStays', async () => {
    // Given: the caller owns Acme alone, and an organization the memberships do not list
    consoleApi.me = {
      ...FAKE_ME,
      memberships: [
        { organizationId: ACME, organizationName: 'Acme Payments', role: 'owner' },
        { organizationId: LEDGER, organizationName: 'Ledger Labs', role: 'admin' },
      ],
    };
    consoleApi.answer = ({ method }) =>
      method === 'DELETE'
        ? { status: 409, problem: { type: LAST_OWNER, detail: 'Transfer the ownership of these organizations before deleting the account.', extensions: { organizationIds: [ACME, UNKNOWN] } } }
        : undefined;

    // When
    const attempt = await deleteAccountFromForm(context(), form('delete my account'));

    // Then: names from the memberships, no guessing for an unknown ID; the session stays
    assert.equal(attempt.kind, 'refused');
    assert.deepEqual(attempt.kind === 'refused' ? attempt.state.soleOwnerOf : null, [
      { id: ACME, name: 'Acme Payments' },
      { id: UNKNOWN, name: null },
    ]);
    assert.ok(bff.sessions.get(session.idHash));
    assert.deepEqual(logged(), [['action', 'backend_error', 409]]);
  });

  test('givenProfileUnreadable_whenSoleOwnerDeleting_thenOrganizationsListedWithoutNames', async () => {
    // Given
    consoleApi.meStatus = 503;
    consoleApi.answer = ({ method }) =>
      method === 'DELETE' ? { status: 409, problem: { type: LAST_OWNER, detail: 'x', extensions: { organizationIds: [ACME] } } } : undefined;

    try {
      // When
      const attempt = await deleteAccountFromForm(context(), form('delete my account'));

      // Then
      assert.deepEqual(attempt.kind === 'refused' ? attempt.state.soleOwnerOf : null, [{ id: ACME, name: null }]);
    } finally {
      consoleApi.meStatus = 200;
    }
  });

  test('givenConflictOfAnotherType_whenDeleting_thenUnexpectedErrorNotTheSoleOwnerList', async () => {
    // Given: a 409 with organizationIds whose type is not last-owner (F.7 tests review T11)
    consoleApi.answer = ({ method }) =>
      method === 'DELETE'
        ? { status: 409, problem: { type: 'urn:hookrelay:problem:conflict', detail: 'internal detail text', extensions: { organizationIds: [ACME] } } }
        : undefined;

    // When
    const attempt = await deleteAccountFromForm(context(), form('delete my account'));

    // Then: the fixed unexpected-error sentence with the request ID; no organization list; the session stays
    assert.equal(attempt.kind, 'refused');
    assert.equal(attempt.kind === 'refused' ? attempt.state.soleOwnerOf : 'accepted', undefined);
    assert.match(attempt.kind === 'refused' ? (attempt.state.message ?? '') : '', /request ID: req-account-7\.$/);
    assert.ok(bff.sessions.get(session.idHash));
  });

  const problems: ReadonlyArray<readonly [label: string, status: number, retryAfter: string | undefined, message: RegExp]> = [
    ['account-delete quota', 429, '7200', /^Too many requests\. Try again in 7,200 seconds\.$/],
    ['database unavailable', 503, '5', new RegExp(`^${brand.productName} is temporarily unavailable\\. Try again in 5 seconds\\.$`)],
    ['missing confirmation header', 400, undefined, /request ID: req-account-7\.$/],
  ];
  for (const [label, status, retryAfter, message] of problems) {
    test(`givenBackendRefusal_whenDeleting_thenMessageAndSessionKept (${label})`, async () => {
      // Given
      consoleApi.answer = ({ method }) =>
        method === 'DELETE' ? { status, problem: { detail: 'internal detail text' }, ...(retryAfter === undefined ? {} : { retryAfter }) } : undefined;

      // When
      const attempt = await deleteAccountFromForm(context(), form('delete my account'));

      // Then: a fixed sentence, never the backend's detail; the session stays
      assert.equal(attempt.kind, 'refused');
      const shown = attempt.kind === 'refused' ? (attempt.state.message ?? '') : '';
      assert.match(shown, message);
      assert.ok(!shown.includes('internal detail text'));
      assert.ok(bff.sessions.get(session.idHash));
    });
  }
});
