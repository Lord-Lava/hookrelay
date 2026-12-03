package com.hookrelay.security.ssrf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link SsrfAddressClass} and the class the production {@link
 * PublicInternetAddressPolicy} attaches to its rejections.
 */
@ExtendWith(MockitoExtension.class)
class SsrfAddressClassTest {

  private final PublicInternetAddressPolicy policy = new PublicInternetAddressPolicy();

  // ==================== CLASSIFICATION TESTS ====================

  @ParameterizedTest
  @CsvSource({
    "0.0.0.0, unspecified",
    "127.0.0.1, loopback",
    "::1, loopback",
    "169.254.169.254, link_local",
    "fe80::1, link_local",
    "224.0.0.1, multicast",
    "10.1.2.3, private",
    "192.168.0.10, private",
    "fd00::5, private",
    "100.64.0.1, reserved",
    "192.0.2.10, reserved",
    "2001:db8::1, reserved"
  })
  void givenRejectedAddress_whenClassified_thenBoundedClassOnly(String literal, String expected) {
    // Given
    InetAddress address = InetAddress.ofLiteral(literal);

    // When
    SsrfAddressClass addressClass = SsrfAddressClass.of(address);

    // Then
    assertThat(addressClass.label()).isEqualTo(expected);
  }

  // ==================== POLICY REJECTION TESTS ====================

  @ParameterizedTest
  @CsvSource({
    "127.0.0.1, LOOPBACK",
    "169.254.169.254, LINK_LOCAL",
    "10.1.2.3, PRIVATE",
    "fd00::5, PRIVATE",
    "198.18.0.1, RESERVED",
    "2002::1, RESERVED"
  })
  void givenNonPublicAddress_whenPolicyValidates_thenRejectionCarriesClassButNotAddress(
      String literal, SsrfAddressClass expected) {
    // Given
    InetAddress address = InetAddress.ofLiteral(literal);

    // When / Then
    assertThatThrownBy(() -> policy.validate(address))
        .isInstanceOfSatisfying(
            SsrfAddressRejectedException.class,
            rejection -> {
              assertThat(rejection.addressClass()).isEqualTo(expected);
              assertThat(rejection.getMessage())
                  .isEqualTo("URL host is not allowed")
                  .doesNotContain(literal);
            });
  }
}
