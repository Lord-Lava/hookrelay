import './next-runtime.ts';

import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';

import { NextRequest } from 'next/server.js';

import { createBff, writeStats } from '#server/bff.ts';
import { handleInvitationStash } from '#server/invitations/stash.ts';
import { handleCallback, handleLogin, handleLogout, handleSessionEnded } from '#server/oidc/handlers.ts';
import { INVITE_COOKIE, LOGIN_COOKIE, SESSION_COOKIE } from '#server/session/cookies.ts';

import { browserRequest, CookieJar, DASHBOARD_ORIGIN, location, signIn, TestClock, testConfig, testEnvironment } from './bff.ts';
import { startFakeOidc } from './fake-oidc.ts';

/**
 * Run as a child process by test/log.test.ts: one complete OIDC flow with the production logger
 * (JSON lines on stdout), then every sensitive value the flow handled as one JSON array on stderr,
 * so that the parent can search the real stdout for them.
 */

const oidc = await startFakeOidc();
const clock = new TestClock();
const config = testConfig(oidc);
const bff = createBff(config, { clock: clock.now });
const sensitive: string[] = [oidc.clientSecret];
const jar = new CookieJar();

// A sign-in, with the login transaction's cookie, state, nonce and PKCE challenge captured.
const { login, callbackUrl } = await signIn(bff, oidc, jar, '/organizations?tab=all');
const authorization = location(login);
for (const name of ['state', 'nonce', 'code_challenge']) {
  sensitive.push(authorization.searchParams.get(name) ?? '');
}
sensitive.push(callbackUrl.search, callbackUrl.searchParams.get('code') ?? '', callbackUrl.searchParams.get('session_state') ?? '');
const loginCookie = login.headers.getSetCookie().find((line) => line.startsWith(`${LOGIN_COOKIE}=`));
sensitive.push(loginCookie?.split(';')[0]?.slice(LOGIN_COOKIE.length + 1) ?? '');
sensitive.push(jar.get(SESSION_COOKIE) ?? '');

// A replayed callback (expired transaction), a state mismatch and a Keycloak error answer.
await handleCallback(browserRequest(callbackUrl.pathname + callbackUrl.search, jar), bff);
const second = new CookieJar();
const secondLogin = await handleLogin(browserRequest('/auth/login', second), bff);
second.apply(secondLogin);
const secondCallback = await oidc.authorize(location(secondLogin));
sensitive.push(secondCallback.searchParams.get('code') ?? '', secondCallback.searchParams.get('state') ?? '');
secondCallback.searchParams.set('state', 'wrong-state-value-wrong-state-value-wrong-st');
await handleCallback(browserRequest(secondCallback.pathname + secondCallback.search, second), bff);

// A refresh grant, then a failed one that ends the session.
clock.advance(275_000);
await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'probe-refresh', method: 'GET' });
clock.advance(275_000);
oidc.behaviour.refreshInvalidGrant = true;
await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'probe-refresh-failed', method: 'GET' });
handleSessionEnded(browserRequest('/auth/session-ended?returnTo=%2Forganizations', jar), bff);

// A sign-out of a new session, a forged one, and the proxy's refusal.
oidc.behaviour.refreshInvalidGrant = false;
const third = new CookieJar();
await signIn(bff, oidc, third);
sensitive.push(third.get(SESSION_COOKIE) ?? '');

// An invitation token kept across a sign-in (F.4 H.2), which sign-out then deletes.
const invitationToken = `hri_${'Q'.repeat(20)}probe${'z'.repeat(18)}`;
const stashed = await handleInvitationStash(
  browserRequest('/invitations/stash', third, {
    method: 'POST',
    headers: { origin: DASHBOARD_ORIGIN, 'content-type': 'application/json' },
    body: JSON.stringify({ token: invitationToken }),
  }),
  bff,
);
third.apply(stashed);
sensitive.push(invitationToken, third.get(INVITE_COOKIE) ?? '');
handleLogout(browserRequest('/auth/logout', third, { method: 'POST', headers: { origin: 'null' } }), bff);
handleLogout(browserRequest('/auth/logout', third, { method: 'POST', headers: { origin: DASHBOARD_ORIGIN } }), bff);
writeStats(bff);

const directory = mkdtempSync(path.join(tmpdir(), 'hookrelay-log-probe-'));
const secretFile = path.join(directory, 'secret');
writeFileSync(secretFile, `${oidc.clientSecret}\n`);
Object.assign(process.env, testEnvironment(oidc), { HOOKRELAY_OIDC_CLIENT_SECRET_FILE: secretFile });
const { proxy } = await import('../../src/proxy.ts');
proxy(
  new NextRequest(`${DASHBOARD_ORIGIN}/auth/logout?code=probe`, {
    method: 'POST',
    headers: { origin: 'null', cookie: `${SESSION_COOKIE}=${third.get(SESSION_COOKIE) ?? ''}` },
  }),
);

sensitive.push(...oidc.issued.accessTokens, ...oidc.issued.refreshTokens, ...oidc.issued.idTokens, ...oidc.issued.codes);
for (const request of oidc.tokenRequests) {
  sensitive.push(request.authorization ?? '', request.form.get('code_verifier') ?? '');
}
await oidc.close();
process.stderr.write(JSON.stringify(sensitive.filter((value) => value.length >= 8)));
