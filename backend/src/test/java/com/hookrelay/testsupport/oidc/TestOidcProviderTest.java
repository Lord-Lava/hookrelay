package com.hookrelay.testsupport.oidc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.testsupport.time.Poll;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The test identity provider itself ({@link TestOidcProvider}, step A.2 of {@code
 * docs/AUTH_PLAN.md}, H.6), so that a console test failing against it points at the backend: the
 * published key verifies the tokens it signs, the broken tokens are broken as named, the counters
 * count, userinfo answers live claims, an unreachable provider refuses connections and comes back
 * on the same port, a held JWKS answers only once released, and a rotation publishes a second key.
 */
class TestOidcProviderTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private TestOidcProvider provider;
  private HttpClient client;

  @BeforeEach
  void start() {
    provider = TestOidcProvider.start();
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
  }

  @AfterEach
  void stop() {
    client.close();
    provider.close();
  }

  // ==================== ENDPOINT TESTS ====================

  @Test
  void givenProvider_whenJwksFetched_thenPublishedKeyServedAndRequestCounted() throws Exception {
    // When
    HttpResponse<String> response = get(provider.jwksUri(), null);

    // Then
    assertThat(response.statusCode()).isEqualTo(200);
    JWKSet keys = JWKSet.parse(response.body());
    assertThat(keys.getKeys()).hasSize(1);
    assertThat(keys.getKeyByKeyId(TestOidcProvider.KEY_ID).toRSAKey().toRSAPublicKey())
        .isEqualTo(TestOidcProvider.publicKey());
    assertThat(keys.getKeys().getFirst().isPrivate()).isFalse();
    assertThat(provider.jwksRequests()).isEqualTo(1);
    assertThat(provider.jwksRequestTimes()).hasSize(1);
  }

  @Test
  void givenProvider_whenDiscoveryFetched_thenIssuerAndEndpointsListed() throws Exception {
    // When
    HttpResponse<String> response =
        get(provider.issuer() + "/.well-known/openid-configuration", null);

    // Then
    JsonNode document = JSON.readTree(response.body());
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(document.path("issuer").asString()).isEqualTo(provider.issuer());
    assertThat(document.path("jwks_uri").asString()).isEqualTo(provider.jwksUri());
    assertThat(document.path("userinfo_endpoint").asString()).isEqualTo(provider.userInfoUri());
  }

  @Test
  void givenLiveClaims_whenUserInfoRequested_thenClaimsOfTheTokenSubject() throws Exception {
    // Given
    TestOidcProvider.TokenBuilder token = provider.token();
    provider.userInfo(token.subject(), "live@example.com", false, "Live Name");

    // When
    HttpResponse<String> response = get(provider.userInfoUri(), token.sign());

    // Then
    JsonNode claims = JSON.readTree(response.body());
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(claims.path("sub").asString()).isEqualTo(token.subject());
    assertThat(claims.path("email").asString()).isEqualTo("live@example.com");
    assertThat(claims.path("email_verified").asBoolean()).isFalse();
    assertThat(claims.path("name").asString()).isEqualTo("Live Name");
    assertThat(provider.userInfoRequests()).isEqualTo(1);
  }

  @Test
  void givenUnknownSubjectOrFailingUserInfo_whenRequested_then401Or503() throws Exception {
    // Given
    String token = provider.token().sign();

    // When
    int unknown = get(provider.userInfoUri(), token).statusCode();
    provider.userInfoFailing(true);
    int failing = get(provider.userInfoUri(), token).statusCode();

    // Then
    assertThat(unknown).isEqualTo(401);
    assertThat(failing).isEqualTo(503);
    assertThat(provider.userInfoRequests()).isEqualTo(2);
  }

  @Test
  void givenUnreachable_whenConnecting_thenRefusedUntilReachableAgainOnTheSamePort()
      throws Exception {
    // Given
    String jwksUri = provider.jwksUri();

    // When
    provider.unreachable();

    // Then
    assertThat(provider.isReachable()).isFalse();
    assertThatThrownBy(() -> get(jwksUri, null)).isInstanceOf(ConnectException.class);
    provider.reachable();
    assertThat(provider.jwksUri()).isEqualTo(jwksUri);
    assertThat(get(jwksUri, null).statusCode()).isEqualTo(200);
  }

  @Test
  void givenHeldJwks_whenFetched_thenCountedAtOnceAndAnsweredOnlyAfterRelease() throws Exception {
    // Given
    provider.holdJwks();

    // When: a JWKS request arrives while the answer is held, and userinfo is asked meanwhile
    CompletableFuture<HttpResponse<String>> held =
        client.sendAsync(
            HttpRequest.newBuilder(URI.create(provider.jwksUri()))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    Poll.until(
        Duration.ofSeconds(5), "the held JWKS request counted", () -> provider.jwksRequests() == 1);
    int userInfo = get(provider.userInfoUri(), null).statusCode();
    boolean answeredBeforeRelease = held.isDone();
    provider.releaseJwks();

    // Then: other endpoints answer while the JWKS is held; the JWKS answers once released
    assertThat(userInfo).isEqualTo(401);
    assertThat(answeredBeforeRelease).isFalse();
    HttpResponse<String> released = held.get(5, TimeUnit.SECONDS);
    assertThat(released.statusCode()).isEqualTo(200);
    assertThat(JWKSet.parse(released.body()).getKeyByKeyId(TestOidcProvider.KEY_ID)).isNotNull();
  }

  @Test
  void givenRotatedKeyPublished_whenJwksFetched_thenBothKeysServedAndRotatedTokenVerifies()
      throws Exception {
    // Given
    String before = get(provider.jwksUri(), null).body();
    provider.publishRotatedKey();

    // When
    JWKSet after = JWKSet.parse(get(provider.jwksUri(), null).body());
    SignedJWT rotated = SignedJWT.parse(provider.token().signWithRotatedKey());

    // Then
    assertThat(JWKSet.parse(before).getKeyByKeyId(TestOidcProvider.ROTATED_KEY_ID)).isNull();
    assertThat(after.getKeys()).hasSize(2);
    assertThat(after.getKeyByKeyId(TestOidcProvider.KEY_ID)).isNotNull();
    assertThat(rotated.getHeader().getKeyID()).isEqualTo(TestOidcProvider.ROTATED_KEY_ID);
    assertThat(
            rotated.verify(
                new RSASSAVerifier(
                    after.getKeyByKeyId(TestOidcProvider.ROTATED_KEY_ID).toRSAKey())))
        .isTrue();
    assertThat(rotated.verify(new RSASSAVerifier(TestOidcProvider.publicKey()))).isFalse();
  }

  // ==================== TOKEN TESTS ====================

  @Test
  void givenDefaultToken_whenSigned_thenRs256VerifiedByPublishedKeyWithKeycloakClaims()
      throws Exception {
    // Given
    TestOidcProvider.TokenBuilder builder = provider.token();

    // When
    SignedJWT jwt = SignedJWT.parse(builder.sign());

    // Then
    JWTClaimsSet claims = jwt.getJWTClaimsSet();
    assertThat(jwt.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.RS256);
    assertThat(jwt.getHeader().getKeyID()).isEqualTo(TestOidcProvider.KEY_ID);
    assertThat(jwt.verify(new RSASSAVerifier(TestOidcProvider.publicKey()))).isTrue();
    assertThat(claims.getIssuer()).isEqualTo(provider.issuer());
    assertThat(claims.getAudience()).contains(TestOidcProvider.AUDIENCE);
    assertThat(claims.getStringClaim("azp")).isEqualTo(TestOidcProvider.AUTHORIZED_PARTY);
    assertThat(claims.getStringClaim("typ")).isEqualTo("Bearer");
    assertThat(claims.getSubject()).isEqualTo(builder.subject());
    assertThat(claims.getIssueTime().toInstant()).isEqualTo(builder.issuedAt());
    assertThat(claims.getExpirationTime().toInstant()).isAfter(Instant.now());
    assertThat(claims.getBooleanClaim("email_verified")).isTrue();
  }

  @Test
  void givenChangedAndRemovedClaims_whenSigned_thenTokenCarriesTheChanges() throws Exception {
    // Given
    Instant issuedAt = Instant.parse("2026-12-05T12:00:00Z");

    // When
    JWTClaimsSet claims =
        SignedJWT.parse(
                provider
                    .token()
                    .issuedAt(issuedAt)
                    .expiresAt(issuedAt.plusSeconds(60))
                    .email("changed@example.com")
                    .without("azp")
                    .sign())
            .getJWTClaimsSet();

    // Then
    assertThat(claims.getIssueTime().toInstant()).isEqualTo(issuedAt);
    assertThat(claims.getStringClaim("email")).isEqualTo("changed@example.com");
    assertThat(claims.getClaims()).doesNotContainKey("azp");
  }

  @Test
  void givenBrokenTokens_whenInspected_thenEachIsBrokenAsNamed() throws Exception {
    // Given
    TestOidcProvider.TokenBuilder builder = provider.token();
    RSASSAVerifier published = new RSASSAVerifier(TestOidcProvider.publicKey());

    // When
    PlainJWT unsigned = PlainJWT.parse(builder.unsigned());
    JWSObject hs256 = JWSObject.parse(builder.hs256WithPublicKey());
    SignedJWT unknownKey = SignedJWT.parse(provider.token().signWithUnknownKey());

    // Then
    assertThat(unsigned.getHeader().getAlgorithm().getName()).isEqualTo("none");
    assertThat(hs256.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.HS256);
    assertThat(unknownKey.getHeader().getKeyID()).isNotEqualTo(TestOidcProvider.KEY_ID);
    assertThat(unknownKey.verify(published)).isFalse();
  }

  // ==================== HELPERS ====================

  private HttpResponse<String> get(String uri, String bearer) throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create(uri)).timeout(Duration.ofSeconds(5)).GET();
    if (bearer != null) {
      request.header("Authorization", "Bearer " + bearer);
    }
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }
}
