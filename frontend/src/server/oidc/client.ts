import 'server-only';

import {
  allowInsecureRequests,
  authorizationCodeGrant,
  buildAuthorizationUrl,
  buildEndSessionUrl,
  calculatePKCECodeChallenge,
  ClientError,
  ClientSecretBasic,
  Configuration,
  enableNonRepudiationChecks,
  refreshTokenGrant,
  ResponseBodyError,
} from 'openid-client';
import type { ServerMetadata, TokenEndpointResponse } from 'openid-client';

import type { DashboardConfig } from '#server/config.ts';
import { hasErrorKind, markErrorKind } from '#server/errors.ts';
import type { LoginTransaction } from '#server/oidc/transactions.ts';

const OPENID_CONNECT = '/protocol/openid-connect';

/** The tokens of one grant, with lifetimes in seconds as Keycloak reports them. */
export interface GrantedTokens {
  readonly subject: string;
  readonly accessToken: string;
  readonly expiresInSeconds: number;
  readonly refreshToken: string | undefined;
  /** Keycloak's `refresh_expires_in`; undefined when the response does not carry it. */
  readonly refreshExpiresInSeconds: number | undefined;
  readonly idToken: string | undefined;
}

/**
 * Why a grant failed. `invalid_grant`: the token endpoint refused a spent, rotated, revoked or
 * expired code or refresh token. `rejected`: any other refusal by the token endpoint, or an answer
 * that fails validation (ID-token signature, `iss`, `aud`, `nonce`, `exp`, subject). `unavailable`:
 * Keycloak could not be reached in time, answered with an unexpected status, or answered with a
 * server error (5xx, an OAuth error body included: Keycloak without its database, game day S-A2),
 * which is an outage and no refusal of the grant.
 */
export type GrantFailure = 'invalid_grant' | 'rejected' | 'unavailable';

/** A failed grant. The message is a fixed sentence; it never carries the response or a token. */
export class OidcGrantError extends Error {
  readonly failure: GrantFailure;

  constructor(failure: GrantFailure, options?: { cause: unknown }) {
    super(`The grant failed: ${failure}`, options);
    this.name = 'OidcGrantError';
    this.failure = failure;
    markErrorKind(this, 'OidcGrantError');
  }
}

/** Whether `value` is an {@link OidcGrantError} of any bundle (never use `instanceof`: `#server/errors.ts`). */
export function isOidcGrantError(value: unknown): value is OidcGrantError {
  return hasErrorKind(value, 'OidcGrantError');
}

export interface OidcClient {
  authorizationUrl(transaction: LoginTransaction): Promise<URL>;
  exchangeCode(callbackUrl: URL, transaction: LoginTransaction): Promise<GrantedTokens>;
  refresh(refreshToken: string, expectedSubject: string): Promise<GrantedTokens>;
  /** Keycloak's end-session URL; `state` comes back to `/signed-out` as its query's `state`. */
  endSessionUrl(idTokenHint: string | undefined, state?: string): URL;
}

export interface OidcClientOptions {
  /** Deadline of each sign-in token request and its JWKS request (openid-client's default is 30 seconds). */
  readonly timeoutSeconds?: number;
  /** Deadline of each refresh grant and its JWKS request; {@link REFRESH_TIMEOUT_SECONDS} by default. */
  readonly refreshTimeoutSeconds?: number;
}

/** Deadline of a sign-in's code exchange: the user waits on the callback for it. */
export const SIGN_IN_TIMEOUT_SECONDS = 10;
/**
 * Deadline of a refresh grant. A render waits for it, so it bounds how long a console page can
 * hang while Keycloak is unreachable (game day S-A1: about 5 s per request, then the 500 page),
 * and stays well above the token endpoint's answer time when Keycloak is healthy.
 */
export const REFRESH_TIMEOUT_SECONDS = 4;

/**
 * Explicit server metadata instead of discovery (docs/FRONTEND_PLAN.md F.2 H.1): the browser-facing
 * authorization and end-session endpoints under the public issuer, the token and JWKS endpoints
 * under the internal base URL with the same path, because the BFF cannot reach the public sign-in
 * host from the internal network. Keycloak puts `iss` into every authorization response, so its
 * absence is refused (mix-up defence).
 */
export function serverMetadata(config: DashboardConfig): ServerMetadata {
  const realmPath = new URL(config.oidcIssuer).pathname;
  const internal = `${config.oidcInternalBaseUrl}${realmPath}${OPENID_CONNECT}`;
  return {
    issuer: config.oidcIssuer,
    authorization_endpoint: `${config.oidcIssuer}${OPENID_CONNECT}/auth`,
    end_session_endpoint: `${config.oidcIssuer}${OPENID_CONNECT}/logout`,
    token_endpoint: `${internal}/token`,
    jwks_uri: `${internal}/certs`,
    authorization_response_iss_parameter_supported: true,
    code_challenge_methods_supported: ['S256'],
    id_token_signing_alg_values_supported: ['RS256'],
    token_endpoint_auth_methods_supported: ['client_secret_basic'],
  };
}

function seconds(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isFinite(value) && value > 0 ? value : undefined;
}

function grantedTokens(response: TokenEndpointResponse, subject: string): GrantedTokens {
  const expiresIn = seconds(response.expires_in);
  if (expiresIn === undefined) {
    throw new OidcGrantError('rejected');
  }
  return {
    subject,
    accessToken: response.access_token,
    expiresInSeconds: expiresIn,
    refreshToken: response.refresh_token,
    refreshExpiresInSeconds: seconds(response['refresh_expires_in']),
    idToken: response.id_token,
  };
}

/** openid-client codes of a request that did not get a usable answer, as opposed to a refused one. */
const UNAVAILABLE_CODES: ReadonlySet<string> = new Set(['OAUTH_TIMEOUT', 'OAUTH_ABORT', 'OAUTH_RESPONSE_IS_NOT_CONFORM']);

function grantError(error: unknown): OidcGrantError {
  if (isOidcGrantError(error)) {
    return error;
  }
  if (error instanceof ResponseBodyError) {
    if (error.status >= 500) {
      return new OidcGrantError('unavailable', { cause: error });
    }
    return new OidcGrantError(error.error === 'invalid_grant' ? 'invalid_grant' : 'rejected', { cause: error });
  }
  const unavailable =
    error instanceof TypeError ||
    (error instanceof ClientError && (error.code === undefined || UNAVAILABLE_CODES.has(error.code)));
  return new OidcGrantError(unavailable ? 'unavailable' : 'rejected', { cause: error });
}

/** One `Configuration` of the client; every request it sends has the deadline `timeoutSeconds`. */
function clientConfiguration(config: DashboardConfig, timeoutSeconds: number): Configuration {
  const configuration = new Configuration(
    serverMetadata(config),
    config.oidcClientId,
    { id_token_signed_response_alg: 'RS256' },
    ClientSecretBasic(config.oidcClientSecret.reveal()),
  );
  if (config.oidcInternalBaseUrl.startsWith('http://')) {
    allowInsecureRequests(configuration);
  }
  enableNonRepudiationChecks(configuration);
  configuration.timeout = timeoutSeconds;
  return configuration;
}

/**
 * The `hookrelay-dashboard` client of openid-client 6 (D-F05): confidential, `client_secret_basic`
 * (D-F10), PKCE S256 with `state` and `nonce`, ID tokens RS256 and signature-checked against the
 * JWKS ({@link enableNonRepudiationChecks}, because openid-client otherwise relies on TLS for a
 * token-endpoint response, and the internal hop is plain HTTP). openid-client's HTTPS-only rule
 * applies to a whole `Configuration`; it is lifted only when the internal base URL is `http://`,
 * and config.ts admits `http://` for the public endpoints only on `localhost`, so in a deployment
 * the lifted rule covers exactly the internal token and JWKS requests (the beta exception D-A18).
 * A `Configuration` has one deadline for all of its requests, so the refresh grant has its own,
 * shorter one ({@link REFRESH_TIMEOUT_SECONDS}).
 */
export function createOidcClient(config: DashboardConfig, options: OidcClientOptions = {}): OidcClient {
  const configuration = clientConfiguration(config, options.timeoutSeconds ?? SIGN_IN_TIMEOUT_SECONDS);
  const refreshConfiguration = clientConfiguration(config, options.refreshTimeoutSeconds ?? REFRESH_TIMEOUT_SECONDS);
  const redirectUri = `${config.dashboardOrigin}/auth/callback`;

  return {
    async authorizationUrl(transaction) {
      return buildAuthorizationUrl(configuration, {
        redirect_uri: redirectUri,
        scope: 'openid email profile',
        state: transaction.state,
        nonce: transaction.nonce,
        code_challenge: await calculatePKCECodeChallenge(transaction.codeVerifier),
        code_challenge_method: 'S256',
      });
    },

    async exchangeCode(callbackUrl, transaction) {
      try {
        const response = await authorizationCodeGrant(configuration, callbackUrl, {
          expectedState: transaction.state,
          expectedNonce: transaction.nonce,
          pkceCodeVerifier: transaction.codeVerifier,
          idTokenExpected: true,
        });
        const subject = response.claims()?.sub;
        if (subject === undefined || response.id_token === undefined) {
          throw new OidcGrantError('rejected');
        }
        return grantedTokens(response, subject);
      } catch (error) {
        throw grantError(error);
      }
    },

    async refresh(refreshToken, expectedSubject) {
      try {
        const response = await refreshTokenGrant(refreshConfiguration, refreshToken);
        const subject = response.claims()?.sub;
        if (subject !== undefined && subject !== expectedSubject) {
          throw new OidcGrantError('rejected');
        }
        return grantedTokens(response, expectedSubject);
      } catch (error) {
        throw grantError(error);
      }
    },

    endSessionUrl(idTokenHint, state) {
      return buildEndSessionUrl(configuration, {
        post_logout_redirect_uri: `${config.dashboardOrigin}/signed-out`,
        ...(idTokenHint === undefined ? {} : { id_token_hint: idTokenHint }),
        ...(state === undefined ? {} : { state }),
      });
    },
  };
}
