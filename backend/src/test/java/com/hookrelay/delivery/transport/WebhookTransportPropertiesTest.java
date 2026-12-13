package com.hookrelay.delivery.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/** Pure unit tests for the defaults and validation of {@link WebhookTransportProperties}. */
@ExtendWith(MockitoExtension.class)
class WebhookTransportPropertiesTest {

  // ==================== DEFAULT TESTS ====================

  @Test
  void givenNoValues_whenCreated_thenDocumentedDefaultsApply() {
    // When
    WebhookTransportProperties properties =
        new WebhookTransportProperties(null, null, null, 0, 0, 0, null, null);

    // Then
    assertThat(properties.connectTimeout()).isEqualTo(Duration.ofSeconds(3));
    assertThat(properties.handshakeTimeout()).isEqualTo(Duration.ofSeconds(3));
    assertThat(properties.responseTimeout()).isEqualTo(Duration.ofSeconds(5));
    assertThat(properties.totalTimeout()).isEqualTo(Duration.ofSeconds(10));
    assertThat(properties.maxResponseBodyBytes()).isEqualTo(8192);
    assertThat(properties.maxConnections()).isEqualTo(16);
    assertThat(properties.maxConnectionsPerRoute()).isEqualTo(16);
    assertThat(properties.sslBundle()).isNull();
  }

  @Test
  void givenPackagedApplicationYml_whenReadingTheResponseBodyCap_thenEqualsTheRecordDefault()
      throws IOException {
    // Given: the packaged configuration, whose cap the receiver guide and the contract state
    List<PropertySource<?>> packaged =
        new YamlPropertySourceLoader()
            .load("packaged-application-yml", new ClassPathResource("application.yml"));

    // When
    Object cap =
        packaged.getFirst().getProperty("hookrelay.delivery.transport.max-response-body-bytes");

    // Then
    assertThat(cap)
        .isEqualTo(
            new WebhookTransportProperties(null, null, null, 0, 0, 0).maxResponseBodyBytes());
  }

  @Test
  void givenOnlyMaxConnections_whenCreated_thenPerRouteCapFollowsIt() {
    // When
    WebhookTransportProperties properties =
        new WebhookTransportProperties(null, null, null, 0, 32, 0, null, null);

    // Then
    assertThat(properties.maxConnectionsPerRoute()).isEqualTo(32);
  }

  @Test
  void givenExplicitPerRouteCap_whenCreated_thenKept() {
    // When
    WebhookTransportProperties properties =
        new WebhookTransportProperties(null, null, null, 0, 32, 8, null, null);

    // Then
    assertThat(properties.maxConnectionsPerRoute()).isEqualTo(8);
  }

  // ==================== VALIDATION TESTS ====================

  @ParameterizedTest
  @ValueSource(strings = {"PT0S", "PT-1S"})
  void givenNonPositiveTotalTimeout_whenCreated_thenRejected(String totalTimeout) {
    // When / Then: an enforced deadline of zero would abort every attempt at once
    assertThatThrownBy(() ->
            new WebhookTransportProperties(
                null, null, Duration.parse(totalTimeout), 0, 0, 0, null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid transport configuration");
  }
}
