package com.hookrelay.console;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Console API settings ({@code hookrelay.console.*}, step A.2 of {@code docs/AUTH_PLAN.md}, Section
 * 8; ADR-029). The binding exists whether or not the console is enabled, because the admission
 * filter reads {@link #enabled()}; every other console bean exists only when it is {@code true}. An
 * invalid value or an unknown key under the prefix fails start-up; the messages name properties,
 * never values. Production adds the stricter rules of {@code ProductionConfigurationGuard}
 * (CFG-14).
 *
 * @param enabled whether the console API, its Spring Security chain and every console bean exist
 *     (default {@code false})
 * @param oidc how bearer tokens of the identity provider are validated; never null (defaults)
 * @param organizations organization limits (step A.3); never null (defaults)
 * @param memberships membership limits (step A.3); never null (defaults)
 * @param invitations invitation lifetime and limit (step A.4); never null (defaults)
 * @param dashboardBaseUrl the dashboard's origin, optionally with a path, that invitation links
 *     point to (step A.4; default {@value #DEFAULT_DASHBOARD_BASE_URL}, the local dashboard port);
 *     an absolute {@code http} or {@code https} URI without user information, query or fragment,
 *     stored without a trailing slash. Production requires {@code https} when the console is
 *     enabled (CFG-15)
 * @param projects project limits (step A.5); never null (defaults)
 * @param apiKeys API-key limits (step A.5); never null (defaults)
 */
@ConfigurationProperties(prefix = "hookrelay.console", ignoreUnknownFields = false)
public record ConsoleProperties(
    boolean enabled,
    Oidc oidc,
    Organizations organizations,
    Memberships memberships,
    Invitations invitations,
    String dashboardBaseUrl,
    Projects projects,
    ApiKeys apiKeys) {

  /** The local dashboard's origin (Grafana holds 127.0.0.1:3000 locally). */
  public static final String DEFAULT_DASHBOARD_BASE_URL = "http://localhost:3001";

  private static final String PREFIX = "hookrelay.console.oidc.";

  private static final String DASHBOARD_BASE_URL_RULE =
      "hookrelay.console.dashboard-base-url must be an absolute http:// or https:// URI without"
          + " user information, query or fragment";

  public ConsoleProperties {
    oidc = oidc == null ? Oidc.defaults() : oidc;
    organizations = organizations == null ? Organizations.defaults() : organizations;
    memberships = memberships == null ? Memberships.defaults() : memberships;
    invitations = invitations == null ? Invitations.defaults() : invitations;
    projects = projects == null ? Projects.defaults() : projects;
    apiKeys = apiKeys == null ? ApiKeys.defaults() : apiKeys;
    dashboardBaseUrl =
        dashboardBaseUrl == null || dashboardBaseUrl.isBlank()
            ? DEFAULT_DASHBOARD_BASE_URL
            : dashboardBaseUrl(dashboardBaseUrl.trim());
    if (enabled && (oidc.issuer() == null || oidc.jwksUri() == null)) {
      throw new IllegalArgumentException(
          PREFIX + "issuer and " + PREFIX + "jwks-uri must be set when hookrelay.console.enabled");
    }
  }

  /**
   * The validated base URL without trailing slashes.
   *
   * @throws IllegalArgumentException naming the property, never the value
   */
  private static String dashboardBaseUrl(String value) {
    URI uri;
    try {
      uri = new URI(value);
    } catch (URISyntaxException invalid) {
      throw new IllegalArgumentException(DASHBOARD_BASE_URL_RULE, invalid);
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (!(scheme.equals("https") || scheme.equals("http"))
        || uri.getHost() == null
        || uri.getRawUserInfo() != null
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null) {
      throw new IllegalArgumentException(DASHBOARD_BASE_URL_RULE);
    }
    String trimmed = value;
    while (trimmed.endsWith("/")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    return trimmed;
  }

  /**
   * Project limits ({@code hookrelay.console.projects.*}, step A.5 of {@code docs/AUTH_PLAN.md},
   * Section 8; value approved 2026-12-05; Phase B replaces it with the plan's limit).
   *
   * @param maxPerOrganization how many projects one organization may hold (default 20), 1 to 1,000;
   *     creating one more is a 409 "Project limit reached", and the console lists at most this many
   */
  public record Projects(Integer maxPerOrganization) {

    /** Largest {@code max-per-organization}. */
    public static final int MAX_PER_ORGANIZATION = 1000;

    public Projects {
      maxPerOrganization = maxPerOrganization == null ? 20 : maxPerOrganization;
      if (maxPerOrganization < 1 || maxPerOrganization > MAX_PER_ORGANIZATION) {
        throw new IllegalArgumentException(
            "hookrelay.console.projects.max-per-organization must be from 1 to "
                + MAX_PER_ORGANIZATION);
      }
    }

    /** The default limit. */
    public static Projects defaults() {
      return new Projects(null);
    }
  }

  /**
   * API-key limits ({@code hookrelay.console.api-keys.*}, step A.5 of {@code docs/AUTH_PLAN.md},
   * Section 8; value approved 2026-12-05).
   *
   * @param maxActivePerProject how many unrevoked keys one project may hold (default 20), 1 to
   *     1,000; creating one more through the console is a 409 {@code api-key-limit-reached}
   */
  public record ApiKeys(Integer maxActivePerProject) {

    /** Largest {@code max-active-per-project}. */
    public static final int MAX_ACTIVE_PER_PROJECT = 1000;

    public ApiKeys {
      maxActivePerProject = maxActivePerProject == null ? 20 : maxActivePerProject;
      if (maxActivePerProject < 1 || maxActivePerProject > MAX_ACTIVE_PER_PROJECT) {
        throw new IllegalArgumentException(
            "hookrelay.console.api-keys.max-active-per-project must be from 1 to "
                + MAX_ACTIVE_PER_PROJECT);
      }
    }

    /** The default limit. */
    public static ApiKeys defaults() {
      return new ApiKeys(null);
    }
  }

  /**
   * Invitation settings ({@code hookrelay.console.invitations.*}, step A.4 of {@code
   * docs/AUTH_PLAN.md}, Section 8; values approved 2026-12-05).
   *
   * @param ttl how long an invitation can be accepted after its creation (default 7 days), 1 h to
   *     30 days; measured by the database clock
   * @param maxPendingPerOrganization how many pending (open and unexpired) invitations one
   *     organization may hold (default 50), 1 to 1,000; one more is a 409 "Too many pending
   *     invitations"
   */
  public record Invitations(Duration ttl, Integer maxPendingPerOrganization) {

    /** Shortest {@code ttl}. */
    public static final Duration MIN_TTL = Duration.ofHours(1);

    /** Longest {@code ttl}. */
    public static final Duration MAX_TTL = Duration.ofDays(30);

    /** Largest {@code max-pending-per-organization}. */
    public static final int MAX_PENDING_PER_ORGANIZATION = 1000;

    public Invitations {
      ttl = ttl == null ? Duration.ofDays(7) : ttl;
      maxPendingPerOrganization =
          maxPendingPerOrganization == null ? 50 : maxPendingPerOrganization;
      if (ttl.compareTo(MIN_TTL) < 0 || ttl.compareTo(MAX_TTL) > 0) {
        throw new IllegalArgumentException(
            "hookrelay.console.invitations.ttl must be between 1h and 30d");
      }
      if (maxPendingPerOrganization < 1
          || maxPendingPerOrganization > MAX_PENDING_PER_ORGANIZATION) {
        throw new IllegalArgumentException(
            "hookrelay.console.invitations.max-pending-per-organization must be from 1 to "
                + MAX_PENDING_PER_ORGANIZATION);
      }
    }

    /** The default lifetime and limit. */
    public static Invitations defaults() {
      return new Invitations(null, null);
    }
  }

  /**
   * Organization limits ({@code hookrelay.console.organizations.*}, step A.3 of {@code
   * docs/AUTH_PLAN.md}, Section 8; value approved 2026-12-05).
   *
   * @param maxOwnedPerUser how many active organizations one user may own (default 5), 1 to 100;
   *     creating one more is a 409 {@code organization-limit-reached}
   */
  public record Organizations(Integer maxOwnedPerUser) {

    /** Largest {@code max-owned-per-user}. */
    public static final int MAX_OWNED_PER_USER = 100;

    public Organizations {
      maxOwnedPerUser = maxOwnedPerUser == null ? 5 : maxOwnedPerUser;
      if (maxOwnedPerUser < 1 || maxOwnedPerUser > MAX_OWNED_PER_USER) {
        throw new IllegalArgumentException(
            "hookrelay.console.organizations.max-owned-per-user must be from 1 to "
                + MAX_OWNED_PER_USER);
      }
    }

    /** The default limit. */
    public static Organizations defaults() {
      return new Organizations(null);
    }
  }

  /**
   * Membership limits ({@code hookrelay.console.memberships.*}, step A.3 of {@code
   * docs/AUTH_PLAN.md}, Section 8; value approved 2026-12-05).
   *
   * @param maxPerUser how many memberships of active organizations one user may hold (default 100),
   *     1 to 1,000; joining one more is a 409 {@code organization-limit-reached} with the detail
   *     "Membership limit reached"
   */
  public record Memberships(Integer maxPerUser) {

    /** Largest {@code max-per-user}. */
    public static final int MAX_PER_USER = 1000;

    public Memberships {
      maxPerUser = maxPerUser == null ? 100 : maxPerUser;
      if (maxPerUser < 1 || maxPerUser > MAX_PER_USER) {
        throw new IllegalArgumentException(
            "hookrelay.console.memberships.max-per-user must be from 1 to " + MAX_PER_USER);
      }
    }

    /** The default limit. */
    public static Memberships defaults() {
      return new Memberships(null);
    }
  }

  /**
   * Token validation and JWKS retrieval ({@code hookrelay.console.oidc.*}). A null value takes the
   * default shown. The issuer and the JWKS URI are bound as text and validated as URIs here: Boot
   * leaves an empty {@code URI} value unbound, which {@code ignoreUnknownFields = false} would turn
   * into a start-up failure for the documented empty defaults; a blank value is unset.
   *
   * @param issuer the exact {@code iss} of accepted tokens, for example {@code
   *     https://auth.example.com/realms/hookrelay}; required when the console is enabled
   * @param jwksUri where the realm's signing keys are fetched, an {@code http} or {@code https} URI
   *     (internally {@code http://keycloak:8080/realms/hookrelay/protocol/openid-connect/certs});
   *     required when the console is enabled. The OIDC {@code userinfo} endpoint used for the
   *     equal-{@code iat} tie-break is its sibling {@code userinfo} ({@link #userinfoUri()},
   *     Keycloak's endpoint layout)
   * @param audience a value {@code aud} must contain (default {@code hookrelay-api})
   * @param authorizedParty the exact {@code azp} (default {@code hookrelay-dashboard})
   * @param clockSkew tolerance of the {@code exp} and {@code nbf} checks (default 30 s), 0 to 120 s
   * @param jwksConnectTimeout connect timeout of a JWKS or userinfo request (default 2 s), 100 ms
   *     to 10 s
   * @param jwksReadTimeout read timeout of a JWKS or userinfo request (default 2 s), 100 ms to 10 s
   * @param jwksCacheTtl how long fetched keys are used without a refetch (default 5 min), 1 s to 1
   *     h and strictly greater than {@code jwksMinRefetchInterval}
   * @param jwksMinRefetchInterval the rate-limit period of JWKS fetches (default 30 s), 500 ms to 5
   *     min; Nimbus allows at most two fetches per period (one spare for a key rotation)
   * @param jwksOutageTolerance how long the last good key set is served while the JWKS endpoint
   *     fails (default 1 h), 1 min to 6 h; always on
   */
  public record Oidc(
      String issuer,
      String jwksUri,
      String audience,
      String authorizedParty,
      Duration clockSkew,
      Duration jwksConnectTimeout,
      Duration jwksReadTimeout,
      Duration jwksCacheTtl,
      Duration jwksMinRefetchInterval,
      Duration jwksOutageTolerance) {

    public Oidc {
      issuer = issuer == null || issuer.isBlank() ? null : issuer.trim();
      jwksUri = jwksUri == null || jwksUri.isBlank() ? null : jwksUri.trim();
      audience = audience == null ? "hookrelay-api" : audience;
      authorizedParty = authorizedParty == null ? "hookrelay-dashboard" : authorizedParty;
      clockSkew = clockSkew == null ? Duration.ofSeconds(30) : clockSkew;
      jwksConnectTimeout = jwksConnectTimeout == null ? Duration.ofSeconds(2) : jwksConnectTimeout;
      jwksReadTimeout = jwksReadTimeout == null ? Duration.ofSeconds(2) : jwksReadTimeout;
      jwksCacheTtl = jwksCacheTtl == null ? Duration.ofMinutes(5) : jwksCacheTtl;
      jwksMinRefetchInterval =
          jwksMinRefetchInterval == null ? Duration.ofSeconds(30) : jwksMinRefetchInterval;
      jwksOutageTolerance = jwksOutageTolerance == null ? Duration.ofHours(1) : jwksOutageTolerance;

      if (audience.isBlank() || authorizedParty.isBlank()) {
        throw new IllegalArgumentException(
            PREFIX + "audience and " + PREFIX + "authorized-party must not be blank");
      }
      requireHttpScheme(issuer, "issuer");
      requireHttpScheme(jwksUri, "jwks-uri");
      requireRange(clockSkew, Duration.ZERO, Duration.ofSeconds(120), "clock-skew");
      requireRange(
          jwksConnectTimeout,
          Duration.ofMillis(100),
          Duration.ofSeconds(10),
          "jwks-connect-timeout");
      requireRange(
          jwksReadTimeout, Duration.ofMillis(100), Duration.ofSeconds(10), "jwks-read-timeout");
      requireRange(jwksCacheTtl, Duration.ofSeconds(1), Duration.ofHours(1), "jwks-cache-ttl");
      requireRange(
          jwksMinRefetchInterval,
          Duration.ofMillis(500),
          Duration.ofMinutes(5),
          "jwks-min-refetch-interval");
      requireRange(
          jwksOutageTolerance, Duration.ofMinutes(1), Duration.ofHours(6), "jwks-outage-tolerance");
      // Nimbus JWKSourceBuilder.build() refuses a refetch interval that is not below the cache TTL.
      if (jwksMinRefetchInterval.compareTo(jwksCacheTtl) >= 0) {
        throw new IllegalArgumentException(
            PREFIX + "jwks-min-refetch-interval must be less than " + PREFIX + "jwks-cache-ttl");
      }
    }

    /** Every default; issuer and JWKS URI unset. */
    public static Oidc defaults() {
      return new Oidc(null, null, null, null, null, null, null, null, null, null);
    }

    /** {@link #jwksUri()} as a URI, or null when unset. */
    public URI jwksLocation() {
      return jwksUri == null ? null : URI.create(jwksUri);
    }

    /** The OIDC userinfo endpoint, the {@code userinfo} sibling of the JWKS URI, or null. */
    public URI userinfoLocation() {
      return jwksUri == null ? null : URI.create(jwksUri).resolve("userinfo");
    }

    private static void requireRange(Duration value, Duration min, Duration max, String name) {
      if (value.compareTo(min) < 0 || value.compareTo(max) > 0) {
        throw new IllegalArgumentException(
            PREFIX + name + " must be between " + text(min) + " and " + text(max));
      }
    }

    /** {@code 500ms}, {@code 30s}, {@code 5m} or {@code 1h}: the property syntax. */
    private static String text(Duration duration) {
      if (duration.toMillis() % 1000 != 0) {
        return duration.toMillis() + "ms";
      }
      long seconds = duration.toSeconds();
      if (seconds != 0 && seconds % 3600 == 0) {
        return seconds / 3600 + "h";
      }
      if (seconds != 0 && seconds % 60 == 0) {
        return seconds / 60 + "m";
      }
      return seconds + "s";
    }

    private static void requireHttpScheme(String value, String name) {
      if (value == null) {
        return;
      }
      String message = PREFIX + name + " must be an absolute http:// or https:// URI";
      URI uri;
      try {
        uri = new URI(value);
      } catch (URISyntaxException invalid) {
        throw new IllegalArgumentException(message, invalid);
      }
      String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
      if (!(scheme.equals("https") || scheme.equals("http")) || uri.getHost() == null) {
        throw new IllegalArgumentException(message);
      }
    }
  }
}
