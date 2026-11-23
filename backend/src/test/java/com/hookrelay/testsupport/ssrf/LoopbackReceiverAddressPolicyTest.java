package com.hookrelay.testsupport.ssrf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.security.ssrf.DefaultSsrfUrlValidator;
import com.hookrelay.security.ssrf.PublicInternetAddressPolicy;
import com.hookrelay.security.ssrf.SsrfValidationException;
import com.hookrelay.testsupport.dns.StaticDnsResolver;
import com.hookrelay.testsupport.tls.TlsReceiver;
import java.net.InetAddress;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Unit tests for the test-only {@link LoopbackReceiverAddressPolicy}: it must widen the real
 * production policy by exactly 127.0.0.1 and the ports of running receivers, nothing else.
 */
@ExtendWith(MockitoExtension.class)
class LoopbackReceiverAddressPolicyTest {

  private final LoopbackReceiverAddressPolicy policy =
      new LoopbackReceiverAddressPolicy(new PublicInternetAddressPolicy());

  // ==================== ADDRESS TESTS ====================

  @Test
  void givenIpv4Loopback_whenValidate_thenAccepted() {
    // Given
    InetAddress loopback = InetAddress.ofLiteral("127.0.0.1");

    // When / Then
    assertThatCode(() -> policy.validate(loopback)).doesNotThrowAnyException();
  }

  @ParameterizedTest
  @ValueSource(strings = {"::1", "10.0.0.1", "169.254.169.254", "fe80::1", "0.0.0.0", "127.0.0.2"})
  void givenNonPublicAddressOtherThanLoopback_whenValidate_thenRejected(String literal) {
    // Given
    InetAddress address = InetAddress.ofLiteral(literal);

    // When / Then
    assertThatThrownBy(() -> policy.validate(address))
        .isInstanceOf(SsrfValidationException.class)
        .hasMessage("URL host is not allowed");
  }

  @Test
  void givenPublicAddress_whenValidate_thenAccepted() {
    // Given
    InetAddress publicAddress = InetAddress.ofLiteral("8.8.8.8");

    // When / Then
    assertThatCode(() -> policy.validate(publicAddress)).doesNotThrowAnyException();
  }

  // ==================== PORT TESTS ====================

  @Test
  void givenRunningReceiverPort_whenIsPortAllowed_thenTrue() {
    // Given
    try (TlsReceiver receiver = TlsReceiver.start()) {

      // When
      boolean allowed = policy.isPortAllowed(receiver.port());

      // Then
      assertThat(allowed).isTrue();
    }
  }

  @Test
  void givenPort443_whenIsPortAllowed_thenTrue() {
    // When
    boolean allowed = policy.isPortAllowed(443);

    // Then
    assertThat(allowed).isTrue();
  }

  @Test
  void givenClosedReceiverPort_whenIsPortAllowed_thenFalse() {
    // Given
    TlsReceiver receiver = TlsReceiver.start();
    int port = receiver.port();
    receiver.close();

    // When
    boolean allowed = policy.isPortAllowed(port);

    // Then
    assertThat(allowed).isFalse();
  }

  @Test
  void givenUnrelatedPort_whenIsPortAllowed_thenFalse() {
    // When
    boolean allowed = policy.isPortAllowed(8443);

    // Then
    assertThat(allowed).isFalse();
  }

  // ==================== VALIDATOR INTEGRATION TESTS ====================

  @Test
  void givenRunningReceiver_whenValidatorUsesTestPolicy_thenPortedReceiverUrlAccepted() {
    // Given
    var validator = new DefaultSsrfUrlValidator(StaticDnsResolver.loopbackReceivers(), policy);
    try (TlsReceiver receiver = TlsReceiver.start()) {

      // When / Then
      assertThatCode(() -> validator.validate(receiver.url("/hooks"))).doesNotThrowAnyException();
      assertThatCode(() -> validator.validate(receiver.deliveryUrl("/hooks")))
          .doesNotThrowAnyException();
    }
  }

  @Test
  void givenRunningReceiver_whenValidatorUsesProductionPolicy_thenReceiverUrlsStillRejected() {
    // Given
    var production = new DefaultSsrfUrlValidator(StaticDnsResolver.loopbackReceivers());
    try (TlsReceiver receiver = TlsReceiver.start()) {

      // When / Then
      assertThatThrownBy(() -> production.validate(receiver.url("/hooks")))
          .isInstanceOf(SsrfValidationException.class)
          .hasMessage("URL host is not allowed");
      assertThatThrownBy(() -> production.validate(receiver.deliveryUrl("/hooks")))
          .isInstanceOf(SsrfValidationException.class)
          .hasMessage("Only port 443 is allowed");
    }
  }
}
