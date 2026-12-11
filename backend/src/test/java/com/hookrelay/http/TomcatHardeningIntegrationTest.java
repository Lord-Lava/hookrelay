package com.hookrelay.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.config.TomcatHardeningProperties;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.apache.catalina.connector.Connector;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tomcat connector hardening over a real socket (ruling X-08, remediation step R8.1; R2.1 bypass
 * table row 14). Both requests are answered by Tomcat before any application filter runs, so the
 * responses carry no {@code WWW-Authenticate} challenge. Tomcat 11's defaults give the same answers
 * today; these tests fail if the pins are removed and a default changes.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TomcatHardeningIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String KEY = "hr_live_tomcatx_abcdefghijklmnopqrstuvwx";
  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private WebServerApplicationContext context;
  @Autowired private TomcatHardeningProperties hardening;
  private HttpClient client;

  @BeforeEach
  void seed() {
    client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    jdbc.update("DELETE FROM api_keys WHERE key_prefix = 'tomcatx'");
    jdbc.update("INSERT INTO organizations(id, name) VALUES (?, 'tomcat-hardening')", organization);
    jdbc.update(
        "INSERT INTO projects(id, organization_id, name, environment)"
            + " VALUES (?, ?, 'tomcat-hardening', 'development')",
        project,
        organization);
    jdbc.update(
        "INSERT INTO api_keys(id, project_id, name, key_prefix, key_hash)"
            + " VALUES (?, ?, 'test', 'tomcatx', ?)",
        UUID.randomUUID(),
        project,
        ApiKeyAuthService.sha256(KEY));
  }

  @AfterEach
  void closeClient() {
    client.close();
  }

  // ==================== CONNECTOR TESTS ====================

  @Test
  void givenEncodedSolidusPath_whenRequested_then400() throws Exception {
    // Given: a valid key and an encoded '/' in the path
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/endpoints%2Fx"))
            .timeout(TIMEOUT)
            .header("X-Api-Key", KEY)
            .GET()
            .build();

    // When
    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

    // Then
    assertThat(response.statusCode()).isEqualTo(400);
    assertThat(response.headers().firstValue("WWW-Authenticate")).isEmpty();
  }

  @Test
  void givenTraceMethod_whenRequested_then405() throws Exception {
    // Given
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/events"))
            .timeout(TIMEOUT)
            .header("X-Api-Key", KEY)
            .method("TRACE", HttpRequest.BodyPublishers.noBody())
            .build();

    // When
    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

    // Then
    assertThat(response.statusCode()).isEqualTo(405);
    assertThat(response.headers().firstValue("WWW-Authenticate")).isEmpty();
  }

  @Test
  void givenRunningServer_whenConnectorInspected_thenHardeningPropertiesApplied() {
    // Given
    Connector connector = ((TomcatWebServer) context.getWebServer()).getTomcat().getConnector();

    // When / Then: the bound values (application.yml) are the ones the live connector uses
    assertThat(hardening.encodedSolidusHandling()).isEqualTo("reject");
    assertThat(hardening.allowBackslash()).isFalse();
    assertThat(hardening.allowTrace()).isFalse();
    assertThat(connector.getEncodedSolidusHandling()).isEqualTo("reject");
    assertThat(connector.getAllowBackslash()).isFalse();
    assertThat(connector.getAllowTrace()).isFalse();
    assertThat(((AbstractHttp11Protocol<?>) connector.getProtocolHandler()).getMaxSwallowSize())
        .isEqualTo(1024 * 1024);
  }
}
