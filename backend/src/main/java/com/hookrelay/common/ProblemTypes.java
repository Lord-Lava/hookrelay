package com.hookrelay.common;

import java.net.URI;

/**
 * Typed problem {@code type} URIs of the product plans ({@code docs/AUTH_PLAN.md} Section 5.9,
 * decision D-A13): {@code urn:hookrelay:problem:<slug>}. RFC 9457 allows any URI; a URN needs no
 * domain HookRelay does not own yet. Responses that existed before the console keep {@code
 * about:blank} ({@link Problems}). A step that introduces a problem type adds its constant here
 * together with the {@code docs/openapi.yaml} component that documents it.
 */
public final class ProblemTypes {

  /** 401 on {@code /v1/console/**}: a missing, malformed, expired or rejected bearer token. */
  public static final URI CONSOLE_AUTHENTICATION_REQUIRED =
      URI.create("urn:hookrelay:problem:console-authentication-required");

  /** 403 on a console route that requires a verified email address. */
  public static final URI EMAIL_NOT_VERIFIED =
      URI.create("urn:hookrelay:problem:email-not-verified");

  /** 403 for a member whose role lacks the route's permission. */
  public static final URI INSUFFICIENT_ROLE = URI.create("urn:hookrelay:problem:insufficient-role");

  /** 409 when a change would leave an organization without an owner (step A.3). */
  public static final URI LAST_OWNER = URI.create("urn:hookrelay:problem:last-owner");

  /**
   * 409 when the user owns the most organizations allowed, or holds the most memberships allowed
   * (step A.3).
   */
  public static final URI ORGANIZATION_LIMIT_REACHED =
      URI.create("urn:hookrelay:problem:organization-limit-reached");

  private ProblemTypes() {}
}
