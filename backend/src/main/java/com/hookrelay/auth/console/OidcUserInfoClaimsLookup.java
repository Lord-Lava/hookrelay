package com.hookrelay.auth.console;

import com.hookrelay.auth.user.AuthoritativeClaims;
import com.hookrelay.auth.user.AuthoritativeUserClaimsLookup;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.console.ConsoleProperties.Oidc;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Asks the identity provider's OIDC {@code userinfo} endpoint for a user's live claims, with the
 * request's own access token (step A.2 of {@code docs/AUTH_PLAN.md}, H.3). Keycloak answers it from
 * the current user state, so it settles a conflict between two tokens with the same whole-second
 * {@code iat}. The endpoint is the {@code userinfo} sibling of {@code
 * hookrelay.console.oidc.jwks-uri} (Keycloak's {@code .../protocol/openid-connect/} layout), on the
 * internal network.
 *
 * <p>A synchronous {@link RestClient} over the JDK HTTP client: the JWKS timeouts, no proxy, no
 * redirect, a 64 KiB body limit. The answer counts only when its {@code sub} is exactly the token's
 * (OpenID Connect Core 1.0, section 5.3.2). Any failure (connection, timeout, non-2xx status, body
 * too large or not JSON) is an empty result, logged by exception class only, and the caller fails
 * closed. Never called inside a database transaction.
 */
public class OidcUserInfoClaimsLookup implements AuthoritativeUserClaimsLookup {

  /** Largest userinfo document accepted, in bytes. */
  static final int MAX_BODY_BYTES = 64 * 1024;

  private static final Logger LOG = LoggerFactory.getLogger(OidcUserInfoClaimsLookup.class);

  private final RestClient client;
  private final URI userinfo;
  private final ObjectMapper mapper;

  public OidcUserInfoClaimsLookup(ConsoleProperties properties, ObjectMapper mapper) {
    Oidc oidc = properties.oidc();
    HttpClient httpClient =
        HttpClient.newBuilder()
            .connectTimeout(oidc.jwksConnectTimeout())
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(HttpClient.Builder.NO_PROXY)
            .build();
    JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
    requestFactory.setReadTimeout(oidc.jwksReadTimeout());
    this.client = RestClient.builder().requestFactory(requestFactory).build();
    this.userinfo = oidc.userinfoLocation();
    this.mapper = mapper;
  }

  @Override
  public Optional<AuthoritativeClaims> lookup(ConsolePrincipal principal, String accessToken) {
    try {
      byte[] body =
          client
              .get()
              .uri(userinfo)
              .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
              .accept(MediaType.APPLICATION_JSON)
              .exchange((request, response) -> {
                if (!response.getStatusCode().is2xxSuccessful()) {
                  LOG.warn(
                      "OIDC userinfo answered {}; claim conflict left unresolved",
                      response.getStatusCode().value());
                  return null;
                }
                return readLimited(response.getBody());
              });
      return body == null ? Optional.empty() : claims(principal, mapper.readTree(body));
    } catch (RestClientException | JacksonException failure) {
      LOG.warn(
          "OIDC userinfo lookup failed: {}; claim conflict left unresolved",
          failure.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  private static Optional<AuthoritativeClaims> claims(ConsolePrincipal principal, JsonNode body) {
    if (!body.isObject() || !principal.subject().equals(body.path("sub").asString(null))) {
      LOG.warn("OIDC userinfo answered for another subject; claim conflict left unresolved");
      return Optional.empty();
    }
    String email = ConsolePrincipalConverter.email(text(body, "email"));
    boolean verified =
        body.path("email_verified").isBoolean() && body.path("email_verified").asBoolean();
    String name = ConsolePrincipalConverter.displayName(text(body, "name"));
    return Optional.of(new AuthoritativeClaims(email, verified, name));
  }

  private static String text(JsonNode body, String field) {
    JsonNode value = body.get(field);
    return value != null && value.isString() ? value.asString() : null;
  }

  private static byte[] readLimited(InputStream input) throws IOException {
    byte[] body = input.readNBytes(MAX_BODY_BYTES + 1);
    if (body.length > MAX_BODY_BYTES) {
      throw new IOException("userinfo response exceeds " + MAX_BODY_BYTES + " bytes");
    }
    return body;
  }
}
