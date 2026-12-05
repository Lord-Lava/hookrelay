package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.apache.catalina.connector.Connector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.tomcat.TomcatConnectorCustomizer;

/**
 * Pure unit tests for {@link TomcatHardeningConfiguration} and {@link TomcatHardeningProperties}
 * (ruling X-08, remediation step R8.1).
 */
@ExtendWith(MockitoExtension.class)
class TomcatHardeningConfigurationTest {

  // ==================== CUSTOMIZER TESTS ====================

  @Test
  void givenHardeningProperties_whenCustomizerApplied_thenConnectorAttributesPinned() {
    // Given: a connector with the opposite values, so the customizer must change every attribute
    Connector connector = new Connector();
    connector.setEncodedSolidusHandling("decode");
    connector.setAllowBackslash(true);
    connector.setAllowTrace(true);
    TomcatConnectorCustomizer customizer =
        new TomcatHardeningConfiguration()
            .tomcatHardeningConnectorCustomizer(
                new TomcatHardeningProperties("reject", false, false));

    // When
    customizer.customize(connector);

    // Then
    assertThat(connector.getEncodedSolidusHandling()).isEqualTo("reject");
    assertThat(connector.getAllowBackslash()).isFalse();
    assertThat(connector.getAllowTrace()).isFalse();
  }

  // ==================== PROPERTY VALIDATION TESTS ====================

  @Test
  void givenMixedCaseSolidusHandling_whenBound_thenNormalized() {
    // Given / When
    TomcatHardeningProperties properties = new TomcatHardeningProperties(" Reject ", false, false);

    // Then
    assertThat(properties.encodedSolidusHandling()).isEqualTo("reject");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "allow", "rejected"})
  void givenUnknownSolidusHandling_whenBound_thenRejected(String value) {
    // When / Then
    assertThatThrownBy(() -> new TomcatHardeningProperties(value, false, false))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "hookrelay.http.tomcat.encoded-solidus-handling must be reject, decode or passthrough");
  }

  @Test
  void givenMissingAttribute_whenBound_thenRejected() {
    // When / Then
    assertThatThrownBy(() -> new TomcatHardeningProperties(null, false, false))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("hookrelay.http.tomcat.encoded-solidus-handling must be set");
    assertThatThrownBy(() -> new TomcatHardeningProperties("reject", null, false))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("hookrelay.http.tomcat.allow-backslash must be set");
    assertThatThrownBy(() -> new TomcatHardeningProperties("reject", false, null))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("hookrelay.http.tomcat.allow-trace must be set");
  }
}
