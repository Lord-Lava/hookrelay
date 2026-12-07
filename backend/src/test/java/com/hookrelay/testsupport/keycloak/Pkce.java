package com.hookrelay.testsupport.keycloak;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;

/**
 * A PKCE S256 code verifier and its challenge (RFC 7636 section 4): the verifier is the unpadded
 * base64url of 32 random bytes, the challenge the unpadded base64url SHA-256 of the verifier's
 * ASCII bytes.
 *
 * @param verifier the {@code code_verifier} of the token request
 * @param challenge the {@code code_challenge} of the authorization request
 */
public record Pkce(String verifier, String challenge) {

  /** A new random verifier and its S256 challenge. */
  public static Pkce create() {
    String verifier = KeycloakHttp.base64Url(KeycloakHttp.randomBytes(32));
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
      return new Pkce(verifier, KeycloakHttp.base64Url(digest));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is not available", exception);
    }
  }

  /** Adds {@code code_challenge} and {@code code_challenge_method=S256} to {@code query}. */
  public Map<String, String> apply(Map<String, String> query) {
    query.put("code_challenge", challenge);
    query.put("code_challenge_method", "S256");
    return query;
  }
}
