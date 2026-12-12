package com.hookrelay.auth.console;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * No console thread-local survives its request (step A.2 of {@code docs/AUTH_PLAN.md}, decision
 * D-A17). Tomcat runs one worker thread ({@code server.tomcat.threads.max=1}), so consecutive
 * requests share it, which each test asserts. A filter between the cleanup filter and the admission
 * filter records what the thread holds when the next request starts ({@link
 * ConsoleTestRoutes#atRequestStart()}), and a machine route reports what its handler sees. A
 * rejection after the user was resolved leaves nothing behind, because the cleanup filter clears
 * the console caller, the tenant context and MDC {@code userId} in a {@code finally}: Spring MVC
 * skips {@code afterCompletion} of an interceptor whose {@code preHandle} threw.
 *
 * <p>The rate-limited case (step A.8): the request window is {@value #REQUEST_LIMIT} requests per
 * user, so a user's third console request is refused with 429 after it was resolved and before any
 * context is set. Each test starts with fresh users (the window rows go with them), and no other
 * case makes more than two console requests of one user.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({
  ConsoleTestRoutes.class,
  ConsoleContextLeakHttpIntegrationTest.ThrowingInterceptorConfiguration.class
})
class ConsoleContextLeakHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final String THROWS_AFTER_USER = "/v1/console/test/throws-after-user";
  private static final String PROBE = "/v1/test/context-probe";
  private static final int REQUEST_LIMIT = 2;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
    registry.add("server.tomcat.threads.max", () -> 1);
    registry.add("server.tomcat.threads.min-spare", () -> 1);
    registry.add("hookrelay.console.rate-limit.requests", () -> REQUEST_LIMIT);
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
  }

  /** An interceptor after the console user's that throws once the user is resolved. */
  @TestConfiguration(proxyBeanMethods = false)
  static class ThrowingInterceptorConfiguration implements WebMvcConfigurer {

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
      registry
          .addInterceptor(
              new HandlerInterceptor() {
                @Override
                public boolean preHandle(
                    HttpServletRequest request, HttpServletResponse response, Object handler) {
                  throw new IllegalStateException("test interceptor after the console user");
                }
              })
          .addPathPatterns(THROWS_AFTER_USER)
          .order(1);
    }
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  private HttpClient client;
  private URI base;
  private UUID project;
  private String apiKey;

  @BeforeEach
  void seed() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    base = URI.create("http://127.0.0.1:" + port + "/");
    UUID organization = UUID.randomUUID();
    project = UUID.randomUUID();
    UUID apiKeyId = UUID.randomUUID();
    String prefix = apiKeyId.toString().replace("-", "").substring(0, 12);
    apiKey = "hr_live_" + prefix + "_consoleleaksecret000001";
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'console-leak')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "console-leak-" + project);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'leak',?,?)",
        apiKeyId,
        project,
        prefix,
        ApiKeyAuthService.sha256(apiKey));
  }

  @AfterEach
  void cleanUp() {
    client.close();
    jdbc.execute("TRUNCATE users CASCADE");
    jdbc.execute("TRUNCATE organizations CASCADE");
  }

  // ==================== LEAK TESTS ====================

  @Test
  void
      givenUnverifiedEmailRejected_whenNextRequestOnSameThreadIsMachineMutation_thenNoUserActorAndNoOrganizationAuditRow()
          throws Exception {
    // Given: a console request of an unverified user, refused by the verified-email rule
    HttpResponse<String> rejected =
        console("/v1/console/test/verified", OIDC.token().emailVerified(false).sign());
    assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(403);
    String consoleThread = threadAtRequestStart();

    // When: the next request on the same worker thread is a machine request
    JsonNode seen = probe();

    // Then: neither the filter at its start nor its handler sees a console user; the handler sees
    // only the machine tenant
    assertThat(threadAtRequestStart()).isEqualTo(consoleThread);
    assertEmptyAtRequestStart();
    assertThat(seen.path("consoleUserId").isMissingNode() || seen.path("consoleUserId").isNull())
        .as(seen.toString())
        .isTrue();
    assertThat(seen.path("mdcUserId").isMissingNode() || seen.path("mdcUserId").isNull()).isTrue();
    assertThat(seen.path("tenantProjectId").asString()).isEqualTo(project.toString());

    // When: a machine mutation on the same worker thread (step A.6: endpoint mutations tell the
    // console's mutation listener, which acts only for a console caller)
    HttpResponse<String> created = createEndpointWithApiKey();

    // Then: it runs as the API key alone, with no organization lock and no organization audit row
    assertThat(threadAtRequestStart()).isEqualTo(consoleThread);
    assertEmptyAtRequestStart();
    OpenApiContract.expect(created, 201);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM organization_audit_events", Integer.class))
        .isZero();
  }

  @Test
  void
      givenInterceptorThrowsAfterUserResolved_whenNextRequestOnSameThread_thenConsoleContextAndMdcEmpty()
          throws Exception {
    // Given: a console request whose user was resolved and set, then a later interceptor threw
    HttpResponse<String> failed = console(THROWS_AFTER_USER, OIDC.token().sign());
    assertThat(failed.statusCode()).as(failed.body()).isEqualTo(500);
    String consoleThread = threadAtRequestStart();

    // When: the next request on the same worker thread
    JsonNode seen = probe();

    // Then: the console caller and MDC userId of the failed request are gone
    assertThat(threadAtRequestStart()).isEqualTo(consoleThread);
    assertEmptyAtRequestStart();
    assertThat(seen.path("mdcUserId").isMissingNode() || seen.path("mdcUserId").isNull()).isTrue();
  }

  @Test
  void givenConsoleRequestCompleted_whenNextMachineRequest_thenTenantContextIsTheMachineTenant()
      throws Exception {
    // Given: a successful console request
    HttpResponse<String> me = console("/v1/console/me", OIDC.token().sign());
    OpenApiContract.expect(me, 200);
    String consoleThread = threadAtRequestStart();

    // When
    JsonNode seen = probe();

    // Then: the machine handler runs in its own tenant, without the console caller
    assertThat(threadAtRequestStart()).isEqualTo(consoleThread);
    assertEmptyAtRequestStart();
    assertThat(seen.path("tenantProjectId").asString()).isEqualTo(project.toString());
    assertThat(seen.path("consoleUserId").isMissingNode() || seen.path("consoleUserId").isNull())
        .isTrue();
  }

  @Test
  void givenInactiveUserRejected_whenNextRequestOnSameThread_thenConsoleContextEmpty()
      throws Exception {
    // Given: a provisioned user whose deletion started, refused with the console 401
    String token = OIDC.token().sign();
    OpenApiContract.expect(console("/v1/console/me", token), 200);
    jdbc.update("UPDATE users SET status = 'DELETION_PENDING', deletion_requested_at = now()");
    HttpResponse<String> rejected = console("/v1/console/me", token);
    assertThat(rejected.statusCode()).isEqualTo(401);
    String consoleThread = threadAtRequestStart();

    // When
    probe();

    // Then
    assertThat(threadAtRequestStart()).isEqualTo(consoleThread);
    assertEmptyAtRequestStart();
  }

  @Test
  void givenRateLimitedConsoleRequest_whenNextRequestOnSameThread_thenConsoleContextEmpty()
      throws Exception {
    // Given: a user's request window used, then a request refused by the limiter after the user
    // was resolved
    String token = OIDC.token().sign();
    for (int request = 0; request < REQUEST_LIMIT; request++) {
      OpenApiContract.expect(console("/v1/console/me", token), 200);
    }
    HttpResponse<String> limited = console("/v1/console/me", token);
    OpenApiContract.expect(limited, 429);
    String consoleThread = threadAtRequestStart();

    // When: the next request on the same worker thread is a machine request
    JsonNode seen = probe();

    // Then: nothing of the refused console request is left on the thread
    assertThat(threadAtRequestStart()).isEqualTo(consoleThread);
    assertEmptyAtRequestStart();
    assertThat(seen.path("consoleUserId").isMissingNode() || seen.path("consoleUserId").isNull())
        .isTrue();
    assertThat(seen.path("mdcUserId").isMissingNode() || seen.path("mdcUserId").isNull()).isTrue();
    assertThat(seen.path("tenantProjectId").asString()).isEqualTo(project.toString());
  }

  // ==================== HELPERS ====================

  private static void assertEmptyAtRequestStart() {
    Map<String, Object> state = ConsoleTestRoutes.atRequestStart();
    assertThat(state.get("consoleUserId")).as("console caller at request start").isNull();
    assertThat(state.get("tenantProjectId")).as("tenant at request start").isNull();
    assertThat(state.get("mdcUserId")).as("MDC userId at request start").isNull();
  }

  private static String threadAtRequestStart() {
    return (String) ConsoleTestRoutes.atRequestStart().get("thread");
  }

  private HttpResponse<String> console(String path, String token) throws Exception {
    return client.send(
        HttpRequest.newBuilder(base.resolve(path))
            .timeout(Duration.ofSeconds(20))
            .header("Authorization", "Bearer " + token)
            .GET()
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> createEndpointWithApiKey() throws Exception {
    return client.send(
        HttpRequest.newBuilder(base.resolve("/v1/endpoints"))
            .timeout(Duration.ofSeconds(20))
            .header("X-Api-Key", apiKey)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{\"url\":\"https://8.8.4.63/leak\"}"))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private JsonNode probe() throws Exception {
    HttpResponse<String> response =
        client.send(
            HttpRequest.newBuilder(base.resolve(PROBE))
                .timeout(Duration.ofSeconds(20))
                .header("X-Api-Key", apiKey)
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return mapper.readTree(response.body());
  }
}
