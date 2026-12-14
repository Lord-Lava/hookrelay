package com.hookrelay.notification.template;

import java.net.URI;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Absolute links to the dashboard ({@code docs/EMAIL_PLAN.md} Section 8.3, decision D-E16): the
 * only origin is {@code hookrelay.console.dashboard-base-url}, and a path must have one of the
 * dashboard's route shapes, so no value of a request or a row can make a mail link elsewhere. The
 * accept link carries the invitation token in its fragment, never in its path or query (step A.4).
 */
public final class DashboardLinks {

  private static final String UUID_PATTERN =
      "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

  /** The route shapes a mail may link to. */
  private static final List<Pattern> ROUTES =
      List.of(
          Pattern.compile(
              "/organizations/" + UUID_PATTERN + "/(members|invitations|audit|settings)"),
          Pattern.compile("/organizations/" + UUID_PATTERN),
          Pattern.compile("/projects/" + UUID_PATTERN + "/(api-keys|endpoints|settings)"),
          Pattern.compile("/projects/" + UUID_PATTERN + "/endpoints/" + UUID_PATTERN),
          Pattern.compile("/account"),
          Pattern.compile("/organizations"));

  /** The token shape of {@code InvitationTokens}: {@code hri_} and 43 base64url characters. */
  private static final Pattern TOKEN = Pattern.compile("hri_[A-Za-z0-9_-]{43}");

  private final String origin;

  /**
   * @param dashboardBaseUrl the dashboard's absolute {@code https} (or, for local runs, {@code
   *     http}) base URL, optionally with a path, without user information, query or fragment (the
   *     rule of {@code hookrelay.console.dashboard-base-url})
   * @throws IllegalArgumentException for any other value
   */
  public DashboardLinks(String dashboardBaseUrl) {
    Objects.requireNonNull(dashboardBaseUrl, "dashboardBaseUrl");
    URI uri = URI.create(dashboardBaseUrl);
    boolean base =
        ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
            && uri.getHost() != null
            && uri.getRawUserInfo() == null
            && uri.getRawQuery() == null
            && uri.getRawFragment() == null;
    if (!base) {
      throw new IllegalArgumentException(
          "The dashboard base URL must be absolute, without user information, query or fragment");
    }
    String trimmed = dashboardBaseUrl;
    while (trimmed.endsWith("/")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    this.origin = trimmed;
  }

  /**
   * The absolute link of a dashboard route.
   *
   * @throws IllegalArgumentException when {@code path} is not one of the route shapes
   */
  public Link route(String path) {
    Objects.requireNonNull(path, "path");
    if (ROUTES.stream().noneMatch(route -> route.matcher(path).matches())) {
      throw new IllegalArgumentException("Not a dashboard route a mail may link to");
    }
    return new Link(origin + path, false);
  }

  /** {@code /organizations/<id>/<page>}. */
  public Link organization(UUID organizationId, String page) {
    return route("/organizations/" + organizationId + "/" + page);
  }

  /** {@code /projects/<id>/<page>}. */
  public Link project(UUID projectId, String page) {
    return route("/projects/" + projectId + "/" + page);
  }

  /**
   * The accept link of an invitation: the token in the fragment, which browsers never send to a
   * server. The only secret a mail carries.
   *
   * @throws IllegalArgumentException when {@code token} is not an invitation token
   */
  public Link accept(String token) {
    if (token == null || !TOKEN.matcher(token).matches()) {
      throw new IllegalArgumentException("Not an invitation token");
    }
    return new Link(origin + "/invitations/accept#token=" + token, true);
  }

  /**
   * An absolute dashboard link.
   *
   * @param url the link
   * @param secret whether it carries a secret (the accept link)
   */
  public record Link(String url, boolean secret) {

    @Override
    public String toString() {
      return secret ? "Link[redacted]" : "Link[" + url + "]";
    }
  }
}
