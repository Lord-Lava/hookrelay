package com.hookrelay.delivery.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.security.ssrf.DefaultSsrfUrlValidator;
import com.hookrelay.security.ssrf.DnsResolver;
import com.hookrelay.security.ssrf.PublicInternetAddressPolicy;
import java.net.UnknownHostException;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.NoSuchSslBundleException;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;

/**
 * Pure unit tests for the optional SSL-bundle trust seam of {@link SsrfSafeWebhookTransport}: the
 * bundle registry is consulted only when {@code hookrelay.delivery.transport.ssl-bundle} names a
 * bundle, and an unknown name fails construction (fail closed).
 */
@ExtendWith(MockitoExtension.class)
class SsrfSafeWebhookTransportSslBundleTest {

  private static final DnsResolver NO_DNS =
      host -> {
        throw new UnknownHostException(host);
      };

  @Mock private SslBundles sslBundles;
  @Mock private SslBundle sslBundle;

  // ==================== DEFAULT TRUST TESTS ====================

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"   "})
  void givenNoSslBundleName_whenTransportConstructed_thenRegistryIsNotConsulted(String name) {
    // Given
    WebhookTransportProperties properties = properties(name);

    // When
    SsrfSafeWebhookTransport transport = transport(properties, sslBundles);

    // Then
    assertThat(properties.sslBundle()).isNull();
    verifyNoInteractions(sslBundles);
    transport.destroy();
  }

  // ==================== BUNDLE TRUST TESTS ====================

  @Test
  void givenNamedSslBundle_whenTransportConstructed_thenContextComesFromBundle() throws Exception {
    // Given
    SSLContext bundleContext = SSLContext.getInstance("TLS");
    bundleContext.init(null, null, null);
    when(sslBundles.getBundle("receiver-ca")).thenReturn(sslBundle);
    when(sslBundle.createSslContext()).thenReturn(bundleContext);

    // When
    SsrfSafeWebhookTransport transport = transport(properties("receiver-ca"), sslBundles);

    // Then
    verify(sslBundles).getBundle("receiver-ca");
    verify(sslBundle).createSslContext();
    transport.destroy();
  }

  @Test
  void givenUnknownSslBundleName_whenTransportConstructed_thenFailsFast() {
    // Given
    WebhookTransportProperties properties = properties("missing-bundle");
    DefaultSslBundleRegistry emptyRegistry = new DefaultSslBundleRegistry();

    // When / Then
    assertThatThrownBy(() -> transport(properties, emptyRegistry))
        .isInstanceOf(NoSuchSslBundleException.class);
  }

  private static WebhookTransportProperties properties(String sslBundleName) {
    return new WebhookTransportProperties(null, null, null, 0, 0, 0, sslBundleName, null);
  }

  private static SsrfSafeWebhookTransport transport(
      WebhookTransportProperties properties, SslBundles bundles) {
    return new SsrfSafeWebhookTransport(
        new DefaultSsrfUrlValidator(NO_DNS),
        NO_DNS,
        new PublicInternetAddressPolicy(),
        properties,
        bundles);
  }
}
