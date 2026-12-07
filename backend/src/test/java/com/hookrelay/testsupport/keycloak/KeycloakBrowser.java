package com.hookrelay.testsupport.keycloak;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The cookies of one browser on Keycloak's host, over {@link KeycloakHttp#client()} (no redirect is
 * followed). Keycloak marks its login cookies {@code Secure} even over plain HTTP on {@code
 * localhost} (where browsers treat the origin as secure), which the JDK's {@code CookieManager}
 * would not send back, so this cookie manager keeps them by name and sends every one with each
 * request, as a browser does for {@code http://localhost}.
 */
public final class KeycloakBrowser {

  private static final Pattern LOGIN_FORM =
      Pattern.compile("<form[^>]*id=\"kc-form-login\"[^>]*action=\"([^\"]+)\"");

  private final Map<String, String> cookies = new LinkedHashMap<>();

  /** {@code GET url} with this browser's cookies. */
  public HttpResponse<String> get(String url) throws IOException, InterruptedException {
    return send(
        HttpRequest.newBuilder(URI.create(url)).timeout(KeycloakHttp.REQUEST_TIMEOUT).GET());
  }

  /** {@code POST url} with the form {@code fields} and this browser's cookies. */
  public HttpResponse<String> post(String url, Map<String, String> fields)
      throws IOException, InterruptedException {
    return send(
        HttpRequest.newBuilder(URI.create(url))
            .timeout(KeycloakHttp.REQUEST_TIMEOUT)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(KeycloakHttp.form(fields))));
  }

  /**
   * Opens {@code authorizationUrl}, which must show Keycloak's login form, and submits {@code
   * username} and {@code password} to the form's {@code action}.
   *
   * @return Keycloak's answer to the submitted form: a {@code 302} to the redirect URI after a
   *     successful sign-in, the login page again after a refused one
   */
  public HttpResponse<String> signIn(String authorizationUrl, String username, String password)
      throws IOException, InterruptedException {
    HttpResponse<String> page = get(authorizationUrl);
    assertThat(page.statusCode()).as("login page").isEqualTo(200);
    Matcher action = LOGIN_FORM.matcher(page.body());
    assertThat(action.find()).as("login form in %s", page.body()).isTrue();
    return post(
        action.group(1).replace("&amp;", "&"),
        Map.of("username", username, "password", password, "credentialId", ""));
  }

  /** Whether {@code page} is Keycloak's login form. */
  public static boolean isLoginForm(String page) {
    return LOGIN_FORM.matcher(page).find();
  }

  /** The cookies this browser holds, as one {@code Cookie} header value. */
  public String cookieHeader() {
    return cookies.entrySet().stream()
        .map(entry -> entry.getKey() + "=" + entry.getValue())
        .collect(Collectors.joining("; "));
  }

  private HttpResponse<String> send(HttpRequest.Builder request)
      throws IOException, InterruptedException {
    if (!cookies.isEmpty()) {
      request.header("Cookie", cookieHeader());
    }
    HttpResponse<String> response =
        KeycloakHttp.client().send(request.build(), HttpResponse.BodyHandlers.ofString());
    for (String header : response.headers().allValues("Set-Cookie")) {
      String pair = header.split(";", 2)[0];
      int equals = pair.indexOf('=');
      if (equals > 0) {
        cookies.put(pair.substring(0, equals).trim(), pair.substring(equals + 1).trim());
      }
    }
    return response;
  }
}
