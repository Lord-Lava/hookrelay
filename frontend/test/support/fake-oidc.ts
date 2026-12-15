import { createHash, generateKeyPairSync, randomBytes, randomUUID, sign } from 'node:crypto';
import type { KeyObject } from 'node:crypto';
import { createServer } from 'node:http';
import type { IncomingMessage, Server, ServerResponse } from 'node:http';
import type { AddressInfo } from 'node:net';

/**
 * A fake Keycloak realm for the BFF's unit tests (docs/FRONTEND_PLAN.md F.2 J): a Node `http`
 * server on loopback with the authorization, token and JWKS endpoints of
 * `/realms/hookrelay/protocol/openid-connect`, RS256 tokens from a key pair generated per server,
 * single-use codes bound to the PKCE challenge, `client_secret_basic` only, and rotating refresh
 * tokens that refuse a second use, as the realm of docs/AUTH_PLAN.md A.1 does. The authorization
 * endpoint answers at once, as Keycloak does for a browser that already has an SSO session.
 *
 * The public issuer is `http://127.0.0.1:<port>/realms/hookrelay` and the internal base URL
 * `http://localhost:<port>`, so a test can tell which host name each request used.
 */

const REALM = '/realms/hookrelay';
const OIDC = `${REALM}/protocol/openid-connect`;

export interface RecordedTokenRequest {
  readonly host: string | undefined;
  readonly authorization: string | undefined;
  readonly contentType: string | undefined;
  readonly cookie: string | undefined;
  readonly form: URLSearchParams;
}

export interface FakeOidcBehaviour {
  /** Put this nonce into the next ID tokens instead of the requested one. */
  nonceOverride?: string;
  /** Answer every refresh grant with 400 `invalid_grant`. */
  refreshInvalidGrant?: boolean;
  /** Hold every token response this long (concurrency tests). */
  tokenDelayMs?: number;
  /** Drop every token request without an answer, as an unreachable Keycloak would. */
  tokenEndpointDown?: boolean;
  /** Answer every token request with this 5xx status and an OAuth error body, as Keycloak without its database would. */
  tokenServerError?: number;
  /** Access-token lifetime in seconds (Keycloak's realm: 300). */
  accessTokenSeconds?: number;
  /** Sign the ID tokens with a key that the JWKS does not publish. */
  foreignIdTokenKey?: boolean;
  /** Put this `aud` into the ID tokens. */
  idTokenAudience?: string;
  /** Put this `iss` into the ID tokens. */
  idTokenIssuer?: string;
  /** Let the ID tokens expire this many seconds from now (negative: already expired). */
  idTokenSeconds?: number;
  /** Put this RFC 9207 `iss` into the authorization responses; `null` leaves it out. */
  authorizationResponseIssuer?: string | null;
}

interface PendingCode {
  readonly nonce: string;
  readonly challenge: string;
  readonly redirectUri: string;
  readonly subject: string;
}

export interface IssuedValues {
  readonly codes: string[];
  readonly accessTokens: string[];
  readonly refreshTokens: string[];
  readonly idTokens: string[];
}

export interface FakeOidc {
  readonly issuer: string;
  readonly internalBaseUrl: string;
  readonly clientId: string;
  readonly clientSecret: string;
  readonly subject: string;
  readonly behaviour: FakeOidcBehaviour;
  readonly tokenRequests: RecordedTokenRequest[];
  /** The `Host` header of every JWKS request. */
  readonly jwksRequests: (string | undefined)[];
  readonly issued: IssuedValues;
  /** Plays the browser at the authorization endpoint and returns the callback URL it redirects to. */
  authorize(authorizationUrl: URL): Promise<URL>;
  /** Forgets recorded requests, issued values and behaviour (codes and refresh tokens stay valid). */
  reset(): void;
  /** Resolves once every token request received so far has been handled (also a delayed one whose client gave up). */
  settled(): Promise<void>;
  close(): Promise<void>;
}

function base64Url(input: Buffer | string): string {
  return Buffer.from(input).toString('base64url');
}

function signJwt(privateKey: KeyObject, kid: string, claims: Record<string, unknown>): string {
  const header = base64Url(JSON.stringify({ alg: 'RS256', typ: 'JWT', kid }));
  const payload = base64Url(JSON.stringify(claims));
  const signature = sign('sha256', Buffer.from(`${header}.${payload}`), privateKey);
  return `${header}.${payload}.${base64Url(signature)}`;
}

/** RFC 6749 section 2.3.1: both parts are form-urlencoded before the Basic encoding. */
export function basicCredentials(header: string | undefined): { id: string; secret: string } | null {
  if (header === undefined || !header.startsWith('Basic ')) {
    return null;
  }
  const decoded = Buffer.from(header.slice('Basic '.length), 'base64').toString('utf8');
  const separator = decoded.indexOf(':');
  if (separator < 0) {
    return null;
  }
  const formDecode = (part: string): string => decodeURIComponent(part.replaceAll('+', ' '));
  return { id: formDecode(decoded.slice(0, separator)), secret: formDecode(decoded.slice(separator + 1)) };
}

async function readBody(request: IncomingMessage): Promise<string> {
  const chunks: Buffer[] = [];
  for await (const chunk of request) {
    chunks.push(chunk as Buffer);
  }
  return Buffer.concat(chunks).toString('utf8');
}

function json(response: ServerResponse, status: number, body: unknown): void {
  response.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
  response.end(JSON.stringify(body));
}

export async function startFakeOidc(clientId = 'hookrelay-dashboard'): Promise<FakeOidc> {
  const { privateKey, publicKey } = generateKeyPairSync('rsa', { modulusLength: 2048 });
  const foreignKey = generateKeyPairSync('rsa', { modulusLength: 2048 }).privateKey;
  const kid = randomUUID();
  const clientSecret = randomBytes(24).toString('base64url');
  const subject = randomUUID();
  const behaviour: FakeOidcBehaviour = {};
  const tokenRequests: RecordedTokenRequest[] = [];
  const jwksRequests: (string | undefined)[] = [];
  const issued: IssuedValues = { codes: [], accessTokens: [], refreshTokens: [], idTokens: [] };
  const codes = new Map<string, PendingCode>();
  const refreshTokens = new Map<string, { readonly nonce: string; readonly subject: string }>();
  let issuer = '';

  const issueTokens = (granted: { readonly nonce: string; readonly subject: string }): Record<string, unknown> => {
    const now = Math.floor(Date.now() / 1000);
    const lifetime = behaviour.accessTokenSeconds ?? 300;
    const accessToken = signJwt(privateKey, kid, {
      iss: issuer,
      sub: granted.subject,
      aud: ['hookrelay-api'],
      azp: clientId,
      typ: 'Bearer',
      iat: now,
      exp: now + lifetime,
      jti: randomUUID(),
      scope: 'openid email profile',
    });
    const idToken = signJwt(behaviour.foreignIdTokenKey === true ? foreignKey : privateKey, kid, {
      iss: behaviour.idTokenIssuer ?? issuer,
      sub: granted.subject,
      aud: behaviour.idTokenAudience ?? clientId,
      azp: clientId,
      typ: 'ID',
      iat: now,
      exp: now + (behaviour.idTokenSeconds ?? lifetime),
      auth_time: now,
      nonce: behaviour.nonceOverride ?? granted.nonce,
      email: 'ada@example.in',
      email_verified: true,
    });
    const refreshToken = randomBytes(32).toString('base64url');
    refreshTokens.set(refreshToken, granted);
    issued.accessTokens.push(accessToken);
    issued.idTokens.push(idToken);
    issued.refreshTokens.push(refreshToken);
    return {
      access_token: accessToken,
      expires_in: lifetime,
      refresh_expires_in: 1800,
      refresh_token: refreshToken,
      token_type: 'Bearer',
      id_token: idToken,
      'not-before-policy': 0,
      session_state: randomUUID(),
      scope: 'openid email profile',
    };
  };

  const handleToken = async (request: IncomingMessage, response: ServerResponse): Promise<void> => {
    const form = new URLSearchParams(await readBody(request));
    tokenRequests.push({
      host: request.headers.host,
      authorization: request.headers.authorization,
      contentType: request.headers['content-type'],
      cookie: request.headers.cookie,
      form,
    });
    if (behaviour.tokenDelayMs !== undefined) {
      await new Promise((resolve) => setTimeout(resolve, behaviour.tokenDelayMs));
    }
    if (behaviour.tokenEndpointDown === true) {
      request.socket.destroy();
      return;
    }
    if (behaviour.tokenServerError !== undefined) {
      json(response, behaviour.tokenServerError, { error: 'unknown_error', error_description: 'For more on this error consult the server log.' });
      return;
    }
    const credentials = basicCredentials(request.headers.authorization);
    if (credentials?.id !== clientId || credentials.secret !== clientSecret || form.has('client_secret')) {
      json(response, 401, { error: 'unauthorized_client', error_description: 'Invalid client credentials' });
      return;
    }
    const grantType = form.get('grant_type');
    if (grantType === 'authorization_code') {
      const code = form.get('code') ?? '';
      const pending = codes.get(code);
      codes.delete(code);
      const verifier = form.get('code_verifier');
      if (pending === undefined || form.get('redirect_uri') !== pending.redirectUri) {
        json(response, 400, { error: 'invalid_grant', error_description: 'Code not valid' });
        return;
      }
      if (verifier === null || base64Url(createHash('sha256').update(verifier).digest()) !== pending.challenge) {
        json(response, 400, { error: 'invalid_grant', error_description: 'PKCE verification failed' });
        return;
      }
      json(response, 200, issueTokens(pending));
      return;
    }
    if (grantType === 'refresh_token') {
      const presented = form.get('refresh_token') ?? '';
      const granted = refreshTokens.get(presented);
      refreshTokens.delete(presented);
      if (behaviour.refreshInvalidGrant === true || granted === undefined) {
        json(response, 400, { error: 'invalid_grant', error_description: 'Token is not active' });
        return;
      }
      json(response, 200, issueTokens(granted));
      return;
    }
    json(response, 400, { error: 'unsupported_grant_type' });
  };

  const handleAuthorize = (url: URL, response: ServerResponse): void => {
    const query = url.searchParams;
    const redirectUri = query.get('redirect_uri') ?? '';
    const target = new URL(redirectUri);
    const state = query.get('state');
    if (state !== null) {
      target.searchParams.set('state', state);
    }
    const responseIssuer = behaviour.authorizationResponseIssuer === undefined ? issuer : behaviour.authorizationResponseIssuer;
    if (responseIssuer !== null) {
      target.searchParams.set('iss', responseIssuer);
    }
    const challenge = query.get('code_challenge');
    if (
      query.get('client_id') !== clientId ||
      query.get('response_type') !== 'code' ||
      query.get('code_challenge_method') !== 'S256' ||
      challenge === null ||
      !(query.get('scope') ?? '').split(' ').includes('openid')
    ) {
      target.searchParams.set('error', 'invalid_request');
      response.writeHead(302, { Location: target.href });
      response.end();
      return;
    }
    const code = randomBytes(32).toString('base64url');
    codes.set(code, { nonce: query.get('nonce') ?? '', challenge, redirectUri, subject });
    issued.codes.push(code);
    target.searchParams.set('code', code);
    target.searchParams.set('session_state', randomUUID());
    response.writeHead(302, { Location: target.href });
    response.end();
  };

  const pendingTokenRequests = new Set<Promise<void>>();
  const server: Server = createServer((request, response) => {
    const url = new URL(request.url ?? '/', 'http://fake');
    if (request.method === 'GET' && url.pathname === `${OIDC}/auth`) {
      handleAuthorize(url, response);
    } else if (request.method === 'POST' && url.pathname === `${OIDC}/token`) {
      const handled = handleToken(request, response).catch(() => json(response, 500, { error: 'server_error' }));
      pendingTokenRequests.add(handled);
      void handled.then(() => pendingTokenRequests.delete(handled));
    } else if (request.method === 'GET' && url.pathname === `${OIDC}/certs`) {
      jwksRequests.push(request.headers.host);
      const jwk = publicKey.export({ format: 'jwk' });
      json(response, 200, { keys: [{ ...jwk, kid, alg: 'RS256', use: 'sig' }] });
    } else {
      json(response, 404, { error: 'not_found' });
    }
  });
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address() as AddressInfo;
  issuer = `http://127.0.0.1:${port}${REALM}`;

  return {
    issuer,
    internalBaseUrl: `http://localhost:${port}`,
    clientId,
    clientSecret,
    subject,
    behaviour,
    tokenRequests,
    jwksRequests,
    issued,
    async authorize(authorizationUrl) {
      const answer = await fetch(authorizationUrl, { redirect: 'manual' });
      const location = answer.headers.get('location');
      if (answer.status !== 302 || location === null) {
        throw new Error(`authorization endpoint answered ${answer.status}`);
      }
      return new URL(location);
    },
    reset() {
      tokenRequests.length = 0;
      jwksRequests.length = 0;
      for (const list of Object.values(issued) as string[][]) {
        list.length = 0;
      }
      for (const key of Object.keys(behaviour) as (keyof FakeOidcBehaviour)[]) {
        delete behaviour[key];
      }
    },
    async settled() {
      await Promise.all([...pendingTokenRequests]);
    },
    close() {
      server.closeAllConnections();
      return new Promise((resolve) => server.close(() => resolve()));
    },
  };
}
