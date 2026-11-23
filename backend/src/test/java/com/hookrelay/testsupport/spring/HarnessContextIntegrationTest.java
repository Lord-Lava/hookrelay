package com.hookrelay.testsupport.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.delivery.transport.WebhookTransportProperties;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.security.ssrf.DefaultSsrfUrlValidator;
import com.hookrelay.security.ssrf.DnsResolver;
import com.hookrelay.security.ssrf.SsrfAddressPolicy;
import com.hookrelay.security.ssrf.SsrfUrlValidator;
import com.hookrelay.security.ssrf.SsrfValidationException;
import com.hookrelay.testsupport.dns.StaticDnsResolver;
import com.hookrelay.testsupport.ssrf.LoopbackReceiverAddressPolicy;
import java.util.UUID;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Proves that the harness seams are wired through the real application context: the production
 * {@link DefaultSsrfUrlValidator} runs with the test resolver and address policy, SSRF negatives
 * still fail, the production endpoint path accepts the receiver host, and the transport's SSL
 * bundle resolves.
 */
class HarnessContextIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String RECEIVER_HOOK = "https://receiver.test/hooks";

  @Autowired private SsrfUrlValidator ssrfUrlValidator;
  @Autowired private DnsResolver dnsResolver;
  @Autowired private SsrfAddressPolicy addressPolicy;
  @Autowired private StaticDnsResolver staticDnsResolver;
  @Autowired private EndpointService endpointService;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private SslBundles sslBundles;
  @Autowired private WebhookTransportProperties transportProperties;

  private UUID projectId;

  @BeforeEach
  void seedProject() {
    UUID organizationId = UUID.randomUUID();
    projectId = UUID.randomUUID();
    jdbcTemplate.update(
        "INSERT INTO organizations (id, name) VALUES (?, 'harness-org')", organizationId);
    jdbcTemplate.update(
        "INSERT INTO projects (id, organization_id, name, environment) VALUES (?, ?, ?, 'development')",
        projectId,
        organizationId,
        "harness-" + projectId);
    staticDnsResolver.resetLookups();
  }

  // ==================== SSRF SEAM TESTS ====================

  @Test
  void givenHarnessContext_whenValidatingReceiverUrl_thenInjectedResolverAndPolicyAccept() {
    // When / Then
    assertThatCode(() -> ssrfUrlValidator.validate(RECEIVER_HOOK)).doesNotThrowAnyException();
    assertThat(ssrfUrlValidator).isInstanceOf(DefaultSsrfUrlValidator.class);
    assertThat(dnsResolver).isSameAs(staticDnsResolver);
    assertThat(addressPolicy).isInstanceOf(LoopbackReceiverAddressPolicy.class);
    assertThat(staticDnsResolver.lookups(StaticDnsResolver.RECEIVER_HOST)).isEqualTo(1);
  }

  @Test
  void givenHarnessContext_whenValidatingMetadataUrl_thenStillRejected() {
    // When / Then
    assertThatThrownBy(() -> ssrfUrlValidator.validate("https://169.254.169.254/"))
        .isInstanceOf(SsrfValidationException.class)
        .hasMessage("URL host is not allowed");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://receiver.test:8443/hooks",
        "http://receiver.test/hooks",
        "https://[::1]/hooks",
        "https://10.0.0.1/hooks",
        "https://unmapped.example/hooks"
      })
  void givenHarnessContext_whenValidatingUrlOutsideTestSeams_thenRejected(String url) {
    // When / Then
    assertThatThrownBy(() -> ssrfUrlValidator.validate(url))
        .isInstanceOf(SsrfValidationException.class);
  }

  // ==================== PRODUCTION PATH TESTS ====================

  @Test
  void givenHarnessContext_whenCreatingEndpointForReceiver_thenStoredCanonicalUrlIsReceiverTest() {
    // When
    var created = endpointService.createEndpoint(projectId, RECEIVER_HOOK, "harness receiver");

    // Then
    assertThat(created.endpoint().url()).isEqualTo(RECEIVER_HOOK);
    assertThat(created.signingSecret()).isNotBlank();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT url FROM endpoints WHERE id = ? AND project_id = ?",
                String.class,
                created.endpoint().id(),
                projectId))
        .isEqualTo(RECEIVER_HOOK);
  }

  // ==================== TLS SEAM TESTS ====================

  @Test
  void givenHarnessContext_whenResolvingSslBundle_thenWebhookTestBundleCreatesContext() {
    // When
    SSLContext context = sslBundles.getBundle(WEBHOOK_TEST_SSL_BUNDLE).createSslContext();

    // Then
    assertThat(context).isNotNull();
    assertThat(transportProperties.sslBundle()).isEqualTo(WEBHOOK_TEST_SSL_BUNDLE);
  }
}
