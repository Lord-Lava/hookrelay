package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.common.Brand;
import com.hookrelay.notification.application.NotificationEmailProperties;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.info.BuildProperties;

/**
 * Unit tests of the brand-derived values of {@link NotificationConfiguration}: the email provider's
 * {@code User-Agent} and the default email names take the product name from {@link Brand}, which
 * scripts/build-brand.py generates from the brand registry, so a rebrand needs no edit here.
 */
class NotificationConfigurationTest {

  // ==================== USER-AGENT TESTS ====================

  @Test
  void givenNoBuildInformation_whenUserAgentDerived_thenProductNameOfTheBrand() {
    // When
    String userAgent = NotificationConfiguration.userAgent(null);

    // Then
    assertThat(userAgent).isEqualTo(Brand.PRODUCT_NAME);
  }

  @Test
  void givenBuildVersion_whenUserAgentDerived_thenProductNameSlashVersion() {
    // Given
    Properties entries = new Properties();
    entries.setProperty("version", "0.4.1");

    // When
    String userAgent = NotificationConfiguration.userAgent(new BuildProperties(entries));

    // Then
    assertThat(userAgent).isEqualTo(Brand.PRODUCT_NAME + "/0.4.1");
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {" ", "\t"})
  void givenMissingOrBlankVersion_whenUserAgentDerived_thenProductNameOnly(String version) {
    // Given
    Properties entries = new Properties();
    if (version != null) {
      entries.setProperty("version", version);
    }

    // When
    String userAgent = NotificationConfiguration.userAgent(new BuildProperties(entries));

    // Then
    assertThat(userAgent).isEqualTo(Brand.PRODUCT_NAME);
  }

  // ==================== DEFAULT NAME TESTS ====================

  @Test
  void givenNoConfiguredName_whenDefaultRead_thenProductNameOfTheBrand() {
    // When
    String defaultName = NotificationEmailProperties.DEFAULT_NAME;

    // Then
    assertThat(defaultName).isEqualTo(Brand.PRODUCT_NAME);
  }
}
