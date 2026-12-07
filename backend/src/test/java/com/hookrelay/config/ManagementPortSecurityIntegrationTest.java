package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The private management port keeps its answers with Spring Security on the classpath (step A.2 of
 * {@code docs/AUTH_PLAN.md}, H.1): Boot registers {@code springSecurityFilterChain} in the
 * management child context as well, where the default chain holds no filter, so readiness, liveness
 * and the Prometheus scrape keep their status, media type and header set. The expected values are
 * the ones the same test recorded on the commit before the step (Spring Security absent), here with
 * the console enabled.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ManagementPortSecurityIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();

  /** Headers Spring Security writes by default; none may appear on the management port. */
  private static final List<String> SECURITY_HEADERS =
      List.of(
          "cache-control",
          "pragma",
          "expires",
          "x-content-type-options",
          "x-frame-options",
          "x-xss-protection",
          "strict-transport-security",
          "www-authenticate",
          "set-cookie");

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
  }

  @LocalManagementPort private int managementPort;
  private HttpClient client;

  @BeforeEach
  void openClient() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  }

  @AfterEach
  void closeClient() {
    client.close();
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      value = {
        "/actuator/health/readiness | application/vnd.spring-boot.actuator.v3+json | content-type,date,transfer-encoding",
        "/actuator/health/liveness  | application/vnd.spring-boot.actuator.v3+json | content-type,date,transfer-encoding",
        "/actuator/prometheus       | text/plain                                   | content-length,content-type,date,vary"
      })
  void givenManagementPort_whenReadinessProbed_thenUnchangedStatusAndHeaders(
      String path, String mediaType, String headerNames) throws Exception {
    // Given: the private management listener, no credential

    // When
    HttpResponse<String> response =
        client.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + managementPort + path))
                .timeout(Duration.ofSeconds(20))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());

    // Then: the pre-step status, media type and header set, and no Spring Security header
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    assertThat(response.headers().firstValue("Content-Type"))
        .hasValueSatisfying(type -> assertThat(type).startsWith(mediaType));
    Set<String> names = new TreeSet<>();
    response.headers().map().keySet().forEach(name -> names.add(name.toLowerCase(Locale.ROOT)));
    names.remove(":status");
    assertThat(names).isEqualTo(new TreeSet<>(List.of(headerNames.split(","))));
    for (String header : SECURITY_HEADERS) {
      assertThat(response.headers().firstValue(header)).as("%s %s", path, header).isEmpty();
    }
  }
}
