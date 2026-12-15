import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import * as problems from '#server/backend/problems.ts';
import type * as BffModule from '#server/bff.ts';
import type { Bff } from '#server/bff.ts';
import * as configModule from '#server/config.ts';
import { loadCurrentUser, verifyForRender } from '#server/dal/render.ts';
import type { RenderRequest } from '#server/dal/render.ts';
import { ERROR_KINDS } from '#server/errors.ts';
import type { ErrorKind } from '#server/errors.ts';
import * as oidcClient from '#server/oidc/client.ts';
import { handleCallback, handleLogin } from '#server/oidc/handlers.ts';
import { SESSION_COOKIE } from '#server/session/cookies.ts';

import { browserRequest, CookieJar, location, signIn, TestClock, testConfig } from './support/bff.ts';
import { startFakeConsole } from './support/fake-console.ts';
import type { FakeConsole } from './support/fake-console.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';
import { importFromBundle } from './support/second-bundle.ts';

// Next.js evaluates a server module once per bundle (ADR-037 note 3): register() creates the
// process's Bff from the instrumentation bundle's copy of src/server, and every route handler and
// page meets it with its own copy. Here the Bff comes from a second instance of the whole src/server
// graph, as in the built server, and the route handlers and the DAL of this test's instance use it.

const INSTRUMENTATION = 'instrumentation';

let oidc: FakeOidc;
let consoleApi: FakeConsole;
let instrumentation: typeof BffModule;
let bff: Bff;

before(async () => {
  oidc = await startFakeOidc();
  consoleApi = await startFakeConsole();
  instrumentation = await importFromBundle<typeof BffModule>('server/bff.ts', INSTRUMENTATION);
});

after(async () => {
  await consoleApi.close();
  await oidc.close();
});

beforeEach(() => {
  oidc.reset();
  consoleApi.meStatus = 200;
  const config = testConfig(oidc, { HOOKRELAY_BACKEND_INTERNAL_URL: consoleApi.baseUrl });
  bff = instrumentation.createBff(config, { write: () => undefined });
});

function renderRequest(jar: CookieJar, returnTo = '/onboarding'): RenderRequest {
  return { sessionCookie: jar.get(SESSION_COOKIE), requestId: 'req-cross-bundle', method: 'GET', returnTo };
}

// ==================== BFF FROM ANOTHER BUNDLE TESTS ====================

describe('a Bff created by another bundle', () => {
  test('givenBffFromAnotherBundle_whenItIsUsed_thenItsClassesAreNotThisBundles', async () => {
    // Given
    const own = await import('#server/bff.ts');

    // When / Then: the precondition of every test below
    assert.notEqual(instrumentation.createBff, own.createBff);
    assert.equal(bff.sessions instanceof (await import('#server/session/store.ts')).SessionStore, false);
  });

  test('givenBffFromAnotherBundle_whenConsoleAnswers401ToFreshSession_thenRenderRedirectsToSessionEndedWithFresh', async () => {
    // Given
    const jar = new CookieJar();
    await signIn(bff, oidc, jar, '/onboarding');
    consoleApi.meStatus = 401;
    const request = renderRequest(jar);
    const verified = await verifyForRender(bff, request);
    assert.equal(verified.kind, 'ok');

    // When
    const rendered = verified.kind === 'ok' ? await loadCurrentUser(bff, request, verified.value) : verified;

    // Then
    assert.deepEqual(rendered, { kind: 'redirect', location: '/auth/session-ended?returnTo=%2Fonboarding&fresh=1' });
    assert.equal(bff.sessions.size, 0);
  });

  test('givenBffFromAnotherBundle_whenTokenEndpointUnreachableAtCallback_then502SignInUnavailable', async () => {
    // Given
    const jar = new CookieJar();
    const login = await handleLogin(browserRequest('/auth/login', jar), bff);
    jar.apply(login);
    const callbackUrl = await oidc.authorize(location(login));
    oidc.behaviour.tokenEndpointDown = true;

    // When
    const callback = await handleCallback(browserRequest(callbackUrl.pathname + callbackUrl.search, jar), bff);

    // Then
    assert.equal(callback.status, 502);
    assert.match(await callback.text(), /Sign-in is unavailable/);
    assert.equal(bff.sessions.size, 0);
  });

  test('givenBffFromAnotherBundle_whenKeycloakUnreachableWithExpiredAccessToken_thenRenderRedirectsToSignInUnavailable', async () => {
    // Given: S-A1 on the built server rendered the 500 page here
    const clock = new TestClock();
    bff = instrumentation.createBff(testConfig(oidc, { HOOKRELAY_BACKEND_INTERNAL_URL: consoleApi.baseUrl }), { clock: clock.now, write: () => undefined });
    const jar = new CookieJar();
    await signIn(bff, oidc, jar, '/onboarding');
    clock.advance(301_000);
    oidc.behaviour.tokenEndpointDown = true;

    // When
    const verified = await verifyForRender(bff, renderRequest(jar));

    // Then
    assert.deepEqual(verified, { kind: 'redirect', location: '/auth/sign-in-unavailable?returnTo=%2Fonboarding' });
    assert.equal(bff.sessions.size, 1);
  });
});

// ==================== ERROR GUARD TESTS ====================

interface ErrorModules {
  readonly problems: typeof problems;
  readonly config: typeof configModule;
  readonly oidcClient: typeof oidcClient;
}

/** For each kind: an error made by the given modules' class, the class itself, and this bundle's guard. */
const ERROR_CASES: Readonly<
  Record<ErrorKind, { make(modules: ErrorModules): Error; own: abstract new (...args: never[]) => Error; guard(value: unknown): boolean }>
> = {
  BackendError: {
    make: (modules) => new modules.problems.BackendError('timeout'),
    own: problems.BackendError,
    guard: problems.isBackendError,
  },
  ConfigError: {
    make: (modules) => new modules.config.ConfigError(['HOOKRELAY_DASHBOARD_ORIGIN']),
    own: configModule.ConfigError,
    guard: configModule.isConfigError,
  },
  OidcGrantError: {
    make: (modules) => new modules.oidcClient.OidcGrantError('unavailable'),
    own: oidcClient.OidcGrantError,
    guard: oidcClient.isOidcGrantError,
  },
  SessionEndedError: {
    make: (modules) => new modules.problems.SessionEndedError(),
    own: problems.SessionEndedError,
    guard: problems.isSessionEndedError,
  },
};

async function modulesOf(bundle: string): Promise<ErrorModules> {
  return {
    problems: await importFromBundle<typeof problems>('server/backend/problems.ts', bundle),
    config: await importFromBundle<typeof configModule>('server/config.ts', bundle),
    oidcClient: await importFromBundle<typeof oidcClient>('server/oidc/client.ts', bundle),
  };
}

describe('error guards', () => {
  for (const kind of ERROR_KINDS) {
    test(`given${kind}FromAnotherBundle_whenGuarded_thenRecognisedThoughInstanceofIsFalse`, async () => {
      // Given
      const { make, own, guard } = ERROR_CASES[kind];
      const foreign = make(await modulesOf(INSTRUMENTATION));

      // When
      const recognised = guard(foreign);

      // Then: the class identity that Next.js's bundles break, and the brand that survives it
      assert.equal(foreign instanceof own, false);
      assert.equal(recognised, true);
      assert.equal(guard(make({ problems, config: configModule, oidcClient })), true);
    });
  }

  test('givenLookalikesAndOtherKinds_whenGuarded_thenNotRecognised', async () => {
    // Given: errors with the same name or fields but no brand, and every other kind's error
    const foreign = await modulesOf(INSTRUMENTATION);
    const lookalikes: unknown[] = [
      Object.assign(new Error('The console API refused the session'), { name: 'SessionEndedError' }),
      Object.assign(new Error('Backend call failed: timeout'), { name: 'BackendError', failure: 'timeout' }),
      { name: 'OidcGrantError', failure: 'unavailable', message: 'The grant failed: unavailable' },
      null,
      undefined,
      'SessionEndedError',
    ];

    // When / Then
    for (const kind of ERROR_KINDS) {
      const { guard } = ERROR_CASES[kind];
      for (const value of lookalikes) {
        assert.equal(guard(value), false, `${kind} guard accepted a lookalike`);
      }
      for (const other of ERROR_KINDS.filter((candidate) => candidate !== kind)) {
        assert.equal(guard(ERROR_CASES[other].make(foreign)), false, `${kind} guard accepted ${other}`);
      }
    }
  });
});
