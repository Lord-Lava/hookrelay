package com.hookrelay.security.ssrf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for the production {@link PublicInternetAddressPolicy}.
 *
 * <p>The twelve address cases are the former {@code SsrfAddressValidatorTest} cases with identical
 * inputs; they now exercise the policy bean that both registration and delivery consult.
 */
@ExtendWith(MockitoExtension.class)
class PublicInternetAddressPolicyTest {

  private final PublicInternetAddressPolicy policy = new PublicInternetAddressPolicy();

  // ==================== ACCEPTED ADDRESS TESTS ====================

  @Test
  void givenPublicIPv4Address_whenValidate_thenAccepted() throws Exception {
    // Given
    InetAddress google = InetAddress.getByName("8.8.8.8");
    InetAddress cloudflare = InetAddress.getByName("1.1.1.1");

    // When / Then
    assertThatCode(() -> policy.validate(google)).doesNotThrowAnyException();
    assertThatCode(() -> policy.validate(cloudflare)).doesNotThrowAnyException();
  }

  @Test
  void givenPublicIPv6Address_whenValidate_thenAccepted() throws Exception {
    // Given
    InetAddress address = InetAddress.getByName("2001:4860:4860::8888");

    // When / Then
    assertThatCode(() -> policy.validate(address)).doesNotThrowAnyException();
  }

  // ==================== REJECTED ADDRESS TESTS ====================

  @Test
  void givenLoopbackIPv4Address_whenValidate_thenRejected() throws Exception {
    // Given
    InetAddress address = InetAddress.getByName("127.0.0.1");

    // When / Then
    assertRejected(address);
  }

  @Test
  void givenLoopbackIPv6Address_whenValidate_thenRejected() throws Exception {
    // Given
    InetAddress address = InetAddress.getByName("::1");

    // When / Then
    assertRejected(address);
  }

  @Test
  void givenPrivateIPv4Address_whenValidate_thenRejected() throws Exception {
    // Given
    InetAddress classA = InetAddress.getByName("10.0.0.1");
    InetAddress classB = InetAddress.getByName("172.16.0.1");
    InetAddress classC = InetAddress.getByName("192.168.1.1");

    // When / Then
    assertRejected(classA);
    assertRejected(classB);
    assertRejected(classC);
  }

  @Test
  void givenLinkLocalIPv6Address_whenValidate_thenRejected() throws Exception {
    // Given
    InetAddress address = InetAddress.getByName("fe80::1");

    // When / Then
    assertRejected(address);
  }

  @Test
  void givenDocumentationIPv6Address_whenValidate_thenRejected() throws Exception {
    // Given
    InetAddress address = InetAddress.getByName("2001:db8::1");

    // When / Then
    assertRejected(address);
  }

  @Test
  void givenMulticastIPv4Address_whenValidate_thenRejected() throws Exception {
    // Given
    InetAddress address = InetAddress.getByName("224.0.0.1");

    // When / Then
    assertRejected(address);
  }

  @Test
  void givenZeroNetworkAddress_whenValidate_thenRejected() throws Exception {
    // Given
    InetAddress address = InetAddress.getByName("0.0.0.0");

    // When / Then
    assertRejected(address);
  }

  @Test
  void givenCarrierGradeNatAddress_whenValidate_thenRejected() throws Exception {
    // Given
    InetAddress address = InetAddress.getByName("100.64.0.1");

    // When / Then
    assertRejected(address);
  }

  @Test
  void givenDocumentationIPv4Address_whenValidate_thenRejected() throws Exception {
    // Given
    InetAddress testNet1 = InetAddress.getByName("192.0.2.1");
    InetAddress testNet2 = InetAddress.getByName("198.51.100.1");
    InetAddress testNet3 = InetAddress.getByName("203.0.113.1");

    // When / Then
    assertRejected(testNet1);
    assertRejected(testNet2);
    assertRejected(testNet3);
  }

  @Test
  void givenMappedIPv4InIPv6Address_whenValidate_thenRejected() throws Exception {
    // Given
    InetAddress address = InetAddress.getByName("::ffff:10.0.0.1");

    // When / Then
    assertRejected(address);
  }

  // ==================== PORT RULE TESTS ====================

  @Test
  void givenPort443_whenIsPortAllowed_thenTrue() {
    // When
    boolean allowed = policy.isPortAllowed(443);

    // Then
    assertThat(allowed).isTrue();
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 80, 444, 8080, 8443, 65535})
  void givenPortOtherThan443_whenIsPortAllowed_thenFalse(int port) {
    // When
    boolean allowed = policy.isPortAllowed(port);

    // Then
    assertThat(allowed).isFalse();
  }

  private void assertRejected(InetAddress address) {
    assertThatThrownBy(() -> policy.validate(address))
        .isInstanceOf(SsrfValidationException.class)
        .hasMessage("URL host is not allowed");
  }
}
